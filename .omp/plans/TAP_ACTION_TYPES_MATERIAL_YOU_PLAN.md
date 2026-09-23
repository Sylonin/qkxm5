# Custom tap action types, earbud-default fallback, Material You (M3 Expressive)

## Context

Custom tap actions (`red.piper.wfanc.tapaction`) can only launch an app today. The user wants:

1. Any gesture can be bound to other actions, for example double tap → play/pause.
1. An unconfigured gesture defaults to what the earbuds would do if custom actions were off. It should not default to "Not assigned".
1. The whole app follows Material You, using Material 3 **Expressive** (the user picked the experimental Expressive APIs).

Hardware constraint: the earbuds can only silence a whole side (`AssignablePreset.NO_FUNCTION` in the combined left/right record). They cannot silence one gesture. The user chose the **automatic** model:

- Customizing any gesture on a side makes the app set that side to `NO_FUNCTION` while custom actions are enabled.
- The app then performs the side's remaining "Earbud default" gestures itself.
- Turning custom actions off restores the side's normal preset.
- The per-side "Silence / Playback / ANC" control becomes an "Earbud default" choice: Playback / Noise control / None.

The user confirmed that double taps were seen as distinct `keyXDoubleTap` telemetry during capture. Treat double and triple taps as detectable under `NO_FUNCTION`. Verification checks this.

## Approach

Implement the steps in order. The tree should build after each step.

### 1. Upgrade Compose to the Expressive-capable BOM

- `gradle/libs.versions.toml`:
  - Set `composeBom = "2026.09.00"`.
  - Change the `androidx-compose-bom` library `name` from `"compose-bom"` to `"compose-bom-alpha"`.
  - `compose-bom-alpha:2026.09.00` maps `material3` to `1.5.0-alpha28` and `ui` to `1.13.0-alpha03` (checked against the published POM). Stable `compose-bom:2026.09.00` still maps `material3` to `1.4.0`.
  - Make no other catalog changes.
- `material3 1.5.0-alpha28` sources contain these APIs:
  - `MaterialExpressiveTheme(colorScheme, motionScheme, shapes, typography, content)`
  - `MotionScheme.expressive()`
  - `ToggleButton(checked, onCheckedChange, modifier, …, shapes, …, content)`
  - `ButtonGroupDefaults.connectedLeadingButtonShapes()`, `connectedMiddleButtonShapes()`, `connectedTrailingButtonShapes()` and `ButtonGroupDefaults.ConnectedSpaceBetween`
  - `ListItem(selected, onClick, …, content)`
  - `SegmentedListItem(onClick, shapes, …, supportingContent, …, content)` and `SegmentedListItem(checked, onCheckedChange, shapes, …)`
  - `ListItemDefaults.segmentedShapes(index, count)`
  - `LargeFlexibleTopAppBar(title, …, navigationIcon, …, scrollBehavior)` and `TopAppBarDefaults.exitUntilCollapsedScrollBehavior()`
  - `LoadingIndicator` and `ModalBottomSheet`
- Opt-in rule: every composable that uses these APIs gets `@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)`. Include only the opt-ins the compiler requires.

### 2. Dynamic color, expressive theme, themed icon, edge-to-edge

- `ui/theme/Theme.kt`: delete `LightColors` and `DarkColors`. Implement `WfancTheme` like this:
  ```kotlin
  val context = LocalContext.current
  val colorScheme = if (isSystemInDarkTheme()) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
  MaterialExpressiveTheme(colorScheme = colorScheme, motionScheme = MotionScheme.expressive(), content = content)
  ```
  - minSdk 31 always supports dynamic color, so skip the static fallback and the `Build.VERSION` check.
