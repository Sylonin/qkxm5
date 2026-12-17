package red.piper.wfanc.tapaction

import red.piper.wfanc.bluetooth.AssignablePreset
import red.piper.wfanc.bluetooth.TapGesture
import red.piper.wfanc.bluetooth.TouchFunction
import red.piper.wfanc.bluetooth.TouchState

/** What the app does for one detected [TapGesture]; see [decideGesture]. */
internal sealed interface GestureDecision {
  /** The earbuds already reacted to the gesture themselves; the app must stay out of it. */
  data class EarbudsReacted(val how: String) : GestureDecision

  /** Nothing to do: a default gesture the earbuds run themselves, or one the phone cannot copy. */
  data object Ignore : GestureDecision

  data class Perform(val action: TapAction) : GestureDecision
}

/**
 * Whether the earbuds react to [gesture] with what they run now, from the live [touch] state:
 * `true` for a fixed preset that binds the gesture or a Custom preset whose function for it is not
 * "no function", `false` if they do nothing, `null` if the live state does not say. The earbuds
 * telemetry reports a gesture whether or not anything runs for it, so this is the only way to know
 * that the hand-over did not apply.
 */
internal fun earbudsReact(gesture: TapGesture, touch: TouchState): Boolean? {
  val preset = touch.preset(gesture.side) ?: return null
  return when (preset) {
    AssignablePreset.PLAYBACK_CONTROL ->
        // With the voice assistant off (the WF-1000XM6 switches it off while no side is on
        // Playback Control) a hold does nothing. Inferred from that setting, not captured.
        if (gesture.kind() == GestureKind.HOLD && touch.voiceAssistant?.isOff == true) false
        else nativeReaction(preset, gesture) != NativeReaction.NONE
    AssignablePreset.AMBIENT_SOUND_CONTROL_QUICK_ACCESS,
    AssignablePreset.NO_FUNCTION -> nativeReaction(preset, gesture) != NativeReaction.NONE
    AssignablePreset.CUSTOM1,
    AssignablePreset.CUSTOM2 ->
        touch.ext?.function(preset, gesture.kind().touchAction())?.let {
          it != TouchFunction.NO_FUNCTION
        }
    else -> null // a preset this app does not model
  }
}

/**
 * Decides what to do for [gesture]. [configured] is the user's action for it, [base] the side's
 * earbud default and [customised] whether any gesture of the side has an action of its own.
 *
 * - If the earbuds react, the app does nothing. A [configured] action other than
 *   [TapAction.Default] then did not take the gesture over, which the caller logs.
 * - Otherwise it performs [configured]. [TapAction.Default] means what [base] would do, but only on
 *   a customised side: an uncustomised side runs its preset itself.
 * - With an unknown live state it falls back to this store-based behaviour alone.
 */
internal fun decideGesture(
    gesture: TapGesture,
    configured: TapAction,
    base: AssignablePreset?,
    customised: Boolean,
    touch: TouchState,
): GestureDecision {
  if (earbudsReact(gesture, touch) == true) {
    return GestureDecision.EarbudsReacted(
        "${touch.preset(gesture.side)} on ${gesture.side} reacts to ${gesture.kind()}"
    )
  }
  val action =
      when (configured) {
        TapAction.Default ->
            if (!customised) return GestureDecision.Ignore
            else nativeReaction(base, gesture).emulation ?: return GestureDecision.Ignore
        else -> configured
      }
  return GestureDecision.Perform(action)
}
