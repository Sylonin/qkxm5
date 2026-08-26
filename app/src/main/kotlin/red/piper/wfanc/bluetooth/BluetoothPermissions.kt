package red.piper.wfanc.bluetooth

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

/**
 * BLUETOOTH_CONNECT is a runtime ("dangerous") permission from API 31 onward, which is this
 * app's minSdk, so it's always required — there's no legacy install-time-only fallback to
 * consider here.
 */
fun Context.hasBluetoothConnectPermission(): Boolean =
    ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) ==
        PackageManager.PERMISSION_GRANTED
