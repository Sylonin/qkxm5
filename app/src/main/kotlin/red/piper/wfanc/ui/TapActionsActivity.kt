package red.piper.wfanc.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import red.piper.wfanc.R
import red.piper.wfanc.WfancApp
import red.piper.wfanc.bluetooth.AssignablePreset
import red.piper.wfanc.bluetooth.EarbudSide
import red.piper.wfanc.bluetooth.EarbudsRepository
import red.piper.wfanc.bluetooth.TapGesture
import red.piper.wfanc.tapaction.TapActionService
import red.piper.wfanc.tapaction.TapActionStore
import red.piper.wfanc.ui.theme.WfancTheme

/**
 * Lets the user bind any installed app to any of the eight touch-sensor gestures the earbuds can
 * detect (see [TapGesture]), and toggle the [TapActionService] that acts on them in the background.
 * Left and right earbud presets share one wire record (see
 * [red.piper.wfanc.bluetooth.Command.SetAssignablePresets]), so "silence local reactions" is
 * offered independently for each side but always writes both back together.
 */
class TapActionsActivity : ComponentActivity() {
  private val repository by lazy { (application as WfancApp).earbudsRepository }
  private val store by lazy { TapActionStore(applicationContext) }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContent {
      WfancTheme {
        Surface { TapActionsScreen(repository, store, onBack = { finish() }) }
      }
    }
  }

  override fun onStart() {
    super.onStart()
    repository.acquire()
    lifecycleScope.launch { runCatching { repository.refreshAssignablePresets() } }
  }

  override fun onStop() {
    repository.release()
    super.onStop()
  }
}

private data class LaunchableApp(val packageName: String, val label: String, val icon: Drawable)

@Composable
private fun rememberLaunchableApps(context: Context): List<LaunchableApp> =
    produceState(initialValue = emptyList(), context) {
          value =
              withContext(Dispatchers.IO) {
                val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val packageManager = context.packageManager
                val resolveInfos: List<ResolveInfo> =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                      packageManager.queryIntentActivities(
                          intent,
                          PackageManager.ResolveInfoFlags.of(0),
                      )
                    } else {
                      @Suppress("DEPRECATION") packageManager.queryIntentActivities(intent, 0)
                    }
                resolveInfos
                    .map { info ->
                      LaunchableApp(
                          packageName = info.activityInfo.packageName,
                          label = info.loadLabel(packageManager).toString(),
                          icon = info.loadIcon(packageManager),
                      )
                    }
                    .distinctBy { it.packageName }
                    .sortedBy { it.label.lowercase() }
              }
        }
        .value

private fun TapGesture.displayName(): String {
  val side = if (side == EarbudSide.LEFT) "Left" else "Right"
  val gesture =
      when (this) {
        TapGesture.LEFT_TAP,
        TapGesture.RIGHT_TAP -> "Tap"
        TapGesture.LEFT_DOUBLE_TAP,
        TapGesture.RIGHT_DOUBLE_TAP -> "Double tap"
        TapGesture.LEFT_TRIPLE_TAP,
        TapGesture.RIGHT_TRIPLE_TAP -> "Triple tap"
        TapGesture.LEFT_HOLD,
        TapGesture.RIGHT_HOLD -> "Hold"
      }
  return "$side · $gesture"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TapActionsScreen(
    repository: EarbudsRepository,
    store: TapActionStore,
    onBack: () -> Unit,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val leftPreset by repository.leftPreset.collectAsStateWithLifecycle()
  val rightPreset by repository.rightPreset.collectAsStateWithLifecycle()
  val apps = rememberLaunchableApps(context)

  var serviceEnabled by remember { mutableStateOf(store.enabled) }
  var mapping by remember {
    mutableStateOf(TapGesture.entries.associateWith { store.packageFor(it) })
  }
  var pickerForGesture by remember { mutableStateOf<TapGesture?>(null) }

  var hasNotificationPermission by remember {
    mutableStateOf(context.hasPostNotificationsPermission())
  }
  val notificationPermissionLauncher =
      rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasNotificationPermission = granted
      }

  fun setServiceEnabled(enabled: Boolean) {
    serviceEnabled = enabled
    store.enabled = enabled
    val intent = Intent(context, TapActionService::class.java)
    if (enabled) {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission) {
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
      }
      ContextCompat.startForegroundService(context, intent)
    } else {
      context.stopService(intent)
    }
  }

  Scaffold(
      topBar = {
        TopAppBar(
            title = { Text(stringResource(R.string.tap_action_title)) },
            navigationIcon = {
              OutlinedButton(onClick = onBack) { Text(stringResource(R.string.close_button)) }
            },
        )
      }
  ) { padding ->
    Column(
        modifier = Modifier.padding(padding).padding(16.dp).fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
      Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(16.dp).fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(modifier = Modifier.weight(1f)) {
            Text(stringResource(R.string.tap_action_enable_title))
            Text(
                stringResource(R.string.tap_action_enable_subtitle),
                style = MaterialTheme.typography.bodySmall,
            )
          }
          Switch(checked = serviceEnabled, onCheckedChange = { setServiceEnabled(it) })
        }
      }

      for (gesture in TapGesture.entries) {
        val app = apps.find { it.packageName == mapping[gesture] }
        GestureRow(
            gesture = gesture,
            appLabel = app?.label ?: mapping[gesture],
            onClick = { pickerForGesture = gesture },
        )
      }

      Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
          LocalReactionModeRow(
              sideLabel = stringResource(R.string.tap_action_side_left),
              preset = leftPreset,
              onSelect = { preset ->
                scope.launch {
                  runCatching { repository.setAssignablePreset(EarbudSide.LEFT, preset) }
                }
              },
          )
          LocalReactionModeRow(
              sideLabel = stringResource(R.string.tap_action_side_right),
              preset = rightPreset,
              onSelect = { preset ->
                scope.launch {
                  runCatching { repository.setAssignablePreset(EarbudSide.RIGHT, preset) }
                }
              },
          )
        }
      }
    }
  }

  pickerForGesture?.let { gesture ->
    AppPickerDialog(
        apps = apps,
        onDismiss = { pickerForGesture = null },
        onPick = { packageName ->
          store.setPackageFor(gesture, packageName)
          mapping = mapping + (gesture to packageName)
          pickerForGesture = null
        },
    )
  }
}

