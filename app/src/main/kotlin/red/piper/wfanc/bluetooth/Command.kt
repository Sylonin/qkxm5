package red.piper.wfanc.bluetooth

private const val OPCODE_ANC_SET: Byte = 0x68
private const val OPCODE_ANC_STATUS_GET: Byte = 0x66
private const val SUPPORTS_AMBIENT_SOUND_CONTROL_2: Byte = 0x17
private const val OPCODE_GET_BATTERY_STATUS: Byte = 0x22

/**
 * A command the phone can send to the earbuds over the Sony V2 protocol. Opcodes and wire
 * layouts are taken from https://github.com/usering-around/sony-wf1000xm5-controller
 * (sony-wf1000xm5/src/command.rs), which reverse-engineered them from Sony's own app.
 */
sealed interface Command {
    val messageType: MessageType
    fun payload(): ByteArray

    /** Handshake sent immediately after opening the socket; must be ack'd before anything else. */
    data object Init : Command {
        override val messageType = MessageType.COMMAND1
        override fun payload() = byteArrayOf(0, 0)
    }

    /** Acknowledges a frame the earbuds sent us, identified by its sequence number. */
    data class Ack(val respondingToSeq: Int) : Command {
        override val messageType = MessageType.ACK
        override fun payload() = ByteArray(0)
    }

    data class SetAnc(
        val mode: AncMode,
        val ambientVoicePassthrough: Boolean = false,
        val ambientLevel: Int = 20,
    ) : Command {
        init {
            require(ambientLevel in 0..20) { "ambientLevel must be within 0..20, was $ambientLevel" }
        }

        override val messageType = MessageType.COMMAND1
        override fun payload() = byteArrayOf(
            OPCODE_ANC_SET,
            SUPPORTS_AMBIENT_SOUND_CONTROL_2,
            1, // "dragging ambient slider" flag: always false, this app only sends discrete modes
            if (mode == AncMode.OFF) 0 else 1,
            if (mode == AncMode.AMBIENT_SOUND) 1 else 0,
            if (ambientVoicePassthrough) 1 else 0,
            ambientLevel.toByte(),
        )
    }

    data object GetAncStatus : Command {
        override val messageType = MessageType.COMMAND1
        override fun payload() = byteArrayOf(OPCODE_ANC_STATUS_GET, SUPPORTS_AMBIENT_SOUND_CONTROL_2)
    }

    data class GetBatteryStatus(val batteryType: BatteryType) : Command {
        override val messageType = MessageType.COMMAND1
        override fun payload() = byteArrayOf(OPCODE_GET_BATTERY_STATUS, batteryType.byte)
    }
}

/**
 * Serializes [command] into a full wire frame. [seqNumber] is the outbound sequence counter used
 * for ordinary commands; acknowledgements instead echo (1 - the sequence number of the frame
 * they're responding to), per the protocol's ack convention.
 */
fun buildCommand(command: Command, seqNumber: Int): ByteArray {
    val seq = when (command) {
        is Command.Ack -> (1 - command.respondingToSeq).mod(256)
        else -> seqNumber
    }
    return encodeFrame(command.messageType, seq, command.payload())
}
