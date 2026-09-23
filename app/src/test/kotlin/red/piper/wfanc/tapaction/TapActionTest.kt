package red.piper.wfanc.tapaction

import org.junit.Assert.assertEquals
import org.junit.Test

class TapActionTest {
  @Test
  fun `every action round-trips through its storage kind`() {
    val all =
        listOf(
            TapAction.Default,
            TapAction.DoNothing,
            TapAction.PlayPause,
            TapAction.NextTrack,
            TapAction.PreviousTrack,
            TapAction.VolumeUp,
            TapAction.VolumeDown,
            TapAction.SwitchNoiseControl,
            TapAction.VoiceAssistant,
            TapAction.LaunchApp("com.example"),
        )
    for (action in all) {
      assertEquals(
          action,
          decodeTapAction(action.storageKind(), (action as? TapAction.LaunchApp)?.packageName),
      )
    }
  }

  @Test
  fun `legacy package-only entries decode as LaunchApp`() {
    assertEquals(TapAction.LaunchApp("com.example"), decodeTapAction(null, "com.example"))
    assertEquals(TapAction.Default, decodeTapAction(null, null))
  }

  @Test
  fun `unknown or package-less launch kinds decode as Default`() {
    assertEquals(TapAction.Default, decodeTapAction("bogus", null))
    assertEquals(TapAction.Default, decodeTapAction("launch_app", null))
  }
}