- `res/mipmap-anydpi-v26/ic_launcher.xml` and `ic_launcher_round.xml`: add `<monochrome android:drawable="@drawable/ic_launcher_foreground"/>` after `<foreground>`. This enables the Android 13+ themed icon. The foreground is already a single-color vector.
- Add `res/drawable/ic_arrow_back.xml`:
  - 24dp vector with viewport 24×24, `android:autoMirrored="true"`, and one path `fillColor="#FFFFFFFF"`.
  - Path data: `M20,11H7.83l5.59,-5.59L12,4l-8,8 8,8 1.41,-1.41L7.83,13H20v-2z`.
  - No icon library dependency is added. `Icon(painterResource(...))` tints the icon.
- Call `enableEdgeToEdge()` (`androidx.activity.enableEdgeToEdge`) in `MainActivity.onCreate` and `TapActionsActivity.onCreate` before `setContent`. Leave `BatteryInfoActivity` unchanged; it is a floating dialog window.

### 3. Shared connected toggle group

New file `ui/ConnectedToggleGroup.kt`:

```kotlin
@Composable
fun <T> ConnectedToggleGroup(
    options: List<Pair<T, Int>>, // value to string resource
    selected: T?,
    onSelect: (T) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
)
```

- Layout: `Row(modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween))`.
- For each option, render a `ToggleButton` with:
  - `checked = selected == value`
  - `onCheckedChange = { onSelect(value) }`
  - `enabled = enabled`
  - `Modifier.weight(1f).semantics { role = Role.RadioButton }`
  - Shapes: leading for index 0, trailing for the last index, middle otherwise.
  - Content: `Text(stringResource(labelRes), maxLines = 1)`.
- This composable replaces `MainActivity`'s FilterChip ANC selector and `TapActionsActivity`'s `SegmentedButton` row. After the change, neither pattern remains in those places.

### 4. Main screen expressive restyle (`ui/MainActivity.kt`)

- `MainScreen`:
  - `val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()`.
  - `Scaffold(modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection), topBar = { LargeFlexibleTopAppBar(title = { Text(stringResource(R.string.app_name)) }, scrollBehavior = scrollBehavior) })`.
  - Add `.verticalScroll(rememberScrollState())` to the content `Column`.
- `AncModeSelector`: keep the `ElevatedCard` and title. Replace the chip `Row` and the `AncModeOption` composable with `ConnectedToggleGroup(options = listOf(AncMode.OFF to R.string.anc_off, AncMode.NOISE_CANCELLING to R.string.anc_noise_cancelling, AncMode.AMBIENT_SOUND to R.string.anc_ambient_sound), selected = current, enabled = enabled, onSelect = onSelect)`. Delete `AncModeOption`.
- `ConnectionStatusCard`: for `ConnectionState.Connecting`, render `LoadingIndicator(Modifier.size(24.dp))` in place of the 12dp dot. Keep the dot for the other states.
- Change the "Custom tap actions" button from `OutlinedButton` to `FilledTonalButton`. Leave the add-tile button as `OutlinedButton`.

### 5. Tap action model (new `tapaction/TapAction.kt`)

```kotlin
sealed interface TapAction {
  data object Default : TapAction          // whatever the side's earbud-default preset does
  data object DoNothing : TapAction
  data object PlayPause : TapAction
  data object NextTrack : TapAction
  data object PreviousTrack : TapAction
  data object VolumeUp : TapAction
  data object VolumeDown : TapAction
  data object SwitchNoiseControl : TapAction
  data object VoiceAssistant : TapAction
  data class LaunchApp(val packageName: String) : TapAction
}
```

Persistence codec (pure functions, `internal`, so JVM tests can call them):

- `internal fun TapAction.storageKind(): String` returns these literals:
  - `Default` → `"default"`
  - `DoNothing` → `"nothing"`
  - `PlayPause` → `"play_pause"`
  - `NextTrack` → `"next_track"`
  - `PreviousTrack` → `"previous_track"`
  - `VolumeUp` → `"volume_up"`
  - `VolumeDown` → `"volume_down"`
  - `SwitchNoiseControl` → `"switch_noise_control"`
  - `VoiceAssistant` → `"voice_assistant"`
  - `LaunchApp` → `"launch_app"`
