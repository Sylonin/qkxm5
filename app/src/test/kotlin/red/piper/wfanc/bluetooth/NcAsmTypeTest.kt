package red.piper.wfanc.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NcAsmTypeTest {

  @Test
  fun `picks the record matching the declared NC ASM function`() {
    assertEquals(NcAsmType.DUAL, NcAsmType.fromSupportedFunctions(setOf(0x29, 0x6b, 0xc2.toByte())))
    assertEquals(
        NcAsmType.DUAL_NOISE_ADAPTATION,
        NcAsmType.fromSupportedFunctions(setOf(0x29, 0x6d, 0xc2.toByte())),
    )
  }

  @Test
  fun `falls back to the dual record when no known NC ASM function is declared`() {
    assertEquals(NcAsmType.DUAL, NcAsmType.fromSupportedFunctions(emptySet()))
    assertEquals(NcAsmType.DUAL, NcAsmType.fromSupportedFunctions(setOf(0x6c)))
  }

  @Test
  fun `maps record type bytes and rejects unknown ones`() {
    assertEquals(NcAsmType.DUAL, NcAsmType.fromByte(0x17))
    assertEquals(NcAsmType.DUAL_NOISE_ADAPTATION, NcAsmType.fromByte(0x19))
    assertNull(NcAsmType.fromByte(0x18))
  }
}
