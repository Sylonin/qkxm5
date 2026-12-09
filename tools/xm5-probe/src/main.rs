// Linux validation probe for the Sony WF-1000XM5/WF-1000XM6 protocol, decoded from a live
// BLE/RFCOMM btsnoop capture + apktool-decompiled Sound Connect APK.
// Live listener mode: connects once, enables tap telemetry, prints every decoded Command1/Command2
// frame with a timestamp so gestures performed on the real earbuds can be correlated interactively.
//
// Env vars (all hex): EARBUDS_ADDR=AA:BB:.. (default: the XM5 below), SET_PRESET=paramId:byte,..,
// GET_PARAM=[messageType:]paramId,.., SEND=[messageType:]payload,.. (raw payloads, e.g.
// SEND=0600,6619,f003 asks for the support-function list, the XM6 NC/ASM record, and the
// touch-sensor capability).

use anyhow::{Context, Result, bail};
use bluer::rfcomm::{Profile, Role, Stream};
use bluer::{Address, Session};
use std::time::{Duration, Instant};
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::time::sleep;
use uuid::Uuid;

const HEADER: u8 = 0x3e;
const TRAILER: u8 = 0x3c;
const ESCAPE: u8 = 0x3d;
const ESCAPE_MASK: u8 = 0b1110_1111;
const SONY_SERVICE_UUID: Uuid = Uuid::from_u128(0x956C7B26_D49A_4BA8_B03F_B17D393CB6E2);
const DEFAULT_EARBUDS_ADDR: &str = "00:11:22:33:44:66";

fn checksum(bytes: &[u8]) -> u8 {
    bytes.iter().fold(0u8, |acc, b| acc.wrapping_add(*b))
}

fn push_escaped(out: &mut Vec<u8>, byte: u8) {
    if matches!(byte, HEADER | TRAILER | ESCAPE) {
        out.push(ESCAPE);
        out.push(byte & ESCAPE_MASK);
    } else {
        out.push(byte);
    }
}

fn build_frame(message_type: u8, seq: u8, payload: &[u8]) -> Vec<u8> {
    let mut buf = Vec::with_capacity(payload.len() + 7);
    buf.push(message_type);
    buf.push(seq);
    buf.extend((payload.len() as u32).to_be_bytes());
    buf.extend_from_slice(payload);
    buf.push(checksum(&buf));
    let mut out = Vec::with_capacity(buf.len() + 2);
    out.push(HEADER);
    for b in buf {
        push_escaped(&mut out, b);
    }
    out.push(TRAILER);
    out
}

#[derive(Debug)]
struct Frame {
    message_type: u8,
    seq: u8,
    payload: Vec<u8>,
}

#[derive(Default)]
struct FrameReader {
    raw: Vec<u8>,
    in_frame: bool,
    escape_next: bool,
}

impl FrameReader {
    fn push_byte(&mut self, b: u8) -> Option<Frame> {
        if !self.in_frame {
            if b == HEADER {
                self.in_frame = true;
                self.raw.clear();
            }
            return None;
        }
        if self.escape_next {
            self.raw.push(b | !ESCAPE_MASK);
            self.escape_next = false;
            return None;
        }
        if b == ESCAPE {
            self.escape_next = true;
            return None;
        }
        if b == TRAILER {
            self.in_frame = false;
            if self.raw.len() < 6 {
                return None;
            }
            let message_type = self.raw[0];
            let seq = self.raw[1];
            let len = u32::from_be_bytes([self.raw[2], self.raw[3], self.raw[4], self.raw[5]]) as usize;
            if self.raw.len() < 6 + len + 1 {
                return None;
            }
            let payload = self.raw[6..6 + len].to_vec();
            return Some(Frame { message_type, seq, payload });
        }
        self.raw.push(b);
        None
    }
}