- `internal fun decodeTapAction(kind: String?, packageName: String?): TapAction` handles these cases:
  - `kind == null`: return `LaunchApp(packageName)` if a package is present. Stores from version 1.1 only have `pkg_<GESTURE>`, so this migrates them without a migration step. Otherwise return `Default`.
  - `"launch_app"`: return `LaunchApp(packageName)`. If the package is null, return `Default`.
  - Each other literal maps back to its object.
  - Unknown strings map to `Default`.

Earbud-native reaction table (same file):

```kotlin
enum class NativeReaction(val emulation: TapAction?) {
  PLAY_PAUSE(TapAction.PlayPause),
  NEXT_TRACK(TapAction.NextTrack),
  PREVIOUS_TRACK(TapAction.PreviousTrack),
  SWITCH_NOISE_CONTROL(TapAction.SwitchNoiseControl),
  VOICE_ASSISTANT(TapAction.VoiceAssistant),
  QUICK_ATTENTION(null), // needs press-and-release; telemetry only reports one keyXHold event
  QUICK_ACCESS(null),    // Sony-side Spotify Tap/Endel binding, not reachable from here
  NONE(TapAction.DoNothing),
}

fun nativeReaction(preset: AssignablePreset?, gesture: TapGesture): NativeReaction
```

- `PLAYBACK_CONTROL`:
  - Tap → `PLAY_PAUSE`
  - Double → `NEXT_TRACK`
  - Triple → `PREVIOUS_TRACK`
  - Hold → `VOICE_ASSISTANT`
- `AMBIENT_SOUND_CONTROL_QUICK_ACCESS`:
  - Tap → `SWITCH_NOISE_CONTROL`
  - Double and Triple → `QUICK_ACCESS`
  - Hold → `QUICK_ATTENTION`
- Any other preset, including `NO_FUNCTION` and `null`, → `NONE`.
- Add a KDoc with provenance:
  - Sony WF-1000XM5 Help Guide, "About the touch sensor" (helpguide.sony.net/mdr/2963/v1/en/contents/TP1000781367.html).
  - Live `0xc9` captures: `keyLTripleTap` → `opPrev` under Playback.
  - The Quick Access double/triple assignment comes from Sony's Quick Access help page and is not verified live.

### 6. Store: per-gesture actions and per-side base preset (`tapaction/TapActionStore.kt`)

- Keep `PREFS_NAME`, `KEY_ENABLED`, and `packageKey()`. Add these keys:
  - `private fun actionKey(gesture: TapGesture) = "action_${gesture.name}"`
  - `private fun basePresetKey(side: EarbudSide) = "base_preset_${side.name}"`
- Replace `packageFor` and `setPackageFor` with:
  - `fun actionFor(gesture: TapGesture): TapAction = decodeTapAction(prefs.getString(actionKey(gesture), null), prefs.getString(packageKey(gesture), null))`
  - `fun setActionFor(gesture: TapGesture, action: TapAction)` writes `actionKey` = `action.storageKind()`. It writes `packageKey` = package for `LaunchApp` and removes `packageKey` otherwise. All writes go in one `edit().apply()`.
- `fun basePreset(side: EarbudSide): AssignablePreset?`: return `null` if the key is absent. Otherwise return `AssignablePreset.fromByte(prefs.getInt(key, 0).toByte())`.
- `fun setBasePreset(side: EarbudSide, preset: AssignablePreset)` stores `preset.byteValue.toInt()`.
- `fun isSideCustomized(side: EarbudSide): Boolean = TapGesture.entries.any { it.side == side && actionFor(it) != TapAction.Default }`
- `fun effectivePreset(side: EarbudSide): AssignablePreset? = if (enabled && isSideCustomized(side)) AssignablePreset.NO_FUNCTION else basePreset(side)`
- Rewrite the class KDoc:
  - Describe the per-gesture actions.
  - Describe the per-side "earbud default" base preset, which is what the side runs when it is not handed over.
  - Note that 1.1-era `pkg_*` entries decode as `LaunchApp`.

