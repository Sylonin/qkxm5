______________________________________________________________________

## name: reverse-engineer-bluetooth-device-protocol description: "Use when reverse-engineering a proprietary Bluetooth (Classic RFCOMM or BLE GATT) device protocol from its official companion Android app — e.g. to discover undocumented settings, hidden commands, or telemetry events not exposed in the app's UI — especially when the device is already paired to a Linux workstation and physical live interaction with the user is possible."

## When to use

The user wants to control, customize, or extend a Bluetooth device (headphones, earbuds, wearables, etc.) beyond what its official app exposes, and you have: the official app's APK, and/or access to a paired instance of the device.

## Workflow (fastest → most authoritative, layer them)

1. **Decompile the APK for protocol constants/enums.**

   - `.apkm`/bundle files are zips: extract `base.apk` first.
   - Prefer `apktool d` (via `nix-shell -p apktool`) over `jadx` — jadx's nix build pulls in
     androguard/quark-engine GUI plugins that commonly fail to build; apktool's smali output is
     sufficient and fast.
   - Search decompiled smali for the vendor's protocol/command package (grep class paths for
     terms like `assignable`, `command`, `protocol`, the feature name from the UI).
   - **Extract enum wire values register-accurately, not by eyeballing.** Kotlin enums compile to
     a constructor call per entry: `invoke-direct {v0, vNAME, vORDINAL, vVALUE}, ...-><init>`. A
     naive `grep` for a hex constant can match a *different* entry's register reuse. Instead walk
     the file linearly, tracking the last `const-string`/`const/16`/`const/4` assignment per
     register, and resolve each `invoke-direct ...-><init>` call's register operands against that
     running table. This is cheap to script (see example pattern: track `reg_str`/`reg_int` dicts,
     resolve on each constructor call) and is the only reliable way to get correct values.

1. **Capture a live protocol trace from the real app talking to the real device.**

   - Android: Developer options → "Enable Bluetooth HCI snoop log" → toggle Bluetooth off/on for a
     clean capture → perform the exact action you want to understand in the app → `adb bugreport`
     (embeds `FS/data/misc/bluetooth/logs/btsnoop_hci.log`) or pull the raw log directly if the OEM
     build exposes it under `/sdcard/`.
   - Parse with `tshark` (`nix-shell -p wireshark`): `tshark -r btsnoop_hci.log -q -z io,phs` first
     to see the protocol hierarchy (confirms RFCOMM/SPP vs BLE GATT/ATT — this determines your
     transport for the live probe in step 3). Then filter frames on the relevant channel
     (`btrfcomm.dlci==N and data`) and dump `data.data` hex per frame with a direction field
     (`frame.p2p_dir`) and frame number/relative time.
   - Reconstruct the full-duplex byte stream **per direction** (concatenate all frames sharing one
     `p2p_dir` in time order into one buffer, then parse framing on that buffer) — don't try to
     parse frame-by-frame across both directions interleaved, and don't assume a single tshark row
     is one complete protocol message (it can contain multiple, or be split across rows).
   - Correlate a specific UI action to specific wire bytes by isolating messages whose *value*
     changes between two known before/after UI states (group all message-type/dataType pairs by
     "connect burst" time windows, diff their content across windows — the one thing that changed
     is almost certainly what you're looking for) rather than eyeballing the whole trace.

1. **If the device is already paired to a Linux workstation, build a live interactive probe instead of round-tripping more phone captures.** This is dramatically faster than repeated `adb bugreport` cycles:

   - Minimal throwaway Rust binary (`bluer` crate, `rfcomm` feature, for Classic BT; devenv ad-hoc
     shell with `languages.rust.enable` + `pkg-config`/`dbus` packages) that connects directly via
     the vendor's service UUID (`bluer::rfcomm::Profile{ role: Client, auto_connect: true }`),
     replays the init handshake observed in the capture, and prints every decoded frame live.
   - Run it as a supervised background process (hub start/logs/restart) so you can iterate on the
     parser without losing the connection, and so you can **ask the user to physically perform one
     gesture/action at a time** ("please double-tap the left earbud now") and immediately read back
     exactly what fired — turns protocol discovery into a tight interactive loop instead of guessing
     from a static capture.
   - Only one control-channel client at a time is typical for these devices — if the probe hangs
     waiting for an ACK/response that never comes, the most likely cause is the phone's official app
     reconnecting and holding the channel; ask the user to disconnect/close it on the phone first.
   - Watch for message-sequence-number bugs: many of these protocols toggle a 1-bit sequence number
     per message pair; hardcoding the same seq for multiple outgoing commands in a loop causes the
     device to silently drop every command after the first (no ACK, no error) — track and alternate
     the seq value properly, exactly matching what the real capture showed.
   - Add a timeout around request/response waits during exploratory sweeps (e.g. probing unknown
     parameter IDs) — an unsupported ID is often *silently dropped* (no ACK at all) rather than
     NAK'd, which otherwise hangs the probe indefinitely.

## Judging when you've found the real mechanism vs. a coincidence

Don't trust a single before/after data point. Confirm a hypothesis by: (a) checking the SET and the
subsequent GET/RET agree byte-for-byte on the new value, (b) restoring the original value and
confirming the RET reflects that too, (c) ideally testing a second, independently distinguishable
change (different target value, different physical trigger) rather than generalizing from one
observation. Register-accurate enum extraction (step 1) is what lets you sanity-check a raw wire
byte against a *named* protocol constant instead of guessing at semantics from context alone.

## Scope honestly

If exhaustive live sweeping doesn't locate a symmetric mechanism you expect to exist (e.g. a
per-side/per-channel counterpart to something you found), don't guess and ship a wrong value against
real hardware — document the gap precisely (what was tried, what range was swept) and scope the
deliverable around what's actually confirmed, rather than blocking or fabricating the rest.
