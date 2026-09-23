package red.piper.wfanc.tapaction

import android.content.Context
import red.piper.wfanc.bluetooth.AssignablePreset
import red.piper.wfanc.bluetooth.EarbudSide
import red.piper.wfanc.bluetooth.TapGesture

private const val PREFS_NAME = "tap_actions"
private const val KEY_ENABLED = "enabled"

private fun packageKey(gesture: TapGesture) = "pkg_${gesture.name}"

private fun actionKey(gesture: TapGesture) = "action_${gesture.name}"

private fun basePresetKey(side: EarbudSide) = "base_preset_${side.name}"

/**
 * Persists the tap-action config: whether [TapActionService] is on, the [TapAction] for each
 * [TapGesture], and each side's "earbud default" [AssignablePreset]. The base preset is what the
 * side runs on the earbuds whenever it isn't handed over to this app; a side with any customized
 * gesture is handed over ([effectivePreset] is [AssignablePreset.NO_FUNCTION]) while the service is
 * enabled. 1.1-era `pkg_*` entries, which have no `action_*` key, decode as [TapAction.LaunchApp].
 * Plain `SharedPreferences`: the whole config is a handful of small values.
 */
class TapActionStore(context: Context) {
  private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  var enabled: Boolean
    get() = prefs.getBoolean(KEY_ENABLED, false)
    set(value) {
      prefs.edit().putBoolean(KEY_ENABLED, value).apply()
    }

  fun actionFor(gesture: TapGesture): TapAction =
      decodeTapAction(
          prefs.getString(actionKey(gesture), null),
          prefs.getString(packageKey(gesture), null),
      )

  fun setActionFor(gesture: TapGesture, action: TapAction) {
    prefs
        .edit()
        .apply {
          putString(actionKey(gesture), action.storageKind())
          if (action is TapAction.LaunchApp) {
            putString(packageKey(gesture), action.packageName)
          } else {
            remove(packageKey(gesture))
          }
        }
        .apply()
  }

  /** Null until first captured from the earbuds; see [syncEarbudPresets]. */
  fun basePreset(side: EarbudSide): AssignablePreset? {
    val key = basePresetKey(side)
    if (!prefs.contains(key)) return null
    return AssignablePreset.fromByte(prefs.getInt(key, 0).toByte())
  }

  fun setBasePreset(side: EarbudSide, preset: AssignablePreset) {
    prefs.edit().putInt(basePresetKey(side), preset.byteValue.toInt()).apply()
  }

  fun isSideCustomized(side: EarbudSide): Boolean =
      TapGesture.entries.any { it.side == side && actionFor(it) != TapAction.Default }

  /** The preset the earbuds should run on [side] right now. */
  fun effectivePreset(side: EarbudSide): AssignablePreset? =
      if (enabled && isSideCustomized(side)) AssignablePreset.NO_FUNCTION else basePreset(side)
}
