package red.piper.wfanc.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Test

class AncNotAppliedTest {
  private val bothOut = WearState(left = false, right = false)
  private val oneOut = WearState(left = false, right = true)
  private val bothIn = WearState(left = true, right = true)

  @Test
  fun `no earbud worn explains a refused mode`() {
    assertEquals(
        AncNotAppliedReason.NO_EARBUD_WORN,
        ancNotAppliedReason(bothOut, available = null),
    )
  }

  @Test
  fun `one earbud worn is no reason`() {
    assertEquals(AncNotAppliedReason.UNKNOWN, ancNotAppliedReason(oneOut, available = null))
  }

  @Test
  fun `the earbuds' own unavailable flag is the reason when the wear state does not explain it`() {
    assertEquals(
        AncNotAppliedReason.UNAVAILABLE,
        ancNotAppliedReason(bothIn, available = false),
    )
    assertEquals(
        AncNotAppliedReason.UNAVAILABLE,
        ancNotAppliedReason(WearState.UNKNOWN, available = false),
    )
  }

  @Test
  fun `without any evidence the reason is unknown`() {
    assertEquals(
        AncNotAppliedReason.UNKNOWN,
        ancNotAppliedReason(WearState.UNKNOWN, available = null),
    )
    assertEquals(AncNotAppliedReason.UNKNOWN, ancNotAppliedReason(bothIn, available = true))
  }

  @Test
  fun `a wear state with an unknown side never counts as none worn`() {
    assertEquals(false, WearState(left = false, right = null).noneWorn)
  }
}
