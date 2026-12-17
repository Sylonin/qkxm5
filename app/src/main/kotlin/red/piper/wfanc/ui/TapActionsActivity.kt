package red.piper.wfanc.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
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
import red.piper.wfanc.tapaction.GestureKind
import red.piper.wfanc.tapaction.NativeReaction
import red.piper.wfanc.tapaction.TapAction
import red.piper.wfanc.tapaction.TapActionService
import red.piper.wfanc.tapaction.TapActionStore
import red.piper.wfanc.tapaction.TapProfile
import red.piper.wfanc.tapaction.keepsNativeOnHandOver
import red.piper.wfanc.tapaction.kind
import red.piper.wfanc.tapaction.nativeReaction
import red.piper.wfanc.tapaction.rapidTapVolume
import red.piper.wfanc.tapaction.syncEarbudPresets
import red.piper.wfanc.ui.theme.WfancTheme

/**
 * Lets the user bind a [TapAction] to any of the eight touch-sensor gestures the earbuds detect
 * (see [TapGesture]), pick each side's "earbud default" preset, and toggle the [TapActionService]
 * that acts on them in the background. A model with Custom presets (the WF-1000XM6) is handed only
 * the gestures that were customized: the others keep their earbud default on the earbuds. A model
 * without them (the WF-1000XM5) can only silence a whole side, so while the service is on the side
 * runs [AssignablePreset.NO_FUNCTION] and the service emulates its remaining default gestures.
 * Turning the service off restores each side's earbud default. Each side can also have a separate
 * [TapProfile.ALONE] set, used while the other earbud is in its case or disconnected.
 */
