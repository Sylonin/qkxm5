package red.piper.wfanc.bluetooth

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.util.Log
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import red.piper.wfanc.DebugLog

/** The Sony SPP service UUID the WF-1000XM5 advertises for its companion-app control channel. */
private val SONY_HEADPHONES_SERVICE_UUID: UUID =
    UUID.fromString("956c7b26-d49a-4ba8-b03f-b17d393cb6e2")

private const val TAG = "EarbudsRepository"
private const val IDLE_DISCONNECT_DELAY_MS = 20_000L
private const val HANDSHAKE_TIMEOUT_MS = 8_000L

/**
 * How long to hold off retrying a connection after it fails. Without this, every time the user
 * merely *views* Quick Settings (or an activity comes to the foreground) while the earbuds are
 * off/out of range, [ensureConnected] would spend several seconds paging the peer over the radio
 * before giving up — and the QS panel can be opened dozens of times a day, all for a doomed
 * attempt. Passive refreshes ([refreshAll]/[refreshAncStatus]/[refreshBatteryStatus]) back off
 * during the cooldown instead of retrying; an explicit tap ([setAncMode]) always retries
 * immediately since that's a deliberate, infrequent user action rather than an ambient one.
 */
private const val CONNECT_FAILURE_COOLDOWN_MS = 15_000L

sealed interface ConnectionState {
  data object Disconnected : ConnectionState

  data object Connecting : ConnectionState

  data object Connected : ConnectionState

  data class Failed(val reason: String) : ConnectionState
}

data class EarbudsBatteryState(
    val left: Int? = null,
    val right: Int? = null,
    val case: Int? = null,
) {
  /**
   * The only earbud connected, or null if both are, neither is, or levels are unknown. An earbud in
   * its case (disconnected) reports 0% in the `0x23`/`0x25` headphone battery record; confirmed
   * live.
   */
  fun aloneSide(): EarbudSide? =
      when {
        left == null || right == null -> null
        left > 0 && right == 0 -> EarbudSide.LEFT
        right > 0 && left == 0 -> EarbudSide.RIGHT
        else -> null
      }
}

/**
 * Application-scoped gateway to a paired WF-1000XM5. Callers [acquire] a lease while they need a
 * live connection (the quick settings tile while listening, a UI screen while visible) and
 * [release] it afterwards; the Bluetooth socket is torn down after a short idle grace period once
 * nothing holds a lease, and is (re)established lazily the next time a command is sent.
 */
