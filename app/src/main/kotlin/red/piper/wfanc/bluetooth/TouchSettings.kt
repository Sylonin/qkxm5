package red.piper.wfanc.bluetooth

/*
 * Wire model of the table1 "assignable settings" (SystemInquiredType 0x03): what each touch sensor
 * can be bound to (the capability), and the per-gesture functions of the Custom presets (the ext
 * settings). Byte values come from libmdr (MIT, `ProtocolV2T1.hpp`: `Action`, `Function`, `Key`,
 * `Type`) and were confirmed against a real WF-1000XM6, see AGENTS.md.
 */

/** The gesture an ext setting or capability entry is about (libmdr `Action`). */
enum class TouchAction(val byteValue: Byte) {
  SINGLE_TAP(0x00),
  DOUBLE_TAP(0x01),
  TRIPLE_TAP(0x02),
  REPEAT_TAP(0x03),
  SINGLE_TAP_AND_HOLD(0x10),
  DOUBLE_TAP_AND_HOLD(0x11),
  LONG_PRESS_THEN_ACTIVATE(0x21),
  LONG_PRESS_DURING_ACTIVATE(0x22),
  ;

  companion object {
    fun fromByte(byte: Byte): TouchAction? = entries.firstOrNull { it.byteValue == byte }
  }
}

/** What a gesture does on the earbuds (libmdr `Function`). */
enum class TouchFunction(val byteValue: Byte) {
  NO_FUNCTION(0x00),
  NC_ASM_OFF(0x01),
  NC_ASM(0x02),
  NC_OFF(0x03),
  ASM_OFF(0x04),
  QUICK_ATTENTION(0x10),
  NC_OPTIMIZER(0x11),
  PLAY_PAUSE(0x20),
  NEXT_TRACK(0x21),
  PREV_TRACK(0x22),
  VOLUME_UP(0x23),
  VOLUME_DOWN(0x24),
  VOICE_RECOGNITION(0x30),
  GET_YOUR_NOTIFICATION(0x31),
  TALK_TO_GOOGLE_ASSISTANT(0x32),
  STOP_GOOGLE_ASSISTANT(0x33),
  VOICE_INPUT_CANCEL(0x34),
  TALK_TO_TENCENT_XIAOWEI(0x35),
  CANCEL_VOICE_RECOGNITION(0x36),
  VOICE_INPUT_AMAZON_ALEXA(0x37),
  CANCEL_AMAZON_ALEXA(0x38),
  CANCEL_TENCENT_XIAOWEI(0x39),
  NEXT_TRACK_STOP_GEMINI_LIVE(0x3a),
  PREV_TRACK_STOP_GEMINI_LIVE(0x3b),
  LAUNCH_MLP(0x40),
  TALK_TO_YOUR_MLP(0x41),
  SPTF_ONE_TOUCH(0x42),
  QUICK_ACCESS1(0x43),
  QUICK_ACCESS2(0x44),
  TALK_TO_TENCENT_XIAOWEI_CANCEL(0x45),
  Q_MSC_ONE_TOUCH(0x46),
  TEAMS(0x47),
  TEAMS_VOICE_SKILLS(0x48),
  NC_NCSS_ASM_OFF(0x50),
  NC_NCSS_ASM(0x51),
  NC_NCSS_OFF(0x52),
  NCSS_ASM_OFF(0x53),
  NC_NCSS(0x54),
  NCSS_ASM(0x55),
  NCSS_OFF(0x56),
  AMB_SETTING(0x57),
  STANDARD_VOICE_SOUND(0x58),
  LISTENING_MODE(0x59),
  MIC_MUTE(0x70),
  GAME_UP(0x71),
  CHAT_UP(0x72),
  ;

  companion object {
    fun fromByte(byte: Byte): TouchFunction? = entries.firstOrNull { it.byteValue == byte }
  }
}

