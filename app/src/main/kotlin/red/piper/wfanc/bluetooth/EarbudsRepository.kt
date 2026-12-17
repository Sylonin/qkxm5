package red.piper.wfanc.bluetooth

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.SystemClock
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
import kotlinx.coroutines.flow.update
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

/** A cached NC/ASM record older than this is read again before [EarbudsRepository.setAncMode]. */
private const val NC_ASM_STALE_MS = 5_000L

/**
 * How often [EarbudsRepository.setAncMode] reads the mode back, and how long it waits between
 * reads, before it decides the earbuds did not apply it.
 */
private const val ANC_READBACK_ATTEMPTS = 3
private const val ANC_READBACK_INTERVAL_MS = 400L

/** Support function types (libmdr `v2::t1::FunctionType`) that gate optional handshake steps. */
private const val FUNCTION_ALERT: Byte = 0x90.toByte()
private const val FUNCTION_TIME_SERIES_LOG: Byte = 0xc2.toByte()
private const val FUNCTION_PLAYBACK_BY_WEARING: Byte = 0xf1.toByte()
private const val FUNCTION_ASSIGNABLE_SETTING: Byte = 0xf3.toByte()
private const val FUNCTION_VOICE_ASSISTANT_SETTING: Byte = 0xf4.toByte()
private const val FUNCTION_WEARING_STATUS_DETECTOR: Byte = 0xf6.toByte()

