package red.piper.wfanc.tapaction

import red.piper.wfanc.bluetooth.EarbudSide
import red.piper.wfanc.bluetooth.EarbudsRepository

/**
 * Makes the earbuds run [TapActionStore.effectivePreset] on both sides. The store is the source of
 * truth; a side with no stored base preset first adopts whatever the earbuds currently run. Syncing
 * is idempotent, so concurrent or duplicate calls are harmless. Throws on connection failure.
 */
suspend fun syncEarbudPresets(
    repository: EarbudsRepository,
    store: TapActionStore,
    force: Boolean,
) {
  repository.refreshAssignablePresets(force)
  val liveLeft = repository.leftPreset.value
  val liveRight = repository.rightPreset.value
  if (store.basePreset(EarbudSide.LEFT) == null) {
    liveLeft?.let { store.setBasePreset(EarbudSide.LEFT, it) }
  }
  if (store.basePreset(EarbudSide.RIGHT) == null) {
    liveRight?.let { store.setBasePreset(EarbudSide.RIGHT, it) }
  }
  val left = store.effectivePreset(EarbudSide.LEFT) ?: return
  val right = store.effectivePreset(EarbudSide.RIGHT) ?: return
  if (left != liveLeft || right != liveRight) repository.setAssignablePresets(left, right)
}
