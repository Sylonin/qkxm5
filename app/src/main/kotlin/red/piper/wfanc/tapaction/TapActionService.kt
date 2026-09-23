package red.piper.wfanc.tapaction

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.IBinder
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import red.piper.wfanc.DebugLog
import red.piper.wfanc.R
import red.piper.wfanc.WfancApp
import red.piper.wfanc.bluetooth.AncMode
import red.piper.wfanc.bluetooth.ConnectionState
import red.piper.wfanc.bluetooth.EarbudsRepository
import red.piper.wfanc.bluetooth.TapGesture
import red.piper.wfanc.ui.MainActivity

private const val TAG = "TapActionService"
private const val NOTIFICATION_CHANNEL_ID = "tap_actions"
private const val NOTIFICATION_ID = 2 // distinct from any tile-related notification ids

/**
 * Foreground service that holds a permanent lease on [EarbudsRepository] -- keeping its Bluetooth
 * connection, and therefore [EarbudsRepository.tapEvents], alive independent of any visible
 * activity or quick-settings tile -- and performs the [TapAction] that [TapActionStore] has
 * configured for each physical gesture as it's detected. A side with any customized gesture is
 * silenced on the earbuds, so this service also emulates that side's remaining earbud-default
 * gestures, and it resyncs the presets ([syncEarbudPresets]) on every (re)connect. It also switches
 * a side to its [TapProfile.ALONE] profile while that side is the only earbud connected. Started/
 * stopped from the "Custom tap actions" switch in [red.piper.wfanc.ui.TapActionsActivity]; not
 * started automatically at boot, since setting it up always requires visiting that screen first
 * anyway.
 */
class TapActionService : Service() {
  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var collectJob: Job? = null
  private var syncJob: Job? = null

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
        repository.tapEvents.collect { gesture ->
          DebugLog.d(TAG) { "gesture received: $gesture" }
          onGesture(gesture)
        }
      }
      syncJob = serviceScope.launch {
        launch { syncQuietly() } // opens the connection if none is open yet
        launch {
          repository.battery
              .map { it.aloneSide() }
              .distinctUntilChanged()
              .drop(1) // the initial sync above covers the current state
              .collect { syncQuietly() }
        }
        repository.connectionState
            .drop(1)
            .filter { it == ConnectionState.Connected }
            .collect { syncQuietly() }
      }
    }
    return START_STICKY
  }

  override fun onDestroy() {
    collectJob?.cancel()
    collectJob = null
    syncJob?.cancel()
    syncJob = null
    repository.release()
    serviceScope.cancel()
    super.onDestroy()
  }

  private suspend fun syncQuietly() {
    runCatching {
          // The reply arrives asynchronously; the aloneSide collector resyncs if it changes.
          repository.refreshBatteryStatus()
          syncEarbudPresets(repository, store, force = false)
        }
        .onFailure { Log.w(TAG, "failed to sync earbud touch presets", it) }
  }

  private fun onGesture(gesture: TapGesture) {
    val profile = store.activeProfile(gesture.side, repository.battery.value.aloneSide())
    val action =
        when (val configured = store.actionFor(gesture, profile)) {
          // An uncustomized side still runs its preset on the earbuds, which already reacted.
          TapAction.Default ->
              if (!store.isSideCustomized(gesture.side, profile)) return
              else
                  nativeReaction(store.basePreset(gesture.side, profile), gesture).emulation
                      ?: return
          else -> configured
        }
    DebugLog.d(TAG) { "gesture $gesture ($profile) -> action $action" }
    perform(action)
  }

  private fun perform(action: TapAction) {
    when (action) {
      TapAction.Default,
      TapAction.DoNothing -> Unit
      TapAction.PlayPause -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
      TapAction.NextTrack -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
      TapAction.PreviousTrack -> sendMediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
      TapAction.VolumeUp -> adjustVolume(AudioManager.ADJUST_RAISE)
      TapAction.VolumeDown -> adjustVolume(AudioManager.ADJUST_LOWER)
      TapAction.SwitchNoiseControl ->
          serviceScope.launch {
            val next =
                if (repository.ancMode.value == AncMode.NOISE_CANCELLING) AncMode.AMBIENT_SOUND
                else AncMode.NOISE_CANCELLING
            runCatching { repository.setAncMode(next) }
                .onFailure { Log.w(TAG, "failed to switch noise control", it) }
          }
      TapAction.VoiceAssistant -> startActivitySafely(Intent(Intent.ACTION_VOICE_COMMAND))
      is TapAction.LaunchApp -> {
        val launchIntent =
            packageManager.getLaunchIntentForPackage(action.packageName)
                ?: run {
                  Log.w(TAG, "configured package ${action.packageName} is no longer launchable")
                  return
                }
        startActivitySafely(launchIntent)
      }
    }
  }

  private fun sendMediaKey(code: Int) {
    val audioManager = getSystemService(AudioManager::class.java)
    audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
    audioManager.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
  }

  private fun adjustVolume(direction: Int) {
    getSystemService(AudioManager::class.java)
        .adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, AudioManager.FLAG_SHOW_UI)
  }

  private fun startActivitySafely(intent: Intent) {
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    try {
      startActivity(intent)
    } catch (e: ActivityNotFoundException) {
      Log.w(TAG, "no activity for $intent", e)
    }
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
