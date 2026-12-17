# Repository Guidelines

Android app (Kotlin + Jetpack Compose, package `red.piper.wfanc`) controlling a Sony WF-1000XM5 or WF-1000XM6
over Bluetooth Classic RFCOMM: a Quick Settings tile for noise-control mode, and custom
per-gesture touch-sensor actions (media keys, volume, noise-control switch, voice assistant, or
launch any app on tap/double-tap/triple-tap/hold, per earbud).
`README.md` is the user-facing feature writeup (tile long-press limitations, battery-usage
design); this file is the agent-facing map plus the wire protocol.

## Project Overview

- Talks only to an already-bonded WF-1000XM5 or WF-1000XM6 (`SupportedEarbuds.kt`) over an RFCOMM SPP socket — never scans or
  pairs. No emulator/NDK usage: this app has no native code and the emulator can't do real
  Bluetooth Classic.
- Two independently useful features share one Bluetooth transport (`EarbudsRepository`):
  1. **Noise-control Quick Settings tile** — cycles Off → Noise Cancelling → Ambient Sound → Off;
     mode + both-earbud battery levels always shown on the tile label/subtitle (no gesture
     required, since `TileService` has no long-press callback — see "Quick Settings tile
     long-press" in `README.md`).
  1. **Custom touch-sensor tap actions** — binds a `TapAction` (media/volume/noise-control/
     voice-assistant/launch-app) to any of the 8 physical touch-sensor gestures via a background
     foreground service, independent of any tile/activity being visible. Unset gestures default to
     what the side's "earbud default" preset would do.
- No native theme DayNight mechanism is used (that's an AppCompat/Material-library concept, not
  available at minSdk 31 native theme level) — day/night is `res/values/themes.xml` +
  `res/values-night/themes.xml` overriding `android:Theme.DeviceDefault.*` parents directly. Compose
  content uses Material You: `WfancTheme` is `MaterialExpressiveTheme` over
  `dynamic{Light,Dark}ColorScheme` (always available at minSdk 31, so no static palette).

## Architecture & Data Flow

```
red.piper.wfanc/
├── WfancApp                          application-scoped EarbudsRepository singleton (by lazy); DebugLog.init()
├── DebugLog.kt                        toggleable verbose Bluetooth-frame/gesture logging (off by default)
├── bluetooth/
│   ├── Framing.kt                     byte-stuffed frame encode/decode; FrameDecoder resyncs, never throws
│   ├── Command.kt                     outbound Command sealed interface + opcodes; buildCommand()
│   ├── Payload.kt                     inbound Payload sealed interface; parsePayload() dispatch
│   ├── AncMode.kt / BatteryType.kt    ANC + battery wire enums
│   ├── NcAsmType.kt                   per-model NC/ASM record (0x17 XM5, 0x19 XM6) + NcAsmSettings
│   ├── SupportedEarbuds.kt            supported model names; bonded-device matcher (skips LE-only LE_<model>)
│   ├── TapGesture.kt                  8 touch-sensor gesture wire names (keyLTap, keyRHold, ...)
│   ├── AssignablePreset.kt            touch-sensor preset wire enum (3 in Sony's UI, plus Custom 1/2 on the XM6)
│   ├── TouchSettings.kt               wire types for the touch capability, per-gesture ("ext") settings, voice assistant, alerts, wear state
│   ├── TouchSettingsController.kt     reads and writes the touch state; answers the XM6's alert questions
│   ├── AncNotApplied.kt               AncNotAppliedException + the reason picked when the earbuds refuse a mode
│   ├── BluetoothPermissions.kt        Context.hasBluetoothConnectPermission() extension
│   ├── EarbudsConnection.kt           owns one transport; send with ACK check and resend, ACK-before-parse, duplicate drop; request<T>()
│   └── EarbudsRepository.kt           lease-counted connection lifecycle; StateFlow<ConnectionState/AncMode/Battery/touch/wearing>, tapEvents SharedFlow
├── tile/NoiseCancellingTileService.kt Quick Settings tile
├── tapaction/
│   ├── TapAction.kt                   TapAction sealed interface + storage codec; NativeReaction per-preset gesture map
│   ├── TapActionStore.kt              SharedPreferences: gesture -> TapAction, per-side base preset, service on/off
│   ├── TouchTargetPlan.kt             computeTouchTarget(): the presets and Custom-preset gestures the earbuds should run
│   ├── GestureDecision.kt             decideGesture(): the app acts only if the earbuds did not already react
│   ├── EarbudPresetSync.kt            syncEarbudPresets(): compute the target and write it through the repository
│   ├── TapActionService.kt            foreground service (connectedDevice type); permanent lease; performs/emulates actions; battery notification + connect alert; reconnects with bounded backoff on ACL_CONNECTED or a lost session
│   └── TapActionBootReceiver.kt       restarts the service on BOOT_COMPLETED / MY_PACKAGE_REPLACED if enabled
└── ui/
    ├── MainActivity.kt                permission + manual controls + battery + "add tile" button
    ├── TapActionsActivity.kt          per-side "earbud default" toggle group + per-gesture action picker sheet, plus each side's optional "used alone" set
    ├── ConnectedToggleGroup.kt        M3 Expressive single-choice connected button group (Main + TapActions)
    ├── BatteryInfoActivity.kt         tile long-press fallback (ACTION_QS_TILE_PREFERENCES)
    ├── BatteryRow.kt                  shared label/percent row composable (Main + BatteryInfo)
    └── theme/Theme.kt                 MaterialExpressiveTheme + dynamic color
```

**Connection lifecycle.** `EarbudsRepository` is the *one* connection owner; every other class
acquires/releases a lease (`acquire()`/`release()`, or `acquireAndRefresh(callerScope)` which also
kicks a `runCatching { refreshAll() }`) rather than touching `EarbudsConnection` directly. The
socket opens lazily on first command and closes `IDLE_DISCONNECT_DELAY_MS` (20_000L) after the
last lease releases (`IDLE_DISCONNECT_DELAY_MS` in `EarbudsRepository.kt`).
`TapActionService` holds a **permanent** lease for as long as it's running — the only holder that
never calls `release()` — which is what lets tap actions fire with no activity/tile visible.

**Failure-cooldown.** `ensureConnected(force: Boolean)` — passive refreshes (`refreshAll`, tile
`onStartListening`, activity `onStart`) call it with the default `force = false` and back off new
connection attempts for `CONNECT_FAILURE_COOLDOWN_MS` (15_000L) after any prior failure, tracked
via `lastConnectFailureAtMs`. An explicit user tap (`NoiseCancellingTileService.onClick()` →
`setAncMode()`) always passes `force = true` and bypasses the cooldown. A session that ends because
the earbuds close it (`49 0f`) or the link drops also sets the cooldown.

**State exposure.** `EarbudsRepository` exposes `connectionState: StateFlow<ConnectionState>`
(`Disconnected`/`Connecting`/`Connected`/`ClosedByEarbuds`/`Failed(reason)`),
`ancMode: StateFlow<AncMode?>`, `battery: StateFlow<EarbudsBatteryState>`,
`touch: StateFlow<TouchState>` (presets, capability, per-gesture settings, voice assistant),
`wearing: StateFlow<WearState>`, `ancAvailable: StateFlow<Boolean?>`, `tapEvents: SharedFlow<TapGesture>` and `sessionLost: SharedFlow<Unit>` (a session ended on an error). UI collects with
`collectAsStateWithLifecycle()`/`combine(...)`; no ViewModel layer, no DI framework — the single
`EarbudsRepository` instance is looked up as `(application as WfancApp).earbudsRepository` from
every consumer (`WfancApp.kt:6-8`, used identically in `MainActivity`, `TapActionsActivity`,
`BatteryInfoActivity`, `NoiseCancellingTileService`, `TapActionService`).

**Wire protocol (table1/table2).** Frame: `0x3e HEADER | MessageType(1B) | seq(1B) | len(4B BE) | payload(len B) | checksum(1B) | 0x3c TRAILER`; `0x3e`/`0x3c`/`0x3d` inside the framed region are
byte-stuffed as `0x3d, (byte & 0xef)` (`Framing.kt`). `MessageType`: Ack=`0x1`,
Command1/"table1"=`0xc`, Common=`0xd`, Command2/"table2"=`0xe`, LargeCommand1=`0x2c`; every kind
except Ack must be ACKed. Table 2 is mostly unexplored (see `tools/xm5-probe`); the app reads only
the wear status from it. One outbound command is in flight at a time (`EarbudsConnection.send`
under `sendMutex`); inbound frames are ACKed independently of it. The ACK, resend and duplicate
rules follow Sound Connect and are in the `EarbudsConnection` KDoc; change them only with that
source (`wl0/c.java` in jadx 13.4.0) at hand.

These payload families matter for tap actions, all under `MessageType.COMMAND1`:

- **`0xc9` — tap telemetry, but only after a client asks.** The earbuds send none until sent
  `Command.EnableTapTelemetry` (`0xc4 0x01 0x00`, `LOG_SET_STATUS` enabling the
  `TIME_SERIES_OPERATIONLOG_NOTIFIER`), which `EarbudsRepository` sends right after `Init` on
  every connection — decompiled from Sound Connect 13.2.1's `nf0.g$b`; confirmed live, no `0xc9`
  frame arrived for any gesture without it. Once enabled, telemetry fires unconditionally on every
  physical gesture regardless of local assignment: ASCII event names `"keyLTap"`,
  `"keyRDoubleTap"`, `"keyLHold"`, etc., plus resulting `"opPlay"`/`"opNext"` and unrelated
  `"rUnitWear"`/`"rUnitRemove"` in-ear events (parsed to `Payload.WearEvent`).
  `Payload.parseTapTelemetry` tries two length-prefix byte offsets since both shapes were observed
  live for the same dataType
  — matches the standalone probe's `describe_c9` in `tools/xm5-probe/src/main.rs`. A separate
  `LogInquiredType.ACTION_LOG_NOTIFIER` (type `0x00`) exists at the same opcode; it only makes the
  earbuds upload a JSON usage-statistics blob, not gesture events — don't confuse the two.
- **`0xf6`/`0xf7`/`0xf8`/`0xf9` (param id `0x03`, `ASSIGNABLE_SETTINGS_PARAM_ID`)** — GET/RET/SET/
  NOTIFY of touch-sensor presets. **One combined record for both earbuds**, content
  `[0x02, leftPresetByte, rightPresetByte]` (`Command.SetAssignablePresets`). Proved live: changing
  only the third content byte flips the right earbud's behavior independently of the left; an
  exhaustive sweep of every responsive param id in Command1's `0x00..0x70` and Command2's
  `0x00..0x10` found no second, per-side record. **Never write `SetAssignablePresets` without both
  intended values.** After every write the earbuds notify the presets they run now, applied or
  refused, so read that back instead of trusting the write.
- **Per-gesture settings of a Custom preset (WF-1000XM6, support function `0xF3`)** — the same
  param id `0x03` with other opcodes: capability `f0`→`f1`, ext settings `fa`→`fb`, write `fc`,
  notify `fd`. The ext record lists every preset's `(action, function)` pairs and a write replaces
  the whole list, so a change starts from a fresh read (`TouchExtSettings.applying`). Order matters:
  write the ext record first, then the preset pair (`TouchSettingsController.apply`).
- **Voice assistant (`f6 04`→`f7 04`, write `f8 04`, notify `f9 04`; `30` on, `ff` off) and
  alerts (support function `0x90`).** The XM6 refuses a preset pair in which no side is on
  `PLAYBACK_CONTROL` unless the app answers its question `99 00 <message> 01` with
  `98 00 <message> 01`, and it then switches the voice assistant off and leaves it off.
  `EnableAlerts` (`94 00 00`) must be sent first or such writes are silently refused.
  `TouchSettingsController` answers yes only to the four "disable voice assistant" cautions while
  its own write is pending, and `TapActionStore.savedVoiceAssistant` makes it restore the
  assistant afterwards, including after a restart.

Per-gesture hand-over. The WF-1000XM6 offers a Custom preset per side (`CUSTOM1` left, `CUSTOM2`
right) whose gestures each run a stored function, `NO_FUNCTION` included. While custom actions are
on, `computeTouchTarget` puts a side with any non-`Default` gesture on its Custom preset, sets the
customised gestures to `NO_FUNCTION` and every other gesture to what the side's base preset does
(where the Custom preset offers it), so only the customised gestures are handed over. The user's
own Custom entry is saved in `TapActionStore` (`saved_ext_*`) before the first overwrite and written
back when the hand-over ends. A model without a usable Custom preset (the WF-1000XM5, whose
capability reply has not been captured) falls back to `NO_FUNCTION` for the whole side, and
`TapActionService` then emulates the side's remaining default gestures from
`nativeReaction(basePreset, gesture)`. Quick Attention and Quick Access can't be emulated. `0xc9`
telemetry fires whether or not anything runs for a gesture, so `decideGesture` reads the live
`TouchState` to see if the earbuds already reacted; the app then does nothing, which prevents a
double toggle. Rapid 4+-tap volume (`rapidTapVolume`) is lost on a handed-over side: it sends only
after-the-fact `opRepeatVol*`/`opVol*` records and `NO_FUNCTION` sends nothing for it.

Only 3 of `AssignablePreset`'s wire values are offered by Sound Connect's own UI:
`AMBIENT_SOUND_CONTROL_QUICK_ACCESS`, `PLAYBACK_CONTROL`, `NO_FUNCTION` ("Not Assigned"), mirrored
in `TapActionsActivity.BASE_PRESET_OPTIONS`. The XM5 rejects every other preset byte except `0x10`
(Volume Control, which ignores rapid taps); the XM6 also takes `0x71`/`0x72` and stores `0x10` as
`0xff`. Turning custom actions off restores each side's stored base preset.
`TapActionService` resyncs on every `Connected` transition.

**Used-alone profile.** Each side can enable a second `TapProfile.ALONE` set (own base preset and
4 gestures) that `TapActionStore.activeProfile()` selects while custom actions are on and that side
is the only earbud connected. Detection is `EarbudsBatteryState.aloneSide()`: an earbud in its
case reports 0% in the headphone battery record, and the earbuds push that `0x25` notify within
about a second of the lid closing (confirmed live, so there is no polling). `TapActionService`
resyncs presets whenever `aloneSide()` changes; `SetAssignablePresets` is accepted while the
other earbud is out.

**Model support.** The XM5 and XM6 share every record this app uses except the NC/ASM one. The
handshake is `Init` (reply: protocol version, table 1 and 2 flags) → `GetSupportFunctions`
(`06 00` → `07 00 n (fn, prio)×n`) → `EnableTapTelemetry` if `0xC2` is listed → `EnableAlerts` if
`0x90` is listed. The touch capability, ext and voice-assistant reads are gated on `0xF3`/`0xF4`
and tried once per session. `NcAsmType.fromSupportedFunctions` picks the record from the declared
function types, as Sound Connect 13.4.0 does (`hv.e`): `0x6b` → `0x17` (XM5, 7 bytes), `0x6d` →
`0x19` (XM6, 9 bytes, adds Auto Ambient Sound on/off and its sensitivity). The record type lives
on the repository's per-connection `Session`; never hardcode it, since the XM6 answers `66 17`
with an all-zero record that reads as "off". A set replaces the whole record, so `setAncMode`
resends the last reported fields with only the mode changed. The XM6 facts come from a real XM6
capture (austin-karren/xmbuds `knowledge/xm6-mdr-reads.md`: function list, `67 19`, both battery
records) and the decompiled Sound Connect 13.4.0 (`fn0.f`/`fn0.g` validators, `dn0.d1` builder).
Confirmed on an XM6: preset and Custom-preset writes, alerts, the voice assistant, the `keyRTap`,
`keyRDoubleTap` and `keyRTripleTap` records and the Table 2 wear status (`f2 00` → `f3 00 <code>`,
no notify when a bud moves). Not confirmed: the hold record names and the rapid-tap volume records.
A noise-control write the earbuds refuse (one bud out: they switch to Ambient Sound themselves)
throws `AncNotAppliedException`; `0x65` is an availability flag, never a mode. When several
supported models are bonded, `findPairedEarbuds` prefers the one with an A2DP or HFP link up.

## Key Directories

- `app/src/main/kotlin/red/piper/wfanc/` — all production Kotlin, structure above.
- `app/src/main/res/` — `values/` + `values-night/` (manual theme parents, no AppCompat DayNight),
  `drawable/` (3 tile-state icons: `ic_tile_off.xml`, `ic_tile_noise_cancelling.xml`,
  `ic_tile_ambient_sound.xml`), `mipmap-anydpi-v26/` (adaptive icon only — no legacy raster
  mipmaps, consistent with minSdk 31). No `res/xml/` — the tile is registered purely via the
  manifest `<service>` entry, no supplementary tile-preferences resource.
- `app/src/test/kotlin/red/piper/wfanc/{bluetooth,tapaction}/` — JVM unit tests: framing, commands,
  payloads, `EarbudsConnection` over fake streams, the touch target and gesture decision. No UI/Compose
  tests, no instrumented tests — this app has no emulator to run them against anyway.
- `tools/xm5-probe/` — standalone Rust CLI (own `devenv.nix`, `Cargo.toml`; `bluer` + `tokio`), not
  part of the Gradle build. Reimplements framing independently (not shared code with the Kotlin
  codec) as a throwaway-turned-kept protocol-sweeping dev tool.
- Root: `build.gradle.kts`/`settings.gradle.kts` (empty top-level, all config in `app/`),
  `gradle/libs.versions.toml` (version catalog), `.gitlab-ci.yml`, `devenv.nix`/`devenv.yaml`.

## Development Commands

```
devenv shell -- gradle assembleDebug         # app/build/outputs/apk/debug/app-debug.apk
devenv shell -- gradle assembleRelease       # app/build/outputs/apk/release/app-release.apk
devenv shell -- gradle testDebugUnitTest     # JVM unit tests (bluetooth/ codec + enums)
devenv shell -- gradle lintDebug
devenv shell -- gradle installDebug          # requires adb reachable to a paired device
devenv shell -- gradle installRelease
devenv shell -- treefmt                      # ktfmt/nixfmt/yamlfmt/taplo/mdformat/xmllint
```

`devenv shell -- treefmt --ci` is what CI's `fmt` stage runs (check-only, no rewrite) — run plain
`treefmt` (which rewrites) locally before committing formatting-sensitive files.

`installRelease`/`assembleRelease` need real signing env vars (`ANDROID_KEYSTORE_FILE`,
`ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEYSTORE_ALIAS`, read in `app/build.gradle.kts`'s
`signingConfigs`); without them `release` silently falls back to
`signingConfigs.getByName("debug")` — fine for local `adb install`, not for distribution. The real
distribution key lives in a separate KeePass vault, never in this repo or on disk by default.

Before running anything against real hardware: pair the earbuds with the target phone/PC through
system Bluetooth first (this app and `tools/xm5-probe` only open a socket to an already-bonded
device). The earbuds' SPP channel accepts one client at a time — a phone connected via Sound
Connect (or this app) blocks a PC-side tool from reaching it, and vice versa; disconnect one side
before using the other.

## Code Conventions & Common Patterns

- **No DI framework, no ViewModel layer.** Single `EarbudsRepository` instance owned by
  `WfancApp: Application`, looked up everywhere as `(application as WfancApp).earbudsRepository`.
  State flows outward via `StateFlow`/`SharedFlow`; Compose screens collect with
  `collectAsStateWithLifecycle()`, `TileService`/`Service` collect in a
  `CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)` job started in
  `onStartListening()`/`onCreate()` and cancelled in `onStopListening()`/`onDestroy()`.
- **Lease pattern, not raw connect/disconnect.** Any new lease holder must call
  `repository.acquire()`/`acquireAndRefresh(scope)` on becoming active and `repository.release()`
  on becoming inactive — never hold `EarbudsConnection` directly or bypass the lease count.
  Exception: `TapActionService` acquires once in `onCreate()` and never releases, by design.
  `IDLE_DISCONNECT_DELAY_MS` / `CONNECT_FAILURE_COOLDOWN_MS` constants live in
  `EarbudsRepository.kt` — change both call sites' comments if you retune either.
  - **Write, then verify from the earbuds.** `setAncMode` and the touch writes never set a
    `StateFlow` from the request: they wait for the earbuds' notify or read the value back, and
    report a refusal (`AncNotAppliedException`, `TouchApplyResult.applied == false`). The first
    `setAncMode` on a connection reads the NC/ASM record before writing it, since the write must
    carry its fields.
- **Sealed interfaces for wire types, not enums-with-payload.** `Command` (outbound) and `Payload`
  (inbound) are `sealed interface` with `data object`/`data class` variants per shape; `AncMode`,
  `BatteryType`, `TapGesture`, `AssignablePreset` are plain enums with a `byteValue`/`wireName`
  property and a `companion object fun from*()` lookup — follow this exact shape for any new wire
  type rather than introducing when/string dispatch elsewhere.
- **Wire constants are `private const val` at file top**, named `OPCODE_*`/`PAYLOAD_*`, hex as
  `0xNN` or `0xNN.toByte()` when signed-byte overflow requires it (see `Command.kt:3-8`,
  `Payload.kt:3-9`). Keep new opcodes in this style, not inline magic numbers.
- **Doc comments carry reverse-engineering provenance.** Every wire-format class/constant has a
  KDoc explaining *how* it was verified (decompiled APK register, live capture, exhaustive param
  sweep) — continue this when adding new wire surface; it's load-bearing context for future
  protocol work, not incidental commentary.
- **Error handling:** `ConnectionState.Failed(reason: String)` for connection-layer failures;
  `runCatching { }.onFailure { Log.w(TAG, ...) }` for best-effort background refreshes that
  shouldn't crash a caller; `parsePayload`/`parseTapTelemetry`/etc. return nullable (`Payload?`)
  rather than throwing on unrecognized/malformed input — unknown payloads are silently ignored, not
  logged as errors. `FrameDecoder` drops bad frames and resyncs instead of throwing.
- **SharedPreferences, not a heavier storage layer**, for the small tap-action config
  (`TapActionStore`: `enabled` and `connect_battery_alert` bools, 8 `action_*` kind strings plus `pkg_*` package names, 2
  `base_preset_*` ints, and the same keys with a `solo_` prefix for `TapProfile.ALONE` plus 2
  `solo_enabled_*` bools). 1.1-era `pkg_*`-only entries decode as `LaunchApp`; the `action_*` kind
  literals in `TapAction.kt` are a storage format, never rename them. Don't introduce
  Room/DataStore for data this size without a concrete reason.
- **Package-name-keyed app launching** avoids the `QUERY_ALL_PACKAGES` permission via a narrow
  `<queries>` manifest declaration (`MAIN`/`LAUNCHER` intent) — preserve this pattern for any
  future "list installed apps" feature.

## Important Files

- `app/src/main/AndroidManifest.xml` — permissions (`BLUETOOTH_CONNECT`, `FOREGROUND_SERVICE`,
  `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `POST_NOTIFICATIONS`), the `<queries>` package-visibility
  declaration, and every activity/service with its exported/intent-filter/foregroundServiceType.
- `app/src/main/kotlin/red/piper/wfanc/bluetooth/EarbudsRepository.kt` — connection lifecycle,
  lease counting, all public `StateFlow`/`SharedFlow` surfaces; read before touching anything
  Bluetooth-related.
- `app/src/main/kotlin/red/piper/wfanc/bluetooth/{Command,Payload}.kt` — the wire contract; any
  new opcode/payload shape goes here plus a matching test.
- `app/build.gradle.kts` — `compileSdk`/`minSdk`/`targetSdk` (37/31/37), signing configs,
  `isMinifyEnabled` release config.
- `gradle/libs.versions.toml` — version catalog (AGP 9.2.0, Kotlin 2.3.20, Compose BOM
  2026.01.00 with `material3` pinned to `1.5.0-alpha28` for the Expressive APIs, coroutines 1.11.0,
  JUnit 4.13.2). The pin pulls Compose core to `1.13.0-alpha01`. Don't switch to
  `compose-bom-alpha` 2026.09.00: its `1.13.0-alpha03` modules need compileSdk 37.1 (platform
  `android-37.1`), which `devenv.nix` does not provision.
- `devenv.nix` — provisions the Android SDK/JDK/Gradle; do not add `languages.kotlin.enable` (see
  Runtime/Tooling below).
- `tools/xm5-probe/src/main.rs` — one-shot protocol-sweep + live tap-telemetry listener CLI; reach
  for this before guessing at undiscovered protocol surface (e.g. the rest of `COMMAND2`/table2).
  Env vars (all hex): `EARBUDS_ADDR=AA:BB:...` (defaults to the XM5's address in the source),
  `GET_PARAM=[messageType:]paramId[,...]` (messageType defaults to `0xc`, e.g.
  `GET_PARAM=0e:05,03`), `SET_PRESET=paramId:byte,byte,...` (e.g. `SET_PRESET=03:02,20,35`),
  `SEND=[messageType:]payload[,...]` for raw payloads (e.g. `SEND=0600,6619,f003`). It enables tap
  telemetry (`c4 01 00`) right after `Init`.
- `.gitlab-ci.yml` — stages `check` (fmt) → `build` (test+lint+assembleDebug) → `release`
  (assembleRelease, only on `v[0-9]+.[0-9]+.[0-9]+` protected tags, real signing from CI vars) →
  `publish` (GitLab Release with APK asset).

## Runtime/Tooling Preferences

- **devenv + direnv** (`direnv allow`), Nix-provisioned: Android SDK platform 37 / build-tools
  37.0.0, JDK 21 (`pkgs.jdk21`), Gradle 9.5.1 via **`pkgs.gradle_9` explicitly** — do **not** add
  `languages.kotlin.enable`, it pulls in nixpkgs' default `gradle` alias (currently 8.x) which
  shadows `gradle_9` on PATH and breaks AGP 9.2's minimum-Gradle-version check (`devenv.nix:20-27`
  has the full rationale in-line). `pkgs.kotlin` + `pkgs.kotlin-language-server` are listed
  explicitly for the same reason.
- `android.emulator.enable`/`systemImages.enable`/`ndk.enable`/`googleTVAddOns.enable` are all
  `false` in `devenv.nix` — this app never needs them; don't re-enable without a concrete reason.
- No committed Gradle wrapper — Gradle comes from the devenv shell, always invoke via
  `devenv shell -- gradle ...`, never a bare `gradle`/`./gradlew`.
- `treefmt` is the formatter for every text format in this repo (ktfmt for Kotlin, nixfmt,
  yamlfmt, taplo for `libs.versions.toml`, mdformat, xmllint) — no separate per-language formatter
  invocation.
- AGP 9.2.0 has **built-in Kotlin support**; the standalone `org.jetbrains.kotlin.android` Gradle
  plugin is not applied anywhere and should not be re-added.

## Testing & QA

- **JUnit4** (`org.junit.Test`/`Assert`), backtick-named test methods, e.g. `` `parses tap telemetry key records as TapTriggered, both length-prefix shapes` ``,
  `` `parses the combined left right assignable-presets record` ``,
  `` `returns null for a preset record with an unknown param id or too few bytes` `` — see
  `PayloadTest.kt`, `CommandTest.kt`, `FramingTest.kt`, `AncModeTest.kt`. Assertions check exact
  byte-array/enum round-trips (`parsePayload(...)` against the captured bytes), including
  explicit null-on-malformed-input cases — add coverage here for any new `Command`/`Payload` wire
  shape, not just a smoke build. `Xm6Touch` holds the XM6 touch fixtures; `EarbudsConnectionTest`
  runs the connection over fake streams. There is no JUnit coroutine-test dependency, so tests use
  `runBlocking`.
- **No Compose UI tests, no instrumented/androidTest tree, no `detekt`/`ktlint` config** (only
  Android Lint via `gradle lintDebug` plus `treefmt`'s `ktfmt`). This is a real, confirmed gap, not
  an oversight to silently work around — if a UI regression needs a regression test, there is no
  existing harness to extend.
- Run `devenv shell -- gradle testDebugUnitTest` for unit tests, `lintDebug` for Android Lint;
  both run in CI's `build` stage alongside `assembleDebug`.
- Real device verification is manual only: `adb install`/`aapt2 dump badging` /
  `dumpsys package` were the tools used to confirm builds on a real Pixel device during
  development (see `README.md`'s "Verification" section) — there is no automated on-device or
  emulator test path for this app (Bluetooth Classic RFCOMM can't be emulated).

## Conventions

- Conventional Commits scoped to the package touched: `feat(tap-action): ...`,
  `fix(bluetooth): ...`, `ci: ...`, `chore(tools): ...`, `chore(release): ...` (version-bump
  commits are their own commit, separate from the feature commit that motivated them — see
  `git log`).
- Bump `versionCode`/`versionName` in `app/build.gradle.kts` **before** tagging a release —
  `v[0-9]+.[0-9]+.[0-9]+` tags trigger the CI `release`/`publish_release` stages, which build and
  publish whatever's checked out at the tag; the version is not derived from the tag name.
