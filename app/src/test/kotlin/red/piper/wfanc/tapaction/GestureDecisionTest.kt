package red.piper.wfanc.tapaction

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import red.piper.wfanc.bluetooth.AssignablePreset
import red.piper.wfanc.bluetooth.TapGesture
import red.piper.wfanc.bluetooth.TouchAction
import red.piper.wfanc.bluetooth.TouchExtChange
import red.piper.wfanc.bluetooth.TouchFunction
import red.piper.wfanc.bluetooth.TouchState
import red.piper.wfanc.bluetooth.VoiceAssistant
import red.piper.wfanc.bluetooth.Xm6Touch

class GestureDecisionTest {
  private val playback = AssignablePreset.PLAYBACK_CONTROL
  private val custom = AssignablePreset.CUSTOM1

  /** The XM6 with its left side on Custom 1, the single tap and the hold silenced by the app. */
  private val handedOver =
      TouchState(
          left = custom,
          right = playback,
          ext =
              Xm6Touch.originalExt()
                  .applying(
                      listOf(
                          TouchExtChange(custom, TouchAction.SINGLE_TAP, TouchFunction.NO_FUNCTION),
                          TouchExtChange(
                              custom,
                              TouchAction.LONG_PRESS_DURING_ACTIVATE,
                              TouchFunction.NO_FUNCTION,
                          ),
                      )
                  ),
      )

  @Test
  fun `a gesture whose Custom function is silenced is performed by the app`() {
    val decision =
        decideGesture(
            TapGesture.LEFT_TAP,
            TapAction.NextTrack,
            playback,
            customised = true,
            handedOver,
        )

    assertEquals(GestureDecision.Perform(TapAction.NextTrack), decision)
  }

  @Test
  fun `a gesture the Custom preset still runs is left to the earbuds`() {
    // The double tap still runs Volume Up on the earbuds, so the app doing play/pause on top of
    // it would act twice.
    val decision =
        decideGesture(
            TapGesture.LEFT_DOUBLE_TAP,
            TapAction.PlayPause,
            playback,
            customised = true,
            handedOver,
        )

    assertTrue(decision is GestureDecision.EarbudsReacted)
  }

  @Test
  fun `a default gesture on a customised side is emulated when the earbuds are silent`() {
    val decision =
        decideGesture(
            TapGesture.LEFT_HOLD,
            TapAction.Default,
            playback,
            customised = true,
            handedOver,
        )

    assertEquals(GestureDecision.Perform(TapAction.VoiceAssistant), decision)
  }

  @Test
  fun `a default gesture the earbuds still run is not emulated`() {
    val decision =
        decideGesture(
            TapGesture.LEFT_TRIPLE_TAP,
            TapAction.Default,
            playback,
            customised = true,
            handedOver,
        )

    assertTrue(decision is GestureDecision.EarbudsReacted)
  }

  @Test
  fun `a side on Playback Control reacts to a tap itself, so a play pause action is not doubled`() {
    val touch = TouchState(left = playback, right = playback)

    val decision =
        decideGesture(TapGesture.LEFT_TAP, TapAction.PlayPause, playback, customised = false, touch)

    assertTrue(decision is GestureDecision.EarbudsReacted)
  }

  @Test
  fun `a side on no function does nothing by itself, so the configured action runs`() {
    val touch = TouchState(left = AssignablePreset.NO_FUNCTION, right = playback)

    assertEquals(
        GestureDecision.Perform(TapAction.PlayPause),
        decideGesture(TapGesture.LEFT_TAP, TapAction.PlayPause, playback, customised = true, touch),
    )
    assertEquals(
        GestureDecision.Ignore,
        decideGesture(TapGesture.LEFT_TAP, TapAction.Default, playback, customised = false, touch),
    )
  }

  @Test
  fun `a hold on Playback Control does nothing while the voice assistant is off`() {
    val touch = TouchState(left = playback, right = playback, voiceAssistant = VoiceAssistant.OFF)

    assertEquals(false, earbudsReact(TapGesture.LEFT_HOLD, touch))
    assertEquals(
        true,
        earbudsReact(
            TapGesture.LEFT_HOLD,
            touch.copy(voiceAssistant = VoiceAssistant.VOICE_RECOGNITION),
        ),
    )
    assertEquals(true, earbudsReact(TapGesture.LEFT_HOLD, touch.copy(voiceAssistant = null)))
  }

  @Test
  fun `without live state the decision uses only the configuration`() {
    val unknown = TouchState()

    assertNull(earbudsReact(TapGesture.LEFT_TAP, unknown))
    assertEquals(
        GestureDecision.Perform(TapAction.PlayPause),
        decideGesture(
            TapGesture.LEFT_TAP,
            TapAction.PlayPause,
            playback,
            customised = true,
            unknown,
        ),
    )
    assertEquals(
        GestureDecision.Ignore,
        decideGesture(
            TapGesture.LEFT_TAP,
            TapAction.Default,
            playback,
            customised = false,
            unknown,
        ),
    )
    assertEquals(
        GestureDecision.Perform(TapAction.PlayPause),
        decideGesture(TapGesture.LEFT_TAP, TapAction.Default, playback, customised = true, unknown),
    )
  }

  @Test
  fun `a Custom preset whose gesture functions are unknown gives no verdict`() {
    val touch = TouchState(left = custom, right = playback, ext = null)

    assertNull(earbudsReact(TapGesture.LEFT_TAP, touch))
    assertNull(earbudsReact(TapGesture.LEFT_TAP, TouchState(left = AssignablePreset.TRACK_CONTROL)))
  }
}
