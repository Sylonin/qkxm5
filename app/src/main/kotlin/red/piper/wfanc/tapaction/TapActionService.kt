package red.piper.wfanc.tapaction

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import red.piper.wfanc.DebugLog
import red.piper.wfanc.R
import red.piper.wfanc.WfancApp
import red.piper.wfanc.bluetooth.AncMode
import red.piper.wfanc.bluetooth.ConnectionState
import red.piper.wfanc.bluetooth.EarbudsBatteryState
import red.piper.wfanc.bluetooth.EarbudsRepository
import red.piper.wfanc.bluetooth.TapGesture
import red.piper.wfanc.bluetooth.isSupportedEarbuds
import red.piper.wfanc.ui.MainActivity

private const val TAG = "TapActionService"
private const val NOTIFICATION_CHANNEL_ID = "tap_actions"
private const val NOTIFICATION_ID = 2 // distinct from any tile-related notification ids
private const val CONNECT_ALERT_CHANNEL_ID = "connect_battery"
private const val CONNECT_ALERT_ID = 3
private const val CONNECT_ALERT_TIMEOUT_MS = 6_000L
private const val BATTERY_REPORT_WAIT_MS = 5_000L

/** Link flaps (walking out of range) shouldn't re-alert; one alert per this window. */
private const val CONNECT_ALERT_MIN_INTERVAL_MS = 5 * 60_000L

/**
 * Delays before each control-channel attempt after the earbuds' Bluetooth link comes up. The SPP
 * service isn't always accepting yet the instant ACL connects; the list is bounded so an earbud
 * that never offers it costs three attempts, not a retry loop.
 */
private val RECONNECT_DELAYS_MS = longArrayOf(2_000L, 5_000L, 10_000L)

/**
 * Foreground service that holds a permanent lease on [EarbudsRepository] -- keeping its Bluetooth
 * connection, and therefore [EarbudsRepository.tapEvents], alive independent of any visible
 * activity or quick-settings tile -- and performs the [TapAction] that [TapActionStore] has
 * configured for each physical gesture as it's detected. A side with any customized gesture is
 * silenced on the earbuds, so this service also emulates that side's remaining earbud-default
 * gestures, and it resyncs the presets ([syncEarbudPresets]) on every (re)connect. It also switches
 * a side to its [TapProfile.ALONE] profile while that side is the only earbud connected.
 *
 * Its ongoing notification shows both earbuds' battery levels, and, if
 * [TapActionStore.connectBatteryAlert] is on, a short heads-up notification shows them each time
 * the earbuds connect. Nothing polls: the earbuds' Bluetooth link coming up
 * ([BluetoothDevice.ACTION_ACL_CONNECTED]) triggers the reconnect, and battery changes arrive as
 * earbud-pushed notify frames. Started from the "Custom tap actions" switch in
 * [red.piper.wfanc.ui.TapActionsActivity], and again at boot and after an app update by
 * [TapActionBootReceiver] if that switch is on.
 */
class TapActionService : Service() {
  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private var collectJob: Job? = null
  private var syncJob: Job? = null

  private val repository: EarbudsRepository
    get() = (application as WfancApp).earbudsRepository

  private val store: TapActionStore by lazy { TapActionStore(applicationContext) }

  override fun onBind(intent: Intent?): IBinder? = null

  private var reconnectJob: Job? = null
  private var lastConnectAlertAt = 0L
  private var aclReceiverRegistered = false

  /** Reconnects the control channel when the earbuds' Bluetooth link comes back. */
  private val aclReceiver =
      object : BroadcastReceiver() {
        @Suppress("MissingPermission") // BLUETOOTH_CONNECT is required to receive this broadcast
        override fun onReceive(context: Context, intent: Intent) {
          val device =
              IntentCompat.getParcelableExtra(
                  intent,
                  BluetoothDevice.EXTRA_DEVICE,
                  BluetoothDevice::class.java,
              )
          if (device?.isSupportedEarbuds() != true) return
          reconnectJob?.cancel()
          reconnectJob = serviceScope.launch { reconnectAfterLinkUp() }
        }
      }

