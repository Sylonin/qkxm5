package red.piper.wfanc.tapaction

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import red.piper.wfanc.bluetooth.hasBluetoothConnectPermission

private const val TAG = "TapActionBootReceiver"

/**
 * Restarts [TapActionService] if custom tap actions are on. A reboot, or an app update (which kills
 * the process), would otherwise leave them off until the app is next opened. Both broadcasts are
 * exempt from the background foreground-service start restriction, and `connectedDevice` is not one
 * of the types Android 15 bars from starting at boot.
 */
class TapActionBootReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    if (
        intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_MY_PACKAGE_REPLACED
    ) {
      return
    }
    // A connectedDevice service can't start without BLUETOOTH_CONNECT.
    if (!TapActionStore(context).enabled || !context.hasBluetoothConnectPermission()) return
    runCatching {
          ContextCompat.startForegroundService(
              context,
              Intent(context, TapActionService::class.java),
          )
        }
        .onFailure { Log.w(TAG, "couldn't start tap-action service", it) }
  }
}
