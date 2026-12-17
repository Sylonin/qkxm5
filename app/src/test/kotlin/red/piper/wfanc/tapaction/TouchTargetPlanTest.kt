package red.piper.wfanc.tapaction

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import red.piper.wfanc.bluetooth.AssignablePreset
import red.piper.wfanc.bluetooth.EarbudSide
import red.piper.wfanc.bluetooth.TouchAction
import red.piper.wfanc.bluetooth.TouchCapability
import red.piper.wfanc.bluetooth.TouchExtChange
import red.piper.wfanc.bluetooth.TouchExtPreset
import red.piper.wfanc.bluetooth.TouchFunction
import red.piper.wfanc.bluetooth.Xm6Touch

class TouchTargetPlanTest {
  private val capability = Xm6Touch.capability()
  private val liveExt = Xm6Touch.originalExt()
  private val playback = AssignablePreset.PLAYBACK_CONTROL
  private val quickAccess = AssignablePreset.AMBIENT_SOUND_CONTROL_QUICK_ACCESS

  private fun change(preset: AssignablePreset, action: TouchAction, function: TouchFunction) =
      TouchExtChange(preset, action, function)

  private fun target(
      left: SideConfig,
      right: SideConfig = SideConfig(playback, emptySet()),
      enabled: Boolean = true,
      capability: TouchCapability? = this.capability,
      ext: Boolean = true,
      saved: Map<AssignablePreset, TouchExtPreset> = emptyMap(),
  ) = computeTouchTarget(enabled, left, right, capability, if (ext) liveExt else null, saved)

  @Test
  fun `a side without customised gestures keeps its base preset and writes no ext entries`() {
    val result = target(left = SideConfig(quickAccess, emptySet()))

    assertEquals(quickAccess, result.left)
    assertEquals(playback, result.right)
    assertTrue(result.extChanges.isEmpty())
    assertTrue(result.restoredPresets.isEmpty())
  }

  @Test
  fun `with the service off every side runs its base preset`() {
    val result = target(left = SideConfig(quickAccess, setOf(GestureKind.TAP)), enabled = false)

    assertEquals(quickAccess, result.left)
    assertTrue(result.extChanges.isEmpty())
  }

  @Test
  fun `customising one gesture of a Playback side hands over only that gesture`() {
    val result = target(left = SideConfig(playback, setOf(GestureKind.DOUBLE_TAP)))
    val custom = AssignablePreset.CUSTOM1

    assertEquals(custom, result.left)
    assertEquals(playback, result.right)
    assertEquals(
        listOf(
            change(custom, TouchAction.SINGLE_TAP, TouchFunction.PLAY_PAUSE),
            change(custom, TouchAction.DOUBLE_TAP, TouchFunction.NO_FUNCTION),
            change(custom, TouchAction.TRIPLE_TAP, TouchFunction.PREV_TRACK),
            // The hold has no voice assistant option in a Custom preset, so the app emulates it.
            change(custom, TouchAction.LONG_PRESS_DURING_ACTIVATE, TouchFunction.NO_FUNCTION),
        ),
        result.extChanges,
    )
    assertTrue(result.restoredPresets.isEmpty())
  }

  @Test
  fun `a Quick Access side keeps its tap and its hold on the earbuds`() {
    val result = target(left = SideConfig(quickAccess, setOf(GestureKind.TRIPLE_TAP)))
    val custom = AssignablePreset.CUSTOM1

    assertEquals(custom, result.left)
    assertEquals(
        listOf(
            change(custom, TouchAction.SINGLE_TAP, TouchFunction.NC_ASM),
            change(custom, TouchAction.DOUBLE_TAP, TouchFunction.NO_FUNCTION),
            change(custom, TouchAction.TRIPLE_TAP, TouchFunction.NO_FUNCTION),
            change(custom, TouchAction.LONG_PRESS_DURING_ACTIVATE, TouchFunction.QUICK_ATTENTION),
        ),
        result.extChanges,
    )
  }

  @Test
  fun `the right side uses its own Custom preset`() {
    val result =
        target(
            left = SideConfig(playback, emptySet()),
            right = SideConfig(playback, setOf(GestureKind.TAP)),
        )

    assertEquals(playback, result.left)
    assertEquals(AssignablePreset.CUSTOM2, result.right)
    assertTrue(result.extChanges.all { it.preset == AssignablePreset.CUSTOM2 })
    assertEquals(TouchFunction.NO_FUNCTION, result.extChanges.first().function)
  }

  @Test
  fun `a base that is the Custom preset keeps the user's own functions for other gestures`() {
    val result = target(left = SideConfig(AssignablePreset.CUSTOM1, setOf(GestureKind.TAP)))
    val custom = AssignablePreset.CUSTOM1

    assertEquals(custom, result.left)
    assertEquals(
        listOf(
            change(custom, TouchAction.SINGLE_TAP, TouchFunction.NO_FUNCTION),
            change(custom, TouchAction.DOUBLE_TAP, TouchFunction.VOLUME_UP),
            change(custom, TouchAction.TRIPLE_TAP, TouchFunction.VOLUME_DOWN),
            change(custom, TouchAction.LONG_PRESS_DURING_ACTIVATE, TouchFunction.QUICK_ATTENTION),
        ),
        result.extChanges,
    )
  }

