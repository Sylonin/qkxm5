# Separate tap actions for an earbud used alone

## Context

Each earbud can have a second tap-action profile. It applies while that earbud is the only one connected, for example when the other one is in its case. The profile has its own "earbud default" preset (Playback / Noise control / None) and its own action for each of the 4 gestures. "No custom actions at all" is this profile with every gesture left on "Earbud default". The profile is off by default. When it is off, the earbud uses its normal set as it does today.

Detection signal: the user tested this on real hardware. When an earbud goes into its case, its battery level reads 0%. We already parse this reply from `0x23`/`0x25` (`Payload.parseBatteryLevel`). So "LEFT is alone" means `battery.left > 0 && battery.right == 0`, and the same the other way round. Null (no reading yet) or both at 0 means "not alone".

## Approach

### 1. Add `aloneSide()` to the battery state (`bluetooth/EarbudsRepository.kt`)

Add a member to `data class EarbudsBatteryState`:

```kotlin
/**
 * The only earbud connected, or null if both are, neither is, or levels are unknown. An earbud in
 * its case (disconnected) reports 0% in the `0x23`/`0x25` headphone battery record; confirmed live.
 */
fun aloneSide(): EarbudSide? =
    when {
      left == null || right == null -> null
      left > 0 && right == 0 -> EarbudSide.LEFT
      right > 0 && left == 0 -> EarbudSide.RIGHT
      else -> null
    }
```

Do not change `Payload.kt`. The tile and battery screens should still show 0%.

### 2. Add profiles to `TapActionStore` (`tapaction/TapActionStore.kt`)

Add this to the same file:

```kotlin
/** Which gesture set a side uses: its normal one, or the one for when it's the only earbud connected. */
enum class TapProfile(internal val keyPrefix: String) {
  NORMAL(""),
  ALONE("solo_"),
}
```

The key functions become `packageKey(profile, gesture) = "${profile.keyPrefix}pkg_${gesture.name}"`, `actionKey(profile, gesture) = "${profile.keyPrefix}action_${gesture.name}"` and `basePresetKey(profile, side) = "${profile.keyPrefix}base_preset_${side.name}"`. NORMAL produces exactly the existing keys, which are a storage format. Add `private fun aloneEnabledKey(side: EarbudSide) = "solo_enabled_${side.name}"`.

Change the signatures. Add a `profile` parameter with no default, and update every caller in steps 3–5:

- `fun actionFor(gesture: TapGesture, profile: TapProfile): TapAction`
- `fun setActionFor(gesture: TapGesture, profile: TapProfile, action: TapAction)`
- `fun basePreset(side: EarbudSide, profile: TapProfile): AssignablePreset?`. For ALONE with no stored key, return `basePreset(side, TapProfile.NORMAL)`.
- `fun setBasePreset(side: EarbudSide, profile: TapProfile, preset: AssignablePreset)`
- `fun isSideCustomized(side: EarbudSide, profile: TapProfile): Boolean`
- `fun effectivePreset(side: EarbudSide, profile: TapProfile): AssignablePreset?`. Keep the body and pass `profile` through.

Add:

- `fun isAloneProfileEnabled(side: EarbudSide): Boolean` (default `false`) and `fun setAloneProfileEnabled(side: EarbudSide, enabled: Boolean)`.
- `fun activeProfile(side: EarbudSide, aloneSide: EarbudSide?): TapProfile = if (enabled && aloneSide == side && isAloneProfileEnabled(side)) TapProfile.ALONE else TapProfile.NORMAL`. It checks `enabled` because only the running service tracks connection changes. With custom actions off, the earbuds always get the NORMAL base preset. This also keeps the live-preset capture in `setServiceEnabled`, which runs while `enabled == false`, writing to NORMAL.

Update the class KDoc: add a sentence describing the ALONE profile and the `solo_` key prefix.

Callers to update: run `lsp references` on `actionFor`, `setActionFor`, `basePreset`, `setBasePreset`, `isSideCustomized` and `effectivePreset`. They should appear only in `EarbudPresetSync.kt`, `TapActionService.kt` and `TapActionsActivity.kt`.

### 3. Sync the active profile (`tapaction/EarbudPresetSync.kt`)

In `syncEarbudPresets`:

