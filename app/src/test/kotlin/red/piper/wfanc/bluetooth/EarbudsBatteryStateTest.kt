package red.piper.wfanc.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EarbudsBatteryStateTest {

  @Test
  fun `a side is alone when it reports a level and the other reports 0`() {
    assertEquals(EarbudSide.LEFT, EarbudsBatteryState(left = 80, right = 0).aloneSide())
    assertEquals(EarbudSide.RIGHT, EarbudsBatteryState(left = 0, right = 80).aloneSide())
  }

  @Test
  fun `no side is alone when both or neither report a level`() {
    assertNull(EarbudsBatteryState(left = 80, right = 80).aloneSide())
    assertNull(EarbudsBatteryState(left = 0, right = 0).aloneSide())
  }

  @Test
  fun `no side is alone while either level is unknown`() {
    assertNull(EarbudsBatteryState().aloneSide())
    assertNull(EarbudsBatteryState(left = 80, right = null).aloneSide())
  }
}
