package red.piper.wfanc.tapaction

import red.piper.wfanc.bluetooth.AssignablePreset
import red.piper.wfanc.bluetooth.TapGesture

/** What [TapActionService] does when a [TapGesture] is detected. */
sealed interface TapAction {
  /** Whatever the side's "earbud default" preset does for this gesture; see [nativeReaction]. */
  data object Default : TapAction

  data object DoNothing : TapAction

  data object PlayPause : TapAction

  data object NextTrack : TapAction

  data object PreviousTrack : TapAction

  data object VolumeUp : TapAction

  data object VolumeDown : TapAction

  /** Toggles Noise Cancelling and Ambient Sound, like the earbuds' own noise-control tap. */
  data object SwitchNoiseControl : TapAction

  data object VoiceAssistant : TapAction

  data class LaunchApp(val packageName: String) : TapAction
}

private const val KIND_DEFAULT = "default"
private const val KIND_NOTHING = "nothing"
private const val KIND_PLAY_PAUSE = "play_pause"
private const val KIND_NEXT_TRACK = "next_track"
private const val KIND_PREVIOUS_TRACK = "previous_track"
private const val KIND_VOLUME_UP = "volume_up"
private const val KIND_VOLUME_DOWN = "volume_down"
private const val KIND_SWITCH_NOISE_CONTROL = "switch_noise_control"
private const val KIND_VOICE_ASSISTANT = "voice_assistant"
private const val KIND_LAUNCH_APP = "launch_app"

/**
 * Persisted discriminator for [TapActionStore]; the literals are a storage format, never rename.
 */
internal fun TapAction.storageKind(): String =
    when (this) {
      TapAction.Default -> KIND_DEFAULT
      TapAction.DoNothing -> KIND_NOTHING
      TapAction.PlayPause -> KIND_PLAY_PAUSE
      TapAction.NextTrack -> KIND_NEXT_TRACK
      TapAction.PreviousTrack -> KIND_PREVIOUS_TRACK
      TapAction.VolumeUp -> KIND_VOLUME_UP
      TapAction.VolumeDown -> KIND_VOLUME_DOWN
      TapAction.SwitchNoiseControl -> KIND_SWITCH_NOISE_CONTROL
      TapAction.VoiceAssistant -> KIND_VOICE_ASSISTANT
      is TapAction.LaunchApp -> KIND_LAUNCH_APP
    }

/**
 * Inverse of [storageKind]. A missing [kind] with a [packageName] is a 1.1-era entry, which could
 * only launch apps, so it decodes as [TapAction.LaunchApp] without a migration step.
 */
internal fun decodeTapAction(kind: String?, packageName: String?): TapAction =
    when (kind) {
      null,
      KIND_LAUNCH_APP -> packageName?.let(TapAction::LaunchApp) ?: TapAction.Default
      KIND_NOTHING -> TapAction.DoNothing
      KIND_PLAY_PAUSE -> TapAction.PlayPause
      KIND_NEXT_TRACK -> TapAction.NextTrack
      KIND_PREVIOUS_TRACK -> TapAction.PreviousTrack
      KIND_VOLUME_UP -> TapAction.VolumeUp
      KIND_VOLUME_DOWN -> TapAction.VolumeDown
      KIND_SWITCH_NOISE_CONTROL -> TapAction.SwitchNoiseControl
      KIND_VOICE_ASSISTANT -> TapAction.VoiceAssistant
      else -> TapAction.Default
    }

/**
 * What the earbuds themselves do for a gesture under a given [AssignablePreset]. [emulation] is the
 * [TapAction] that reproduces it on the phone once the side is silenced
 * ([AssignablePreset.NO_FUNCTION]), or null when the phone cannot reproduce it.
 */
enum class NativeReaction(val emulation: TapAction?) {
  PLAY_PAUSE(TapAction.PlayPause),
  NEXT_TRACK(TapAction.NextTrack),
  PREVIOUS_TRACK(TapAction.PreviousTrack),
  SWITCH_NOISE_CONTROL(TapAction.SwitchNoiseControl),
  VOICE_ASSISTANT(TapAction.VoiceAssistant),
  /** Needs press-and-release; telemetry only reports a single `keyXHold` event. */
  QUICK_ATTENTION(null),
  /** Sony-side Spotify Tap/Endel binding, not reachable from this app. */
  QUICK_ACCESS(null),
  NONE(TapAction.DoNothing),
}