### 7. Repository: forced refresh and a both-sides write (`bluetooth/EarbudsRepository.kt`)

- Change `refreshAssignablePresets()` to `suspend fun refreshAssignablePresets(force: Boolean = false)` and pass `force` to `ensureConnected(force)`. The existing caller in `TapActionsActivity.onStart` keeps the default.
- Replace `setAssignablePreset(side, preset)`, including its read-modify-write, with this function:
  ```kotlin
  suspend fun setAssignablePresets(left: AssignablePreset, right: AssignablePreset) =
      withContext(Dispatchers.IO) {
        val conn = ensureConnected(force = true)
        conn.send(Command.SetAssignablePresets(left, right))
        _leftPreset.value = left
        _rightPreset.value = right
      }
  ```
  - KDoc: both sides share one wire record. Callers must pass both intended values. The only caller, `syncEarbudPresets`, reads the live record first through `refreshAssignablePresets`.
- `awaitAssignablePresetsStatus` stays; `refreshAssignablePresets` still uses it.
- The only callers of `setAssignablePreset` are `TapActionsActivity.kt:243,252`. Step 10 rewrites both.

### 8. Preset sync (new `tapaction/EarbudPresetSync.kt`)

```kotlin
suspend fun syncEarbudPresets(repository: EarbudsRepository, store: TapActionStore, force: Boolean) {
  repository.refreshAssignablePresets(force)
  val liveLeft = repository.leftPreset.value
  val liveRight = repository.rightPreset.value
  if (store.basePreset(EarbudSide.LEFT) == null) liveLeft?.let { store.setBasePreset(EarbudSide.LEFT, it) }
  if (store.basePreset(EarbudSide.RIGHT) == null) liveRight?.let { store.setBasePreset(EarbudSide.RIGHT, it) }
  val left = store.effectivePreset(EarbudSide.LEFT) ?: return
  val right = store.effectivePreset(EarbudSide.RIGHT) ?: return
  if (left != liveLeft || right != liveRight) repository.setAssignablePresets(left, right)
}
```

- The function throws on connection failure. Callers wrap it in `runCatching`.
- KDoc: the store is the source of truth for what the earbuds should run. Syncing is idempotent, so concurrent or duplicate calls are harmless.

### 9. Service: emulate defaults, perform all action types, keep presets synced (`tapaction/TapActionService.kt`)

- Add `private var syncJob: Job? = null`.
- In `onStartCommand`, inside the existing `if (collectJob == null)` block after `collectJob`:
  ```kotlin
  syncJob = serviceScope.launch {
    launch { syncQuietly() } // opens the connection if none is open yet
    repository.connectionState.drop(1).filter { it == ConnectionState.Connected }.collect { syncQuietly() }
  }
  ```
  - Reconnections reapply the presets, for example after the earbuds were out of range when the service started.
  - `onDestroy` cancels `syncJob` and sets it to null, next to `collectJob`.
- `private suspend fun syncQuietly()` calls `runCatching { syncEarbudPresets(repository, store, force = false) }.onFailure { Log.w(TAG, "failed to sync earbud touch presets", it) }`.
- Replace `onGesture`:
  ```kotlin
  private fun onGesture(gesture: TapGesture) {
    val action =
        when (val configured = store.actionFor(gesture)) {
          // An uncustomized side still runs its preset on the earbuds, which already reacted.
          TapAction.Default ->
              if (!store.isSideCustomized(gesture.side)) return
              else nativeReaction(store.basePreset(gesture.side), gesture).emulation ?: return
          else -> configured
        }
    perform(action)
  }
  ```
