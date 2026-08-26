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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

/** The Sony SPP service UUID the WF-1000XM5 advertises for its companion-app control channel. */
private val SONY_HEADPHONES_SERVICE_UUID: UUID = UUID.fromString("956c7b26-d49a-4ba8-b03f-b17d393cb6e2")

private const val TAG = "EarbudsRepository"
private const val IDLE_DISCONNECT_DELAY_MS = 20_000L
private const val HANDSHAKE_TIMEOUT_MS = 8_000L

sealed interface ConnectionState {
    data object Disconnected : ConnectionState
    data object Connecting : ConnectionState
    data object Connected : ConnectionState
    data class Failed(val reason: String) : ConnectionState
}

data class EarbudsBatteryState(val left: Int? = null, val right: Int? = null, val case: Int? = null)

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

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _ancMode = MutableStateFlow<AncMode?>(null)
    val ancMode: StateFlow<AncMode?> = _ancMode.asStateFlow()

    private val _battery = MutableStateFlow(EarbudsBatteryState())
    val battery: StateFlow<EarbudsBatteryState> = _battery.asStateFlow()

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

    suspend fun setAncMode(mode: AncMode) {
        val conn = ensureConnected()
        conn.send(Command.SetAnc(mode = mode))
        _ancMode.value = mode // optimistic; reconciled once the status confirmation below arrives
        runCatching { conn.send(Command.GetAncStatus) }
            .onFailure { Log.w(TAG, "failed to confirm ANC status after set", it) }
    }

    suspend fun refreshAncStatus() {
        val conn = ensureConnected()
        conn.send(Command.GetAncStatus)
    }

    suspend fun refreshBatteryStatus() {
        val conn = ensureConnected()
        conn.send(Command.GetBatteryStatus(BatteryType.HEADPHONES))
        conn.send(Command.GetBatteryStatus(BatteryType.CASE))
    }

    /** Refreshes both ANC mode and battery levels in one round-trip; used whenever a screen or
     *  the quick settings tile becomes visible, so displayed state doesn't lag a stale cache. */
    suspend fun refreshAll() {
        val conn = ensureConnected()
        conn.send(Command.GetAncStatus)
        conn.send(Command.GetBatteryStatus(BatteryType.HEADPHONES))
        conn.send(Command.GetBatteryStatus(BatteryType.CASE))
    }

    @Suppress("MissingPermission") // gated on hasBluetoothConnectPermission() below
    private suspend fun ensureConnected(): EarbudsConnection = connectionMutex.withLock {
        val existing = connection
        if (existing != null && !existing.closed.isCompleted) {
            return@withLock existing
        }

        if (!appContext.hasBluetoothConnectPermission()) {
            _connectionState.value = ConnectionState.Failed("Bluetooth permission not granted")
            throw IOException("BLUETOOTH_CONNECT permission not granted")
        }

        _connectionState.value = ConnectionState.Connecting
        val device = findPairedEarbuds() ?: run {
            val reason = "WF-1000XM5 isn't paired in Bluetooth settings"
            _connectionState.value = ConnectionState.Failed(reason)
            throw IOException(reason)
        }

        val newConnection = try {
            val socket = withContext(Dispatchers.IO) {
                device.createRfcommSocketToServiceRecord(SONY_HEADPHONES_SERVICE_UUID).also { it.connect() }
            }
            EarbudsConnection(socket)
        } catch (e: IOException) {
            _connectionState.value = ConnectionState.Failed(e.message ?: "couldn't open Bluetooth socket")
            throw e
        }

        scope.launch { collectPayloads(newConnection) }
        watchForDisconnect(newConnection)

        try {
            withTimeout(HANDSHAKE_TIMEOUT_MS) { newConnection.send(Command.Init) }
        } catch (e: Exception) {
            newConnection.close()
            _connectionState.value = ConnectionState.Failed(e.message ?: "handshake failed")
            throw e
        }

        connection = newConnection
        _connectionState.value = ConnectionState.Connected
        newConnection
    }

    private fun watchForDisconnect(target: EarbudsConnection) {
        scope.launch {
            val cause = target.closed.await()
            connectionMutex.withLock {
                if (connection === target) {
                    connection = null
                    _connectionState.value = if (cause == null) {
                        ConnectionState.Disconnected
                    } else {
                        ConnectionState.Failed(cause.message ?: "connection lost")
                    }
                }
            }
        }
    }

    private suspend fun collectPayloads(conn: EarbudsConnection) {
        conn.payloads.collect { payload ->
            when (payload) {
                is Payload.AncStatus -> _ancMode.value = payload.mode
                is Payload.BatteryLevel -> updateBattery(payload.info)
                Payload.InitReply -> Unit
            }
        }
    }

    private fun updateBattery(info: EarbudsBattery) {
        _battery.value = when (info) {
            is EarbudsBattery.Case -> _battery.value.copy(case = info.percent)
            is EarbudsBattery.Buds -> _battery.value.copy(left = info.left, right = info.right)
        }
    }

    @Suppress("MissingPermission") // gated on hasBluetoothConnectPermission() by the only caller
    private fun findPairedEarbuds(): BluetoothDevice? {
        val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter ?: return null
        if (!adapter.isEnabled) return null
        return adapter.bondedDevices?.firstOrNull { it.name?.contains("WF-1000XM5") == true }
    }
}