/**
 * Per-preset gesture map. Source: Sony WF-1000XM5 Help Guide, "About the touch sensor"
 * (helpguide.sony.net/mdr/2963/v1/en/contents/TP1000781367.html). The WF-1000XM6 Help Guide lists
 * the same factory defaults:
 * helpguide.sony.net/mdr/2985/v1/en/contents/F013_About_the_touch_sensor.html. Confirmed live on
 * the XM5 via `0xc9` telemetry: `keyLTripleTap` is followed by `opPrev` under
 * [AssignablePreset.PLAYBACK_CONTROL]. The Quick Access double/triple-tap assignment comes from
 * Sony's Quick Access help page and is not verified live. Rapid repeated taps are handled
 * separately by [rapidTapVolume].
 */
fun nativeReaction(preset: AssignablePreset?, gesture: TapGesture): NativeReaction {
  val kind = gesture.kind()
  return when (preset) {
    AssignablePreset.PLAYBACK_CONTROL ->
        when (kind) {
          GestureKind.TAP -> NativeReaction.PLAY_PAUSE
          GestureKind.DOUBLE_TAP -> NativeReaction.NEXT_TRACK
          GestureKind.TRIPLE_TAP -> NativeReaction.PREVIOUS_TRACK
          GestureKind.HOLD -> NativeReaction.VOICE_ASSISTANT
        }
    AssignablePreset.AMBIENT_SOUND_CONTROL_QUICK_ACCESS ->
        when (kind) {
          GestureKind.TAP -> NativeReaction.SWITCH_NOISE_CONTROL
          GestureKind.DOUBLE_TAP,
          GestureKind.TRIPLE_TAP -> NativeReaction.QUICK_ACCESS
          GestureKind.HOLD -> NativeReaction.QUICK_ATTENTION
        }
    else -> NativeReaction.NONE
  }
}

/**
 * The volume change the earbuds make for 4+ rapid taps under [preset], or null for none. Live
 * capture: a side running the preset sends `opRepeatVol{Up,Down}Start`, one `opVol{Up,Down}` per
 * step, then `opRepeatVol{Up,Down}End`, all after the fact and with no `key*` record. A side
 * running [AssignablePreset.NO_FUNCTION] sends nothing, so this app cannot detect or emulate the
 * gesture. Only observed with the right earbud on Playback and the left on Noise control, so
 * whether the direction follows the preset or the side is unverified. Every other preset byte tried
 * as a replacement for `NO_FUNCTION` (`0x10`, `0x21`-`0x22`, `0x30`-`0x32`, `0x34`, `0x36`,
 * `0x38`-`0x40`, `0x42`-`0x43`, `0x45`-`0x47`, `0x70`-`0x72`) was rejected: the earbuds kept
 * `0xff`.
 */
fun rapidTapVolume(preset: AssignablePreset?): TapAction? =
    when (preset) {
      AssignablePreset.PLAYBACK_CONTROL -> TapAction.VolumeUp
      AssignablePreset.AMBIENT_SOUND_CONTROL_QUICK_ACCESS -> TapAction.VolumeDown
      else -> null
    }

/** A [TapGesture] without its side. */
internal enum class GestureKind {
  TAP,
  DOUBLE_TAP,
  TRIPLE_TAP,
  HOLD,
}

internal fun TapGesture.kind(): GestureKind =
    when (this) {
      TapGesture.LEFT_TAP,
      TapGesture.RIGHT_TAP -> GestureKind.TAP
      TapGesture.LEFT_DOUBLE_TAP,
      TapGesture.RIGHT_DOUBLE_TAP -> GestureKind.DOUBLE_TAP
      TapGesture.LEFT_TRIPLE_TAP,
      TapGesture.RIGHT_TRIPLE_TAP -> GestureKind.TRIPLE_TAP
      TapGesture.LEFT_HOLD,
      TapGesture.RIGHT_HOLD -> GestureKind.HOLD
    }
