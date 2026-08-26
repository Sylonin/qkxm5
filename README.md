# WF-1000XM5 Control

Android app (Kotlin + Jetpack Compose) that adds a Quick Settings tile for cycling the noise
control mode — Off → Noise Cancelling → Ambient Sound → Off — of a connected Sony WF-1000XM5.
Long-pressing the tile opens a small floating dialog with battery levels for both earbuds and
the case.

Builds against Android 17 (API 37, `compileSdk`/`targetSdk = 37`), `minSdk = 31`.

## Setup

Environment is managed by [devenv](https://devenv.sh) (Nix), wired up via direnv:

```
direnv allow      # or: eval "$(devenv direnvrc)" && use devenv
```

This provisions the Android SDK (platform 37, build-tools 37.0.0, platform-tools), JDK 21,
Gradle 9.5.1 (required by AGP 9.2's built-in-Kotlin support — nixpkgs' default `gradle` alias is
still 8.x and is deliberately *not* used here, see `devenv.nix`), and the Kotlin CLI/LSP. The
emulator, system images and NDK are disabled: this app only ever talks to real WF-1000XM5
hardware over Bluetooth RFCOMM and has no native code, so none of that is needed.

```
devenv shell -- gradle assembleDebug     # -> app/build/outputs/apk/debug/app-debug.apk
devenv shell -- gradle installDebug      # requires `adb` reachable to a device
```

This whole pipeline — `devenv shell` provisioning the SDK/Gradle and `gradle assembleDebug`
building the APK — was run end-to-end while building this project; see "Verification" below.

Before either command, pair the earbuds with the phone through the system Bluetooth settings
as usual — this app never scans or pairs, it only opens an RFCOMM socket to an already-bonded
`WF-1000XM5*` device.

## Architecture

```
red.piper.wfanc/
├── WfancApp                     application-scoped EarbudsRepository singleton
├── bluetooth/
│   ├── Framing.kt                byte-stuffed frame encode/decode + checksum
│   ├── Command.kt / Payload.kt   protocol opcodes/payload layouts, AncMode, BatteryType
│   ├── EarbudsConnection.kt      owns one BluetoothSocket; send-and-await-ack, auto-ack inbound frames
│   └── EarbudsRepository.kt      lease-counted connection lifecycle, StateFlow<ConnectionState/AncMode/Battery>
├── tile/NoiseCancellingTileService.kt   the Quick Settings tile
└── ui/
    ├── MainActivity.kt           permission + manual controls + battery + "add tile" button
    ├── BatteryInfoActivity.kt    tile long-press destination (ACTION_QS_TILE_PREFERENCES), dialog-themed
    └── theme/Theme.kt            Compose Material3 theme
```

Long-pressing a Quick Settings tile is a platform-level gesture with no `TileService` callback;
by default it opens the app's "App info" screen. Declaring `ACTION_QS_TILE_PREFERENCES` on
`BatteryInfoActivity` redirects that gesture there instead, which is Android's documented hook
for this — that activity renders as a small floating `AlertDialog`, giving the "tile expands to
show battery info" behavior the tile itself doesn't natively support.

The Bluetooth connection is a lease-counted singleton (`EarbudsRepository.acquire()/release()`):
the tile (while the Quick Settings panel is open) and both activities (while visible) each hold
a lease. The underlying socket is opened lazily on first command and torn down after ~20s with
no leases held, so the tile stays responsive across repeated taps without keeping a Bluetooth
socket open indefinitely in the background.

## Protocol

Frame format, opcodes and payload layouts are taken from
[usering-around/sony-wf1000xm5-controller](https://github.com/usering-around/sony-wf1000xm5-controller)
(`sony-wf1000xm5/src/{lib,command,payload,frame_parser}.rs`), which reverse-engineered them from
Sony's own Android app. Only the ANC-set/get and battery-status commands this app needs were
ported; the equalizer/codec/sound-pressure surface from that project was intentionally left out.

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
- ANC mode changes are applied optimistically (the tile/UI update immediately on tap) and
  reconciled by a follow-up `GetAncStatus` query; if the earbuds reject the change for some
  reason the displayed mode will correct itself within about a second.

## Verification

`devenv shell -- gradle assembleDebug` was run to a successful build (`BUILD SUCCESSFUL`,
`app/build/outputs/apk/debug/app-debug.apk` produced, `aapt2 dump badging` confirms
`compileSdkVersion='37' compileSdkVersionCodename='17'`, the manifest's `BLUETOOTH_CONNECT`
permission, and `red.piper.wfanc.ui.MainActivity` as the launchable activity). Runtime behavior
(pairing an actual WF-1000XM5, tapping/long-pressing the installed tile) was not exercised —
there's no physical device or emulator-with-Bluetooth available in this environment — so treat
the on-device UX (icon rendering, tile state transitions, the battery dialog's placement) as
implemented-to-spec but not yet hardware-verified.