- Add `private fun perform(action: TapAction)` as a `when`:
  - `Default` and `DoNothing` → `Unit`.
  - `PlayPause` → `sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)`.
  - `NextTrack` → `KEYCODE_MEDIA_NEXT`.
  - `PreviousTrack` → `KEYCODE_MEDIA_PREVIOUS`.
  - `VolumeUp` and `VolumeDown` → `getSystemService(AudioManager::class.java).adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE /* or ADJUST_LOWER */, AudioManager.FLAG_SHOW_UI)`.
  - `SwitchNoiseControl` → `serviceScope.launch { runCatching { repository.setAncMode(if (repository.ancMode.value == AncMode.NOISE_CANCELLING) AncMode.AMBIENT_SOUND else AncMode.NOISE_CANCELLING) }.onFailure { Log.w(TAG, "failed to switch noise control", it) } }`. This mirrors the earbuds' own NC↔Ambient toggle. From Off or unknown, it switches to NC.
  - `VoiceAssistant` → `startActivitySafely(Intent(Intent.ACTION_VOICE_COMMAND))`.
  - `LaunchApp` → existing logic: `getLaunchIntentForPackage`. If that returns null, keep the existing `Log.w`. Otherwise call `startActivitySafely(it)`.
- `private fun sendMediaKey(code: Int)` calls `AudioManager.dispatchMediaKeyEvent` with `KeyEvent(KeyEvent.ACTION_DOWN, code)` and then `KeyEvent(KeyEvent.ACTION_UP, code)`. No permission is needed.
- `private fun startActivitySafely(intent: Intent)` adds `FLAG_ACTIVITY_NEW_TASK` and calls `startActivity`. It catches `ActivityNotFoundException` and logs `Log.w(TAG, "no activity for $intent", e)`.
- Update the class KDoc. The service now:
  - performs any `TapAction`;
  - emulates a customized side's earbud-default gestures;
  - resyncs presets on every connect.

### 10. Tap actions screen rewrite (`ui/TapActionsActivity.kt`)

Activity class:

- Call `enableEdgeToEdge()`, as in step 2.
- Keep `onStart` and `onStop` unchanged.
- Update the KDoc to describe the automatic hand-over.

Screen state in `TapActionsScreen`:

- `serviceEnabled`: unchanged.
- `actions by remember { mutableStateOf(TapGesture.entries.associateWith { store.actionFor(it) }) }`
- `storedBase by remember { mutableStateOf(EarbudSide.entries.associateWith { store.basePreset(it) }) }`
- `leftPreset` and `rightPreset` are collected from the repository, as they are now.
- `fun baseFor(side): AssignablePreset? = if (serviceEnabled) storedBase[side] else livePreset(side) ?: storedBase[side]`
  - While custom actions are off, the earbuds' live preset is the truth, including changes made in Sony's app.
  - While custom actions are on, the store is the truth.
- `fun sync()` = `scope.launch { runCatching { syncEarbudPresets(repository, store, force = true) } }`.
- `pickerFor: TapGesture?`: replaces `pickerForGesture`.

`setServiceEnabled(enabled)`:

- When enabling, capture the live presets as base before starting the service. Run this for each side where `live` is non-null:
  ```kotlin
  // A live NO_FUNCTION with a stored base is most likely our own silencing whose restore failed.
  if (live != AssignablePreset.NO_FUNCTION || storedBase[side] == null) store.setBasePreset(side, live)
  ```
  Then refresh `storedBase` from the store. Keep the existing notification-permission request and `startForegroundService`. The service performs the sync.
- When disabling: set `store.enabled = false`, call `stopService`, then call `sync()`. The sync computes effective = base and restores the earbuds.

Handlers:

- Pick an action: `store.setActionFor(g, a)`, update `actions`, and call `sync()` if `serviceEnabled`.
- Pick an earbud default for a side: `store.setBasePreset(side, p)`, update `storedBase`, and call `sync()`. When the service is off, this writes the preset straight to the earbuds, like the old control did.

Layout:

- `Scaffold` with `LargeFlexibleTopAppBar`:
  - Title `R.string.tap_action_title`.
  - `navigationIcon = { IconButton(onClick = onBack) { Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.back_button)) } }`.
  - `exitUntilCollapsedScrollBehavior` wired with `nestedScroll`.