fn describe_c9(payload: &[u8]) -> Option<String> {
    if payload.len() < 3 || payload[0] != 0xc9 {
        return None;
    }
    // length byte position varies (seen at offset 2 for "keyLTap"-style records, offset 3 for
    // "opXxx"-style records) -- try both and take whichever yields a string that exactly
    // accounts for the remaining bytes (allowing up to 2 trailing padding bytes).
    for len_pos in [2usize, 3usize] {
        if payload.len() <= len_pos {
            continue;
        }
        let len = payload[len_pos] as usize;
        let start = len_pos + 1;
        if start + len > payload.len() {
            continue;
        }
        if let Ok(s) = std::str::from_utf8(&payload[start..start + len]) {
            if s.chars().all(|c| c.is_ascii_graphic()) && !s.is_empty() {
                return Some(s.to_string());
            }
        }
    }
    None
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect::<Vec<_>>().join("")
}

async fn read_frame(stream: &mut Stream, reader: &mut FrameReader) -> Result<Frame> {
    let mut byte = [0u8; 1];
    loop {
        stream.read_exact(&mut byte).await.context("stream closed while reading frame")?;
        if let Some(frame) = reader.push_byte(byte[0]) {
            return Ok(frame);
        }
    }
}

/// Sends one command and handles inbound frames until its ack, returning the next sequence number
/// (the ack carries it). Replies that follow the ack are printed by whatever reads next.
async fn send_command(
    stream: &mut Stream,
    reader: &mut FrameReader,
    start: Instant,
    message_type: u8,
    seq: u8,
    payload: &[u8],
) -> Result<u8> {
    eprintln!("=== send messageType=0x{message_type:02x} seq={seq} payload={} ===", hex(payload));
    stream.write_all(&build_frame(message_type, seq, payload)).await?;
    let ack = tokio::time::timeout(Duration::from_millis(1500), async move {
        loop {
            let f = read_frame(stream, reader).await?;
            handle_frame(stream, &f, start).await?;
            if f.message_type == 0x1 {
                return Ok::<u8, anyhow::Error>(f.seq);
            }
        }
    })
    .await;
    match ack {
        Ok(result) => result,
        Err(_) => {
            eprintln!("    (no ack within 1.5s, skipping -- command likely unsupported)");
            Ok(seq ^ 1) // guess the toggle anyway so later commands don't desync
        }
    }
}

/// Splits a `[messageType:]rest` entry; messageType is hex and defaults to 0xc (Command1).
fn split_message_type(entry: &str) -> (u8, &str) {
    let (mtype_hex, rest) = entry.split_once(':').unwrap_or(("c", entry));
    let mtype = u8::from_str_radix(mtype_hex.trim(), 16).expect("bad messageType hex");
    (mtype, rest.trim())
}

async fn handle_frame(stream: &mut Stream, f: &Frame, start: Instant) -> Result<()> {
    let t = start.elapsed().as_secs_f32();
    if f.message_type == 0x1 {
        println!("[{t:8.3}s] ACK seq={}", f.seq);
        return Ok(());
    }
    if f.message_type == 0xc || f.message_type == 0xe {
        // ack every inbound command frame
        let ack_seq = 1u8.wrapping_sub(f.seq);
        let ack = build_frame(0x1, ack_seq, &[]);
        stream.write_all(&ack).await?;

        if f.payload.is_empty() {
            println!("[{t:8.3}s] Command{} empty payload", if f.message_type == 0xc { 1 } else { 2 });
            return Ok(());
        }
        match f.payload[0] {
            0xc9 => {
                if let Some(s) = describe_c9(&f.payload) {
                    println!("[{t:8.3}s] >>> TAP TELEMETRY: {s:<20} (raw: {})", hex(&f.payload));
                } else {
                    println!("[{t:8.3}s] >>> 0xc9 (unparsed): {}", hex(&f.payload));
                }
            }
            0xf7 if f.payload.len() >= 2 => {
                println!(
                    "[{t:8.3}s] RET param 0x{:02x} content={}",
                    f.payload[1],
                    hex(&f.payload[2..])
                );
            }
            other => {
                println!("[{t:8.3}s] Command{} dataType=0x{other:02x} raw={}", if f.message_type == 0xc { 1 } else { 2 }, hex(&f.payload));
            }
        }
    }
    Ok(())
}

