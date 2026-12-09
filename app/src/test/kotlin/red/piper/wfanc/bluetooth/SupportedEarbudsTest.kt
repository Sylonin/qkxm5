package red.piper.wfanc.bluetooth

import android.bluetooth.BluetoothDevice
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SupportedEarbudsTest {

  @Test
  fun `accepts both supported models over Classic or dual-mode links`() {
    assertTrue(isSupportedEarbuds("WF-1000XM5", BluetoothDevice.DEVICE_TYPE_CLASSIC))
    assertTrue(isSupportedEarbuds("WF-1000XM6", BluetoothDevice.DEVICE_TYPE_DUAL))
    assertTrue(isSupportedEarbuds("WF-1000XM6", BluetoothDevice.DEVICE_TYPE_UNKNOWN))
  }

  @Test
  fun `rejects the LE-only LE Audio identity, which has no RFCOMM channel`() {
    assertFalse(isSupportedEarbuds("LE_WF-1000XM6", BluetoothDevice.DEVICE_TYPE_LE))
    assertFalse(isSupportedEarbuds("LE_WF-1000XM5", BluetoothDevice.DEVICE_TYPE_LE))
  }

  @Test
  fun `rejects other models and unnamed devices`() {
    assertFalse(isSupportedEarbuds("WF-1000XM4", BluetoothDevice.DEVICE_TYPE_CLASSIC))
    assertFalse(isSupportedEarbuds("WH-1000XM6", BluetoothDevice.DEVICE_TYPE_CLASSIC))
    assertFalse(isSupportedEarbuds(null, BluetoothDevice.DEVICE_TYPE_CLASSIC))
  }
}
