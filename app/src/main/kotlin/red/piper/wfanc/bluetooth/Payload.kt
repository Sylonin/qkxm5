package red.piper.wfanc.bluetooth

private const val PAYLOAD_INIT_REPLY = 0x1
private const val PAYLOAD_BATTERY_LEVEL = 0x23
private const val PAYLOAD_BATTERY_LEVEL_NOTIFY = 0x25
private const val PAYLOAD_ANC_STATUS = 0x67
private const val PAYLOAD_ANC_STATUS_NOTIFY = 0x69
private const val PAYLOAD_TAP_TELEMETRY = 0xc9
private const val PAYLOAD_ASSIGNABLE_SETTINGS_RET = 0xf7

/** Only [Command.ASSIGNABLE_SETTINGS_PARAM_ID] carries the combined left/right preset record. */
sealed interface EarbudsBattery {
  data class Case(val percent: Int) : EarbudsBattery

  data class Buds(val left: Int, val right: Int) : EarbudsBattery
}

/**
 * A decoded, application-level message from the earbuds, as opposed to the raw [Frame] it arrived
 * in. Only the payload kinds this app acts on are modeled here; anything else parses to `null` and
 * is ignored (see sony-wf1000xm5/src/payload.rs upstream for the full set).
 */
sealed interface Payload {
  data object InitReply : Payload

  data class BatteryLevel(val info: EarbudsBattery) : Payload

  data class AncStatus(val mode: AncMode, val voicePassthrough: Boolean, val ambientLevel: Int) :
      Payload

  /**
   * A physical touch-sensor gesture was just detected, per the earbuds' own telemetry (dataType
   * `0xc9`). Fires unconditionally regardless of what -- if anything -- [AssignablePreset] binds to
   * it on that side; confirmed live for all eight [TapGesture] values.
   */
  data class TapTriggered(val gesture: TapGesture) : Payload

  /**
   * The presets currently bound to each earbud's touch sensor, in reply to
   * [Command.GetAssignablePresets] or after a [Command.SetAssignablePresets] round-trip.
   */
  data class AssignablePresetsStatus(val left: AssignablePreset?, val right: AssignablePreset?) :
      Payload
}

/** Parses a Command1 frame's payload bytes; payload[0] is itself a payload-type discriminator. */
fun parsePayload(messageType: MessageType, bytes: ByteArray): Payload? {
  if (messageType != MessageType.COMMAND1 || bytes.isEmpty()) return null
  return when (bytes[0].toInt() and 0xff) {
    PAYLOAD_INIT_REPLY -> Payload.InitReply
    PAYLOAD_BATTERY_LEVEL,
    PAYLOAD_BATTERY_LEVEL_NOTIFY -> parseBatteryLevel(bytes)
    PAYLOAD_ANC_STATUS,
    PAYLOAD_ANC_STATUS_NOTIFY -> parseAncStatus(bytes)
    PAYLOAD_TAP_TELEMETRY -> parseTapTelemetry(bytes)
    PAYLOAD_ASSIGNABLE_SETTINGS_RET -> parseAssignablePresetsStatus(bytes)
    else -> null
  }
}

private fun parseBatteryLevel(bytes: ByteArray): Payload.BatteryLevel? {
  if (bytes.size < 5) return null
  val type = BatteryType.fromResponseByte(bytes[1]) ?: return null
  val info =
      when (type) {
        BatteryType.CASE -> EarbudsBattery.Case(percent = bytes[2].toInt() and 0xff)
        BatteryType.HEADPHONES ->
            EarbudsBattery.Buds(left = bytes[2].toInt() and 0xff, right = bytes[4].toInt() and 0xff)
      }
  return Payload.BatteryLevel(info)
}

private fun parseAncStatus(bytes: ByteArray): Payload.AncStatus? {
  if (bytes.size < 7) return null
  val mode =
      when {
        bytes[3].toInt() == 0 -> AncMode.OFF
        bytes[4].toInt() == 0 -> AncMode.NOISE_CANCELLING
        else -> AncMode.AMBIENT_SOUND
      }
  return Payload.AncStatus(
      mode = mode,
      voicePassthrough = bytes[5].toInt() == 1,
      ambientLevel = bytes[6].toInt() and 0xff,
  )
}

/**
 * Decodes a `0xc9` telemetry record's embedded ASCII event name and, if it names a physical gesture
 * (`"keyLTap"`, `"keyRHold"`, ...), returns [Payload.TapTriggered]. Other event names this dataType
 * also carries -- the resulting local operation (`"opPlay"`, `"opNext"`, ...) and unrelated ones
 * (`"rUnitRemove"`/`"rUnitWear"` in-ear detection) -- parse to `null`, since this app only acts on
 * the gesture itself.
 *
 * The length-prefix byte's position varies by record: one byte before the string for `"key*"`
 * records, two for `"op*"`/other records (both shapes were observed live for the same dataType), so
 * both offsets are tried.
 */
private fun parseTapTelemetry(bytes: ByteArray): Payload.TapTriggered? {
  for (lengthPos in intArrayOf(2, 3)) {
    if (bytes.size <= lengthPos) continue
    val length = bytes[lengthPos].toInt() and 0xff
    val start = lengthPos + 1
    if (start + length > bytes.size) continue
    val name = String(bytes, start, length, Charsets.US_ASCII)
    if (name.any { it.code !in 0x21..0x7e }) continue // not a clean ASCII token at this offset
    return TapGesture.fromWireName(name)?.let { Payload.TapTriggered(it) } ?: return null
  }
  return null
}

private fun parseAssignablePresetsStatus(bytes: ByteArray): Payload.AssignablePresetsStatus? {
  if (bytes.size < 5 || bytes[1] != ASSIGNABLE_SETTINGS_PARAM_ID) return null
  return Payload.AssignablePresetsStatus(
      AssignablePreset.fromByte(bytes[3]),
      AssignablePreset.fromByte(bytes[4]),
  )
}