- The capture-if-missing code uses `store.basePreset(side, TapProfile.NORMAL)` and `store.setBasePreset(side, TapProfile.NORMAL, it)`.
- After `refreshAssignablePresets`, read `val aloneSide = repository.battery.value.aloneSide()`. Compute `left = store.effectivePreset(LEFT, store.activeProfile(LEFT, aloneSide))`, and `right` the same way.
- Leave the rest unchanged. The disconnected side's byte gets its NORMAL effective preset. The record is combined, so both bytes are always written.
- Update the KDoc: the sync applies each side's active profile.

### 4. Service: track the alone state and use the active profile (`tapaction/TapActionService.kt`)

- In `syncQuietly`, run `repository.refreshBatteryStatus()` before `syncEarbudPresets(...)`, inside the same `runCatching`. The reply arrives asynchronously, and step 4's collector re-syncs when it changes the alone state.
- In `syncJob`, add another child next to the existing connection-state collector:
  ```kotlin
  launch {
    repository.battery
        .map { it.aloneSide() }
        .distinctUntilChanged()
        .drop(1) // the initial sync above covers the current state
        .collect { syncQuietly() }
  }
  ```
  Import `kotlinx.coroutines.flow.map` and `distinctUntilChanged`.
- In `onGesture`, compute `val profile = store.activeProfile(gesture.side, repository.battery.value.aloneSide())`. Use `store.actionFor(gesture, profile)`, `store.isSideCustomized(gesture.side, profile)` and `store.basePreset(gesture.side, profile)`. Add `profile` to the existing `DebugLog.d` line: `"gesture $gesture ($profile) -> action $action"`.
- Update the class KDoc with one sentence: the service switches a side to its alone profile while it is the only earbud connected.

### 5. UI (`ui/TapActionsActivity.kt`, `res/values/strings.xml`)

Strings to add:

- `tap_action_alone_title`: "Different actions when used alone"
- `tap_action_alone_subtitle`: "Used while the other earbud is in its case or disconnected"
- `tap_action_alone_active`: "In use now: the other earbud isn't connected"
- `tap_action_alone_base_title`: "Earbud default when alone"

In `TapActionsActivity.onStart`, change the launch to `runCatching { repository.refreshAssignablePresets(); repository.refreshBatteryStatus() }`.

In `TapActionsScreen`:

- Collect `val battery by repository.battery.collectAsStateWithLifecycle()`. Let `aloneSide = battery.aloneSide()`.
- State:
  - `actions: Map<Pair<TapProfile, TapGesture>, TapAction>`, loaded from `store.actionFor` for every profile × gesture.
  - `storedBase: Map<Pair<TapProfile, EarbudSide>, AssignablePreset?>`, loaded by a local `fun loadBases()` that reads every profile × side via `store.basePreset(side, profile)`. Call it after every base write, because ALONE falls back to NORMAL.
  - `aloneEnabled: Map<EarbudSide, Boolean>`, loaded from `store.isAloneProfileEnabled`.
  - `pickerFor: Pair<TapProfile, TapGesture>?`.
- `baseFor(side, profile)`:
  - NORMAL keeps the current logic: live preset when the service is off, otherwise stored.
  - ALONE returns `storedBase[TapProfile.ALONE to side]`.
- `isCustomized(side, profile)` filters `actions` by that profile.
- `setBase(side, profile, preset)` calls `store.setBasePreset(side, profile, preset)`, then `storedBase = loadBases()`, then `sync()`.
- `setServiceEnabled`: its capture calls `store.setBasePreset(side, TapProfile.NORMAL, live)`, and the check uses `storedBase[TapProfile.NORMAL to side]`. Refresh `storedBase` with `loadBases()`.
- Move the gesture rows and the rapid-tap note into a local `fun LazyListScope.gestureRows(side: EarbudSide, profile: TapProfile)`. Item keys are `"${profile.name}_${gesture.name}"` and `"rapid_${profile.name}_${side.name}"`. `handedOver = serviceEnabled && isCustomized(side, profile)`. Rows set `pickerFor = profile to gesture`. Call `gestureRows(side, TapProfile.NORMAL)` where the rows are now.
- After that call, add one item per side, keyed `"alone_${side.name}"`. It is a `SegmentedListItem` with a Switch, following the master-switch item. Details:
  - `checked = aloneEnabled[side]`
  - Title: `tap_action_alone_title`.
  - Supporting text: `tap_action_alone_active` when `serviceEnabled && aloneSide == side`, otherwise `tap_action_alone_subtitle`.
  - Wrap it in `Modifier.padding(top = 16.dp)`.
  - `onCheckedChange`: `store.setAloneProfileEnabled(side, it)`, update the map, then `if (serviceEnabled) sync()`.
