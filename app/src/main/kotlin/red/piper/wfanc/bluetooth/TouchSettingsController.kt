package red.piper.wfanc.bluetooth

import android.util.Log
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import red.piper.wfanc.DebugLog

private const val TAG = "TouchSettings"

/**
 * How long a write waits for the earbuds' own notify before it reads the value back anyway. The XM6
 * sends `f9 03` after every preset write, applied or refused, usually within a few hundred
 * milliseconds; a question it asks first (see [TouchSettingsController.answerQuestion]) adds a
 * round trip.
 */
internal const val TOUCH_NOTIFY_TIMEOUT_MS = 2_000L

/** What the app knows of the earbuds' touch controls; a `null` field is unknown. */
data class TouchState(
    val left: AssignablePreset? = null,
    val right: AssignablePreset? = null,
    val capability: TouchCapability? = null,
    val ext: TouchExtSettings? = null,
    val voiceAssistant: VoiceAssistant? = null,
) {
  fun preset(side: EarbudSide): AssignablePreset? =
      when (side) {
        EarbudSide.LEFT -> left
        EarbudSide.RIGHT -> right
      }
}

/**
 * What a touch write should leave on the earbuds. [restoredPresets] names the presets whose
 * [extChanges] put the user's own entry back; the saved copy is dropped once the earbuds confirm.
 */
data class TouchTarget(
    val left: AssignablePreset,
    val right: AssignablePreset,
    val extChanges: List<TouchExtChange> = emptyList(),
    val restoredPresets: Set<AssignablePreset> = emptySet(),
)

/** What the earbuds report after a touch write. [applied] is true only if they run the target. */
data class TouchApplyResult(
    val applied: Boolean,
    val left: AssignablePreset?,
    val right: AssignablePreset?,
)

/**
 * What the app must remember across restarts to give the earbuds' own settings back. The WF-1000XM6
 * turns the voice assistant off when no side is on Playback Control, and only an explicit write
 * turns it back on. A Custom preset's gesture functions belong to the user, so the app keeps their
 * original entry while it uses the preset for its own gestures.
 */
interface TouchMemory {
  var savedVoiceAssistant: VoiceAssistant?

  fun savedExtEntry(preset: AssignablePreset): TouchExtPreset?

  /** Stores [entry] for [preset], or forgets it when [entry] is `null`. */
  fun setSavedExtEntry(preset: AssignablePreset, entry: TouchExtPreset?)
}

/**
 * Keeps the touch state of one connection current and writes it. One instance serves the repository
 * for its whole life; [reset] runs when a new session starts.
 *
 * A write is confirmed from the earbuds' data, never assumed: ext entries first (`fc 03`), then the
 * preset pair (`f8 03`), the order Sound Connect uses, then the earbuds' notify and a read-back
 * decide the result. While a write is pending the WF-1000XM6 may ask whether it may switch the
 * voice assistant off ([AlertMessage.voiceAssistantDisableCautions]); the user chose to allow that.
 * Every other question is declined.
 */
internal class TouchSettingsController(private val scope: CoroutineScope) {
  private val _state = MutableStateFlow(TouchState())
  val state: StateFlow<TouchState> = _state.asStateFlow()

  private val writeMutex = Mutex()
  private val refreshMutex = Mutex()

  // Each optional read is tried once per session, so a model that does not answer it costs the
  // request timeout once and not on every sync.
  private var capabilityTried = false
  private var extTried = false
  private var voiceAssistantTried = false

  /** Set only while [apply] runs; its presence is what allows answering "yes" to a question. */
  @Volatile private var pendingMemory: TouchMemory? = null

  fun reset() {
    _state.value = TouchState()
    capabilityTried = false
    extTried = false
    voiceAssistantTried = false
  }

  private fun update(change: (TouchState) -> TouchState) = _state.update(change)

  /** Feeds one payload from the connection's collector into the state; answers alerts. */
  fun onPayload(connection: EarbudsConnection, payload: Payload) {
    when (payload) {
      is Payload.AssignablePresetsStatus ->
          update { it.copy(left = payload.left, right = payload.right) }
      is Payload.TouchCapabilityStatus -> update { it.copy(capability = payload.capability) }
      is Payload.TouchExtStatus -> update { it.copy(ext = payload.settings) }
      is Payload.VoiceAssistantStatus -> update { it.copy(voiceAssistant = payload.value) }
      is Payload.AlertNotified -> onAlert(connection, payload)
      else -> Unit
    }
  }

