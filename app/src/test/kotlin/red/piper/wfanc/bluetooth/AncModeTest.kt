package red.piper.wfanc.bluetooth

import org.junit.Assert.assertEquals
import org.junit.Test

class AncModeTest {
    @Test
    fun `cycles Off to Noise Cancelling to Ambient Sound and back to Off`() {
        assertEquals(AncMode.NOISE_CANCELLING, AncMode.OFF.next())
        assertEquals(AncMode.AMBIENT_SOUND, AncMode.NOISE_CANCELLING.next())
        assertEquals(AncMode.OFF, AncMode.AMBIENT_SOUND.next())
    }
}