- Body: one `LazyColumn(contentPadding = padding, verticalArrangement = Arrangement.spacedBy(2.dp))` with horizontal padding 16dp. Items, in order:
  1. Master switch: `SegmentedListItem(checked = serviceEnabled, onCheckedChange = ::setServiceEnabled, shapes = ListItemDefaults.segmentedShapes(0, 1), supportingContent = { Text(stringResource(R.string.tap_action_enable_subtitle)) }, trailingContent = { Switch(checked = serviceEnabled, onCheckedChange = null) }) { Text(stringResource(R.string.tap_action_enable_title)) }`.
  1. For each `EarbudSide` (LEFT, then RIGHT):
     - Header `Text(stringResource(if LEFT R.string.tap_action_side_left else R.string.tap_action_side_right), style = MaterialTheme.typography.titleMedium)`, with 24dp top padding.
     - `Text(stringResource(R.string.tap_action_base_title), style = labelLarge)`.
     - `ConnectedToggleGroup(BASE_PRESET_OPTIONS, selected = baseFor(side), onSelect = …)`.
     - The side's four gestures as `SegmentedListItem(onClick = { pickerFor = g }, shapes = ListItemDefaults.segmentedShapes(index, 4), supportingContent = { Text(actionLabel(...)) }) { Text(stringResource(g.labelRes())) }`.
- `BASE_PRESET_OPTIONS = listOf(AssignablePreset.PLAYBACK_CONTROL to R.string.tap_action_mode_playback, AssignablePreset.AMBIENT_SOUND_CONTROL_QUICK_ACCESS to R.string.tap_action_mode_anc, AssignablePreset.NO_FUNCTION to R.string.tap_action_mode_none)`. This replaces `LOCAL_REACTION_MODES`.
- Delete `LocalReactionModeRow`, `GestureRow`, `TapGesture.displayName()`, and `AppPickerDialog`.
- `private fun TapGesture.labelRes(): Int` maps to `R.string.tap_gesture_tap`, `tap_gesture_double_tap`, `tap_gesture_triple_tap`, and `tap_gesture_hold`. The side is conveyed by the section header.

Label composable `actionLabel(gesture, action, base, sideCustomized, apps): String` (with `sideCustomized = actions.any { (g, a) -> g.side == gesture.side && a != TapAction.Default }`):

- `Default` with `base == null` → `tap_action_default`.
- Otherwise, `Default` computes `r = nativeReaction(base, gesture)`:
  - If `serviceEnabled && sideCustomized && r.emulation == null` → `tap_action_default_unavailable` formatted with `r`'s label.
  - Otherwise → `tap_action_default_with` formatted with `r`'s label.
- `NativeReaction` label resources:
  - `PLAY_PAUSE` → `tap_action_play_pause`
  - `NEXT_TRACK` → `tap_action_next_track`
  - `PREVIOUS_TRACK` → `tap_action_previous_track`
  - `SWITCH_NOISE_CONTROL` → `tap_action_switch_noise_control`
  - `VOICE_ASSISTANT` → `tap_action_voice_assistant`
  - `QUICK_ATTENTION` → `native_quick_attention`
  - `QUICK_ACCESS` → `native_quick_access`
  - `NONE` → `tap_action_nothing`
- `LaunchApp(p)` → `tap_action_launch_app_named` formatted with the app label from `apps`, falling back to `p`.
- Other actions use their own string: `DoNothing` → `tap_action_nothing`, `PlayPause` → `tap_action_play_pause`, and so on.

Action picker:

