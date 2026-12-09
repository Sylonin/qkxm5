package red.piper.wfanc.bluetooth

import android.Manifest
import android.bluetooth.BluetoothDevice
import androidx.annotation.RequiresPermission

/**
 * Bluetooth names of the models this app controls. They share the Sony SPP control channel and
 * every record this app uses except the NC/ASM one, which [NcAsmType] picks per connection.
 */
internal val SUPPORTED_MODEL_NAMES = listOf("WF-1000XM5", "WF-1000XM6")

/**
 * Whether a bonded device is a supported model's Classic (BR/EDR) identity, the only one that has
 * the RFCOMM control channel. These models also advertise an LE Audio identity named `LE_<model>`
 * (Sound Connect 13.4.0, `kmp.autoplay.core.devices.KnownDeviceNames`); if Android lists that as
 * its own bonded device, it is LE-only, and a name match alone would pick it too.
 */
internal fun isSupportedEarbuds(name: String?, deviceType: Int): Boolean =
    deviceType != BluetoothDevice.DEVICE_TYPE_LE &&
        name != null &&
        SUPPORTED_MODEL_NAMES.any { name.contains(it) }

@RequiresPermission(Manifest.permission.BLUETOOTH_CONNECT)
internal fun BluetoothDevice.isSupportedEarbuds(): Boolean = isSupportedEarbuds(name, type)