#[tokio::main]
async fn main() -> Result<()> {
    let session = Session::new().await?;
    let adapter = session.default_adapter().await?;
    let addr_str = std::env::var("EARBUDS_ADDR").unwrap_or_else(|_| DEFAULT_EARBUDS_ADDR.to_string());
    let addr: Address = addr_str.parse().context("bad EARBUDS_ADDR")?;
    let device = adapter.device(addr)?;

    eprintln!("connecting to {addr_str}...");
    if !device.is_connected().await.unwrap_or(false) {
        device.connect().await.context("failed to connect (classic BT). Is the case open / earbuds powered on?")?;
    }
    eprintln!("connected at BT level, registering Sony RFCOMM profile...");

    let profile = Profile {
        uuid: SONY_SERVICE_UUID,
        role: Some(Role::Client),
        auto_connect: Some(true),
        ..Default::default()
    };
    let mut profile_handle = session.register_profile(profile).await?;

    let connection = tokio::select! {
        Some(req) = futures::StreamExt::next(&mut profile_handle) => req,
        _ = sleep(Duration::from_secs(8)) => bail!("timed out waiting for RFCOMM profile connection"),
    };
    let mut stream = connection.accept()?;
    eprintln!("RFCOMM channel open. Sending init handshake...");

    let mut reader = FrameReader::default();
    let start = Instant::now();

    let mut seq = send_command(&mut stream, &mut reader, start, 0xc, 0, &[0, 0]).await?;

    // LOG_SET_STATUS: enable the time-series operation log, without which no 0xc9 gesture
    // records arrive (see the app's Command.EnableTapTelemetry).
    seq = send_command(&mut stream, &mut reader, start, 0xc, seq, &[0xc4, 0x01, 0x00]).await?;

    // optional one-shot raw param write, e.g. SET_PRESET=03:02,20,35 (paramId:contentByte,contentByte,...)
    if let Ok(spec) = std::env::var("SET_PRESET") {
        let (param_hex, content_spec) =
            spec.split_once(':').expect("SET_PRESET=paramId:byte,byte,..., all hex");
        let param = u8::from_str_radix(param_hex, 16).expect("bad paramId hex");
        let mut payload = vec![0xf8, param];
        payload.extend(
            content_spec
                .split(',')
                .map(|b| u8::from_str_radix(b.trim(), 16).expect("bad content byte hex")),
        );
        seq = send_command(&mut stream, &mut reader, start, 0xc, seq, &payload).await?;
    }

    // optional one-shot param reads, e.g. GET_PARAM=02,04,0e:05
    if let Ok(spec) = std::env::var("GET_PARAM") {
        for entry in spec.split(',') {
            let (mtype, param_hex) = split_message_type(entry);
            let param = u8::from_str_radix(param_hex, 16).expect("bad paramId hex");
            seq = send_command(&mut stream, &mut reader, start, mtype, seq, &[0xf6, param]).await?;
        }
    }

    // optional raw payloads, e.g. SEND=0600,6619,0e:0600
    if let Ok(spec) = std::env::var("SEND") {
        for entry in spec.split(',') {
            let (mtype, payload_hex) = split_message_type(entry);
            let payload: Vec<u8> = (0..payload_hex.len())
                .step_by(2)
                .map(|i| u8::from_str_radix(&payload_hex[i..i + 2], 16).expect("bad payload hex"))
                .collect();
            seq = send_command(&mut stream, &mut reader, start, mtype, seq, &payload).await?;
        }
    }

    eprintln!("=== listening. perform gestures now. ===");

    loop {
        let f = read_frame(&mut stream, &mut reader).await?;
        handle_frame(&mut stream, &f, start).await?;
    }
}