/** Which physical control a capability record describes (libmdr `Key`). */
enum class TouchKey(val byteValue: Byte) {
  LEFT_SIDE(0x00),
  RIGHT_SIDE(0x01),
  CUSTOM(0x02),
  C(0x03),
  NC_AMB_KEY(0x04),
  NC_AMBIENT_KEY(0x05),
  ;

  companion object {
    fun fromByte(byte: Byte): TouchKey? = entries.firstOrNull { it.byteValue == byte }

    fun of(side: EarbudSide): TouchKey =
        when (side) {
          EarbudSide.LEFT -> LEFT_SIDE
          EarbudSide.RIGHT -> RIGHT_SIDE
        }
  }
}

/** The kind of control a capability record describes (libmdr `Type`). */
enum class TouchKeyType(val byteValue: Byte) {
  TOUCH_SENSOR(0x00),
  BUTTON(0x01),
  FACE_TAP(0x02),
  ;

  companion object {
    fun fromByte(byte: Byte): TouchKeyType? = entries.firstOrNull { it.byteValue == byte }
  }
}

/** One gesture and the function it runs: a fixed capability entry or an ext setting. */
data class TouchActionEntry(val action: TouchAction, val function: TouchFunction)

/** A gesture the user may rebind within a preset, with its default and the functions on offer. */
data class TouchCustomisableAction(
    val action: TouchAction,
    val defaultFunction: TouchFunction,
    val functions: List<TouchFunction>,
)

/** What one preset does on one touch sensor: fixed gestures plus customisable ones. */
data class TouchPresetCapability(
    val preset: AssignablePreset,
    val fixedActions: List<TouchActionEntry>,
    val customisableActions: List<TouchCustomisableAction>,
) {
  fun customisable(action: TouchAction): TouchCustomisableAction? =
      customisableActions.firstOrNull {
        it.action == action
      }
}

/** One touch sensor: its default preset and every preset it offers. */
data class TouchKeyCapability(
    val key: TouchKey,
    val type: TouchKeyType,
    val defaultPreset: AssignablePreset,
    val presets: List<TouchPresetCapability>,
) {
  fun preset(preset: AssignablePreset): TouchPresetCapability? = presets.firstOrNull {
    it.preset == preset
  }
}

/**
 * The whole touch capability, in reply to [Command.GetTouchCapability]. A model without Custom
 * presets (the WF-1000XM5, as far as is known) offers none, and [forSide] then finds nothing the
 * app could use.
 */
data class TouchCapability(val keys: List<TouchKeyCapability>) {
  fun forSide(side: EarbudSide): TouchKeyCapability? = keys.firstOrNull {
    it.key == TouchKey.of(side)
  }
}

/** The gesture functions stored for one preset (ext settings). */
data class TouchExtPreset(val preset: AssignablePreset, val actions: List<TouchActionEntry>) {
  fun function(action: TouchAction): TouchFunction? =
      actions.firstOrNull { it.action == action }?.function
}

/** One function to store for one gesture of one preset. */
data class TouchExtChange(
    val preset: AssignablePreset,
    val action: TouchAction,
    val function: TouchFunction,
)

/**
 * Every preset's per-gesture functions, as the earbuds report them in [Payload.TouchExtStatus] and
 * as [Command.SetTouchExtSettings] writes them. A write replaces the whole list, so a change starts
 * from a fresh read and keeps every other entry as it was.
 */
data class TouchExtSettings(val presets: List<TouchExtPreset>) {
  fun entry(preset: AssignablePreset): TouchExtPreset? = presets.firstOrNull { it.preset == preset }

  fun function(preset: AssignablePreset, action: TouchAction): TouchFunction? =
      entry(preset)?.function(action)

  /** True if every change is already stored. */
  fun satisfies(changes: List<TouchExtChange>): Boolean = changes.all {
    function(it.preset, it.action) == it.function
  }

