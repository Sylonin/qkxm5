package red.piper.wfanc.tapaction

import red.piper.wfanc.bluetooth.EarbudSide
import red.piper.wfanc.bluetooth.EarbudsRepository

/**
 * Makes the earbuds run [TapActionStore.effectivePreset] of each side's active [TapProfile] (see
 * [TapActionStore.activeProfile]). The store is the source of truth; a side with no stored normal
 * base preset first adopts whatever the earbuds currently run. Syncing is idempotent, so concurrent
 * or duplicate calls are harmless. Throws on connection failure.
 */
suspend fun syncEarbudPresets(
    repository: EarbudsRepository,
    store: TapActionStore,
    force: Boolean,
) {
  repository.refreshAssignablePresets(force)
  val liveLeft = repository.leftPreset.value
  val liveRight = repository.rightPreset.value
  if (store.basePreset(EarbudSide.LEFT, TapProfile.NORMAL) == null) {
    liveLeft?.let { store.setBasePreset(EarbudSide.LEFT, TapProfile.NORMAL, it) }
  }
  if (store.basePreset(EarbudSide.RIGHT, TapProfile.NORMAL) == null) {
    liveRight?.let { store.setBasePreset(EarbudSide.RIGHT, TapProfile.NORMAL, it) }
  }
  val aloneSide = repository.battery.value.aloneSide()
  val left =
      store.effectivePreset(EarbudSide.LEFT, store.activeProfile(EarbudSide.LEFT, aloneSide))
          ?: return
  val right =
      store.effectivePreset(EarbudSide.RIGHT, store.activeProfile(EarbudSide.RIGHT, aloneSide))
          ?: return
  if (left != liveLeft || right != liveRight) repository.setAssignablePresets(left, right)
}
