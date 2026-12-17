package red.piper.wfanc.tapaction

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import red.piper.wfanc.bluetooth.AssignablePreset
import red.piper.wfanc.bluetooth.Xm6Touch

class ExtEntryCodecTest {
  private val entry = Xm6Touch.originalExt().entry(AssignablePreset.CUSTOM1)!!

  @Test
  fun `encodes a Custom entry as hex action=function pairs`() {
    assertEquals("00=02,01=23,02=24,22=10", encodeExtEntry(entry))
  }

  @Test
  fun `decode restores what encode stored`() {
    assertEquals(entry, decodeExtEntry(AssignablePreset.CUSTOM1, encodeExtEntry(entry)))
  }

  @Test
  fun `decode rejects damaged or unknown text instead of guessing`() {
    assertNull(decodeExtEntry(AssignablePreset.CUSTOM1, ""))
    assertNull(decodeExtEntry(AssignablePreset.CUSTOM1, "00=02,01"))
    assertNull(decodeExtEntry(AssignablePreset.CUSTOM1, "zz=02"))
    assertNull(decodeExtEntry(AssignablePreset.CUSTOM1, "00=ee")) // not a function
    assertNull(decodeExtEntry(AssignablePreset.CUSTOM1, "05=02")) // not an action
  }
}
