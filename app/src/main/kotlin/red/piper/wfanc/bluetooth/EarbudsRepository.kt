package red.piper.wfanc.bluetooth

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.util.Log
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.resume
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import red.piper.wfanc.DebugLog

/**
 * The Sony SPP service UUID the supported models advertise for the companion-app control channel.
 */
private val SONY_HEADPHONES_SERVICE_UUID: UUID =
    UUID.fromString("956c7b26-d49a-4ba8-b03f-b17d393cb6e2")

private const val TAG = "EarbudsRepository"
private const val IDLE_DISCONNECT_DELAY_MS = 20_000L
private const val HANDSHAKE_TIMEOUT_MS = 8_000L
private const val PROFILE_PROXY_TIMEOUT_MS = 2_000L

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
 * Application-scoped gateway to a paired WF-1000XM5 or WF-1000XM6. Callers [acquire] a lease while
 * they need a live connection (the quick settings tile while listening, a UI screen while visible)
 * and [release] it afterwards; the Bluetooth socket is torn down after a short idle grace period
 * once nothing holds a lease, and is (re)established lazily the next time a command is sent.
 */
class EarbudsRepository(private val appContext: Context) {
  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  private val connectionMutex = Mutex()
  private val leaseLock = Any()

  private var session: Session? = null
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
            session?.connection?.close()
            session = null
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
   * only runs off an explicit tap rather than an ambient/repeated trigger. The earbuds replace the
   * whole NC/ASM record, so the other fields (ambient level, focus on voice, the XM6's Auto Ambient
   * Sound) are resent as last reported, reading them first if nothing has been reported yet.
   */
  suspend fun setAncMode(mode: AncMode) =
      withContext(Dispatchers.IO) {
        val session = ensureConnected(force = true)
        val current =
            session.ncAsmSettings
                ?: session.connection
                    .request<Payload.AncStatus>(Command.GetAncStatus(session.ncAsmType)) {
                      it.type == session.ncAsmType
                    }
                    .settings
        session.connection.send(Command.SetAnc(session.ncAsmType, current.copy(mode = mode)))
        _ancMode.value = mode // optimistic; reconciled once the status confirmation below arrives
        runCatching { session.connection.send(Command.GetAncStatus(session.ncAsmType)) }
            .onFailure { Log.w(TAG, "failed to confirm ANC status after set", it) }
      }

  suspend fun refreshAncStatus() =
      withContext(Dispatchers.IO) {
        val session = ensureConnected()
        session.connection.send(Command.GetAncStatus(session.ncAsmType))
      }

  suspend fun refreshBatteryStatus() =
      withContext(Dispatchers.IO) {
        val conn = ensureConnected().connection
        conn.send(Command.GetBatteryStatus(BatteryType.HEADPHONES))
        conn.send(Command.GetBatteryStatus(BatteryType.CASE))
      }

  /**
   * Refreshes both ANC mode and battery levels in one round-trip; used whenever a screen or the
   * quick settings tile becomes visible, so displayed state doesn't lag a stale cache.
   */
  suspend fun refreshAll() =
      withContext(Dispatchers.IO) {
        val session = ensureConnected()
        val conn = session.connection
        conn.send(Command.GetAncStatus(session.ncAsmType))
        conn.send(Command.GetBatteryStatus(BatteryType.HEADPHONES))
        conn.send(Command.GetBatteryStatus(BatteryType.CASE))
      }

  /** Opens the connection now, ignoring the failure cooldown; for a known-fresh Bluetooth link. */
  suspend fun connect() {
    withContext(Dispatchers.IO) { ensureConnected(force = true) }
  }

  /**
   * Writes both sides' touch-sensor presets. Both sides share one wire record
   * ([Command.SetAssignablePresets]), so callers must pass both intended values; the only caller,
   * `syncEarbudPresets`, reads the live record first via [refreshAssignablePresets].
   */
  suspend fun setAssignablePresets(left: AssignablePreset, right: AssignablePreset) =
      withContext(Dispatchers.IO) {
        ensureConnected(force = true).connection.send(Command.SetAssignablePresets(left, right))
        _leftPreset.value = left
        _rightPreset.value = right
      }

  suspend fun refreshAssignablePresets(force: Boolean = false) =
      withContext(Dispatchers.IO) {
        val status =
            ensureConnected(force)
                .connection
                .request<Payload.AssignablePresetsStatus>(Command.GetAssignablePresets)
        _leftPreset.value = status.left
        _rightPreset.value = status.right
      }

  /**
   * Sends [command] and waits for the first reply of type [T] that [accept] takes. [onSubscription]
   * sends the request only once a collector is attached, so the reply can't arrive and be dropped
   * before we start listening for it.
   */
  private suspend inline fun <reified T : Payload> EarbudsConnection.request(
      command: Command,
      crossinline accept: (T) -> Boolean = { true },
  ): T =
      withTimeout(HANDSHAKE_TIMEOUT_MS) {
        payloads.onSubscription { send(command) }.filterIsInstance<T>().first { accept(it) }
      }

