// Throwaway Linux validation probe for the Sony WF-1000XM5 "table1/system" assignable-settings
// protocol, decoded from a live BLE/RFCOMM btsnoop capture + apktool-decompiled Sound Connect APK.
// Live listener mode: connects once, prints every decoded Command1/Command2 frame with a
// timestamp so gestures performed on the real earbuds can be correlated interactively.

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
const EARBUDS_ADDR: &str = "00:11:22:33:44:66";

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
    let addr: Address = EARBUDS_ADDR.parse().context("bad address")?;
    let device = adapter.device(addr)?;

    eprintln!("connecting to {EARBUDS_ADDR}...");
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

    let init = build_frame(0xc, 0, &[0, 0]);
    stream.write_all(&init).await?;
    loop {
        let f = read_frame(&mut stream, &mut reader).await?;
        handle_frame(&mut stream, &f, start).await?;
        if f.message_type == 0x1 {
            break;
        }
    }

    // optional one-shot raw param write, e.g. SET_PRESET=03:02,20,35 (paramId:contentByte,contentByte,...)
    if let Ok(spec) = std::env::var("SET_PRESET") {
        let (param_hex, content_spec) =
            spec.split_once(':').expect("SET_PRESET=paramId:byte,byte,..., all hex");
        let param = u8::from_str_radix(param_hex, 16).expect("bad paramId hex");
        let content: Vec<u8> = content_spec
            .split(',')
            .map(|b| u8::from_str_radix(b.trim(), 16).expect("bad content byte hex"))
            .collect();
        eprintln!("=== sending SET param 0x{param:02x} content={} ===", hex(&content));
        let mut payload = vec![0xf8, param];
        payload.extend_from_slice(&content);
        let set_frame = build_frame(0xc, 1, &payload);
        stream.write_all(&set_frame).await?;
        loop {
            let f = read_frame(&mut stream, &mut reader).await?;
            handle_frame(&mut stream, &f, start).await?;
            if f.message_type == 0x1 {
                eprintln!("=== SET acked ===");
                break;
            }
        }
    }

    // optional one-shot param read, e.g. GET_PARAM=02,04,0e:05 (comma-separated
    // [messageType:]paramId, both hex; messageType defaults to 0xc/Command1)
    if let Ok(spec) = std::env::var("GET_PARAM") {
        let mut get_seq: u8 = 1; // first command after init always uses seq=1
        for entry in spec.split(',') {
            let (mtype_hex, param_hex) = entry.split_once(':').unwrap_or(("c", entry));
            let mtype = u8::from_str_radix(mtype_hex.trim(), 16).expect("bad messageType hex");
            let param = u8::from_str_radix(param_hex.trim(), 16).expect("bad paramId hex");
            eprintln!("=== GET messageType=0x{mtype:02x} param=0x{param:02x} (seq={get_seq}) ===");
            let get_frame = build_frame(mtype, get_seq, &[0xf6, param]);
            stream.write_all(&get_frame).await?;
            let ack = tokio::time::timeout(Duration::from_millis(1500), async {
                loop {
                    let f = read_frame(&mut stream, &mut reader).await?;
                    handle_frame(&mut stream, &f, start).await?;
                    if f.message_type == 0x1 {
                        return Ok::<u8, anyhow::Error>(f.seq);
                    }
                }
            })
            .await;
            match ack {
                Ok(Ok(seq)) => get_seq = seq,
                _ => {
                    eprintln!("    (no ack within 1.5s, skipping -- param likely unsupported)");
                    get_seq ^= 1; // guess the toggle anyway so we don't desync further params
                }
            }
        }
    }

    eprintln!("=== listening. perform gestures now. ===");

    loop {
        let f = read_frame(&mut stream, &mut reader).await?;
        handle_frame(&mut stream, &f, start).await?;
    }
}
