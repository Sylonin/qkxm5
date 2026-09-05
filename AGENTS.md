# AGENTS.md

Android app (Kotlin + Jetpack Compose) controlling a Sony WF-1000XM5 over Bluetooth Classic
RFCOMM: a Quick Settings tile for noise-control mode, and custom per-gesture touch-sensor actions
(launch any app on tap/double-tap/triple-tap/hold, per earbud). See `README.md` for the
user-facing feature writeup, tile long-press limitations, and battery-usage design; this file is
the agent-facing map plus the wire protocol, which the README only summarizes.

## Environment

Nix + devenv, wired via direnv (`direnv allow`). Provisions Android SDK (platform 37, build-tools
37.0.0), JDK 21, Gradle 9.5.1 (`pkgs.gradle_9` explicitly — do **not** add
`languages.kotlin.enable`, it shadows this with nixpkgs' 8.x `gradle` alias and breaks AGP 9.2's
minimum-Gradle check; see `devenv.nix` comments). No emulator/NDK: this app only ever talks to
real hardware over RFCOMM.

```
devenv shell -- gradle assembleDebug         # app/build/outputs/apk/debug/app-debug.apk
devenv shell -- gradle testDebugUnitTest     # JVM unit tests (bluetooth/ codec + enums)
devenv shell -- gradle lintDebug
devenv shell -- gradle installDebug          # requires adb reachable to a paired device
devenv shell -- treefmt                      # ktfmt/nixfmt/yamlfmt/taplo/mdformat/xmllint
```

`installRelease`/`assembleRelease` need a real signing key (env vars `ANDROID_KEYSTORE_FILE`,
`ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEYSTORE_ALIAS` — see `app/build.gradle.kts`'s
`signingConfigs`); without them the release build type silently falls back to the committed debug
keystore (fine for local `adb install`, not for real distribution). The actual distribution key
lives in a separate KeePass vault, not in this repo or on disk anywhere by default.

Before running anything against real hardware: pair the earbuds with the target phone/PC through
the system Bluetooth as usual first — this app and `tools/xm5-probe` both only open an RFCOMM
socket to an already-bonded device, neither scans nor pairs. The earbuds' `SPP` control channel
accepts one client at a time: a phone actively connected via Sound Connect (or this app) will
block a PC-side tool (or vice versa) from reaching it — disconnect one side before using the
other.

## Architecture

```
red.piper.wfanc/
├── WfancApp                          application-scoped EarbudsRepository singleton
├── bluetooth/
│   ├── Framing.kt                     byte-stuffed frame encode/decode + checksum
│   ├── Command.kt / Payload.kt        protocol opcodes/payload layouts
│   ├── AncMode.kt / BatteryType.kt    ANC + battery wire enums
│   ├── TapGesture.kt                  the 8 touch-sensor gesture wire names (keyLTap, ...)
│   ├── AssignablePreset.kt            touch-sensor preset wire enum (32 values, only 3 in Sony's UI)
│   ├── EarbudsConnection.kt           owns one BluetoothSocket; send-and-await-ack, auto-ack inbound frames
│   └── EarbudsRepository.kt           lease-counted connection lifecycle; StateFlow<ConnectionState/AncMode/Battery/presets>, tapEvents SharedFlow
├── tile/NoiseCancellingTileService.kt Quick Settings tile
├── tapaction/
│   ├── TapActionStore.kt              SharedPreferences: gesture -> package name, service on/off
│   └── TapActionService.kt            foreground service (connectedDevice type); permanent EarbudsRepository lease, launches the configured app per gesture
└── ui/
    ├── MainActivity.kt                permission + manual controls + battery + nav buttons
    ├── TapActionsActivity.kt          per-gesture app picker + per-side Silence/Playback/ANC segmented control
    ├── BatteryInfoActivity.kt         tile long-press fallback (ACTION_QS_TILE_PREFERENCES)
    └── theme/Theme.kt                 Compose Material3 theme
```

`EarbudsRepository` is the one connection owner; everything else acquires/releases a lease
(`acquire()`/`release()`) rather than touching `EarbudsConnection` directly. `TapActionService`
holds a *permanent* lease for as long as it's running — that's what lets tap actions fire with no
activity/tile visible, unlike every other lease holder (which releases on `onStop()`/panel-close
and lets the socket idle-timeout after `IDLE_DISCONNECT_DELAY_MS`).

## Wire protocol (table1/system namespace)