@Composable
private fun GestureRow(gesture: TapGesture, appLabel: String?, onClick: () -> Unit) {
  Card(modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)) {
    Row(
        modifier = Modifier.padding(12.dp).fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
      Text(gesture.displayName())
      Text(
          appLabel ?: stringResource(R.string.tap_action_not_set),
          style = MaterialTheme.typography.bodySmall,
      )
    }
  }
}

private val LOCAL_REACTION_MODES =
    listOf(
        AssignablePreset.NO_FUNCTION to R.string.tap_action_mode_silence,
        AssignablePreset.PLAYBACK_CONTROL to R.string.tap_action_mode_playback,
        AssignablePreset.AMBIENT_SOUND_CONTROL_QUICK_ACCESS to R.string.tap_action_mode_anc,
    )

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LocalReactionModeRow(
    sideLabel: String,
    preset: AssignablePreset?,
    onSelect: (AssignablePreset) -> Unit,
) {
  Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
    Text(stringResource(R.string.tap_action_silence_title, sideLabel))
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
      LOCAL_REACTION_MODES.forEachIndexed { index, (mode, labelRes) ->
        SegmentedButton(
            selected = preset == mode,
            onClick = { onSelect(mode) },
            shape =
                SegmentedButtonDefaults.itemShape(index = index, count = LOCAL_REACTION_MODES.size),
        ) {
          Text(stringResource(labelRes))
        }
      }
    }
  }
}

@Composable
private fun AppPickerDialog(
    apps: List<LaunchableApp>,
    onDismiss: () -> Unit,
    onPick: (String?) -> Unit,
) {
  Dialog(onDismissRequest = onDismiss) {
    Surface(shape = RoundedCornerShape(16.dp), tonalElevation = 4.dp) {
      Column(modifier = Modifier.heightIn(max = 480.dp).padding(vertical = 8.dp)) {
        Text(
            stringResource(R.string.tap_action_pick_app_title),
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
        LazyColumn {
          item {
            ListItem(
                headlineContent = { Text(stringResource(R.string.tap_action_clear)) },
                modifier = Modifier.clickable(onClick = { onPick(null) }),
            )
          }
          items(apps, key = { it.packageName }) { app ->
            ListItem(
                headlineContent = { Text(app.label) },
                leadingContent = {
                  Image(
                      bitmap =
                          remember(app.packageName) { app.icon.toBitmap(96, 96).asImageBitmap() },
                      contentDescription = null,
                      modifier = Modifier.size(32.dp),
                  )
                },
                modifier = Modifier.clickable(onClick = { onPick(app.packageName) }),
            )
          }
        }
      }
    }
  }
}

private fun Context.hasPostNotificationsPermission(): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
