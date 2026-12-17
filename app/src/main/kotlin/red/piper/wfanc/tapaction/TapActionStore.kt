package red.piper.wfanc.tapaction

import android.annotation.SuppressLint
import android.content.Context
import red.piper.wfanc.bluetooth.AssignablePreset
import red.piper.wfanc.bluetooth.EarbudSide
import red.piper.wfanc.bluetooth.TapGesture
import red.piper.wfanc.bluetooth.TouchAction
import red.piper.wfanc.bluetooth.TouchActionEntry
import red.piper.wfanc.bluetooth.TouchExtPreset
import red.piper.wfanc.bluetooth.TouchFunction
import red.piper.wfanc.bluetooth.TouchMemory
import red.piper.wfanc.bluetooth.VoiceAssistant

private const val PREFS_NAME = "tap_actions"
private const val KEY_SAVED_VOICE_ASSISTANT = "saved_voice_assistant"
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

private fun savedExtKey(preset: AssignablePreset) = "saved_ext_${preset.name}"

/**
 * Text form of a saved Custom entry, `action=function` pairs in hex: `00=02,01=23,22=10`. The
 * preset is part of the key, so it is not repeated here.
 */
internal fun encodeExtEntry(entry: TouchExtPreset): String =
    entry.actions.joinToString(",") {
      "%02x=%02x"
          .format(it.action.byteValue.toInt() and 0xff, it.function.byteValue.toInt() and 0xff)
    }

/** Inverse of [encodeExtEntry]; `null` if the text is damaged or names an unknown value. */
internal fun decodeExtEntry(preset: AssignablePreset, text: String): TouchExtPreset? {
  val actions =
      text.split(',').map { pair ->
        val (action, function) = pair.split('=').takeIf { it.size == 2 } ?: return null
        val actionByte = action.toIntOrNull(16) ?: return null
        val functionByte = function.toIntOrNull(16) ?: return null
        TouchActionEntry(
            TouchAction.fromByte(actionByte.toByte()) ?: return null,
            TouchFunction.fromByte(functionByte.toByte()) ?: return null,
        )
      }
  return TouchExtPreset(preset, actions)
}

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
 * gesture is handed over while the service is enabled, either whole ([effectivePreset] is
 * [AssignablePreset.NO_FUNCTION]) or gesture by gesture on a model with Custom presets, see
 * [computeTouchTarget]. 1.1-era `pkg_*` entries, which have no `action_*` key, decode as
 * [TapAction.LaunchApp]. It also keeps what the app must give back to the earbuds ([TouchMemory]).
 * Each side can also enable a [TapProfile.ALONE] profile (same keys with a `solo_` prefix), used
 * instead while it's the only earbud connected. Plain `SharedPreferences`: the whole config is a
 * handful of small values.
 */
class TapActionStore(context: Context) : TouchMemory {
  private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  /**
   * Written with `commit()`: the earbuds already switched the assistant off when this is saved, so
   * the value must not be lost if the process dies right after.
   */
  @set:SuppressLint("ApplySharedPref")
  override var savedVoiceAssistant: VoiceAssistant?
    get() =
        if (prefs.contains(KEY_SAVED_VOICE_ASSISTANT)) {
          VoiceAssistant(prefs.getInt(KEY_SAVED_VOICE_ASSISTANT, 0).toByte())
        } else null
    set(value) {
      val edit = prefs.edit()
      if (value == null) edit.remove(KEY_SAVED_VOICE_ASSISTANT)
      else edit.putInt(KEY_SAVED_VOICE_ASSISTANT, value.byteValue.toInt())
      edit.commit()
    }

  /** Written with `commit()` for the same reason as [savedVoiceAssistant]. */
  override fun savedExtEntry(preset: AssignablePreset): TouchExtPreset? =
      prefs.getString(savedExtKey(preset), null)?.let { decodeExtEntry(preset, it) }

  @SuppressLint("ApplySharedPref")
  override fun setSavedExtEntry(preset: AssignablePreset, entry: TouchExtPreset?) {
    val edit = prefs.edit()
    if (entry == null) edit.remove(savedExtKey(preset))
    else edit.putString(savedExtKey(preset), encodeExtEntry(entry))
    edit.commit()
  }

  /** Every Custom entry saved so far, keyed by its preset. */
  fun savedExtEntries(): Map<AssignablePreset, TouchExtPreset> =
      listOf(AssignablePreset.CUSTOM1, AssignablePreset.CUSTOM2)
          .mapNotNull { preset -> savedExtEntry(preset)?.let { preset to it } }
          .toMap()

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

  /** What the touch target computation needs for [side]; null until a base preset is known. */
  internal fun sideConfig(side: EarbudSide, profile: TapProfile): SideConfig? {
    val base = basePreset(side, profile) ?: return null
    val customised =
        TapGesture.entries
            .filter { it.side == side && actionFor(it, profile) != TapAction.Default }
            .map { it.kind() }
            .toSet()
    return SideConfig(base, customised)
  }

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
