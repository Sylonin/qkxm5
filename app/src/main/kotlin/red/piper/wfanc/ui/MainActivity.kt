package red.piper.wfanc.ui

import android.Manifest
import android.app.StatusBarManager
import android.content.ComponentName
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import red.piper.wfanc.R
import red.piper.wfanc.WfancApp
import red.piper.wfanc.bluetooth.AncMode
import red.piper.wfanc.bluetooth.ConnectionState
import red.piper.wfanc.bluetooth.EarbudsBatteryState
import red.piper.wfanc.bluetooth.EarbudsRepository
import red.piper.wfanc.bluetooth.hasBluetoothConnectPermission
import red.piper.wfanc.tile.NoiseCancellingTileService
import red.piper.wfanc.ui.theme.WfancTheme

class MainActivity : ComponentActivity() {
    private val repository by lazy { (application as WfancApp).earbudsRepository }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            WfancTheme {
                Surface { MainScreen(repository) }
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainScreen(repository: EarbudsRepository) {
    val context = LocalContext.current
    val connectionState by repository.connectionState.collectAsStateWithLifecycle()
    val ancMode by repository.ancMode.collectAsStateWithLifecycle()
    val battery by repository.battery.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()

    var hasBluetoothPermission by remember { mutableStateOf(context.hasBluetoothConnectPermission()) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasBluetoothPermission = granted
    }

    Scaffold(topBar = { TopAppBar(title = { Text(stringResource(R.string.app_name)) }) }) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .padding(16.dp)
                .fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (!hasBluetoothPermission) {
                PermissionCard(onGrant = { permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT) })
            }

            ConnectionStatusCard(connectionState)

            AncModeSelector(
                current = ancMode,
                enabled = hasBluetoothPermission,
                onSelect = { mode -> scope.launch { withContext(Dispatchers.IO) { runCatching { repository.setAncMode(mode) } } } },
            )

            BatteryCard(
                battery = battery,
                onRefresh = { scope.launch { withContext(Dispatchers.IO) { runCatching { repository.refreshBatteryStatus() } } } },
            )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                OutlinedButton(onClick = {
                    val statusBarManager = context.getSystemService(StatusBarManager::class.java)
                    statusBarManager?.requestAddTileService(
                        ComponentName(context, NoiseCancellingTileService::class.java),
                        context.getString(R.string.tile_name),
                        Icon.createWithResource(context, R.drawable.ic_tile_noise_cancelling),
                        ContextCompat.getMainExecutor(context),
                    ) {}
                }) { Text(stringResource(R.string.add_tile_button)) }
            }

            Text(stringResource(R.string.long_press_hint), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun PermissionCard(onGrant: () -> Unit) {
    ElevatedCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.permission_rationale))
            Button(onClick = onGrant) { Text(stringResource(R.string.grant_permission_button)) }
        }
    }
}

@Composable
private fun ConnectionStatusCard(state: ConnectionState) {
    val (label, color) = when (state) {
        ConnectionState.Connected -> stringResource(R.string.status_connected) to MaterialTheme.colorScheme.primary
        ConnectionState.Connecting -> stringResource(R.string.status_connecting) to MaterialTheme.colorScheme.tertiary
        ConnectionState.Disconnected -> stringResource(R.string.status_disconnected) to MaterialTheme.colorScheme.outline
        is ConnectionState.Failed -> state.reason to MaterialTheme.colorScheme.error
    }
    ElevatedCard {
        Row(
            modifier = Modifier
                .padding(16.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(12.dp)
                    .background(color = color, shape = CircleShape),
            ) {}
            Text(label)
        }
    }
}

@Composable
private fun AncModeSelector(current: AncMode?, enabled: Boolean, onSelect: (AncMode) -> Unit) {
    ElevatedCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.anc_mode_title), style = MaterialTheme.typography.titleMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                AncModeOption(AncMode.OFF, R.string.anc_off, current, enabled, onSelect)
                AncModeOption(AncMode.NOISE_CANCELLING, R.string.anc_noise_cancelling, current, enabled, onSelect)
                AncModeOption(AncMode.AMBIENT_SOUND, R.string.anc_ambient_sound, current, enabled, onSelect)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AncModeOption(mode: AncMode, labelRes: Int, current: AncMode?, enabled: Boolean, onSelect: (AncMode) -> Unit) {
    FilterChip(
        selected = current == mode,
        enabled = enabled,
        onClick = { onSelect(mode) },
        label = { Text(stringResource(labelRes)) },
    )
}

@Composable
private fun BatteryCard(battery: EarbudsBatteryState, onRefresh: () -> Unit) {
    ElevatedCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.battery_title), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onRefresh) { Text(stringResource(R.string.refresh_button)) }
            }
            BatteryRow(stringResource(R.string.battery_left), battery.left)
            BatteryRow(stringResource(R.string.battery_right), battery.right)
            BatteryRow(stringResource(R.string.battery_case), battery.case)
        }
    }
}

@Composable
private fun BatteryRow(label: String, percent: Int?) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label)
        Text(percent?.let { "$it%" } ?: stringResource(R.string.battery_unknown))
    }
}