  override fun onCreate() {
    super.onCreate()
    createNotificationChannels()
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    startForeground(
        NOTIFICATION_ID,
        buildOngoingNotification(repository.connectionState.value, repository.battery.value),
        ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
    )
    if (collectJob == null) {
      repository.acquire()
      aclReceiverRegistered =
          runCatching {
                ContextCompat.registerReceiver(
                    this,
                    aclReceiver,
                    IntentFilter(BluetoothDevice.ACTION_ACL_CONNECTED),
                    ContextCompat.RECEIVER_NOT_EXPORTED,
                )
              }
              .onFailure { Log.w(TAG, "can't watch for earbud connections", it) }
              .isSuccess
      collectJob = serviceScope.launch {
        repository.tapEvents.collect { gesture ->
          DebugLog.d(TAG) { "gesture received: $gesture" }
          onGesture(gesture)
        }
      }
      syncJob = serviceScope.launch {
        launch { syncQuietly() } // opens the connection if none is open yet
        launch {
          // distinctUntilChanged: rebuild only when the shown text would change.
          combine(repository.connectionState, repository.battery) { state, battery ->
                (state == ConnectionState.Connected) to battery
              }
              .distinctUntilChanged()
              .collect { (connected, battery) -> updateOngoingNotification(connected, battery) }
        }
        launch {
          repository.connectionState
              .filter { it == ConnectionState.Connected }
              .collect { showConnectAlert() }
        }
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
    reconnectJob?.cancel()
    if (aclReceiverRegistered) unregisterReceiver(aclReceiver)
    getSystemService(NotificationManager::class.java).cancel(CONNECT_ALERT_ID)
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

  private suspend fun reconnectAfterLinkUp() {
    for (wait in RECONNECT_DELAYS_MS) {
      delay(wait)
      if (repository.connectionState.value == ConnectionState.Connected) return
      runCatching { repository.connect() }
          .onSuccess {
            return
          }
          .onFailure { DebugLog.d(TAG) { "reconnect after link up failed: $it" } }
    }
  }

  /**
   * Posts the connect alert once a fresh battery reading arrives. It skips the alert if the earbuds
   * don't report within [BATTERY_REPORT_WAIT_MS], since cached levels may be hours old.
   */
  private suspend fun showConnectAlert() {
    if (!store.connectBatteryAlert) return
    val now = SystemClock.elapsedRealtime()
    if (lastConnectAlertAt != 0L && now - lastConnectAlertAt < CONNECT_ALERT_MIN_INTERVAL_MS) return
    val battery =
        withTimeoutOrNull(BATTERY_REPORT_WAIT_MS) {
          repository.batteryReports
              .onSubscription {
                runCatching { repository.refreshBatteryStatus() }
                    .onFailure { Log.w(TAG, "failed to read battery for connect alert", it) }
              }
              .first()
        } ?: return
    val text = formatBattery(this, battery) ?: return
    val notifications = NotificationManagerCompat.from(this)
    if (!notifications.areNotificationsEnabled()) return
    lastConnectAlertAt = now
    val notification =
        NotificationCompat.Builder(this, CONNECT_ALERT_CHANNEL_ID)
            .setContentTitle(getString(R.string.connect_alert_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_tile_noise_cancelling)
            .setContentIntent(openAppIntent())
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setTimeoutAfter(CONNECT_ALERT_TIMEOUT_MS)
            .apply {
              // A Live Update (status-bar chip) must be ongoing; the timeout still removes it.
              if (store.connectBatteryChip) {
                setOngoing(true)
                setRequestPromotedOngoing(true)
                compactBattery(battery)?.let { setShortCriticalText(it) }
              }
            }
            .build()
    @Suppress("MissingPermission") // areNotificationsEnabled() above covers POST_NOTIFICATIONS
    notifications.notify(CONNECT_ALERT_ID, notification)
  }

  private fun createNotificationChannels() {
    val ongoing =
        NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.tap_action_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
    // High importance for a heads-up peek, but silent: it's a glance, not an alarm.
    val connectAlert =
        NotificationChannel(
                CONNECT_ALERT_CHANNEL_ID,
                getString(R.string.connect_alert_channel),
                NotificationManager.IMPORTANCE_HIGH,
            )
            .apply {
              setSound(null, null)
              enableVibration(false)
            }
    getSystemService(NotificationManager::class.java)
        .createNotificationChannels(listOf(ongoing, connectAlert))
  }

  private fun openAppIntent(): PendingIntent =
      PendingIntent.getActivity(
          this,
          0,
          Intent(this, MainActivity::class.java),
          PendingIntent.FLAG_IMMUTABLE,
      )

  private fun buildOngoingNotification(
      state: ConnectionState,
      battery: EarbudsBatteryState,
  ): Notification =
      NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
          .setContentTitle(getString(R.string.tap_action_notification_title))
          .setContentText(
              if (state == ConnectionState.Connected) formatBattery(this, battery)
              else getString(R.string.tap_action_notification_disconnected)
          )
          .setSmallIcon(R.drawable.ic_tile_noise_cancelling)
          .setContentIntent(openAppIntent())
          .setOngoing(true)
          .setOnlyAlertOnce(true)
          .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
          .build()

  private fun updateOngoingNotification(connected: Boolean, battery: EarbudsBatteryState) {
    val notifications = NotificationManagerCompat.from(this)
    if (!notifications.areNotificationsEnabled()) return
    val state = if (connected) ConnectionState.Connected else ConnectionState.Disconnected
    @Suppress("MissingPermission") // areNotificationsEnabled() above covers POST_NOTIFICATIONS
    notifications.notify(NOTIFICATION_ID, buildOngoingNotification(state, battery))
  }
}

/**
 * "L 80% · R in case · Case 60%", or null if no level is known. A bud in its case reports 0% (see
 * [EarbudsBatteryState.aloneSide]), so 0 means "in case", not "empty".
 */
internal fun formatBattery(context: Context, battery: EarbudsBatteryState): String? {
  fun bud(percent: Int) =
      if (percent == 0) context.getString(R.string.battery_in_case)
      else context.getString(R.string.battery_percent, percent)
  return listOfNotNull(
          battery.left?.let { context.getString(R.string.battery_side_left, bud(it)) },
          battery.right?.let { context.getString(R.string.battery_side_right, bud(it)) },
          battery.case?.let {
            context.getString(
                R.string.battery_side_case,
                context.getString(R.string.battery_percent, it),
            )
          },
      )
      .joinToString(" · ")
      .ifEmpty { null }
}

/**
 * "L80 R75" for the status-bar chip, which truncates past a few characters; buds in case omitted.
 */
internal fun compactBattery(battery: EarbudsBatteryState): String? =
    listOfNotNull(
            battery.left?.takeIf { it > 0 }?.let { "L$it" },
            battery.right?.takeIf { it > 0 }?.let { "R$it" },
        )
        .joinToString(" ")
        .ifEmpty { null }
