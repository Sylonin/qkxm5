package red.piper.wfanc.tapaction

import android.content.Context
import red.piper.wfanc.bluetooth.AssignablePreset
import red.piper.wfanc.bluetooth.EarbudSide
import red.piper.wfanc.bluetooth.TapGesture

private const val PREFS_NAME = "tap_actions"
private const val KEY_ENABLED = "enabled"
private const val KEY_CONNECT_BATTERY_ALERT = "connect_battery_alert"
private const val KEY_CONNECT_BATTERY_CHIP = "connect_battery_chip"

private fun packageKey(profile: TapProfile, gesture: TapGesture) =
    "${profile.keyPrefix}pkg_${gesture.name}"

private fun actionKey(profile: TapProfile, gesture: TapGesture) =
    "${profile.keyPrefix}action_${gesture.name}"

private fun basePresetKey(profile: TapProfile, side: EarbudSide) =
    "${profile.keyPrefix}base_preset_${side.name}"

private fun aloneEnabledKey(side: EarbudSide) = "solo_enabled_${side.name}"

/**
 * Which gesture set a side uses: its normal one, or the one for when it's the only earbud
 * connected.
 */
enum class TapProfile(internal val keyPrefix: String) {
  NORMAL(""),
  ALONE("solo_"),
}

/**
 * Persists the tap-action config: whether [TapActionService] is on, the [TapAction] for each
 * [TapGesture], and each side's "earbud default" [AssignablePreset]. The base preset is what the
 * side runs on the earbuds whenever it isn't handed over to this app; a side with any customized
 * gesture is handed over ([effectivePreset] is [AssignablePreset.NO_FUNCTION]) while the service is
 * enabled. 1.1-era `pkg_*` entries, which have no `action_*` key, decode as [TapAction.LaunchApp].
 * Each side can also enable a [TapProfile.ALONE] profile (same keys with a `solo_` prefix), used
 * instead while it's the only earbud connected. Plain `SharedPreferences`: the whole config is a
 * handful of small values.
 */
class TapActionStore(context: Context) {
  private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  var enabled: Boolean
    get() = prefs.getBoolean(KEY_ENABLED, false)
    set(value) {
      prefs.edit().putBoolean(KEY_ENABLED, value).apply()
    }

  /** Whether [TapActionService] briefly shows battery levels each time the earbuds connect. */
  var connectBatteryAlert: Boolean
    get() = prefs.getBoolean(KEY_CONNECT_BATTERY_ALERT, true)
    set(value) {
      prefs.edit().putBoolean(KEY_CONNECT_BATTERY_ALERT, value).apply()
    }

  /** Whether the connect alert also requests a status-bar chip (Android 16 Live Update). */
  var connectBatteryChip: Boolean
    get() = prefs.getBoolean(KEY_CONNECT_BATTERY_CHIP, true)
    set(value) {
      prefs.edit().putBoolean(KEY_CONNECT_BATTERY_CHIP, value).apply()
    }

  fun actionFor(gesture: TapGesture, profile: TapProfile): TapAction =
      decodeTapAction(
          prefs.getString(actionKey(profile, gesture), null),
          prefs.getString(packageKey(profile, gesture), null),
      )

  fun setActionFor(gesture: TapGesture, profile: TapProfile, action: TapAction) {
    prefs
        .edit()
        .apply {
          putString(actionKey(profile, gesture), action.storageKind())
          if (action is TapAction.LaunchApp) {
            putString(packageKey(profile, gesture), action.packageName)
          } else {
            remove(packageKey(profile, gesture))
          }
        }
        .apply()
  }

  /**
   * Null until first captured from the earbuds; see [syncEarbudPresets]. [TapProfile.ALONE] falls
   * back to the side's normal base preset until one is picked for it.
   */
  fun basePreset(side: EarbudSide, profile: TapProfile): AssignablePreset? {
    val key = basePresetKey(profile, side)
    if (!prefs.contains(key)) {
      return if (profile == TapProfile.ALONE) basePreset(side, TapProfile.NORMAL) else null
    }
    return AssignablePreset.fromByte(prefs.getInt(key, 0).toByte())
  }

  fun setBasePreset(side: EarbudSide, profile: TapProfile, preset: AssignablePreset) {
    prefs.edit().putInt(basePresetKey(profile, side), preset.byteValue.toInt()).apply()
  }

  fun isSideCustomized(side: EarbudSide, profile: TapProfile): Boolean =
      TapGesture.entries.any { it.side == side && actionFor(it, profile) != TapAction.Default }

  fun isAloneProfileEnabled(side: EarbudSide): Boolean =
      prefs.getBoolean(aloneEnabledKey(side), false)

  fun setAloneProfileEnabled(side: EarbudSide, enabled: Boolean) {
    prefs.edit().putBoolean(aloneEnabledKey(side), enabled).apply()
  }

  /**
   * The profile [side] uses given the currently [aloneSide]. Only the running service tracks
   * connection changes, so [TapProfile.ALONE] needs custom actions [enabled].
   */
  fun activeProfile(side: EarbudSide, aloneSide: EarbudSide?): TapProfile =
      if (enabled && aloneSide == side && isAloneProfileEnabled(side)) TapProfile.ALONE
      else TapProfile.NORMAL

  /** The preset the earbuds should run on [side] right now under [profile]. */
  fun effectivePreset(side: EarbudSide, profile: TapProfile): AssignablePreset? =
      if (enabled && isSideCustomized(side, profile)) AssignablePreset.NO_FUNCTION
      else basePreset(side, profile)
}