  /**
   * Reads the live presets, and, when the model lists the functions, the capability, the ext
   * settings and the voice assistant setting if this session has none yet. A failed optional read
   * only leaves that part unknown.
   */
  suspend fun refresh(
      connection: EarbudsConnection,
      capabilitySupported: Boolean,
      voiceAssistantSupported: Boolean,
  ) = refreshMutex.withLock {
    readPresets(connection)
    if (capabilitySupported) {
      if (!capabilityTried) {
        softRead { readCapability(connection) }
        capabilityTried = true
      }
      if (!extTried) {
        softRead { readExt(connection) }
        extTried = true
      }
    }
    if (voiceAssistantSupported && !voiceAssistantTried) {
      softRead { readVoiceAssistant(connection) }
      voiceAssistantTried = true
    }
  }

  /**
   * Makes the earbuds run [target]. Returns what they report afterwards. A step that the earbuds
   * silently refuse shows up as `applied = false`; a lost connection throws.
   */
  suspend fun apply(
      connection: EarbudsConnection,
      target: TouchTarget,
      memory: TouchMemory,
  ): TouchApplyResult = writeMutex.withLock {
    pendingMemory = memory
    try {
      doApply(connection, target, memory)
    } finally {
      pendingMemory = null
    }
  }

  private suspend fun doApply(
      connection: EarbudsConnection,
      target: TouchTarget,
      memory: TouchMemory,
  ): TouchApplyResult {
    val livePresets = readPresets(connection)
    var extOk = true
    if (target.extChanges.isNotEmpty()) {
      val liveExt = readExt(connection)
      if (!liveExt.satisfies(target.extChanges)) {
        val changed = liveExt.applying(target.extChanges)
        if (changed == null) {
          Log.w(TAG, "the earbuds do not list every gesture to change: ${target.extChanges}")
          extOk = false
        } else {
          // Keep the user's entry before the first change, so it can be put back later.
          for (preset in target.extChanges.map { it.preset }.toSet() - target.restoredPresets) {
            if (memory.savedExtEntry(preset) == null) {
              liveExt.entry(preset)?.let { memory.setSavedExtEntry(preset, it) }
            }
          }
          writeAndAwait(connection, Command.SetTouchExtSettings(changed)) {
            it is Payload.TouchExtStatus && it.notify
          }
        }
      }
    }

    if (extOk && (livePresets.left != target.left || livePresets.right != target.right)) {
      writeAndAwait(connection, Command.SetAssignablePresets(target.left, target.right)) {
        it is Payload.AssignablePresetsStatus && it.notify
      }
    }

    val now = readPresets(connection)
    if (target.extChanges.isNotEmpty() && extOk) {
      extOk = readExt(connection).satisfies(target.extChanges)
    }
    val applied = extOk && now.left == target.left && now.right == target.right
    if (applied) {
      for (preset in target.restoredPresets) memory.setSavedExtEntry(preset, null)
    } else {
      Log.w(TAG, "touch write not applied: wanted $target, earbuds run $now")
    }

    restoreVoiceAssistant(connection, memory, now)
    return TouchApplyResult(applied, now.left, now.right)
  }

  /**
   * If the app switched the voice assistant off earlier, puts it back once a side is on Playback
   * Control again: it writes the saved value and waits for the earbuds to confirm. A value some
   * other client already restored is just forgotten.
   */
  private suspend fun restoreVoiceAssistant(
      connection: EarbudsConnection,
      memory: TouchMemory,
      presets: Payload.AssignablePresetsStatus,
  ) {
    val saved = memory.savedVoiceAssistant ?: return
    val current = readVoiceAssistant(connection)
    if (!current.isOff) {
      memory.savedVoiceAssistant = null
      return
    }
    val playbackOn =
        presets.left == AssignablePreset.PLAYBACK_CONTROL ||
            presets.right == AssignablePreset.PLAYBACK_CONTROL
    if (!playbackOn) return
    writeAndAwait(connection, Command.SetVoiceAssistant(saved)) {
      it is Payload.VoiceAssistantStatus && it.notify
    }
    if (readVoiceAssistant(connection) == saved) {
      memory.savedVoiceAssistant = null
    } else {
      Log.w(TAG, "the earbuds did not take the saved voice assistant setting back")
    }
  }