- When `aloneEnabled[side]` is true, add these items:
  1. Key `"alone_base_${side.name}"`: a `tap_action_alone_base_title` label styled like the existing `tap_action_base_title` label, then `ConnectedToggleGroup(BASE_PRESET_OPTIONS, baseFor(side, ALONE), onSelect = { setBase(side, TapProfile.ALONE, it) })`.
  1. `gestureRows(side, TapProfile.ALONE)`.
- Picker: destructure `pickerFor` into `(profile, gesture)`. Use `defaultActionLabel(gesture, baseFor(gesture.side, profile), serviceEnabled && isCustomized(gesture.side, profile))`. `onPick` calls `store.setActionFor(gesture, profile, action)` and updates `actions[profile to gesture]`.
- Update the activity KDoc with one sentence about the alone profile.

### 6. Unit test

Add `app/src/test/kotlin/red/piper/wfanc/bluetooth/EarbudsBatteryStateTest.kt` in JUnit4 with backtick names, following `PayloadTest.kt`. Test `aloneSide()`:

- `(left=80, right=0)` → LEFT
- `(0, 80)` → RIGHT
- `(80, 80)` → null
- `(0, 0)` → null
- `(null, null)` and `(80, null)` → null

## Critical files & anchors

- `tapaction/TapActionStore.kt`: key functions at the top of the file. NORMAL must produce the existing key strings exactly.
- `tapaction/TapActionService.kt`: `onStartCommand` `syncJob` block and `onGesture`.
- `ui/TapActionsActivity.kt`: the `for (side in EarbudSide.entries)` loop in `TapActionsScreen` (about lines 344–400) and the `pickerFor?.let` block.

## Verification

1. Run `devenv shell -- gradle testDebugUnitTest` at the repository root. Everything passes, including the new `EarbudsBatteryStateTest`.
1. Run `devenv shell -- gradle installDebug` with the phone on adb. Pair the earbuds with the phone, not the PC. Enable Debug logging on the main screen.
1. **Detection with no UI open.** Turn custom actions on and leave the app, so the service stays running. Put the left earbud in the case and close the lid. In `adb logcat -s EarbudsRepository TapActionService`, a `BatteryLevel(info=Buds(left=0, ...))` payload appears within a few seconds.
1. **Alone profile applies.** Set Right: normal Tap = Earbud default, normal base = Playback. Turn on "Different actions when used alone" for Right, then:
   - Set its base to Noise control and its Double tap to Open <some app>.
   - With the left earbud in the case, the Right alone switch reads "In use now…".
   - A right single tap toggles NC↔Ambient natively. The logcat line shows `(ALONE)`.
   - A right double tap opens the app.
   - Sound Connect or the app's preset read shows right = `NO_FUNCTION`, because the ALONE profile is customized.
1. **Back to normal.** Take the left earbud out. Within a few seconds, logcat shows the battery payload with left > 0. A right single tap plays/pauses (`(NORMAL)`), and a right double tap skips to the next track.
1. **"None at all".** Set every Right alone gesture back to Earbud default. With the left earbud in the case, Right runs the alone base preset natively, with no handover.
1. **Custom actions off.** Turn the master switch off with the left earbud in the case. Right returns to its NORMAL base preset.

## Assumptions & contingencies

- If step 3 shows no battery payload after the earbud goes in the case, the earbuds do not push `0x25` for it. In that case, add a poll to `TapActionService`'s `syncJob`: `launch { while (true) { delay(30_000L); runCatching { repository.refreshBatteryStatus() } } }`, as a `private const val ALONE_POLL_INTERVAL_MS = 30_000L`. Then re-run steps 3–5.
- If step 4's preset read-back shows the earbuds ignoring `SetAssignablePresets` while one earbud is disconnected, keep the feature. The gesture actions still work through the service. Report to the user that the alone base preset cannot be written while the other earbud is out, and do not add a workaround.
- The alone profile's base preset defaults to the side's normal base preset until the user picks one. The profile only takes effect while custom actions are on.
