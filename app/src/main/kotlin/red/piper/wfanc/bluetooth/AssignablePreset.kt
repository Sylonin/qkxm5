package red.piper.wfanc.bluetooth

/**
 * A touch-sensor "preset" the earbuds can bind to a whole side (left/right) at once, governing what
 * the gestures on that side ([TapGesture.LEFT_TAP]..[TapGesture.LEFT_HOLD] or the right-side
 * equivalents) locally do, e.g. `PLAYBACK_CONTROL` binds Tap/DoubleTap/TripleTap to
 * Play-Pause/Next/Previous. [byteValue] is the literal wire value, register-accurately extracted
 * from `ProtocolAssignablePreset` in Sony Sound Connect 13.2.1's decompiled APK
 * (`com.sony.songpal.mdr.kmp.tandem.command.v2.table1.system`) and confirmed live: setting param
 * 0x03 (left side) to [PLAYBACK_CONTROL] and back to [AMBIENT_SOUND_CONTROL_QUICK_ACCESS] on real
 * hardware matched the app's own UI exactly.
 *
 * Which presets a model accepts differs, and the touch capability ([TouchCapability]) says which:
 * - The WF-1000XM5 accepts every pair, including [NO_FUNCTION], and rejects `CUSTOM1`/`CUSTOM2`.
 * - The WF-1000XM6 offers [AMBIENT_SOUND_CONTROL_QUICK_ACCESS], [PLAYBACK_CONTROL], [NO_FUNCTION]
 *   and one Custom preset per side ([CUSTOM1] left, [CUSTOM2] right). A Custom preset has no fixed
 *   behaviour: each gesture runs the function stored for it (see [TouchExtSettings]), which can be
 *   [TouchFunction.NO_FUNCTION]. Writing a pair in which neither side is [PLAYBACK_CONTROL] makes
 *   the XM6 ask a question first (see [AlertMessage]).
 *
 * Only three of these ([AMBIENT_SOUND_CONTROL_QUICK_ACCESS], [PLAYBACK_CONTROL], [NO_FUNCTION] via
 * "Not Assigned") are offered by Sound Connect's touch-sensor settings screen; the rest exist in
 * the protocol and firmware but are filtered out of that UI. [NO_FUNCTION] silences every local
 * reaction on that side while [TapGesture] wire events keep firing exactly as before (verified live
 * on an XM5: a `keyLHold` unassigned-gesture event arrived with no paired `op*` local action),
 * making it the way to hand a whole side over to app-defined actions.
 */
enum class AssignablePreset(val byteValue: Byte) {
  AMBIENT_SOUND_CONTROL(0x00),
  VOLUME_CONTROL(0x10),
  PLAYBACK_CONTROL(0x20),
  TRACK_CONTROL(0x21),
  PLAYBACK_CONTROL_VOICE_ASSISTANT_LIMITATION(0x22),
  VOICE_RECOGNITION(0x30),
  GOOGLE_ASSIST(0x31),
  AMAZON_ALEXA(0x32),
  TENCENT_XIAOWEI(0x33),
  MS(0x34),
  AMBIENT_SOUND_CONTROL_QUICK_ACCESS(0x35),
  QUICK_ACCESS(0x36),
  TENCENT_XIAOWEI_Q_MSC(0x37),
  TEAMS(0x38),
  GOOGLE_ASSISTANT_BT_CLASSIC_ONLY(0x39),
  AMAZON_ALEXA_BT_CLASSIC_ONLY(0x40.toByte()),
  TENCENT_XIAOWEI_BT_CLASSIC_ONLY(0x41.toByte()),
  QUICK_ACCESS_BT_CLASSIC_ONLY(0x42.toByte()),
  AMBIENT_SOUND_CONTROL_QUICK_ACCESS_BT_CLASSIC_ONLY(0x43.toByte()),
  TENCENT_XIAOWEI_Q_MSC_BT_CLASSIC_ONLY(0x44.toByte()),
  AMBIENT_SOUND_CONTROL_MIC(0x45.toByte()),
  LISTENING_MODE_QUICK_ACCESS(0x46.toByte()),
  AMBIENT_SOUND_CONTROL_LISTENING_MODE(0x47.toByte()),
  CHAT_MIX(0x70.toByte()),
  CUSTOM1(0x71.toByte()),
  CUSTOM2(0x72.toByte()),
  NO_FUNCTION(0xff.toByte()),
  ;

  companion object {
    fun fromByte(byte: Byte): AssignablePreset? = entries.firstOrNull { it.byteValue == byte }
  }
}
