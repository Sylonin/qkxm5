package red.piper.wfanc.tapaction

import android.util.Log
import red.piper.wfanc.bluetooth.EarbudSide
import red.piper.wfanc.bluetooth.EarbudsRepository
import red.piper.wfanc.bluetooth.TouchState
import red.piper.wfanc.bluetooth.TouchTarget

private const val TAG = "EarbudPresetSync"

/**
 * Makes the earbuds run what [computeTouchTarget] derives from each side's active [TapProfile] (see
 * [TapActionStore.activeProfile]). The store is the source of truth; a side with no stored normal
 * base preset first adopts whatever the earbuds currently run, except a Custom preset the app put
 * there itself. Syncing is idempotent, so concurrent or duplicate calls are harmless. The write is
 * confirmed from the earbuds' own data; the result says whether they run the target.
 *
 * Throws on connection failure.
 */
suspend fun syncEarbudPresets(
    repository: EarbudsRepository,
    store: TapActionStore,
    force: Boolean,
): Boolean {
  repository.refreshTouchState(force)
  val touch = repository.touch.value
  adoptLiveBasePreset(store, EarbudSide.LEFT, touch)
  adoptLiveBasePreset(store, EarbudSide.RIGHT, touch)
  val aloneSide = repository.battery.value.aloneSide()
  val left =
      store.sideConfig(EarbudSide.LEFT, store.activeProfile(EarbudSide.LEFT, aloneSide))
          ?: return true
  val right =
      store.sideConfig(EarbudSide.RIGHT, store.activeProfile(EarbudSide.RIGHT, aloneSide))
          ?: return true
  val target =
      computeTouchTarget(
          enabled = store.enabled,
          left = left,
          right = right,
          capability = touch.capability,
          liveExt = touch.ext,
          savedOriginals = store.savedExtEntries(),
      )
  if (touch.isAlready(target) && store.savedVoiceAssistant == null) return true
  val result = repository.applyTouchTarget(target, store)
  if (!result.applied) Log.w(TAG, "the earbuds do not run $target; they run $result")
  return result.applied
}

/**
 * A side without a stored base preset takes what the earbuds run now. A Custom preset that the app
 * still holds a saved original for is the app's own doing and is not adopted.
 */
private fun adoptLiveBasePreset(store: TapActionStore, side: EarbudSide, touch: TouchState) {
  if (store.basePreset(side, TapProfile.NORMAL) != null) return
  val live = touch.preset(side) ?: return
  if (store.savedExtEntry(live) == null) store.setBasePreset(side, TapProfile.NORMAL, live)
}

/** True if the live state already matches [target] and nothing is left to give back. */
private fun TouchState.isAlready(target: TouchTarget): Boolean =
    left == target.left &&
        right == target.right &&
        target.restoredPresets.isEmpty() &&
        (target.extChanges.isEmpty() || ext?.satisfies(target.extChanges) == true)