class EarbudsRepository(private val appContext: Context) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val connectionMutex = Mutex()
  private val leaseLock = Any()

  private var connection: EarbudsConnection? = null
  private var idleDisconnectJob: Job? = null
  private var leaseCount = 0

  @Volatile private var lastConnectFailureAtMs = 0L

  private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
  val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

  private val _ancMode = MutableStateFlow<AncMode?>(null)
  val ancMode: StateFlow<AncMode?> = _ancMode.asStateFlow()

  private val _battery = MutableStateFlow(EarbudsBatteryState())
  val battery: StateFlow<EarbudsBatteryState> = _battery.asStateFlow()

  private val _tapEvents = MutableSharedFlow<TapGesture>(extraBufferCapacity = 16)
  /** Physical touch-sensor gestures as they're detected; see [Payload.TapTriggered]. */
  val tapEvents: SharedFlow<TapGesture> = _tapEvents.asSharedFlow()

  private val _leftPreset = MutableStateFlow<AssignablePreset?>(null)
  val leftPreset: StateFlow<AssignablePreset?> = _leftPreset.asStateFlow()

  private val _rightPreset = MutableStateFlow<AssignablePreset?>(null)
  val rightPreset: StateFlow<AssignablePreset?> = _rightPreset.asStateFlow()

  private val _batteryReports = MutableSharedFlow<EarbudsBatteryState>(extraBufferCapacity = 4)
  /**
   * Every headphone battery record as it arrives, even one repeating the cached levels; [battery]
   * alone can't tell a fresh reading from a stale one kept across a disconnect.
   */
  val batteryReports: SharedFlow<EarbudsBatteryState> = _batteryReports.asSharedFlow()

  /** Registers interest in a live connection, cancelling any pending idle disconnect. */
  fun acquire() {
    synchronized(leaseLock) {
      leaseCount++
      idleDisconnectJob?.cancel()
      idleDisconnectJob = null
    }
  }

  /** Releases interest; the connection closes after [IDLE_DISCONNECT_DELAY_MS] with no leases. */
  fun release() {
    synchronized(leaseLock) {
      leaseCount = (leaseCount - 1).coerceAtLeast(0)
      if (leaseCount == 0) {
        idleDisconnectJob = scope.launch {
          delay(IDLE_DISCONNECT_DELAY_MS)
          connectionMutex.withLock {
            connection?.close()
            connection = null
            _connectionState.value = ConnectionState.Disconnected
          }
        }
      }
    }
  }

  /**
   * Acquires a lease and kicks off a background refresh so a newly visible screen or tile doesn't
   * show stale cached state; used by every [acquire] call site instead of duplicating the
   * launch-and-swallow-failure boilerplate at each one.
   */
  fun acquireAndRefresh(callerScope: CoroutineScope) {
    acquire()
    callerScope.launch { runCatching { refreshAll() } }
  }

  /**
   * Sets the ANC mode; always attempts a connection even during the failure cooldown, since this
   * only runs off an explicit tap rather than an ambient/repeated trigger.
   */
  suspend fun setAncMode(mode: AncMode) =
      withContext(Dispatchers.IO) {
        val conn = ensureConnected(force = true)
        conn.send(Command.SetAnc(mode = mode))
        _ancMode.value = mode // optimistic; reconciled once the status confirmation below arrives
        runCatching { conn.send(Command.GetAncStatus) }
            .onFailure { Log.w(TAG, "failed to confirm ANC status after set", it) }
      }

  suspend fun refreshAncStatus() =
      withContext(Dispatchers.IO) {
        val conn = ensureConnected()
        conn.send(Command.GetAncStatus)
      }

  suspend fun refreshBatteryStatus() =
      withContext(Dispatchers.IO) {
        val conn = ensureConnected()
        conn.send(Command.GetBatteryStatus(BatteryType.HEADPHONES))
        conn.send(Command.GetBatteryStatus(BatteryType.CASE))
      }

  /**
   * Refreshes both ANC mode and battery levels in one round-trip; used whenever a screen or the
   * quick settings tile becomes visible, so displayed state doesn't lag a stale cache.
   */
  suspend fun refreshAll() =
      withContext(Dispatchers.IO) {
        val conn = ensureConnected()
        conn.send(Command.GetAncStatus)
        conn.send(Command.GetBatteryStatus(BatteryType.HEADPHONES))
        conn.send(Command.GetBatteryStatus(BatteryType.CASE))
      }

  /** Opens the connection now, ignoring the failure cooldown; for a known-fresh Bluetooth link. */
  suspend fun connect() {
    withContext(Dispatchers.IO) { ensureConnected(force = true) }
  }

  /**
   * Reads the combined left/right preset record, sending [Command.GetAssignablePresets] and waiting
   * for the matching [Payload.AssignablePresetsStatus] on [EarbudsConnection.payloads].
   * [onSubscription] sends the request only once a collector is attached, so the response can't
   * arrive and be dropped before we start listening for it.
   */
  private suspend fun awaitAssignablePresetsStatus(
      conn: EarbudsConnection
  ): Payload.AssignablePresetsStatus =
      withTimeout(HANDSHAKE_TIMEOUT_MS) {
        conn.payloads
            .onSubscription { conn.send(Command.GetAssignablePresets) }
            .filterIsInstance<Payload.AssignablePresetsStatus>()
            .first()
      }

  /**
   * Writes both sides' touch-sensor presets. Both sides share one wire record
   * ([Command.SetAssignablePresets]), so callers must pass both intended values; the only caller,
   * `syncEarbudPresets`, reads the live record first via [refreshAssignablePresets].
   */
  suspend fun setAssignablePresets(left: AssignablePreset, right: AssignablePreset) =
      withContext(Dispatchers.IO) {
        val conn = ensureConnected(force = true)
        conn.send(Command.SetAssignablePresets(left, right))
        _leftPreset.value = left
        _rightPreset.value = right
      }

  suspend fun refreshAssignablePresets(force: Boolean = false) =
      withContext(Dispatchers.IO) {
        val conn = ensureConnected(force)
        val status = awaitAssignablePresetsStatus(conn)
        _leftPreset.value = status.left
        _rightPreset.value = status.right
      }

  @Suppress("MissingPermission") // gated on hasBluetoothConnectPermission() below
  private suspend fun ensureConnected(force: Boolean = false): EarbudsConnection =
      connectionMutex.withLock {
        val existing = connection
        if (existing != null && !existing.closed.isCompleted) {
          return@withLock existing
        }

        if (!force) {
          val sinceFailure = System.currentTimeMillis() - lastConnectFailureAtMs
          if (lastConnectFailureAtMs != 0L && sinceFailure < CONNECT_FAILURE_COOLDOWN_MS) {
            throw IOException("recent connection attempt failed; backing off")
          }
        }

        if (!appContext.hasBluetoothConnectPermission()) {
          _connectionState.value = ConnectionState.Failed("Bluetooth permission not granted")
          throw IOException("BLUETOOTH_CONNECT permission not granted")
        }

        _connectionState.value = ConnectionState.Connecting
        val device =
            findPairedEarbuds()
                ?: run {
                  val reason = "WF-1000XM5 isn't paired in Bluetooth settings"
                  _connectionState.value = ConnectionState.Failed(reason)
                  lastConnectFailureAtMs = System.currentTimeMillis()
                  throw IOException(reason)
                }

        val newConnection =
            try {
              val socket =
                  withContext(Dispatchers.IO) {
                    device.createRfcommSocketToServiceRecord(SONY_HEADPHONES_SERVICE_UUID).also {
                      it.connect()
                    }
                  }
              EarbudsConnection(socket)
            } catch (e: IOException) {
              _connectionState.value =
                  ConnectionState.Failed(e.message ?: "couldn't open Bluetooth socket")
              lastConnectFailureAtMs = System.currentTimeMillis()
              throw e
            }

        val payloadsJob = scope.launch { collectPayloads(newConnection) }
        watchForDisconnect(newConnection, payloadsJob)

        try {
          withTimeout(HANDSHAKE_TIMEOUT_MS) {
            newConnection.send(Command.Init)
            newConnection.send(Command.EnableTapTelemetry)
          }
        } catch (e: Exception) {
          newConnection.close()
          _connectionState.value = ConnectionState.Failed(e.message ?: "handshake failed")
          lastConnectFailureAtMs = System.currentTimeMillis()
          throw e
        }

        connection = newConnection
        lastConnectFailureAtMs = 0L
        _connectionState.value = ConnectionState.Connected
        newConnection
      }

  private fun watchForDisconnect(target: EarbudsConnection, payloadsJob: Job) {
    scope.launch {
      val cause = target.closed.await()
      payloadsJob.cancel() // the SharedFlow this collects never completes on its own; without
      // this every reconnect leaks a coroutine parked on a dead connection forever.
      connectionMutex.withLock {
        if (connection === target) {
          connection = null
          _connectionState.value =
              if (cause == null) {
                ConnectionState.Disconnected
              } else {
                // An error mid-session (vs. our own clean idle-timeout close) suggests the
                // peer may be unreachable; back off the next passive reconnect attempt too.
                lastConnectFailureAtMs = System.currentTimeMillis()
                ConnectionState.Failed(cause.message ?: "connection lost")
              }
        }
      }
    }
  }

  private suspend fun collectPayloads(conn: EarbudsConnection) {
    conn.payloads.collect { payload ->
      DebugLog.d(TAG) { "payload received: $payload" }
      when (payload) {
        is Payload.AncStatus -> _ancMode.value = payload.mode
        is Payload.BatteryLevel -> updateBattery(payload.info)
        is Payload.TapTriggered -> _tapEvents.emit(payload.gesture)
        is Payload.AssignablePresetsStatus -> {
          _leftPreset.value = payload.left
          _rightPreset.value = payload.right
        }
        Payload.InitReply -> Unit
      }
    }
  }

  private fun updateBattery(info: EarbudsBattery) {
    _battery.value =
        when (info) {
          is EarbudsBattery.Case -> _battery.value.copy(case = info.percent)
          is EarbudsBattery.Buds -> _battery.value.copy(left = info.left, right = info.right)
        }
    if (info is EarbudsBattery.Buds) _batteryReports.tryEmit(_battery.value)
  }

  @Suppress("MissingPermission") // gated on hasBluetoothConnectPermission() by the only caller
  private fun findPairedEarbuds(): BluetoothDevice? {
    val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter ?: return null
    if (!adapter.isEnabled) return null
    return adapter.bondedDevices?.firstOrNull { it.name?.contains("WF-1000XM5") == true }
  }
}