private const val REASON_LE_AUDIO =
    "The earbuds switched control to LE Audio, which this app does not support"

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

  /**
   * The earbuds closed the control channel themselves (`49 0f`, "disconnecting"), for example
   * because they went into the case. This is not a failure, and the app does not reopen the channel
   * until the Bluetooth link comes back or the user acts.
   */
  data object ClosedByEarbuds : ConnectionState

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

  private val touchController = TouchSettingsController(scope)

  /**
   * What the earbuds run on their touch sensors right now: live presets, per-gesture functions, the
   * capability and the voice assistant setting. Reset when a session starts; `null` fields are
   * unknown. Only the earbuds' own replies and notifies change it.
   */
  val touch: StateFlow<TouchState> = touchController.state

  private val _wearing = MutableStateFlow(WearState.UNKNOWN)

  /** Which earbuds are in an ear, from the Table 2 wearing status and the `0xc9` wear events. */
  val wearing: StateFlow<WearState> = _wearing.asStateFlow()

  private val _ancAvailable = MutableStateFlow<Boolean?>(null)

  /** Whether the earbuds say noise control can be used now (`65`); `null` until they say so. */
  val ancAvailable: StateFlow<Boolean?> = _ancAvailable.asStateFlow()

  private val _sessionLost = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

  /**
   * Emits when an open control channel ended with an error (not on a clean close, an idle close or
   * a notice from the earbuds). The tap action service uses it to reopen the channel while the
   * Bluetooth link is still up.
   */
  val sessionLost: SharedFlow<Unit> = _sessionLost.asSharedFlow()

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

  private fun hasLease(): Boolean = synchronized(leaseLock) { leaseCount > 0 }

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
   * Sets the ANC mode and confirms it from the earbuds. It always attempts a connection even during
   * the failure cooldown, since this only runs off an explicit tap rather than an ambient/repeated
   * trigger.
   *
   * The earbuds replace the whole NC/ASM record, so the other fields (ambient level, focus on
   * voice, the XM6's Auto Ambient Sound) are resent as last reported; a record that is missing or
   * older than [NC_ASM_STALE_MS] is read first. After the write the mode is read back. The
   * WF-1000XM6 drops the write while no earbud is worn, so [ancMode] shows what the earbuds report
   * and nothing is assumed.
   *
   * @throws AncNotAppliedException if the earbuds still run another mode after the read-back; its
   *   `reason` comes from [wearing] and [ancAvailable].
   */
  suspend fun setAncMode(mode: AncMode) =
      withContext(Dispatchers.IO) {
        val session = ensureConnected(force = true)
        val current = session.ncAsmSettings?.takeIf { !session.ncAsmIsStale() } ?: readAnc(session)
        session.connection.send(Command.SetAnc(session.ncAsmType, current.copy(mode = mode)))
        val actual = confirmAncMode(session, mode)
        if (actual != mode) {
          val wearing = readWearing(session) ?: _wearing.value
          val reason = ancNotAppliedReason(wearing, _ancAvailable.value)
          Log.w(TAG, "NC/ASM write not applied: wanted $mode, earbuds run $actual ($reason)")
          throw AncNotAppliedException(mode, actual, reason)
        }
      }

  /** Reads the mode until it is [requested] or the attempts run out; returns the last mode read. */
  private suspend fun confirmAncMode(session: Session, requested: AncMode): AncMode? {
    var actual: AncMode? = null
    for (attempt in 0 until ANC_READBACK_ATTEMPTS) {
      if (attempt > 0) delay(ANC_READBACK_INTERVAL_MS)
      actual =
          try {
            readAnc(session).mode
          } catch (e: IOException) {
            Log.w(TAG, "failed to read the NC/ASM mode back", e)
            actual
          }
      if (actual == requested) break
    }
    return actual
  }

  /** Reads the model's NC/ASM record and records it. */
  private suspend fun readAnc(session: Session): NcAsmSettings {
    val type = session.ncAsmType
    val status =
        session.connection.request<Payload.AncStatus>(Command.GetAncStatus(type)) {
          it.type == type
        }
    recordAnc(session, status.settings)
    return status.settings
  }

  private fun recordAnc(session: Session, settings: NcAsmSettings) {
    session.ncAsmSettings = settings
    session.ncAsmReportedAtMs = SystemClock.elapsedRealtime()
    _ancMode.value = settings.mode
  }

  private fun Session.ncAsmIsStale(): Boolean =
      SystemClock.elapsedRealtime() - ncAsmReportedAtMs > NC_ASM_STALE_MS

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
   * Fills what [touch] does not know yet: the live presets always, and the capability, the
   * per-gesture functions and the voice assistant setting once per session on models that list the
   * functions. A part the earbuds do not answer stays unknown.
   */
  suspend fun refreshTouchState(force: Boolean = false) =
      withContext(Dispatchers.IO) {
        val session = ensureConnected(force)
        touchController.refresh(
            session.connection,
            capabilitySupported = FUNCTION_ASSIGNABLE_SETTING in session.functions,
            voiceAssistantSupported = FUNCTION_VOICE_ASSISTANT_SETTING in session.functions,
        )
      }

  /**
   * Makes the earbuds run [target] and returns what they report afterwards; see
   * [TouchSettingsController.apply]. Always attempts a connection, like [setAncMode], since it
   * follows a settings change or a link-up.
   */
  suspend fun applyTouchTarget(
      target: TouchTarget,
      memory: TouchMemory,
  ): TouchApplyResult =
      withContext(Dispatchers.IO) {
        val session = ensureConnected(force = true)
        touchController.apply(session.connection, target, memory)
      }

  /**
   * True if a supported earbud has an audio link (A2DP or HFP) up. The control channel can only
   * open then, so a service that wants to reopen a lost channel asks first.
   */
  @Suppress("MissingPermission") // gated on hasBluetoothConnectPermission() below
  suspend fun isLinkUp(): Boolean {
    if (!appContext.hasBluetoothConnectPermission()) return false
    val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter ?: return false
    if (!adapter.isEnabled) return false
    return (connectedDevices(adapter, BluetoothProfile.A2DP) +
            connectedDevices(adapter, BluetoothProfile.HEADSET))
        .any { it.isSupportedEarbuds() }
  }

  /** Reads which earbuds are worn; `null` if the model does not offer it or does not answer. */
  private suspend fun readWearing(session: Session): WearState? {
    if (!session.wearingReadable) return null
    return try {
      session.connection.request<Payload.WearingStatus>(Command.GetWearingStatus).state.also {
        _wearing.value = it
      }
    } catch (e: IOException) {
      Log.w(TAG, "failed to read the wearing status", e)
      null
    }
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
          EarbudsConnection.over(socket)
        } catch (e: IOException) {
          _connectionState.value =
              ConnectionState.Failed(e.message ?: "couldn't open Bluetooth socket")
          lastConnectFailureAtMs = System.currentTimeMillis()
          throw e
        }

    val handshake =
        try {
          withTimeout(HANDSHAKE_TIMEOUT_MS) { performHandshake(newConnection) }
        } catch (e: Exception) {
          newConnection.close()
          _connectionState.value = ConnectionState.Failed(e.message ?: "handshake failed")
          lastConnectFailureAtMs = System.currentTimeMillis()
          throw e
        }
    val ncAsmType = NcAsmType.fromSupportedFunctions(handshake.functions)
    Log.i(
        TAG,
        "connected to ${device.name}, protocol 0x%08x, NC/ASM record $ncAsmType"
            .format(handshake.init.protocolVersion),
    )

    val newSession =
        Session(
            connection = newConnection,
            ncAsmType = ncAsmType,
            functions = handshake.functions,
            wearingReadable =
                handshake.init.table2 &&
                    (FUNCTION_WEARING_STATUS_DETECTOR in handshake.functions ||
                        FUNCTION_PLAYBACK_BY_WEARING in handshake.functions),
        )
    touchController.reset()
    _wearing.value = WearState.UNKNOWN
    _ancAvailable.value = null
    // UNDISPATCHED subscribes before launch returns, so no reply to a caller's next command is
    // lost; frames the earbuds pushed during the handshake aren't needed.
    val payloadsJob =
        scope.launch(start = CoroutineStart.UNDISPATCHED) { collectPayloads(newSession) }
    watchForDisconnect(newSession, payloadsJob)

    session = newSession
    lastConnectFailureAtMs = 0L
    _connectionState.value = ConnectionState.Connected
    launchInitialReads(newSession)
    newSession
  }

  private class Handshake(val init: Payload.InitReply, val functions: Set<Byte>)

  /**
   * Init, then the support list, then the optional switches the list allows. Sound Connect sends
   * `0xc9` telemetry and alert enables only to models that list them; so do we.
   */
  private suspend fun performHandshake(connection: EarbudsConnection): Handshake {
    val init = connection.request<Payload.InitReply>(Command.Init, HANDSHAKE_TIMEOUT_MS)
    if (!init.table1) throw IOException("the earbuds do not support the Table 1 protocol")
    val functions =
        connection
            .request<Payload.SupportedFunctions>(Command.GetSupportFunctions, HANDSHAKE_TIMEOUT_MS)
            .functionTypes
    if (FUNCTION_TIME_SERIES_LOG in functions) connection.send(Command.EnableTapTelemetry)
    if (FUNCTION_ALERT in functions) connection.send(Command.EnableAlerts)
    return Handshake(init, functions)
  }

  /**
   * Reads the touch state and the wearing status in the background, so a screen that opens later
   * finds them. Failures are logged; every part reads again when something asks for it.
   */
  private fun launchInitialReads(target: Session) {
    scope.launch {
      try {
        touchController.refresh(
            target.connection,
            capabilitySupported = FUNCTION_ASSIGNABLE_SETTING in target.functions,
            voiceAssistantSupported = FUNCTION_VOICE_ASSISTANT_SETTING in target.functions,
        )
      } catch (e: IOException) {
        Log.w(TAG, "initial touch read failed", e)
      }
      readWearing(target)
    }
  }

  private fun watchForDisconnect(target: Session, payloadsJob: Job) {
    scope.launch {
      val cause = target.connection.closed.await()
      payloadsJob.cancel() // the SharedFlow this collects never completes on its own; without
      // this every reconnect leaks a coroutine parked on a dead connection forever.
      connectionMutex.withLock {
        if (session === target) {
          session = null
          val endState = target.endState
          _connectionState.value =
              when {
                endState != null -> {
                  lastConnectFailureAtMs = System.currentTimeMillis()
                  endState
                }
                cause == null -> ConnectionState.Disconnected
                else -> {
                  // An error mid-session (vs. our own clean idle-timeout close) suggests the
                  // peer may be unreachable; back off the next passive reconnect attempt too.
                  lastConnectFailureAtMs = System.currentTimeMillis()
                  _sessionLost.tryEmit(Unit)
                  ConnectionState.Failed(cause.message ?: "connection lost")
                }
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
            if (payload.type == session.ncAsmType) recordAnc(session, payload.settings)
        is Payload.AncAvailability ->
            if (payload.type == session.ncAsmType) _ancAvailable.value = payload.available
        is Payload.BatteryLevel -> updateBattery(payload.info)
        is Payload.TapTriggered -> _tapEvents.emit(payload.gesture)
        is Payload.WearEvent -> onWearEvent(session, payload)
        is Payload.WearingStatus -> _wearing.value = payload.state
        Payload.ControlChannelClosing -> endSession(session, ConnectionState.ClosedByEarbuds)
        is Payload.ControlTransportSwitch -> onTransportSwitch(session, payload)
        is Payload.TouchCapabilityStatus,
        is Payload.AssignablePresetsStatus,
        is Payload.TouchExtStatus,
        is Payload.VoiceAssistantStatus,
        is Payload.AlertNotified -> touchController.onPayload(session.connection, payload)
        is Payload.SupportedFunctions,
        is Payload.InitReply -> Unit
      }
    }
  }

  /**
   * A wear event gives one side at once; the Table 2 status is read right after to confirm, as
   * libmdr does (it logs the same `unitWear`/`unitRemove` records and re-reads the status).
   */
  private fun onWearEvent(session: Session, event: Payload.WearEvent) {
    event.side?.let { side -> _wearing.update { it.with(side, event.worn) } }
    scope.launch { readWearing(session) }
  }

  /**
   * The earbuds asked for another control transport. SPP is what this app uses, so it reopens at
   * once if anything wants the connection; LE Audio (GATT) is not supported and is reported.
   */
  private fun onTransportSwitch(session: Session, notice: Payload.ControlTransportSwitch) {
    Log.i(TAG, "the earbuds ask for ${notice.transport} control at ${notice.address}")
    when (notice.transport) {
      ControlTransport.SPP -> {
        endSession(session, ConnectionState.Disconnected)
        if (hasLease()) {
          scope.launch {
            try {
              ensureConnected(force = true)
            } catch (e: IOException) {
              Log.w(TAG, "could not reopen the control channel after a switch request", e)
            }
          }
        }
      }
      ControlTransport.BLE_GATT -> endSession(session, ConnectionState.Failed(REASON_LE_AUDIO))
    }
  }

  /** Closes [target] on purpose; [state] replaces what a plain close would publish. */
  private fun endSession(target: Session, state: ConnectionState) {
    target.endState = state
    target.connection.close()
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

  /**
   * One open control channel with what its handshake learnt: the NC/ASM record the model uses, the
   * support function list and whether the Table 2 wearing status can be read.
   */
  private class Session(
      val connection: EarbudsConnection,
      val ncAsmType: NcAsmType,
      val functions: Set<Byte>,
      val wearingReadable: Boolean,
  ) {
    /**
     * The model's NC/ASM record as last reported on this channel; [setAncMode] resends its fields.
     */
    @Volatile var ncAsmSettings: NcAsmSettings? = null

    /** When [ncAsmSettings] was last reported, in [SystemClock.elapsedRealtime] milliseconds. */
    @Volatile var ncAsmReportedAtMs = 0L

    /** Set when the app closes the channel on purpose; replaces the state a plain close shows. */
    @Volatile var endState: ConnectionState? = null
  }
}