Frame: `0x3e HEADER | MessageType(1B) | seq(1B) | len(4B BE) | payload(len B) | checksum(1B) | 0x3c TRAILER`, with `0x3e`/`0x3c`/`0x3d` inside the framed region byte-stuffed as `0x3d, (byte & 0xef)`. `MessageType`: `0x1` Ack, `0xc` Command1 ("table1"), `0xe` Command2 ("table2", mostly
unexplored — see `tools/xm5-probe`). Reverse-engineered originally from
[usering-around/sony-wf1000xm5-controller](https://github.com/usering-around/sony-wf1000xm5-controller);
the touch-sensor pieces below were reverse-engineered directly from a decompiled Sound Connect APK
plus a live BLE/RFCOMM capture, not from that project (which doesn't cover touch-sensor config).

Two payload families matter for tap actions, both under `MessageType.COMMAND1`:

- **`0xc9` — unsolicited tap telemetry.** ASCII event names (`"keyLTap"`, `"keyRDoubleTap"`,
  `"keyLHold"`, plus resulting `"opPlay"`/`"opNext"`/... and unrelated `"rUnitWear"`/
  `"rUnitRemove"` in-ear-detection events) pushed by the earbuds on every physical gesture,
  **unconditionally** — regardless of what, if anything, is locally assigned to that gesture. This
  is the reliable hook `TapActionService` listens on; see `Payload.parseTapTelemetry` for why two
  length-prefix byte offsets have to be tried (both shapes were observed live for the same
  dataType).
- **`0xf6`/`0xf7`/`0xf8` (param id `0x03`) — GET/RET/SET of touch-sensor presets.** This is **one
  combined record for both earbuds**, content `[0x02, leftPresetByte, rightPresetByte]` — *not*
  one param per side. Proved live: changing only the third content byte flipped the right
  earbud's tap behavior independently of the left. An exhaustive sweep of every responsive param
  id in `COMMAND1`'s `0x00..0x70` and `COMMAND2`'s `0x00..0x10` found no second, per-side record.
  `EarbudsRepository.setAssignablePreset(side, preset)` therefore does a race-free
  read-modify-write (`onSubscription`-gated GET, then a combined SET) so setting one side can't
  clobber the other — **never** hand-construct a raw `SetAssignablePresets` without reading
  current state first for the untouched side.

Only ~3 of `AssignablePreset`'s 32 wire values are ever offered by Sound Connect's own UI
(`AMBIENT_SOUND_CONTROL_QUICK_ACCESS`, `PLAYBACK_CONTROL`, `NO_FUNCTION` via "Not Assigned"); the
rest (voice assistants, Teams, `CUSTOM1`/`CUSTOM2`) exist in the protocol/firmware but are
UI-filtered. `NO_FUNCTION` silences a side's local reactions while gesture *detection* (the
`0xc9` telemetry) keeps firing exactly as before — that's the mechanism this app uses to hand a
side over to fully custom actions without losing the ability to still detect the gesture.

## `tools/xm5-probe`

Standalone Rust CLI (own `devenv.nix`, `bluer` + `tokio`), not part of the Gradle build. Reads
frames the same way `Framing.kt`/`Command.kt`/`Payload.kt` do (kept independently, not shared code
— this is a throwaway-turned-kept dev tool, not a library dependency of the app) and exposes env
vars for one-shot GET/SET sweeps (`GET_PARAM=0e:05,03` — `[messageType:]paramId`, comma-separated)
plus a live tap-telemetry listener. Reach for this before guessing at undiscovered protocol
surface (e.g. the rest of `COMMAND2`/table2, or how Quick Access's own app-selection works) —
sweep param ids for a GET/RET pair, confirm the record shape with a real device round-trip, only
then port the finding into the Kotlin codec.

## Conventions

- Conventional Commits with scopes matching the package touched (`feat(tap-action): ...`,
  `fix(bluetooth): ...`, `ci: ...`, `chore(tools): ...`); see `git log` for the established style.
- Unit tests live under `app/src/test/kotlin/red/piper/wfanc/bluetooth/`, JUnit4, backtick-named
  (`` `parses tap telemetry key records as TapTriggered` ``), asserting exact byte arrays for
  codec round-trips — add coverage here for any new `Command`/`Payload` wire shape, not just a
  smoke build.
- `devenv shell -- treefmt --ci` is what CI's `fmt` stage runs; run it (not `--ci` locally, that
  variant only checks) before committing formatting-sensitive files.

## Release

Tags matching `v[0-9]+.[0-9]+.[0-9]+` (protected, maintainer-only) trigger `.gitlab-ci.yml`'s
`release`/`publish_release` stages: a real signed `assembleRelease` build (keystore from CI
variables, never committed) published as a GitLab Release with the APK attached. Bump
`versionCode`/`versionName` in `app/build.gradle.kts` before tagging — CI builds whatever's
checked out at the tag, it doesn't derive the version from the tag name.
