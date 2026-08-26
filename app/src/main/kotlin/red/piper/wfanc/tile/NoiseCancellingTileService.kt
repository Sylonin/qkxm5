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
import red.piper.wfanc.bluetooth.EarbudsRepository
import red.piper.wfanc.bluetooth.next
import red.piper.wfanc.ui.MainActivity

/**
 * Quick Settings tile that cycles the WF-1000XM5's noise control mode on tap:
 * Off -> Noise Cancelling -> Ambient Sound -> Off.
 *
 * Long-pressing the tile is handled entirely by the platform: it opens
 * [red.piper.wfanc.ui.BatteryInfoActivity] because that activity declares the
 * `ACTION_QS_TILE_PREFERENCES` intent filter in the manifest, which is Android's supported hook
 * for overriding a tile's default long-press destination (normally the app's "App info" screen).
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
            combine(repository.ancMode, repository.connectionState) { mode, state -> mode to state }
                .collect { (mode, state) -> updateTile(mode, state) }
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
                runCatching { repository.setAncMode(requestedMode) }.isSuccess
            }
            if (!succeeded) openApp()
        }
    }

    private fun updateTile(mode: AncMode?, connectionState: ConnectionState) {
        val tile = qsTile ?: return
        tile.label = getString(R.string.tile_name)
        when {
            connectionState is ConnectionState.Connected && mode != null -> {
                tile.state = if (mode == AncMode.OFF) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
                applyModeVisuals(tile, mode)
            }

            connectionState is ConnectionState.Connecting -> {
                tile.state = Tile.STATE_INACTIVE
                tile.subtitle = getString(R.string.tile_subtitle_connecting)
                tile.icon = icon(R.drawable.ic_tile_off)
            }

            else -> {
                tile.state = Tile.STATE_UNAVAILABLE
                tile.subtitle = getString(R.string.tile_subtitle_disconnected)
                tile.icon = icon(R.drawable.ic_tile_off)
            }
        }
        tile.updateTile()
    }

    private fun applyModeVisuals(tile: Tile, mode: AncMode) {
        val (subtitleRes, iconRes) = when (mode) {
            AncMode.OFF -> R.string.anc_off to R.drawable.ic_tile_off
            AncMode.NOISE_CANCELLING -> R.string.anc_noise_cancelling to R.drawable.ic_tile_noise_cancelling
            AncMode.AMBIENT_SOUND -> R.string.anc_ambient_sound to R.drawable.ic_tile_ambient_sound
        }
        tile.subtitle = getString(subtitleRes)
        tile.icon = icon(iconRes)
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
