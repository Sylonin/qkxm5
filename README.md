# WF-1000X Control

Android app (Kotlin + Jetpack Compose) that adds a Quick Settings tile for cycling the noise
control mode — Off → Noise Cancelling → Ambient Sound → Off — of a connected Sony WF-1000XM5 or
WF-1000XM6.
The tile's label and subtitle always show the current mode and battery levels for both earbuds;
long-pressing it opens a bottom-sheet screen with the same info as a best-effort fallback (see
"Quick Settings tile long-press" below for why it's a fallback, not the primary UX).

Builds against Android 17 (API 37, `compileSdk`/`targetSdk = 37`), `minSdk = 31`.

## Setup

Environment is managed by [devenv](https://devenv.sh) (Nix), wired up via direnv:

```
direnv allow      # or: eval "$(devenv direnvrc)" && use devenv
```

This provisions the Android SDK (platform 37, build-tools 37.0.0, platform-tools), JDK 21,
Gradle 9.5.1 (required by AGP 9.2's built-in-Kotlin support — nixpkgs' default `gradle` alias is
still 8.x and is deliberately *not* used here, see `devenv.nix`), and the Kotlin CLI/LSP. The
emulator, system images and NDK are disabled: this app only ever talks to real WF-1000XM5/XM6
hardware over Bluetooth RFCOMM and has no native code, so none of that is needed.

```
devenv shell -- gradle assembleDebug     # -> app/build/outputs/apk/debug/app-debug.apk
devenv shell -- gradle assembleRelease   # -> app/build/outputs/apk/release/app-release.apk
devenv shell -- gradle installDebug      # requires `adb` reachable to a device
devenv shell -- gradle installRelease
```

Release is signed with the same auto-generated debug keystore as the debug build type (see
`app/build.gradle.kts`'s `release { signingConfig = signingConfigs.getByName("debug") }`) — that
makes it directly `adb install`-able and able to replace an existing debug install in place
(same signing certificate), which is all local testing needs. It is **not** suitable for actual
distribution (Play Store, etc.); that needs its own dedicated, securely-stored release key.

Release is ~15x smaller than debug (2.0 MB vs 31 MB, measured on this build): R8 minification/
resource shrinking (`isMinifyEnabled = true`) accounts for most of it, plus debug-only weight
that release never carries at all — `debugImplementation(libs.androidx.ui.tooling)` (Compose's
preview/inspection runtime) and unstripped native libs (this environment has no NDK to strip
`libandroidx.graphics.path.so`, so debug packages it as-is; release's R8 pass removes far more
of what's unused regardless).

Before any of the commands above, pair the earbuds with the phone through the system Bluetooth
as usual — this app never scans or pairs, it only opens an RFCOMM socket to an already-bonded
WF-1000XM5 or WF-1000XM6. If both are paired, it uses the one whose audio is connected.

## Architecture

```
red.piper.wfanc/
├── WfancApp                     application-scoped EarbudsRepository singleton
├── bluetooth/
│   ├── Framing.kt                byte-stuffed frame encode/decode + checksum
│   ├── Command.kt / Payload.kt   protocol opcodes/payload layouts, AncMode, BatteryType
│   ├── EarbudsConnection.kt      owns one transport; send waits for the ACK and resends, inbound frames are ACKed before parsing
│   └── EarbudsRepository.kt      lease-counted connection lifecycle, StateFlow<ConnectionState/AncMode/Battery>
├── tile/NoiseCancellingTileService.kt   the Quick Settings tile
└── ui/
    ├── MainActivity.kt           permission + manual controls + battery + "add tile" button
    ├── BatteryInfoActivity.kt    tile long-press fallback (ACTION_QS_TILE_PREFERENCES), bottom-sheet styled
    └── theme/Theme.kt            Compose Material3 theme
```

The Bluetooth connection is a lease-counted singleton (`EarbudsRepository.acquire()/release()`):
the tile (while the Quick Settings panel is open) and both activities (while visible) each hold
a lease. The underlying socket is opened lazily on first command and torn down after ~20s with
no leases held. `refreshAll()` (ANC status + both battery queries) runs whenever the tile starts
listening or an activity starts, so displayed state doesn't lag a stale cache.

## Quick Settings tile long-press

Long-pressing a first-party tile like Wi-Fi opens an in-shade panel without dismissing Quick
Settings. **That is not achievable for a third-party tile via any public API.** Confirmed by
dumping the real `TileService` class from the API 37 `android.jar`
(`javap -p android/service/quicksettings/TileService.class`): its entire method surface is
`onClick()`, `onTileAdded()`, `onTileRemoved()`, `onStartListening()`, `onStopListening()`,
`showDialog(Dialog)`, `startActivityAndCollapse(...)`, `unlockAndRun(...)`. There is no
long-press callback at all. `showDialog()` — the one API that *can* render without collapsing
the shade — can only be invoked from inside `onClick()`; there's no event to hook it to for a
hold gesture. Long-pressing a third-party tile is instead a platform-level gesture handled
entirely by SystemUI: by default it opens the app's "App info" screen, or, if the app declares an
activity with the `ACTION_QS_TILE_PREFERENCES` intent filter (`BatteryInfoActivity` here), routes
there instead — but that's a real activity launch, which always collapses the panel first. This
routing is also known to be unreliable for tiles shown in the collapsed "QQS" row (the icon strip
visible before the panel is fully expanded).

Because of that ceiling, **battery levels and the current mode are shown directly on the tile's
label/subtitle at all times** — no gesture required — which is the part of "show battery
without leaving the shade" that's actually deliverable. `BatteryInfoActivity` still declares the
long-press intent filter as a secondary, best-effort "more detail" screen for devices where it
fires, styled as a bottom-anchored sheet with a fast fade transition to look as close to a native
panel as an ordinary activity launch can — but it will still visibly collapse the shade first.

## Protocol

Frame format, opcodes and payload layouts are taken from
[usering-around/sony-wf1000xm5-controller](https://github.com/usering-around/sony-wf1000xm5-controller)
(`sony-wf1000xm5/src/{lib,command,payload,frame_parser}.rs`), which reverse-engineered them from
Sony's own Android app. Only the ANC-set/get and battery-status commands this app needs were
ported; the equalizer/codec/sound-pressure surface from that project was intentionally left out.

The WF-1000XM6 uses a longer noise-control record than the XM5: it adds the "Auto Ambient Sound"
switch and its sensitivity. The app asks the earbuds which functions they support when it
connects and picks the record from the answer, the way Sony's Sound Connect app does. Changing the
mode keeps the ambient sound level, "Focus on Voice" and Auto Ambient Sound as you set them in
Sound Connect. Sources: a real XM6 capture from
[austin-karren/xmbuds](https://github.com/austin-karren/xmbuds) (`knowledge/xm6-mdr-reads.md`) and
the decompiled Sound Connect 13.4.0.

## Battery usage

No `WorkManager` job, `AlarmManager` schedule, or wake lock exists, and nothing polls: the ANC
mode and battery `StateFlow`s only update from notification frames the earbuds push over the open
socket (see `EarbudsConnection.handleFrame`). Without custom tap actions, nothing runs unless the
Quick Settings tile is visible or an activity is in the foreground.

With custom tap actions on, `TapActionService` is a foreground service holding the socket open. A
boot receiver (`TapActionBootReceiver`) restarts it after a reboot or app update. It reconnects
only when the earbuds' Bluetooth link comes up (`ACTION_ACL_CONNECTED`), or when an open session
ends on an error while the link is still up. It tries at most five times, 2s, 5s, 10s, 30s and 60s
apart, then waits for the next link event: an endless retry could reset the connection of the
phone or computer the earbuds are shared with. If the earbuds close the control channel
themselves, the service does not reconnect. Its ongoing notification shows battery levels and
changes only when the shown text would. The optional "Show battery when earbuds connect" alert
reuses the same connect event, reads the battery once, and appears at most once per five minutes.
Its "Show as status bar chip" sub-toggle requests an Android 16 Live Update, so the levels also
appear as a status-bar chip (for example "L80 R75") until the alert's 6-second timeout removes it.

The Bluetooth RFCOMM socket is the one thing that can meaningfully cost power (an open SPP
connection keeps the local radio out of deep sniff/park power states), so its lifetime is kept as
short as possible: `EarbudsRepository` is lease-counted (`acquire()`/`release()`, one lease per
visible activity plus one while the QS panel is open) and closes the socket
`IDLE_DISCONNECT_DELAY_MS` (20s) after the last lease is released, reopening it lazily on the
next command.

That still left one real drain vector: `onStartListening()`/`onStart()` call `refreshAll()`
every time the QS panel opens or an activity comes to the foreground, which happens many times a
day — and if the earbuds are off or out of range, each of those calls used to retry a full RFCOMM
`connect()`, which can spend several seconds actively paging the peer over the radio before
failing. `EarbudsRepository` now tracks `lastConnectFailureAtMs` and backs off new connection
attempts for `CONNECT_FAILURE_COOLDOWN_MS` (15s) after any failure (`ensureConnected(force = false)`, the default) — merely viewing Quick Settings while the earbuds are unreachable now costs
nothing beyond the first failed attempt in that window. An explicit tap
(`NoiseCancellingTileService.onClick()` → `setAncMode()`) always calls
`ensureConnected(force = true)` and bypasses the cooldown, since that's a deliberate, human-paced
action rather than an ambient one.

## Known limitations

- **compileSdk 37 depends on very fresh tooling.** AGP 9.2.0 requires Gradle 9.4.1+ (project
  pins Gradle 9.5.1) and has *built-in* Kotlin support — applying the separate
  `org.jetbrains.kotlin.android` plugin is no longer supported and was removed from the build
  files. `androidx.core-ktx`/`androidx.lifecycle` versions current as of this writing already
  require `compileSdk 37`, so there was no viable way to stay on API 36 with current library
  versions.
- The platform's native themes have no "DayNight" auto-switching variant (that's an AppCompat/
  Material-library concept); day/night is done the native way via `res/values` +
  `res/values-night` theme parents (`android:Theme.DeviceDefault.Light.*` /
  `android:Theme.DeviceDefault.*`).
- ANC mode changes are never shown before the earbuds confirm them. After a tap the app reads the
  mode back (up to three times, 400 ms apart). If the earbuds kept the old mode, the app and the
  tile say why. The WF-1000XM6 does this when no earbud is worn. With one earbud worn it switches
  itself to Ambient Sound, but it still accepts a request for Noise Cancelling.
- **The tile never uses `Tile.STATE_UNAVAILABLE`.** Android makes unavailable tiles non-clickable
  at the system level. An earlier version set that state whenever `ConnectionState` wasn't
  `Connected`, which — combined with real earbud hardware dropping the idle RFCOMM link
  periodically — made the tile permanently grey and untappable, with long-press to
  `BatteryInfoActivity` as the only remaining way to force a reconnect. Disconnected/connecting/
  failed states now all map to `STATE_INACTIVE`, so a tap can always retry the connection (` onClick()` already lazily reconnects via `EarbudsRepository.ensureConnected()` and falls back
  to opening the app if that fails).
- **Customizing a gesture can turn off other built-in gestures.** The WF-1000XM6 has a Custom
  touch setting for each earbud in which every gesture can be switched off on its own. The app
  uses it, so only the gestures you customize are taken over, and the others keep their earbud
  default where the Custom setting offers it. A side whose Custom setting you changed in Sound
  Connect keeps those gestures: the app saves your entry before it first changes it and writes it
  back when custom actions are turned off. The WF-1000XM5 has no such setting. There the earbuds
  can only silence a whole side, so the app silences a customized side and performs its remaining
  default gestures itself. It cannot do this for Quick Attention, Quick Access, or the rapid-tap
  (4 or more taps) volume change: a silenced side reports nothing for rapid taps. The tap-actions
  screen marks what is off while the side is customized.
- **The WF-1000XM6 asks a question when no earbud is on Playback Control.** It then turns its voice
  assistant off. The app answers yes to that question only while its own touch-settings change is
  running, remembers the previous voice assistant setting, and turns it back on when an earbud is
  on Playback Control again.
- **Only a few WF-1000XM6 behaviours are confirmed on the earbuds.** The noise-control record, the
  battery records, the function list, touch presets, Custom settings, alerts and the wear status
  match what a real XM6 sent. The hold gesture names and the rapid-tap volume reports are assumed
  to match the XM5. The app does not use the earbuds' Bluetooth LE control channel, so an earbud
  that asks to switch to it shows as unsupported.

## Verification

`devenv shell -- gradle assembleDebug`/`installDebug` were run to successful builds throughout
development, most recently installing onto a real phone running Android 17
(`aapt2 dump badging` confirms `compileSdkVersion='37' compileSdkVersionCodename='17'`; `adb shell pm list packages` / `dumpsys package` confirm `red.piper.wfanc` installed). The
`TileService` API surface claims above are grounded in `javap` output from the real API 37
`android.jar`, not documentation guesses. What was **not** independently re-verified on-device
by this agent: the tile's live visual behavior (label/subtitle rendering, state transitions,
long-press routing across QQS vs. full QS row) — that's the user's own hardware in active use,
and the two behavioral bugs fixed in this round (tile going permanently unavailable; long-press
not firing from the small tile) were both reported directly by the user from real usage and
treated as ground truth rather than re-tested blind.

## Licence

GPL-3.0-or-later (see `LICENSE`). The frame format and the first commands started as a port of
usering-around/sony-wf1000xm5-controller, which is BSD-3-Clause licensed. `NOTICE` holds its
licence notice and lists the other sources.