class TapActionsActivity : ComponentActivity() {
  private val repository by lazy { (application as WfancApp).earbudsRepository }
  private val store by lazy { TapActionStore(applicationContext) }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    setContent {
      WfancTheme {
        Surface { TapActionsScreen(repository, store, onBack = { finish() }) }
      }
    }
  }

  override fun onStart() {
    super.onStart()
    repository.acquire()
    lifecycleScope.launch {
      runCatching {
        repository.refreshTouchState()
        repository.refreshBatteryStatus()
      }
    }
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

private val BASE_PRESET_OPTIONS =
    listOf(
        AssignablePreset.PLAYBACK_CONTROL to R.string.tap_action_mode_playback,
        AssignablePreset.AMBIENT_SOUND_CONTROL_QUICK_ACCESS to R.string.tap_action_mode_anc,
        AssignablePreset.NO_FUNCTION to R.string.tap_action_mode_none,
    )

/** Explicit choices offered in the picker, after "Earbud default" and before "Open an app". */
private val PICKABLE_ACTIONS =
    listOf(
        TapAction.DoNothing,
        TapAction.PlayPause,
        TapAction.NextTrack,
        TapAction.PreviousTrack,
        TapAction.VolumeUp,
        TapAction.VolumeDown,
        TapAction.SwitchNoiseControl,
        TapAction.VoiceAssistant,
    )

private fun TapGesture.labelRes(): Int =
    when (kind()) {
      GestureKind.TAP -> R.string.tap_gesture_tap
      GestureKind.DOUBLE_TAP -> R.string.tap_gesture_double_tap
      GestureKind.TRIPLE_TAP -> R.string.tap_gesture_triple_tap
      GestureKind.HOLD -> R.string.tap_gesture_hold
    }

private fun NativeReaction.labelRes(): Int =
    when (this) {
      NativeReaction.PLAY_PAUSE -> R.string.tap_action_play_pause
      NativeReaction.NEXT_TRACK -> R.string.tap_action_next_track
      NativeReaction.PREVIOUS_TRACK -> R.string.tap_action_previous_track
      NativeReaction.SWITCH_NOISE_CONTROL -> R.string.tap_action_switch_noise_control
      NativeReaction.VOICE_ASSISTANT -> R.string.tap_action_voice_assistant
      NativeReaction.QUICK_ATTENTION -> R.string.native_quick_attention
      NativeReaction.QUICK_ACCESS -> R.string.native_quick_access
      NativeReaction.NONE -> R.string.tap_action_nothing
    }

private fun TapAction.labelRes(): Int =
    when (this) {
      TapAction.Default -> R.string.tap_action_default
      TapAction.DoNothing -> R.string.tap_action_nothing
      TapAction.PlayPause -> R.string.tap_action_play_pause
      TapAction.NextTrack -> R.string.tap_action_next_track
      TapAction.PreviousTrack -> R.string.tap_action_previous_track
      TapAction.VolumeUp -> R.string.tap_action_volume_up
      TapAction.VolumeDown -> R.string.tap_action_volume_down
      TapAction.SwitchNoiseControl -> R.string.tap_action_switch_noise_control
      TapAction.VoiceAssistant -> R.string.tap_action_voice_assistant
      is TapAction.LaunchApp -> R.string.tap_action_launch_app
    }

/**
 * What "Earbud default" does for [gesture] under [base]. [handedOver] marks a side the app has
 * taken gestures from, where reactions the phone can't emulate stop working unless the earbuds keep
 * running them ([keptOnEarbuds], from a Custom preset).
 */
@Composable
private fun defaultActionLabel(
    gesture: TapGesture,
    base: AssignablePreset?,
    handedOver: Boolean,
    keptOnEarbuds: Boolean,
): String {
  if (base == null) return stringResource(R.string.tap_action_default)
  val reaction = nativeReaction(base, gesture)
  val reactionLabel = stringResource(reaction.labelRes())
  return if (handedOver && reaction.emulation == null && !keptOnEarbuds) {
    stringResource(R.string.tap_action_default_unavailable, reactionLabel)
  } else {
    stringResource(R.string.tap_action_default_with, reactionLabel)
  }
}

@Composable
private fun actionLabel(
    action: TapAction,
    defaultLabel: String,
    apps: List<LaunchableApp>,
): String =
    when (action) {
      TapAction.Default -> defaultLabel
      is TapAction.LaunchApp ->
          stringResource(
              R.string.tap_action_launch_app_named,
              apps.find { it.packageName == action.packageName }?.label ?: action.packageName,
          )
      else -> stringResource(action.labelRes())
    }

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun TapActionsScreen(
    repository: EarbudsRepository,
    store: TapActionStore,
    onBack: () -> Unit,
) {
  val context = LocalContext.current
  val scope = rememberCoroutineScope()
  val touch by repository.touch.collectAsStateWithLifecycle()
  val battery by repository.battery.collectAsStateWithLifecycle()
  val aloneSide = battery.aloneSide()
  val apps = rememberLaunchableApps(context)

  var serviceEnabled by remember { mutableStateOf(store.enabled) }
  var connectBatteryAlert by remember { mutableStateOf(store.connectBatteryAlert) }
  var connectBatteryChip by remember { mutableStateOf(store.connectBatteryChip) }
  var actions by remember {
    mutableStateOf(
        TapProfile.entries
            .flatMap { profile -> TapGesture.entries.map { profile to it } }
            .associateWith { (profile, gesture) -> store.actionFor(gesture, profile) }
    )
  }
  // ALONE falls back to NORMAL, so reload every entry after any base write.
  fun loadBases(): Map<Pair<TapProfile, EarbudSide>, AssignablePreset?> =
      TapProfile.entries
          .flatMap { profile -> EarbudSide.entries.map { profile to it } }
          .associateWith { (profile, side) -> store.basePreset(side, profile) }
  var storedBase by remember { mutableStateOf(loadBases()) }
  var aloneEnabled by remember {
    mutableStateOf(EarbudSide.entries.associateWith { store.isAloneProfileEnabled(it) })
  }
  var pickerFor by remember { mutableStateOf<Pair<TapProfile, TapGesture>?>(null) }

  var hasNotificationPermission by remember {
    mutableStateOf(context.hasPostNotificationsPermission())
  }
  val notificationPermissionLauncher =
      rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasNotificationPermission = granted
      }

  fun livePreset(side: EarbudSide) = touch.preset(side)

  fun keptOnEarbuds(gesture: TapGesture, base: AssignablePreset?) =
      base != null && keepsNativeOnHandOver(gesture.side, base, gesture.kind(), touch.capability)

  // While custom actions are off, the earbuds (possibly changed via Sony's app) are the truth.
  fun baseFor(side: EarbudSide, profile: TapProfile): AssignablePreset? {
    val stored = storedBase[profile to side]
    return if (profile == TapProfile.ALONE || serviceEnabled) stored else livePreset(side) ?: stored
  }

  fun isCustomized(side: EarbudSide, profile: TapProfile) = actions.any { (key, action) ->
    key.first == profile && key.second.side == side && action != TapAction.Default
  }

  fun sync() {
    scope.launch {
      val applied = runCatching { syncEarbudPresets(repository, store, force = true) }.getOrNull()
      if (applied == false) {
        Toast.makeText(context, R.string.tap_action_not_applied, Toast.LENGTH_LONG).show()
      }
    }
  }

  fun setServiceEnabled(enabled: Boolean) {
    val intent = Intent(context, TapActionService::class.java)
    if (enabled) {
      for (side in EarbudSide.entries) {
        val live = livePreset(side) ?: continue
        // A live NO_FUNCTION with a stored base is most likely our own silencing whose restore
        // failed, not the user's choice. A Custom preset with a saved original is ours as well.
        val ours =
            store.savedExtEntry(live) != null ||
                (live == AssignablePreset.NO_FUNCTION &&
                    storedBase[TapProfile.NORMAL to side] != null)
        if (!ours) store.setBasePreset(side, TapProfile.NORMAL, live)
      }
      storedBase = loadBases()
      store.enabled = true
      serviceEnabled = true
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission) {
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
      }
      ContextCompat.startForegroundService(context, intent)
    } else {
      store.enabled = false
      serviceEnabled = false
      context.stopService(intent)
      sync()
    }
  }

  fun setBase(side: EarbudSide, profile: TapProfile, preset: AssignablePreset) {
    store.setBasePreset(side, profile, preset)
    storedBase = loadBases()
    sync()
  }

  fun setAloneEnabled(side: EarbudSide, enabled: Boolean) {
    store.setAloneProfileEnabled(side, enabled)
    aloneEnabled = aloneEnabled + (side to enabled)
    if (serviceEnabled) sync()
  }

  fun LazyListScope.gestureRows(side: EarbudSide, profile: TapProfile) {
    val gestures = TapGesture.entries.filter { it.side == side }
    val handedOver = serviceEnabled && isCustomized(side, profile)
    gestures.forEachIndexed { index, gesture ->
      item(key = "${profile.name}_${gesture.name}") {
        val base = baseFor(side, profile)
        val defaultLabel =
            defaultActionLabel(gesture, base, handedOver, keptOnEarbuds(gesture, base))
        SegmentedListItem(
            onClick = { pickerFor = profile to gesture },
            shapes = ListItemDefaults.segmentedShapes(index = index, count = gestures.size),
            supportingContent = {
              Text(actionLabel(actions.getValue(profile to gesture), defaultLabel, apps))
            },
        ) {
          Text(stringResource(gesture.labelRes()))
        }
      }
    }
    rapidTapVolume(baseFor(side, profile))?.let { volume ->
      item(key = "rapid_${profile.name}_${side.name}") {
        val volumeLabel = stringResource(volume.labelRes())
        Text(
            stringResource(
                R.string.tap_gesture_rapid_note,
                if (handedOver) {
                  stringResource(R.string.tap_action_default_unavailable, volumeLabel)
                } else {
                  stringResource(R.string.tap_action_default_with, volumeLabel)
                },
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
      }
    }
  }

  val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
  Scaffold(
      modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
      topBar = {
        LargeFlexibleTopAppBar(
            title = { Text(stringResource(R.string.tap_action_title)) },
            navigationIcon = {
              IconButton(onClick = onBack) {
                Icon(
                    painterResource(R.drawable.ic_arrow_back),
                    contentDescription = stringResource(R.string.back_button),
                )
              }
            },
            scrollBehavior = scrollBehavior,
        )
      },
  ) { padding ->
    val settingsRowCount =
        when {
          !serviceEnabled -> 1
          !connectBatteryAlert -> 2
          else -> 3
        }
    LazyColumn(
        modifier = Modifier.padding(horizontal = 16.dp),
        contentPadding = padding,
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
      item {
        SegmentedListItem(
            checked = serviceEnabled,
            onCheckedChange = ::setServiceEnabled,
            shapes = ListItemDefaults.segmentedShapes(index = 0, count = settingsRowCount),
            supportingContent = { Text(stringResource(R.string.tap_action_enable_subtitle)) },
            trailingContent = { Switch(checked = serviceEnabled, onCheckedChange = null) },
        ) {
          Text(stringResource(R.string.tap_action_enable_title))
        }
      }
      // Only the running service watches for connections, so the alert needs it on.
      if (serviceEnabled) {
        item(key = "connect_battery_alert") {
          SegmentedListItem(
              checked = connectBatteryAlert,
              onCheckedChange = {
                store.connectBatteryAlert = it
                connectBatteryAlert = it
              },
              shapes = ListItemDefaults.segmentedShapes(index = 1, count = settingsRowCount),
              supportingContent = {
                Text(stringResource(R.string.connect_alert_setting_subtitle))
              },
              trailingContent = { Switch(checked = connectBatteryAlert, onCheckedChange = null) },
          ) {
            Text(stringResource(R.string.connect_alert_setting_title))
          }
        }
        if (connectBatteryAlert) {
          item(key = "connect_battery_chip") {
            SegmentedListItem(
                checked = connectBatteryChip,
                onCheckedChange = {
                  store.connectBatteryChip = it
                  connectBatteryChip = it
                },
                shapes = ListItemDefaults.segmentedShapes(index = 2, count = settingsRowCount),
                supportingContent = {
                  Text(stringResource(R.string.connect_chip_setting_subtitle))
                },
                trailingContent = { Switch(checked = connectBatteryChip, onCheckedChange = null) },
            ) {
              Text(stringResource(R.string.connect_chip_setting_title))
            }
          }
        }
      }
      for (side in EarbudSide.entries) {
        item {
          Text(
              stringResource(
                  if (side == EarbudSide.LEFT) R.string.tap_action_side_left
                  else R.string.tap_action_side_right
              ),
              style = MaterialTheme.typography.titleMedium,
              modifier = Modifier.padding(top = 24.dp, bottom = 8.dp),
          )
          Text(
              stringResource(R.string.tap_action_base_title),
              style = MaterialTheme.typography.labelLarge,
              modifier = Modifier.padding(bottom = 4.dp),
          )
          ConnectedToggleGroup(
              options = BASE_PRESET_OPTIONS,
              selected = baseFor(side, TapProfile.NORMAL),
              onSelect = { setBase(side, TapProfile.NORMAL, it) },
              modifier = Modifier.padding(bottom = 8.dp),
          )
        }
        gestureRows(side, TapProfile.NORMAL)
        item(key = "alone_${side.name}") {
          val checked = aloneEnabled.getValue(side)
          SegmentedListItem(
              checked = checked,
              onCheckedChange = { setAloneEnabled(side, it) },
              shapes = ListItemDefaults.segmentedShapes(index = 0, count = 1),
              modifier = Modifier.padding(top = 16.dp),
              supportingContent = {
                Text(
                    stringResource(
                        if (serviceEnabled && aloneSide == side) R.string.tap_action_alone_active
                        else R.string.tap_action_alone_subtitle
                    )
                )
              },
              trailingContent = { Switch(checked = checked, onCheckedChange = null) },
          ) {
            Text(stringResource(R.string.tap_action_alone_title))
          }
        }
        if (aloneEnabled.getValue(side)) {
          item(key = "alone_base_${side.name}") {
            Text(
                stringResource(R.string.tap_action_alone_base_title),
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(top = 8.dp, bottom = 4.dp),
            )
            ConnectedToggleGroup(
                options = BASE_PRESET_OPTIONS,
                selected = baseFor(side, TapProfile.ALONE),
                onSelect = { setBase(side, TapProfile.ALONE, it) },
                modifier = Modifier.padding(bottom = 8.dp),
            )
          }
          gestureRows(side, TapProfile.ALONE)
        }
      }
    }
  }

  pickerFor?.let { (profile, gesture) ->
    // Label as if the side were handed over, since picking any other action would hand it over.
    val handedOver = serviceEnabled && isCustomized(gesture.side, profile)
    val base = baseFor(gesture.side, profile)
    ActionPickerSheet(
        current = actions.getValue(profile to gesture),
        defaultLabel = defaultActionLabel(gesture, base, handedOver, keptOnEarbuds(gesture, base)),
        apps = apps,
        onDismiss = { pickerFor = null },
        onPick = { action ->
          store.setActionFor(gesture, profile, action)
          actions = actions + ((profile to gesture) to action)
          pickerFor = null
          if (serviceEnabled) sync()
        },
    )
  }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun ActionPickerSheet(
    current: TapAction,
    defaultLabel: String,
    apps: List<LaunchableApp>,
    onDismiss: () -> Unit,
    onPick: (TapAction) -> Unit,
) {
  var showingApps by remember { mutableStateOf(false) }
  BackHandler(enabled = showingApps) { showingApps = false }
  ModalBottomSheet(
      onDismissRequest = onDismiss,
      sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
  ) {
    Text(
        stringResource(
            if (showingApps) R.string.tap_action_pick_app_title
            else R.string.tap_action_pick_action_title
        ),
        style = MaterialTheme.typography.titleLarge,
        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
    )
    LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
      if (showingApps) {
        items(apps, key = { it.packageName }) { app ->
          ListItem(
              selected = (current as? TapAction.LaunchApp)?.packageName == app.packageName,
              onClick = { onPick(TapAction.LaunchApp(app.packageName)) },
              leadingContent = {
                Image(
                    bitmap =
                        remember(app.packageName) { app.icon.toBitmap(96, 96).asImageBitmap() },
                    contentDescription = null,
                    modifier = Modifier.size(32.dp),
                )
              },
          ) {
            Text(app.label)
          }
        }
      } else {
        item {
          ListItem(
              selected = current == TapAction.Default,
              onClick = { onPick(TapAction.Default) },
          ) {
            Text(defaultLabel)
          }
        }
        items(PICKABLE_ACTIONS) { action ->
          ListItem(selected = current == action, onClick = { onPick(action) }) {
            Text(stringResource(action.labelRes()))
          }
        }
        item {
          ListItem(
              selected = current is TapAction.LaunchApp,
              onClick = { showingApps = true },
          ) {
            Text(stringResource(R.string.tap_action_launch_app))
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
