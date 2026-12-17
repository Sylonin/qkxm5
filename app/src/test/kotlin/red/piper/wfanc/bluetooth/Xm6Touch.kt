package red.piper.wfanc.bluetooth

/**
 * Touch-control fixtures of a WF-1000XM6 (firmware 2.0.5). The ext record is the captured reply to
 * `fa 03`. The capability is built from the decoded reply to `f0 03` (the raw hex was not kept), in
 * libmdr's `AssignableSettingsPresetCapability` layout.
 */
internal object Xm6Touch {
  private val CUSTOM_FUNCTIONS = listOf(0x02, 0x20, 0x21, 0x22, 0x23, 0x24, 0x00)
  private val CUSTOM_HOLD_FUNCTIONS = listOf(0x02, 0x20, 0x21, 0x22, 0x23, 0x24, 0x10, 0x00)

  /** Preset `35`: fixed double, triple, hold and repeat; customisable single tap. */
  private fun quickAccess(repeatVolume: Int) =
      listOf(0x35, 4, 1) +
          listOf(0x01, 0x43, 0x02, 0x44, 0x22, 0x10, 0x03, repeatVolume) +
          listOf(0x00, 0x02, 4, 0x01, 0x02, 0x03, 0x04)

  /** Preset `20`: every gesture fixed. */
  private fun playback(repeatVolume: Int) =
      listOf(0x20, 5, 0) +
          listOf(0x00, 0x20, 0x01, 0x21, 0x02, 0x22, 0x21, 0x30, 0x03, repeatVolume)

  /** A Custom preset: customisable only. */
  private fun custom(preset: Int) =
      listOf(preset, 0, 4) +
          listOf(0x00, 0x02, CUSTOM_FUNCTIONS.size) +
          CUSTOM_FUNCTIONS +
          listOf(0x01, 0x23, CUSTOM_FUNCTIONS.size) +
          CUSTOM_FUNCTIONS +
          listOf(0x02, 0x24, CUSTOM_FUNCTIONS.size) +
          CUSTOM_FUNCTIONS +
          listOf(0x22, 0x10, CUSTOM_HOLD_FUNCTIONS.size) +
          CUSTOM_HOLD_FUNCTIONS

  private val NO_FUNCTION_PRESET = listOf(0xff, 1, 0, 0x00, 0x00)

  private fun key(key: Int, default: Int, custom: Int, volume: Int) =
      listOf(key, 0x00, default, 4) +
          quickAccess(volume) +
          playback(volume) +
          custom(custom) +
          NO_FUNCTION_PRESET

  /** The `f1 03` reply: left (key 0, Custom 1) then right (key 1, Custom 2). */
  fun capabilityBytes(): IntArray =
      (listOf(0xf1, 0x03, 2) +
              key(key = 0, default = 0x35, custom = 0x71, volume = 0x24) +
              key(key = 1, default = 0x20, custom = 0x72, volume = 0x23))
          .toIntArray()

  fun capability(): TouchCapability =
      (parsePayload(MessageType.COMMAND1, capabilityBytes().toByteArray())
              as Payload.TouchCapabilityStatus)
          .capability

  /** The captured `fb 03` reply: both Custom presets as the factory ships them. */
  fun originalExtBytes(): IntArray =
      intArrayOf(
          0xfb,
          0x03,
          0x03,
          0x35,
          0x01,
          0x00,
          0x02,
          0x71,
          0x04,
          0x00,
          0x02,
          0x01,
          0x23,
          0x02,
          0x24,
          0x22,
          0x10,
          0x72,
          0x04,
          0x00,
          0x02,
          0x01,
          0x23,
          0x02,
          0x24,
          0x22,
          0x10,
      )

  fun originalExt(): TouchExtSettings =
      (parsePayload(MessageType.COMMAND1, originalExtBytes().toByteArray())
              as Payload.TouchExtStatus)
          .settings

  private fun IntArray.toByteArray() = ByteArray(size) { this[it].toByte() }
}
