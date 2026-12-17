package red.piper.wfanc.tapaction

import red.piper.wfanc.bluetooth.AssignablePreset
import red.piper.wfanc.bluetooth.EarbudSide
import red.piper.wfanc.bluetooth.TouchAction
import red.piper.wfanc.bluetooth.TouchCapability
import red.piper.wfanc.bluetooth.TouchExtChange
import red.piper.wfanc.bluetooth.TouchExtPreset
import red.piper.wfanc.bluetooth.TouchExtSettings
import red.piper.wfanc.bluetooth.TouchFunction
import red.piper.wfanc.bluetooth.TouchPresetCapability
import red.piper.wfanc.bluetooth.TouchTarget

/**
 * One side's configuration, as far as [computeTouchTarget] needs it: the preset the earbuds run
 * when the app hands nothing over, and the gestures the user gave their own action.
 */
internal data class SideConfig(val base: AssignablePreset, val customised: Set<GestureKind>)

/**
 * The wire gesture a [GestureKind] is stored under in a Custom preset (confirmed on a WF-1000XM6).
 */
internal fun GestureKind.touchAction(): TouchAction =
    when (this) {
      GestureKind.TAP -> TouchAction.SINGLE_TAP
      GestureKind.DOUBLE_TAP -> TouchAction.DOUBLE_TAP
      GestureKind.TRIPLE_TAP -> TouchAction.TRIPLE_TAP
      GestureKind.HOLD -> TouchAction.LONG_PRESS_DURING_ACTIVATE
    }

private val CUSTOM_PRESETS = setOf(AssignablePreset.CUSTOM1, AssignablePreset.CUSTOM2)

private class SidePlan(
    val preset: AssignablePreset,
    val changes: List<TouchExtChange>,
    val restored: Set<AssignablePreset>,
)

/**
 * What the earbuds should run so that only the gestures the user customised are handed over to this
 * app.
 *
 * - Not customised, or the service is off: the side's [SideConfig.base] preset. If the app changed
 *   the side's Custom preset earlier, the user's saved entry is written back.
 * - Customised, and the capability offers the side a Custom preset that covers a single, double,
 *   triple tap and the hold, each with "no function" among its options: that Custom preset. Each
 *   customised gesture gets "no function" so the earbuds stay silent and still report it. Each
 *   other gesture gets what the base preset does, if the options include it, else "no function"
 *   (the app then emulates it). A base that is itself the Custom preset keeps the user's own
 *   functions.
 * - Otherwise (a model without Custom presets, such as the WF-1000XM5): "no function" for the whole
 *   side.
 *
 * [savedOriginals] are the user's Custom entries from before the app first changed them, and
 * [liveExt] is what the earbuds report now.
 */
internal fun computeTouchTarget(
    enabled: Boolean,
    left: SideConfig,
    right: SideConfig,
    capability: TouchCapability?,
    liveExt: TouchExtSettings?,
    savedOriginals: Map<AssignablePreset, TouchExtPreset>,
): TouchTarget {
  val plans =
      EarbudSide.entries.associateWith { side ->
        val config = if (side == EarbudSide.LEFT) left else right
        planSide(side, config, enabled, capability, liveExt, savedOriginals)
      }
  val leftPlan = plans.getValue(EarbudSide.LEFT)
  val rightPlan = plans.getValue(EarbudSide.RIGHT)
  return TouchTarget(
      left = leftPlan.preset,
      right = rightPlan.preset,
      extChanges = leftPlan.changes + rightPlan.changes,
      restoredPresets = leftPlan.restored + rightPlan.restored,
  )
}

private fun planSide(
    side: EarbudSide,
    config: SideConfig,
    enabled: Boolean,
    capability: TouchCapability?,
    liveExt: TouchExtSettings?,
    savedOriginals: Map<AssignablePreset, TouchExtPreset>,
): SidePlan {
  val custom = capability?.forSide(side)?.presets?.firstOrNull { it.preset in CUSTOM_PRESETS }
  val savedOriginal = custom?.let { savedOriginals[it.preset] }
  val customised = enabled && config.customised.isNotEmpty()

  if (customised && custom != null && custom.coversEveryGesture()) {
    val ownsBase = config.base == custom.preset
    val original = if (ownsBase) savedOriginal ?: liveExt?.entry(custom.preset) else null
    if (!ownsBase || original != null) {
      val changes =
          GestureKind.entries.map { kind ->
            val function =
                if (kind in config.customised) TouchFunction.NO_FUNCTION
                else defaultFunction(config.base, kind, custom, original)
            TouchExtChange(custom.preset, kind.touchAction(), function)
          }
      return SidePlan(custom.preset, changes, restored = emptySet())
    }
  }

  val preset = if (customised) AssignablePreset.NO_FUNCTION else config.base
  if (savedOriginal == null) return SidePlan(preset, emptyList(), restored = emptySet())
  val restore =
      savedOriginal.actions.map { TouchExtChange(savedOriginal.preset, it.action, it.function) }
  return SidePlan(preset, restore, restored = setOf(savedOriginal.preset))
}

/**
 * True if a gesture left on "earbud default" keeps working on the earbuds when [side] is handed
 * over: the side's usable Custom preset offers what [base] does for [kind]. The settings screen
 * uses it to tell the user which default gestures survive.
 */
internal fun keepsNativeOnHandOver(
    side: EarbudSide,
    base: AssignablePreset,
    kind: GestureKind,
    capability: TouchCapability?,
): Boolean {
  val custom =
      capability
          ?.forSide(side)
          ?.presets
          ?.firstOrNull { it.preset in CUSTOM_PRESETS }
          ?.takeIf { it.coversEveryGesture() } ?: return false
  if (base == custom.preset) return true
  return defaultFunction(base, kind, custom, original = null) != TouchFunction.NO_FUNCTION
}

private fun TouchPresetCapability.coversEveryGesture(): Boolean =
    GestureKind.entries.all { kind ->
      customisable(kind.touchAction())?.functions?.contains(TouchFunction.NO_FUNCTION) == true
    }

/**
 * What the Custom preset should run for a gesture the user did not customise: what [base] does
 * natively, if the options for that gesture include it, else "no function". Playback Control has no
 * native hold on a model that does not offer voice recognition there, so the app emulates it.
 */
private fun defaultFunction(
    base: AssignablePreset,
    kind: GestureKind,
    custom: TouchPresetCapability,
    original: TouchExtPreset?,
): TouchFunction {
  val action = kind.touchAction()
  if (base == custom.preset) return original?.function(action) ?: TouchFunction.NO_FUNCTION
  val native =
      when (base) {
        AssignablePreset.PLAYBACK_CONTROL ->
            when (kind) {
              GestureKind.TAP -> TouchFunction.PLAY_PAUSE
              GestureKind.DOUBLE_TAP -> TouchFunction.NEXT_TRACK
              GestureKind.TRIPLE_TAP -> TouchFunction.PREV_TRACK
              GestureKind.HOLD -> TouchFunction.VOICE_RECOGNITION
            }
        AssignablePreset.AMBIENT_SOUND_CONTROL_QUICK_ACCESS ->
            when (kind) {
              GestureKind.TAP -> TouchFunction.NC_ASM
              GestureKind.HOLD -> TouchFunction.QUICK_ATTENTION
              GestureKind.DOUBLE_TAP,
              GestureKind.TRIPLE_TAP -> null
            }
        else -> null
      }
  val options = custom.customisable(action)?.functions.orEmpty()
  return native?.takeIf { it in options } ?: TouchFunction.NO_FUNCTION
}