- `ActionPickerSheet(gesture, current: TapAction, defaultLabel: String, apps, onDismiss, onPick: (TapAction) -> Unit)` uses `ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true))`.
- Local state `var showingApps by remember { mutableStateOf(false) }`, plus `BackHandler(enabled = showingApps) { showingApps = false }`.
- Action list (`!showingApps`):
  - Title `tap_action_pick_action_title`.
  - `LazyColumn` of `ListItem(selected = current == option, onClick = { onPick(option) }) { Text(label) }` for `Default` (label = `defaultLabel`), `DoNothing`, `PlayPause`, `NextTrack`, `PreviousTrack`, `VolumeUp`, `VolumeDown`, `SwitchNoiseControl`, `VoiceAssistant`.
  - A final `ListItem(selected = current is TapAction.LaunchApp, onClick = { showingApps = true }) { Text(stringResource(R.string.tap_action_launch_app)) }`.
- App list (`showingApps`):
  - Title `tap_action_pick_app_title`.
  - Reuse the existing `rememberLaunchableApps` result and icon rendering. Use `ListItem(selected = (current as? TapAction.LaunchApp)?.packageName == app.packageName, onClick = { onPick(TapAction.LaunchApp(app.packageName)) }, leadingContent = { existing 32dp icon Image })`.
- After `onPick`, the caller closes the sheet by setting `pickerFor = null`.

### 11. Strings (`res/values/strings.xml`)

- Remove: `tap_action_not_set`, `tap_action_clear`, `tap_action_silence_title`, `tap_action_mode_silence`.
- Change values:
  - `tap_action_enable_subtitle` → "Runs in the background and performs the actions chosen below. Customizing a gesture hands that whole earbud over to this app."
  - `tap_action_side_left` → "Left earbud"
  - `tap_action_side_right` → "Right earbud"
  - `tap_action_mode_anc` → "Noise control"
- Add:
  - `back_button` "Back"
  - `tap_action_base_title` "Earbud default"
  - `tap_action_mode_none` "None"
  - `tap_gesture_tap` "Tap"
  - `tap_gesture_double_tap` "Double tap"
  - `tap_gesture_triple_tap` "Triple tap"
  - `tap_gesture_hold` "Hold"
  - `tap_action_pick_action_title` "Choose an action"
  - `tap_action_default` "Earbud default"
  - `tap_action_default_with` "Earbud default · %1$s"
  - `tap_action_default_unavailable` "Earbud default · %1$s (off while this earbud is customized)"
  - `tap_action_nothing` "Do nothing"
  - `tap_action_play_pause` "Play/pause"
  - `tap_action_next_track` "Next track"
  - `tap_action_previous_track` "Previous track"
  - `tap_action_volume_up` "Volume up"
  - `tap_action_volume_down` "Volume down"
  - `tap_action_switch_noise_control` "Switch noise cancelling/ambient"
  - `tap_action_voice_assistant` "Voice assistant"
  - `tap_action_launch_app` "Open an app…"
  - `tap_action_launch_app_named` "Open %1$s"
  - `native_quick_attention` "Quick Attention"
  - `native_quick_access` "Quick Access"
- Keep `close_button`; `BatteryInfoActivity` still uses it.

### 12. Codec test (new `app/src/test/kotlin/red/piper/wfanc/tapaction/TapActionTest.kt`)

JUnit4 with backtick names, following the `PayloadTest.kt` style. These tests cover the persisted-format contract:

- `` `every action round-trips through its storage kind` ``: for every `TapAction` (including `LaunchApp("com.example")`), `decodeTapAction(a.storageKind(), (a as? TapAction.LaunchApp)?.packageName) == a`.
- `` `legacy package-only entries decode as LaunchApp` ``: `decodeTapAction(null, "com.example") == LaunchApp("com.example")` and `decodeTapAction(null, null) == Default`.
- `` `unknown or package-less launch kinds decode as Default` ``: `decodeTapAction("bogus", null) == Default` and `decodeTapAction("launch_app", null) == Default`.

## Critical files & anchors

