package red.piper.wfanc.ui

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import red.piper.wfanc.R
import red.piper.wfanc.WfancApp
import red.piper.wfanc.bluetooth.ConnectionState
import red.piper.wfanc.bluetooth.EarbudsRepository
import red.piper.wfanc.ui.theme.WfancTheme

/**
 * Fallback long-press destination for the Quick Settings tile (see the ACTION_QS_TILE_PREFERENCES
 * intent filter in the manifest). `TileService` has no long-press callback and no API to render
 * inline without collapsing the panel — see NoiseCancellingTileService's doc comment — so this is
 * a genuine activity launch, not an in-shade overlay. It's styled and positioned as a bottom
 * sheet (matching the platform's own Wi-Fi/Internet panel) and given a fast slide-up transition
 * to feel as close to a native panel as an ordinary activity can, but the outgoing shade will
 * still visibly collapse first on the devices where this path fires at all. Since battery levels
 * are shown directly on the tile itself now, this screen is a secondary "more detail" surface
 * rather than the only way to see them.
 */
class BatteryInfoActivity : ComponentActivity() {
    private val repository by lazy { (application as WfancApp).earbudsRepository }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            // Fast fade rather than a directional slide: this activity has no natural "from"
            // edge to slide from, and a quick materialize-in-place reads closer to the QS
            // panel's own transition than a mismatched slide would.
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, android.R.anim.fade_in, android.R.anim.fade_out)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, android.R.anim.fade_in, android.R.anim.fade_out)
        }
        setContent {
            WfancTheme {
                BatteryPanelContent(repository = repository, onDismiss = ::finish)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        repository.acquireAndRefresh(lifecycleScope)
    }

    override fun onStop() {
        repository.release()
        super.onStop()
    }
}

@Composable
private fun BatteryPanelContent(repository: EarbudsRepository, onDismiss: () -> Unit) {
    val battery by repository.battery.collectAsStateWithLifecycle()
    val connectionState by repository.connectionState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    Box(modifier = Modifier.fillMaxSize()) {
        Surface(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth(),
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 20.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(stringResource(R.string.battery_title), style = MaterialTheme.typography.titleMedium)

                val currentConnectionState = connectionState
                when (currentConnectionState) {
                    is ConnectionState.Connecting -> Text(stringResource(R.string.status_connecting))
                    is ConnectionState.Failed -> Text(currentConnectionState.reason)
                    else -> Unit
                }
                BatteryLine(stringResource(R.string.battery_left), battery.left)
                BatteryLine(stringResource(R.string.battery_right), battery.right)
                BatteryLine(stringResource(R.string.battery_case), battery.case)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = { scope.launch { withContext(Dispatchers.IO) { runCatching { repository.refreshBatteryStatus() } } } }) {
                        Text(stringResource(R.string.refresh_button))
                    }
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.close_button)) }
                }
            }
        }
    }
}

@Composable
private fun BatteryLine(label: String, percent: Int?) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label)
        Text(percent?.let { "$it%" } ?: stringResource(R.string.battery_unknown))
    }
}