  @Test
  fun `a Custom base uses the saved original, not the entry the app wrote last time`() {
    val original = Xm6Touch.originalExt().entry(AssignablePreset.CUSTOM1)!!
    val written =
        liveExt.applying(
            listOf(
                change(AssignablePreset.CUSTOM1, TouchAction.DOUBLE_TAP, TouchFunction.NO_FUNCTION)
            )
        )!!

    val result =
        computeTouchTarget(
            enabled = true,
            left = SideConfig(AssignablePreset.CUSTOM1, setOf(GestureKind.TAP)),
            right = SideConfig(playback, emptySet()),
            capability = capability,
            liveExt = written,
            savedOriginals = mapOf(AssignablePreset.CUSTOM1 to original),
        )

    assertEquals(
        TouchFunction.VOLUME_UP,
        result.extChanges.single { it.action == TouchAction.DOUBLE_TAP }.function,
    )
  }

  @Test
  fun `a Custom base with no known original silences the whole side`() {
    val result =
        target(left = SideConfig(AssignablePreset.CUSTOM1, setOf(GestureKind.TAP)), ext = false)

    assertEquals(AssignablePreset.NO_FUNCTION, result.left)
    assertTrue(result.extChanges.isEmpty())
  }

  @Test
  fun `a model without Custom presets silences the whole side`() {
    val xm5 = target(left = SideConfig(playback, setOf(GestureKind.HOLD)), capability = null)
    val empty =
        target(
            left = SideConfig(playback, setOf(GestureKind.HOLD)),
            capability = TouchCapability(emptyList()),
        )

    for (result in listOf(xm5, empty)) {
      assertEquals(AssignablePreset.NO_FUNCTION, result.left)
      assertEquals(playback, result.right)
      assertTrue(result.extChanges.isEmpty())
    }
  }

  @Test
  fun `a Custom preset that cannot be set to no function for every gesture is not used`() {
    val limited =
        capability.copy(
            keys =
                capability.keys.map { key ->
                  key.copy(
                      presets =
                          key.presets.map { preset ->
                            preset.copy(
                                customisableActions =
                                    preset.customisableActions.map { action ->
                                      if (action.action == TouchAction.LONG_PRESS_DURING_ACTIVATE) {
                                        action.copy(
                                            functions = action.functions - TouchFunction.NO_FUNCTION
                                        )
                                      } else {
                                        action
                                      }
                                    }
                            )
                          }
                  )
                }
        )

    val result = target(left = SideConfig(playback, setOf(GestureKind.TAP)), capability = limited)

    assertEquals(AssignablePreset.NO_FUNCTION, result.left)
  }

  @Test
  fun `ending the hand-over writes the saved Custom entry back`() {
    val original = Xm6Touch.originalExt().entry(AssignablePreset.CUSTOM1)!!

    val result =
        target(
            left = SideConfig(quickAccess, setOf(GestureKind.TAP)),
            enabled = false,
            saved = mapOf(AssignablePreset.CUSTOM1 to original),
        )

    assertEquals(quickAccess, result.left)
    assertEquals(
        listOf(
            change(AssignablePreset.CUSTOM1, TouchAction.SINGLE_TAP, TouchFunction.NC_ASM),
            change(AssignablePreset.CUSTOM1, TouchAction.DOUBLE_TAP, TouchFunction.VOLUME_UP),
            change(AssignablePreset.CUSTOM1, TouchAction.TRIPLE_TAP, TouchFunction.VOLUME_DOWN),
            change(
                AssignablePreset.CUSTOM1,
                TouchAction.LONG_PRESS_DURING_ACTIVATE,
                TouchFunction.QUICK_ATTENTION,
            ),
        ),
        result.extChanges,
    )
    assertEquals(setOf(AssignablePreset.CUSTOM1), result.restoredPresets)
  }

  @Test
  fun `a side that no longer customises anything gets its Custom entry back`() {
    val original = Xm6Touch.originalExt().entry(AssignablePreset.CUSTOM1)!!

    val result =
        target(
            left = SideConfig(playback, emptySet()),
            saved = mapOf(AssignablePreset.CUSTOM1 to original),
        )

    assertEquals(playback, result.left)
    assertEquals(setOf(AssignablePreset.CUSTOM1), result.restoredPresets)
  }

  @Test
  fun `a saved original is kept while the side still uses its Custom preset`() {
    val original = Xm6Touch.originalExt().entry(AssignablePreset.CUSTOM1)!!

    val result =
        target(
            left = SideConfig(playback, setOf(GestureKind.TAP)),
            saved = mapOf(AssignablePreset.CUSTOM1 to original),
        )

    assertEquals(AssignablePreset.CUSTOM1, result.left)
    assertTrue(result.restoredPresets.isEmpty())
  }

  @Test
  fun `no saved original means nothing to restore`() {
    val result = target(left = SideConfig(quickAccess, emptySet()), enabled = false)

    assertTrue(result.extChanges.isEmpty())
    assertTrue(result.restoredPresets.isEmpty())
  }

  @Test
  fun `keepsNativeOnHandOver says which default gestures the earbuds keep running`() {
    val left = EarbudSide.LEFT
    assertTrue(keepsNativeOnHandOver(left, playback, GestureKind.TAP, capability))
    assertTrue(keepsNativeOnHandOver(left, playback, GestureKind.TRIPLE_TAP, capability))
    assertFalse(keepsNativeOnHandOver(left, playback, GestureKind.HOLD, capability))
    assertTrue(keepsNativeOnHandOver(left, quickAccess, GestureKind.HOLD, capability))
    assertFalse(keepsNativeOnHandOver(left, quickAccess, GestureKind.DOUBLE_TAP, capability))
    assertTrue(
        keepsNativeOnHandOver(left, AssignablePreset.CUSTOM1, GestureKind.DOUBLE_TAP, capability)
    )
    assertFalse(keepsNativeOnHandOver(left, playback, GestureKind.TAP, capability = null))
  }
}