- `app/src/main/kotlin/red/piper/wfanc/bluetooth/EarbudsRepository.kt`: `setAssignablePreset` (~L186-202) is replaced. `refreshAssignablePresets` (~L204) gets `force`.
- `app/src/main/kotlin/red/piper/wfanc/tapaction/TapActionService.kt`: `onStartCommand`/`onDestroy` (~L52-69) and `onGesture` (~L71-81).
- `app/src/main/kotlin/red/piper/wfanc/ui/TapActionsActivity.kt`: `TapActionsScreen` (~L152-272) is rewritten. `rememberLaunchableApps` (~L106-134) and `hasPostNotificationsPermission` stay.
- `gradle/libs.versions.toml`: `composeBom` and the `androidx-compose-bom` coordinates.

## Verification

Run the build checks from the repo root:

1. `devenv shell -- gradle testDebugUnitTest`: all tests pass, including the new `TapActionTest` and the existing `bluetooth/` tests.
1. `devenv shell -- gradle lintDebug assembleDebug`: both succeed.

Then run the on-device checks. Prerequisites:

- The earbuds are paired with the phone.
- Sound Connect is closed. The SPP channel accepts one client at a time.
- Install with `devenv shell -- gradle installDebug`.
- Watch logs with `adb logcat -s TapActionService EarbudsRepository`.

3. **Material You.** Change the wallpaper or theme colors in system settings, then reopen the app. The top bar, toggle group, and cards follow the new palette. The top bar is large and collapses on scroll. Enabling Settings → Themed icons makes the launcher icon monochrome and tinted.
1. **Defaults with custom actions off.** Set Right "Earbud default" to Playback with the master switch off. Every Right gesture row reads "Earbud default · …": Play/pause, Next track, Previous track, Voice assistant.
1. **Double tap → play/pause (the user's example).** Turn the master switch on. Set Right double tap to Play/pause, then play music.
   - Double-tapping the right earbud pauses and resumes playback, with no track skip.
   - A right single tap still plays/pauses; this is emulated.
   - A right triple tap goes to the previous track.
   - The Right Hold row shows "Earbud default · Voice assistant", and holding opens the assistant.
   - Left gestures behave as the Left base preset natively.
1. **Hand-over and restore.**
   - Open Sound Connect briefly, or reopen this screen and check that `EarbudsRepository.rightPreset` shows `NO_FUNCTION`: with only Right customized, Right is `NO_FUNCTION` and Left is unchanged.
   - Turn the master switch off, then reopen Sound Connect. Right is back to "Playback Control".
1. **Unavailable default label.** Set Left earbud default to Noise control and customize Left double tap. The Left Hold row reads "Earbud default · Quick Attention (off while this earbud is customized)". Left single tap switches NC↔Ambient, and the Quick Settings tile label follows.
1. **Reconnect resync.** With a side customized, put both earbuds in the case, take them out, and wait for the connection. Logcat shows no sync failure, and customized gestures still do not trigger native actions.
1. **Legacy migration.** Install over the 1.1 build that has an app bound to a gesture. That row reads "Open <app>", and the gesture still launches it.

## Assumptions & contingencies

- The user states that double and triple taps arrive as distinct `keyXDoubleTap`/`keyXTripleTap` under `NO_FUNCTION`. If step 5 shows a double tap arriving as two `keyXTap` events, stop and report it with the logcat evidence. Do not add software tap-coalescing without the user's decision.
- If background `startActivity` for `VoiceAssistant` or `LaunchApp` is silently blocked on the test device, there is no crash, but also no log line from `startActivitySafely`. Report it. Do not add `SYSTEM_ALERT_WINDOW` or other permissions.
- If `compose-bom-alpha:2026.09.00` fails to resolve or compile against AGP 9.2 or compileSdk 37, pin `androidx-material3` directly with `version = "1.5.0-alpha28"`. Keep the stable `compose-bom` at `2026.01.00` for the other Compose artifacts, and let Gradle upgrade transitive Compose modules.
- If an Expressive API named above has a different signature at compile time, use the signature from `material3-android-1.5.0-alpha28-sources.jar` with the same component. Do not fall back to a non-Expressive component.
