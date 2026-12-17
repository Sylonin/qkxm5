package red.piper.wfanc.ui

import android.Manifest
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import red.piper.wfanc.DebugLog
import red.piper.wfanc.R
import red.piper.wfanc.WfancApp
import red.piper.wfanc.bluetooth.AncMode
import red.piper.wfanc.bluetooth.AncNotAppliedException
import red.piper.wfanc.bluetooth.ConnectionState
import red.piper.wfanc.bluetooth.EarbudsBatteryState
import red.piper.wfanc.bluetooth.EarbudsRepository
import red.piper.wfanc.bluetooth.hasBluetoothConnectPermission
import red.piper.wfanc.tapaction.TapActionService
import red.piper.wfanc.tapaction.TapActionStore
import red.piper.wfanc.tile.NoiseCancellingTileService
import red.piper.wfanc.ui.theme.WfancTheme

class MainActivity : ComponentActivity() {
  private val repository by lazy { (application as WfancApp).earbudsRepository }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      WfancTheme {
        Surface { MainScreen(repository) }
      }
    }
  }

  override fun onStart() {
    super.onStart()
    repository.acquireAndRefresh(lifecycleScope)
    // Nothing restarts the service after a reboot or force-stop; a visible activity may.
    if (TapActionStore(applicationContext).enabled) {
      ContextCompat.startForegroundService(this, Intent(this, TapActionService::class.java))
    }
  }

  override fun onStop() {
    repository.release()
    super.onStop()
  }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun MainScreen(repository: EarbudsRepository) {
  val context = LocalContext.current
  val connectionState by repository.connectionState.collectAsStateWithLifecycle()
  val ancMode by repository.ancMode.collectAsStateWithLifecycle()
  val battery by repository.battery.collectAsStateWithLifecycle()
  val scope = rememberCoroutineScope()
  val tileName = stringResource(R.string.tile_name)

  var hasBluetoothPermission by remember { mutableStateOf(context.hasBluetoothConnectPermission()) }
  val permissionLauncher =
      rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasBluetoothPermission = granted
      }

  val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
  Scaffold(
      modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
      topBar = {
        LargeFlexibleTopAppBar(
            title = { Text(stringResource(R.string.app_name)) },
            scrollBehavior = scrollBehavior,
        )
      },
  ) { padding ->
    Column(
        modifier =
            Modifier.padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
                .fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
      if (!hasBluetoothPermission) {
        PermissionCard(
            onGrant = { permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT) }
        )
      }

      ConnectionStatusCard(connectionState)

      AncModeSelector(
          current = ancMode,
          enabled = hasBluetoothPermission,
          onSelect = { mode ->
            scope.launch {
              runCatching { repository.setAncMode(mode) }
                  .onFailure {
                    if (it is AncNotAppliedException) {
                      Toast.makeText(context, it.reason.messageRes(), Toast.LENGTH_LONG).show()
                    }
                  }
            }
          },
      )

      BatteryCard(
          battery = battery,
          onRefresh = { scope.launch { runCatching { repository.refreshBatteryStatus() } } },
      )

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        OutlinedButton(
            onClick = {
              val statusBarManager = context.getSystemService(StatusBarManager::class.java)
              statusBarManager?.requestAddTileService(
                  ComponentName(context, NoiseCancellingTileService::class.java),
                  tileName,
                  Icon.createWithResource(context, R.drawable.ic_tile_noise_cancelling),
                  ContextCompat.getMainExecutor(context),
              ) {}
            }
        ) {
          Text(stringResource(R.string.add_tile_button))
        }
      }

      FilledTonalButton(
          onClick = { context.startActivity(Intent(context, TapActionsActivity::class.java)) }
      ) {
        Text(stringResource(R.string.tap_actions_button))
      }

      DebugLoggingRow()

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

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ConnectionStatusCard(state: ConnectionState) {
  val (label, color) =
      when (state) {
        ConnectionState.Connected ->
            stringResource(R.string.status_connected) to MaterialTheme.colorScheme.primary
        ConnectionState.Connecting ->
            stringResource(R.string.status_connecting) to MaterialTheme.colorScheme.tertiary
        ConnectionState.Disconnected ->
            stringResource(R.string.status_disconnected) to MaterialTheme.colorScheme.outline
        ConnectionState.ClosedByEarbuds ->
            stringResource(R.string.status_closed_by_earbuds) to MaterialTheme.colorScheme.outline
        is ConnectionState.Failed -> state.reason to MaterialTheme.colorScheme.error
      }
  ElevatedCard {
    Row(
        modifier = Modifier.padding(16.dp).fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      if (state == ConnectionState.Connecting) {
        LoadingIndicator(Modifier.size(24.dp))
      } else {
        Box(Modifier.size(12.dp).background(color = color, shape = CircleShape))
      }
      Text(label)
    }
  }
}

@Composable
private fun AncModeSelector(current: AncMode?, enabled: Boolean, onSelect: (AncMode) -> Unit) {
  ElevatedCard {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(stringResource(R.string.anc_mode_title), style = MaterialTheme.typography.titleMedium)
      ConnectedToggleGroup(
          options =
              listOf(
                  AncMode.OFF to R.string.anc_off,
                  AncMode.NOISE_CANCELLING to R.string.anc_noise_cancelling,
                  AncMode.AMBIENT_SOUND to R.string.anc_ambient_sound,
              ),
          selected = current,
          enabled = enabled,
          onSelect = onSelect,
      )
    }
  }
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
private fun DebugLoggingRow() {
  val context = LocalContext.current
  var enabled by remember { mutableStateOf(DebugLog.enabled) }
  Row(
      modifier = Modifier.fillMaxWidth(),
      horizontalArrangement = Arrangement.SpaceBetween,
      verticalAlignment = Alignment.CenterVertically,
  ) {
    Column {
      Text(stringResource(R.string.debug_logging_title))
      Text(
          stringResource(R.string.debug_logging_subtitle),
          style = MaterialTheme.typography.bodySmall,
      )
    }
    Switch(
        checked = enabled,
        onCheckedChange = {
          DebugLog.setEnabled(context, it)
          enabled = it
        },
    )
  }
}
