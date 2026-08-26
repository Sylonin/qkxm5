package red.piper.wfanc.bluetooth

/**
 * Which battery a `GetBatteryStatus` command asks about. Outgoing requests use [byte]; incoming
 * replies are parsed with [fromResponseByte], which additionally accepts `0x9` as a synonym for
 * [HEADPHONES] since the earbuds echo that byte in some headphone-battery replies.
 */
enum class BatteryType(val byte: Byte) {
    HEADPHONES(0x1),
    CASE(0xa),
    ;

    companion object {
        fun fromResponseByte(byte: Byte): BatteryType? = when (byte.toInt() and 0xff) {
            0x1, 0x9 -> HEADPHONES
            0xa -> CASE
            else -> null
        }
    }
}