  @Suppress("MissingPermission") // gated on hasBluetoothConnectPermission() below
  private suspend fun ensureConnected(force: Boolean = false): Session = connectionMutex.withLock {
    val existing = session
    if (existing != null && !existing.connection.closed.isCompleted) {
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
              val reason =
                  "No ${SUPPORTED_MODEL_NAMES.joinToString(" or ")} is paired in Bluetooth settings"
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

    val ncAsmType =
        try {
          withTimeout(HANDSHAKE_TIMEOUT_MS) {
            newConnection.send(Command.Init)
            val functions =
                newConnection.request<Payload.SupportedFunctions>(Command.GetSupportFunctions)
            newConnection.send(Command.EnableTapTelemetry)
            NcAsmType.fromSupportedFunctions(functions.functionTypes)
          }
        } catch (e: Exception) {
          newConnection.close()
          _connectionState.value = ConnectionState.Failed(e.message ?: "handshake failed")
          lastConnectFailureAtMs = System.currentTimeMillis()
          throw e
        }
    Log.i(TAG, "connected to ${device.name}, NC/ASM record $ncAsmType")

    val newSession = Session(newConnection, ncAsmType)
    // UNDISPATCHED subscribes before launch returns, so no reply to a caller's next command is
    // lost; frames the earbuds pushed during the handshake aren't needed.
    val payloadsJob =
        scope.launch(start = CoroutineStart.UNDISPATCHED) { collectPayloads(newSession) }
    watchForDisconnect(newSession, payloadsJob)

    session = newSession
    lastConnectFailureAtMs = 0L
    _connectionState.value = ConnectionState.Connected
    newSession
  }

  private fun watchForDisconnect(target: Session, payloadsJob: Job) {
    scope.launch {
      val cause = target.connection.closed.await()
      payloadsJob.cancel() // the SharedFlow this collects never completes on its own; without
      // this every reconnect leaks a coroutine parked on a dead connection forever.
      connectionMutex.withLock {
        if (session === target) {
          session = null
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

  private suspend fun collectPayloads(session: Session) {
    session.connection.payloads.collect { payload ->
      DebugLog.d(TAG) { "payload received: $payload" }
      when (payload) {
        is Payload.AncStatus ->
            if (payload.type == session.ncAsmType) {
              session.ncAsmSettings = payload.settings
              _ancMode.value = payload.settings.mode
            }
        is Payload.BatteryLevel -> updateBattery(payload.info)
        is Payload.TapTriggered -> _tapEvents.emit(payload.gesture)
        is Payload.AssignablePresetsStatus -> {
          _leftPreset.value = payload.left
          _rightPreset.value = payload.right
        }
        is Payload.SupportedFunctions,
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

  /**
   * The bonded supported earbuds to connect to. With more than one bonded (an older pair kept after
   * upgrading), prefers the one with an audio link up, since only a connected pair can answer;
   * asking the wrong one first would cost a paging timeout and a [ConnectionState.Failed].
   */
  @Suppress("MissingPermission") // gated on hasBluetoothConnectPermission() by the only caller
  private suspend fun findPairedEarbuds(): BluetoothDevice? {
    val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter ?: return null
    if (!adapter.isEnabled) return null
    val candidates = adapter.bondedDevices.orEmpty().filter { it.isSupportedEarbuds() }
    if (candidates.size <= 1) return candidates.firstOrNull()
    val linked =
        connectedDevices(adapter, BluetoothProfile.A2DP) +
            connectedDevices(adapter, BluetoothProfile.HEADSET)
    return candidates.firstOrNull { it in linked } ?: candidates.first()
  }

  /** Devices connected on [profile]; empty if the profile service doesn't answer in time. */
  @Suppress("MissingPermission") // gated on hasBluetoothConnectPermission() by the only caller
  private suspend fun connectedDevices(
      adapter: BluetoothAdapter,
      profile: Int,
  ): List<BluetoothDevice> =
      withTimeoutOrNull(PROFILE_PROXY_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
              val listener =
                  object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                      val devices = proxy.connectedDevices
                      adapter.closeProfileProxy(profile, proxy)
                      cont.resume(devices) // ignored if the timeout already cancelled us
                    }

                    override fun onServiceDisconnected(profile: Int) = Unit
                  }
              if (!adapter.getProfileProxy(appContext, listener, profile)) cont.resume(emptyList())
            }
          }
          .orEmpty()

  /** One open control channel and the NC/ASM record its handshake chose for the connected model. */
  private class Session(val connection: EarbudsConnection, val ncAsmType: NcAsmType) {
    /**
     * The model's NC/ASM record as last reported on this channel; [setAncMode] resends its fields.
     */
    @Volatile var ncAsmSettings: NcAsmSettings? = null
  }
}
