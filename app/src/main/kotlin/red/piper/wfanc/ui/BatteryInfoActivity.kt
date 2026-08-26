package red.piper.wfanc.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import red.piper.wfanc.R
import red.piper.wfanc.WfancApp
import red.piper.wfanc.bluetooth.ConnectionState
import red.piper.wfanc.bluetooth.EarbudsRepository
import red.piper.wfanc.ui.theme.WfancTheme

/**
 * The tile's "expanded" long-press destination (see the ACTION_QS_TILE_PREFERENCES intent filter
 * in the manifest). Renders as a small floating dialog over whatever was on screen, showing the
 * current battery levels and letting the user pull a fresh reading.
 */
class BatteryInfoActivity : ComponentActivity() {
    private val repository by lazy { (application as WfancApp).earbudsRepository }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            WfancTheme {
                BatteryDialogContent(repository = repository, onDismiss = ::finish)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        repository.acquire()
        lifecycleScope.launch { runCatching { repository.refreshBatteryStatus() } }
    }

    override fun onStop() {
        repository.release()
        super.onStop()
    }
}

@Composable
private fun BatteryDialogContent(repository: EarbudsRepository, onDismiss: () -> Unit) {
    val battery by repository.battery.collectAsStateWithLifecycle()
    val connectionState by repository.connectionState.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = { scope.launch { runCatching { repository.refreshBatteryStatus() } } }) {
                Text(stringResource(R.string.refresh_button))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.close_button)) } },
        title = { Text(stringResource(R.string.battery_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val currentConnectionState = connectionState
                when (currentConnectionState) {
                    is ConnectionState.Connecting -> Text(stringResource(R.string.status_connecting))
                    is ConnectionState.Failed -> Text(currentConnectionState.reason)
                    else -> Unit
                }
                BatteryLine(stringResource(R.string.battery_left), battery.left)
                BatteryLine(stringResource(R.string.battery_right), battery.right)
                BatteryLine(stringResource(R.string.battery_case), battery.case)
            }
        },
    )
}

@Composable
private fun BatteryLine(label: String, percent: Int?) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label)
        Text(percent?.let { "$it%" } ?: stringResource(R.string.battery_unknown))
    }
}