  /**
   * A copy with [changes] applied, or `null` if one of them names a preset or gesture the earbuds
   * did not list: adding a new pair is not something any known capture shows.
   */
  fun applying(changes: List<TouchExtChange>): TouchExtSettings? {
    var result = this
    for (change in changes) {
      val entry = result.entry(change.preset) ?: return null
      if (entry.actions.none { it.action == change.action }) return null
      val updated =
          entry.copy(
              actions =
                  entry.actions.map {
                    if (it.action == change.action) it.copy(function = change.function) else it
                  }
          )
      result = result.copy(presets = result.presets.map { if (it === entry) updated else it })
    }
    return result
  }
}

/**
 * The voice assistant setting (libmdr `VoiceAssistant`, SystemInquiredType 0x04). Kept as the raw
 * byte so a value this app does not know can still be saved and written back unchanged.
 */
@JvmInline
value class VoiceAssistant(val byteValue: Byte) {
  /** `0xff` (NO_FUNCTION): the assistant is switched off. */
  val isOff: Boolean
    get() = this == OFF

  companion object {
    val OFF = VoiceAssistant(0xff.toByte())
    val VOICE_RECOGNITION = VoiceAssistant(0x30)
  }
}

/** Who answers an alert (libmdr `AlertActionType`). */
enum class AlertActionType(val byteValue: Byte) {
  CONFIRMATION_ONLY(0x00),
  POSITIVE_NEGATIVE(0x01),
  POSITIVE_CONFIRMATION_WITH_REPLY(0x02),
  ;

  companion object {
    fun fromByte(byte: Byte): AlertActionType? = entries.firstOrNull { it.byteValue == byte }
  }
}

/**
 * The alert message types this app treats specially (libmdr `AlertMessageType`). The four "disable
 * voice assistant" cautions are the questions the WF-1000XM6 asks before it accepts a preset pair
 * in which no side is on Playback Control.
 */
object AlertMessage {
  const val DISABLE_VOICE_ASSISTANT_BUTTON = 0x0e
  const val DISABLE_VOICE_ASSISTANT_SENSOR = 0x0f
  const val DISABLE_VOICE_ASSISTANT_AND_RECONNECT_BUTTON = 0x10
  const val DISABLE_VOICE_ASSISTANT_AND_RECONNECT_SENSOR = 0x11

  val voiceAssistantDisableCautions: Set<Int> =
      setOf(
          DISABLE_VOICE_ASSISTANT_BUTTON,
          DISABLE_VOICE_ASSISTANT_SENSOR,
          DISABLE_VOICE_ASSISTANT_AND_RECONNECT_BUTTON,
          DISABLE_VOICE_ASSISTANT_AND_RECONNECT_SENSOR,
      )
}

/**
 * Whether each earbud is in an ear. A `null` side is unknown. [noneWorn] is `true` only when both
 * sides are known to be out.
 */
data class WearState(val left: Boolean?, val right: Boolean?) {
  val noneWorn: Boolean
    get() = left == false && right == false

  fun with(side: EarbudSide, worn: Boolean): WearState =
      when (side) {
        EarbudSide.LEFT -> copy(left = worn)
        EarbudSide.RIGHT -> copy(right = worn)
      }

  companion object {
    val UNKNOWN = WearState(null, null)

    /**
     * Maps libmdr's `WearingStatusCode` (Table 2, `WEARING_STATUS_CHECKER`): 0 normal (both in), 1
     * illegal, 2 left not worn, 3 right not worn, 4 both not worn.
     */
    fun fromCode(code: Int): WearState? =
        when (code) {
          0 -> WearState(left = true, right = true)
          1 -> UNKNOWN
          2 -> WearState(left = false, right = true)
          3 -> WearState(left = true, right = false)
          4 -> WearState(left = false, right = false)
          else -> null
        }
  }
}

/** The control channel the earbuds ask us to use next (libmdr `ConnectionType`). */
enum class ControlTransport(val byteValue: Byte) {
  SPP(0x00),
  BLE_GATT(0x01),
  ;

  companion object {
    fun fromByte(byte: Byte): ControlTransport? = entries.firstOrNull { it.byteValue == byte }
  }
}