  private fun onAlert(connection: EarbudsConnection, alert: Payload.AlertNotified) {
    when (alert.actionType) {
      AlertActionType.POSITIVE_NEGATIVE ->
          scope.launch { runCatching { answerQuestion(connection, alert.alert) } }
      // Sound Connect shows these alerts and sends no reply for CONFIRMATION_ONLY, and libmdr
      // handles only POSITIVE_NEGATIVE, so there is nothing to answer.
      AlertActionType.CONFIRMATION_ONLY,
      AlertActionType.POSITIVE_CONFIRMATION_WITH_REPLY,
      null ->
          DebugLog.d(TAG) {
            "alert 0x%02x needs no answer: %s".format(alert.alert, alert.actionType)
          }
    }
  }

  /**
   * Answers an alert that asks a question. "Yes" only for a voice assistant caution while this
   * app's own write is pending, and only once the assistant's current value is known and saved.
   */
  private suspend fun answerQuestion(connection: EarbudsConnection, alert: Int) {
    val memory = pendingMemory
    var positive = false
    if (memory != null && alert in AlertMessage.voiceAssistantDisableCautions) {
      positive = rememberVoiceAssistant(connection, memory)
    }
    Log.i(TAG, "alert 0x%02x answered %s".format(alert, if (positive) "POSITIVE" else "NEGATIVE"))
    connection.send(Command.AnswerAlert(alert, positive))
  }

  /** Saves the assistant's current value unless it is already off; false if it is unknown. */
  private suspend fun rememberVoiceAssistant(
      connection: EarbudsConnection,
      memory: TouchMemory,
  ): Boolean {
    val read: VoiceAssistant? =
        try {
          readVoiceAssistant(connection)
        } catch (e: IOException) {
          Log.w(TAG, "could not read the voice assistant setting", e)
          _state.value.voiceAssistant
        }
    val current = read ?: return false
    if (!current.isOff) memory.savedVoiceAssistant = current
    return true
  }

  private suspend fun readPresets(connection: EarbudsConnection): Payload.AssignablePresetsStatus {
    val status =
        connection.request<Payload.AssignablePresetsStatus>(Command.GetAssignablePresets) {
          !it.notify
        }
    update { it.copy(left = status.left, right = status.right) }
    return status
  }

  private suspend fun readCapability(connection: EarbudsConnection) {
    val status = connection.request<Payload.TouchCapabilityStatus>(Command.GetTouchCapability)
    update { it.copy(capability = status.capability) }
  }

  private suspend fun readExt(connection: EarbudsConnection): TouchExtSettings {
    val status =
        connection.request<Payload.TouchExtStatus>(Command.GetTouchExtSettings) { !it.notify }
    update { it.copy(ext = status.settings) }
    return status.settings
  }

  private suspend fun readVoiceAssistant(connection: EarbudsConnection): VoiceAssistant {
    val status =
        connection.request<Payload.VoiceAssistantStatus>(Command.GetVoiceAssistant) { !it.notify }
    update { it.copy(voiceAssistant = status.value) }
    return status.value
  }

  /** Runs an optional read; a missing or bad reply only leaves that part of the state unknown. */
  private suspend fun softRead(read: suspend () -> Unit) {
    try {
      read()
    } catch (e: IOException) {
      Log.w(TAG, "optional touch read failed", e)
    }
  }

  /**
   * Sends [command] and waits up to [TOUCH_NOTIFY_TIMEOUT_MS] for a payload matching [accept]. The
   * subscription exists before the command goes out, so the notify cannot be missed. No notify in
   * time is not an error: the caller reads the value back.
   */
  private suspend fun writeAndAwait(
      connection: EarbudsConnection,
      command: Command,
      accept: (Payload) -> Boolean,
  ) {
    withTimeoutOrNull(TOUCH_NOTIFY_TIMEOUT_MS) {
      connection.payloads.onSubscription { connection.send(command) }.first(accept)
    }
  }
}
