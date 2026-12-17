package red.piper.wfanc.bluetooth

/**
 * One of the eight physical touch-sensor gestures the WF-1000XM5 can detect per earbud. [wireName]
 * is the literal ASCII event name the earbuds push over the "table1 system" channel (dataType
 * `0xc9`) every time the gesture is physically performed -- unconditionally, regardless of whether
 * that side's [AssignablePreset] actually binds anything to it. Reverse-engineered from a live
 * BLE/RFCOMM capture (see [Payload.TapTriggered]/[parsePayload]) and verified interactively against
 * real hardware: every one of these fired exactly once per matching physical gesture.
 */
enum class TapGesture(val side: EarbudSide, val wireName: String) {
  LEFT_TAP(EarbudSide.LEFT, "keyLTap"),
  LEFT_DOUBLE_TAP(EarbudSide.LEFT, "keyLDoubleTap"),
  LEFT_TRIPLE_TAP(EarbudSide.LEFT, "keyLTripleTap"),
  LEFT_HOLD(EarbudSide.LEFT, "keyLHold"),
  RIGHT_TAP(EarbudSide.RIGHT, "keyRTap"),
  RIGHT_DOUBLE_TAP(EarbudSide.RIGHT, "keyRDoubleTap"),
  RIGHT_TRIPLE_TAP(EarbudSide.RIGHT, "keyRTripleTap"),
  RIGHT_HOLD(EarbudSide.RIGHT, "keyRHold"),
  ;

  companion object {
    fun fromWireName(name: String): TapGesture? = entries.firstOrNull { it.wireName == name }
  }
}

enum class EarbudSide {
  LEFT,
  RIGHT,
}
