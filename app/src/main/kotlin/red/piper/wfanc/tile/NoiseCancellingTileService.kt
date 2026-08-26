package red.piper.wfanc.tile

import android.app.PendingIntent
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import red.piper.wfanc.R
import red.piper.wfanc.WfancApp
import red.piper.wfanc.bluetooth.AncMode
import red.piper.wfanc.bluetooth.ConnectionState
import red.piper.wfanc.bluetooth.EarbudsBatteryState
import red.piper.wfanc.bluetooth.EarbudsRepository
import red.piper.wfanc.bluetooth.next
import red.piper.wfanc.ui.MainActivity

/**
 * Quick Settings tile that cycles the WF-1000XM5's noise control mode on tap:
 * Off -> Noise Cancelling -> Ambient Sound -> Off. The current mode and battery levels are
 * shown directly on the tile (label + subtitle) rather than gated behind a gesture, because
 * `TileService` has no long-press callback at all: long-pressing a third-party tile is a
 * platform-level gesture routed entirely by SystemUI, either to the app's "App info" screen or,
 * if declared, to an activity via `ACTION_QS_TILE_PREFERENCES` — and that routing is
 * inconsistent for tiles in the collapsed "QQS" row. [red.piper.wfanc.ui.BatteryInfoActivity]
 * still declares that intent filter as a best-effort fallback for devices where it works, but it
 * is not this app's primary way of surfacing battery info.
 */
class NoiseCancellingTileService : TileService() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observationJob: Job? = null

    private val repository: EarbudsRepository
        get() = (application as WfancApp).earbudsRepository

    override fun onStartListening() {
        super.onStartListening()
        repository.acquire()
        observationJob = serviceScope.launch {
            combine(repository.ancMode, repository.connectionState, repository.battery, ::Triple)
                .collect { (mode, state, battery) -> updateTile(mode, state, battery) }
        }
        // The repository only fetches state in response to a command; opening the QS panel
        // should show fresh data rather than whatever happened to be cached from last time.
        serviceScope.launch {
            withContext(Dispatchers.IO) { runCatching { repository.refreshAll() } }
        }
    }

    override fun onStopListening() {
        observationJob?.cancel()
        observationJob = null
        repository.release()
        super.onStopListening()
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val requestedMode = (repository.ancMode.value ?: AncMode.OFF).next()
        serviceScope.launch {
            val succeeded = withContext(Dispatchers.IO) {
                runCatching {
                    repository.setAncMode(requestedMode)
                    repository.refreshBatteryStatus() // piggyback: connection's already open
                }.isSuccess
            }
            if (!succeeded) openApp()
        }
    }

    private fun updateTile(mode: AncMode?, connectionState: ConnectionState, battery: EarbudsBatteryState) {
        val tile = qsTile ?: return
        when {
            mode != null && connectionState !is ConnectionState.Failed -> {
                // Covers Connected, and also Connecting/Disconnected with cached data: those two
                // just mean the repository's idle-timed-out socket is being silently reopened
                // (normal, usually sub-second) or was cleanly closed and hasn't reconnected yet.
                // Keep showing the last known mode/battery through that instead of flashing a
                // "Connecting…" placeholder every time the shade is pulled down after a period of
                // inactivity — only a genuine Failed state is worth interrupting the display for.
                tile.state = if (mode == AncMode.OFF) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
                applyModeVisuals(tile, mode)
                tile.subtitle = formatBatterySubtitle(battery)
            }

            connectionState is ConnectionState.Connecting || connectionState is ConnectionState.Disconnected -> {
                // No cached mode yet: this is a genuine first-ever connection with nothing to show.
                tile.state = Tile.STATE_INACTIVE
                tile.label = getString(R.string.tile_name)
                tile.subtitle = getString(R.string.tile_subtitle_connecting)
                tile.icon = icon(R.drawable.ic_tile_off)
            }

            else -> {
                // Never STATE_UNAVAILABLE here: Android makes unavailable tiles non-clickable at
                // the system level, which would permanently block onClick()'s own reconnect
                // logic below the moment the RFCOMM link drops (which real earbud hardware does
                // periodically on idle) — leaving long-press as the only way back in. Staying
                // INACTIVE keeps the tile tappable so a tap can always retry the connection.
                tile.state = Tile.STATE_INACTIVE
                tile.label = getString(R.string.tile_name)
                tile.subtitle = (connectionState as? ConnectionState.Failed)?.reason
                    ?: getString(R.string.tile_subtitle_disconnected)
                tile.icon = icon(R.drawable.ic_tile_off)
            }
        }
        tile.updateTile()
    }

    private fun applyModeVisuals(tile: Tile, mode: AncMode) {
        val (labelRes, iconRes) = when (mode) {
            AncMode.OFF -> R.string.anc_off to R.drawable.ic_tile_off
            AncMode.NOISE_CANCELLING -> R.string.anc_noise_cancelling to R.drawable.ic_tile_noise_cancelling
            AncMode.AMBIENT_SOUND -> R.string.anc_ambient_sound to R.drawable.ic_tile_ambient_sound
        }
        tile.label = getString(labelRes)
        tile.icon = icon(iconRes)
    }

    private fun formatBatterySubtitle(battery: EarbudsBatteryState): String? = when {
        battery.left != null && battery.right != null -> getString(R.string.tile_battery_both, battery.left, battery.right)
        battery.left != null -> getString(R.string.tile_battery_left_only, battery.left)
        battery.right != null -> getString(R.string.tile_battery_right_only, battery.right)
        else -> null
    }

    private fun icon(res: Int): Icon = Icon.createWithResource(this, res)

    private fun openApp() {
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pendingIntent = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
            startActivityAndCollapse(pendingIntent)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
