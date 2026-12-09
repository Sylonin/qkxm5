---
name: reverse-engineer-sony-android-headphone-protocol
description: 'Reverse-engineering Sony Sound Connect MDR/tandem Bluetooth protocol (WF-/WH-): hidden settings, tap actions, missing 0xc9 tap telemetry'
---

## Two complementary techniques

1. **Static**: `apktool d` the Sound Connect APK, grep `com/sony/songpal/mdr/kmp/tandem/command/v2/...` for `Protocol*`/enum classes. Extract enum wire byte values *register-accurately*, not by eyeballing nearby `const` lines — Kotlin-compiled enum constructors reuse registers across entries, so a naive "nearest const before invoke-direct" scan silently attributes the wrong value to a name. Walk the smali linearly, tracking the last value written to each register (`const-string`/`const/16`/`const/4`), and resolve each `invoke-direct {v0, vNAME, vORDINAL, vVALUE}, ...-><init>` call against *current* register state at that point in the file.

1. **Live, interactive, on a Linux workstation the earbuds are already paired to** (fastest ground-truth loop, no phone bugreport round-trips needed): write a small Rust probe using `bluer` (BlueZ D-Bus bindings, `rfcomm` feature) that connects directly via the vendor RFCOMM SPP UUID (register a `Profile { uuid, role: Role::Client, auto_connect: Some(true) }`, accept the resulting connection). Implement the MDR/tandem frame codec directly in the probe (don't fight importing someone else's crate's private types) — header `0x3e`, MessageType(1B: `0x1`=Ack,`0xc`=Command1/"table1",`0xe`=Command2/"table2"), seq(1B), len(4B BE), payload, checksum(1B sum), trailer `0x3c`, with `0x3e/0x3c/0x3d` byte-stuffed via `0x3d` + `(byte & 0xef)`. Run it under `hub` (`start`/`logs`/`stop`) so you can watch live decoded output while asking the user to perform one physical gesture at a time in the same turn loop — this turns "reverse-engineer a touch/button gesture protocol" into a fast, fully-verified back-and-forth instead of guesswork from a single static capture.

## Gotchas specific to this protocol family

- **Only one control-channel client at a time.** If the phone's own Sound Connect app (or any other MDR client) is connected, your probe's RFCOMM connect will hang forever after "sending init handshake" with zero response — not an error, just silent starvation. Ask the user to disconnect/forget the earbuds from their phone (or toggle phone Bluetooth off) before your probe can hold the channel.
- **Sequence numbers must alternate**, tracked from the seq value returned in each Ack frame (`build_frame` for your next outgoing command uses whatever seq the last Ack carried; the very first command after Init always uses seq=1). Hardcoding seq=1 on every send only works for a single request — a second request sent with a stale seq gets silently dropped (no Ack, no error), which looks identical to "this param id is invalid". Always alternate properly before concluding a param/opcode is unsupported.
- **A "single param covers N related settings" record is common and easy to misattribute.** Don't assume "byte N of this record = side/key selector" just because it happens to stay constant while you only tested changing one side. Verify by deliberately changing the *other* candidate byte's value with everything else held fixed, and observing the *other* physical device/side react — that's the only way to distinguish "constant selector byte" from "constant because you never touched that side" or "coincidentally matches the untouched side's current value."
- **Telemetry fires independent of what (if anything) is bound to a gesture, but only after the client subscribes** (see "Enabling tap telemetry" below). Sony's earbuds push human-readable ASCII event telemetry (e.g. dataType `0xc9` under Command1: `"keyLTap"`, `"keyRDoubleTap"`, `"keyLHold"`, plus resulting `"opPlay"`/`"opNext"`/etc, and unrelated in-ear-detection events like `"rUnitWear"`) to whichever subscribed client holds the control channel, on every physical gesture, *even when that gesture has "Not Assigned"/no local function* — confirmed by an unassigned "hold" gesture still emitting its `key*` event with no paired `op*` event. This is a far more reliable hook for building custom reactions than fighting the local preset-assignment SET command: bind the gesture to something harmless (or `NO_FUNCTION`/"Not Assigned" if available) in Sony's own settings to suppress the local side-effect, then have your own client react to the telemetry event instead.
- These ASCII telemetry records have an inconsistent length-prefix byte position (one byte before the string for `"key*"` records, two bytes before for `"op*"`/other records under the same dataType) — when parsing, try multiple plausible offsets and accept whichever yields a fully-printable ASCII string that exactly consumes the remaining bytes, rather than hardcoding one offset.
- When a param space is genuinely limited (a related record you expect isn't found at the id you guessed), sweep exhaustively across *both* `Command1`/"table1" and `Command2`/"table2" namespaces before concluding it's missing — the two use separate, non-overlapping param-id spaces for otherwise-similar-looking GET/SET/RET conventions (same `0xf6`/`0xf7`/`0xf8`-style opcode bytes can appear under both message types with completely different semantics).

## Enabling tap telemetry (no 0xc9 frames arrive)

Symptom: Init, ANC, battery and preset GET/SET frames all arrive, but physical taps and holds produce no frame and no parse failure. The earbuds stream gesture events only after a client subscribes; Sound Connect subscribes on every connection, so captures made while it was active look as if telemetry is unconditional.

Fix: after Init on every connection, send as Command1 (message type `0x0c`) payload `[0xc4, 0x01, 0x00]`:

- `0xc4` = `table1.Command.LOG_SET_STATUS`.
- `0x01` = `LogInquiredType.TIME_SERIES_OPERATIONLOG_NOTIFIER`: turns on the `0xc9` `keyXTap`/`keyXDoubleTap`/`keyXHold` and `opPlay`/`opNext` stream.
- `0x00` = `EnableDisable.ENABLE` (ENABLE is 0x00, not 0x01 in this enum).
- Wrong type `0x00` (`ACTION_LOG_NOTIFIER`) is also accepted but only makes the earbuds upload JSON usage-statistics records inside `0xc9` frames, which are easy to mistake for success.

Verify: log every raw inbound COMMAND1/COMMAND2 payload before parsing (a `parsePayload` returning null hides frames), hold one earbud, expect `c9 01 08 6b 65 79 52 48 6f 6c 64 ...` (`keyRHold`).

Finding opcodes in Sound Connect smali (`apktool d`, see the android-apk-reverse-engineering-nixos skill):

- Opcode enum: `com/sony/songpal/tandemfamily/message/mdr/v2/table1/Command.smali`; log params: `.../table1/log/param/LogInquiredType.smali`.
- Payload builders sit in obfuscated classes such as `nf0/f$b` (action log) and `nf0/g$b` (time series). Find them by grepping for the enum type descriptor, then read the builder's `b([B)Z` validator for the exact byte layout.

App gotcha: a foreground `TapActionService` with no boot receiver does not come back after a reboot or force-stop, even with its saved `enabled` flag true. Restart it from a visible activity's `onStart` (qkxm5 uses `TapActionBootReceiver` on MY_PACKAGE_REPLACED/boot), otherwise gestures reach the repository but nobody performs them.
