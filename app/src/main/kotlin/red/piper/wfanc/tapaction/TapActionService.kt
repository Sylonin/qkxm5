package red.piper.wfanc.tapaction

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import red.piper.wfanc.R
import red.piper.wfanc.WfancApp
import red.piper.wfanc.bluetooth.EarbudsRepository
import red.piper.wfanc.bluetooth.TapGesture
import red.piper.wfanc.ui.MainActivity

private const val TAG = "TapActionService"
private const val NOTIFICATION_CHANNEL_ID = "tap_actions"
private const val NOTIFICATION_ID = 2 // distinct from any tile-related notification ids

/**
 * Foreground service that holds a permanent lease on [EarbudsRepository] -- keeping its Bluetooth
 * connection, and therefore [EarbudsRepository.tapEvents], alive independent of any visible
 * activity or quick-settings tile -- and launches whichever app [TapActionStore] has configured for
 * each physical gesture as it's detected. Started/stopped from the "Custom tap actions" switch in
 * [red.piper.wfanc.ui.TapActionsActivity]; not started automatically at boot, since setting it up
 * always requires visiting that screen first anyway.
 */
class TapActionService : Service() {
  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var collectJob: Job? = null

  private val repository: EarbudsRepository
    get() = (application as WfancApp).earbudsRepository

  private val store: TapActionStore by lazy { TapActionStore(applicationContext) }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    createNotificationChannel()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    startForegroundNotification()
    if (collectJob == null) {
      repository.acquire()
      collectJob = serviceScope.launch {
        repository.tapEvents.collect { gesture -> onGesture(gesture) }
      }
    }
    return START_STICKY
  }

  override fun onDestroy() {
    collectJob?.cancel()
    collectJob = null
    repository.release()
    serviceScope.cancel()
    super.onDestroy()
  }

  private fun onGesture(gesture: TapGesture) {
    val packageName = store.packageFor(gesture) ?: return
    val launchIntent =
        packageManager.getLaunchIntentForPackage(packageName)
            ?: run {
              Log.w(TAG, "configured package $packageName for $gesture is no longer launchable")
              return
            }
    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    startActivity(launchIntent)
  }

  private fun createNotificationChannel() {
    val channel =
        NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.tap_action_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
    getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
  }

  private fun startForegroundNotification() {
    val openApp =
        PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
    val notification =
        NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(getString(R.string.tap_action_notification_title))
            .setContentText(getString(R.string.tap_action_notification_text))
            .setSmallIcon(R.drawable.ic_tile_noise_cancelling)
            .setContentIntent(openApp)
            .setOngoing(true)
            .build()
    // minSdk 31 is already >= the API 29 threshold where the typed startForeground overload
    // exists, and API 34+ requires a foregroundServiceType to be specified either way.
    startForeground(
        NOTIFICATION_ID,
        notification,
        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
    )
  }
}
