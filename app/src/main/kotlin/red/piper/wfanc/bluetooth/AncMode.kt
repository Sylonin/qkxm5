package red.piper.wfanc.bluetooth

/** The three noise-control modes the WF-1000XM5 and WF-1000XM6 support. */
enum class AncMode {
  OFF,
  NOISE_CANCELLING,
  AMBIENT_SOUND,
}

/**
 * Cycles Off -> Noise Cancelling -> Ambient Sound -> Off, the order the quick settings tile
 * advances through on each tap.
 */
fun AncMode.next(): AncMode =
    when (this) {
      AncMode.OFF -> AncMode.NOISE_CANCELLING
      AncMode.NOISE_CANCELLING -> AncMode.AMBIENT_SOUND
      AncMode.AMBIENT_SOUND -> AncMode.OFF
    }
