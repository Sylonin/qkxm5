package red.piper.wfanc.bluetooth

private const val PAYLOAD_INIT_REPLY = 0x1
private const val PAYLOAD_BATTERY_LEVEL = 0x23
private const val PAYLOAD_BATTERY_LEVEL_NOTIFY = 0x25
private const val PAYLOAD_ANC_STATUS = 0x67
private const val PAYLOAD_ANC_STATUS_NOTIFY = 0x69

sealed interface EarbudsBattery {
    data class Case(val percent: Int) : EarbudsBattery
    data class Buds(val left: Int, val right: Int) : EarbudsBattery
}

/**
 * A decoded, application-level message from the earbuds, as opposed to the raw [Frame] it
 * arrived in. Only the payload kinds this app acts on are modeled here; anything else parses to
 * `null` and is ignored (see sony-wf1000xm5/src/payload.rs upstream for the full set).
 */
sealed interface Payload {
    data object InitReply : Payload
    data class BatteryLevel(val info: EarbudsBattery) : Payload
    data class AncStatus(val mode: AncMode, val voicePassthrough: Boolean, val ambientLevel: Int) : Payload
}

/** Parses a Command1 frame's payload bytes; payload[0] is itself a payload-type discriminator. */
fun parsePayload(messageType: MessageType, bytes: ByteArray): Payload? {
    if (messageType != MessageType.COMMAND1 || bytes.isEmpty()) return null
    return when (bytes[0].toInt() and 0xff) {
        PAYLOAD_INIT_REPLY -> Payload.InitReply
        PAYLOAD_BATTERY_LEVEL, PAYLOAD_BATTERY_LEVEL_NOTIFY -> parseBatteryLevel(bytes)
        PAYLOAD_ANC_STATUS, PAYLOAD_ANC_STATUS_NOTIFY -> parseAncStatus(bytes)
        else -> null
    }
}

private fun parseBatteryLevel(bytes: ByteArray): Payload.BatteryLevel? {
    if (bytes.size < 5) return null
    val type = BatteryType.fromResponseByte(bytes[1]) ?: return null
    val info = when (type) {
        BatteryType.CASE -> EarbudsBattery.Case(percent = bytes[2].toInt() and 0xff)
        BatteryType.HEADPHONES -> EarbudsBattery.Buds(left = bytes[2].toInt() and 0xff, right = bytes[4].toInt() and 0xff)
    }
    return Payload.BatteryLevel(info)
}

private fun parseAncStatus(bytes: ByteArray): Payload.AncStatus? {
    if (bytes.size < 7) return null
    val mode = when {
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
