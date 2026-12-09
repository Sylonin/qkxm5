package red.piper.wfanc.bluetooth

/**
 * The noise-control record ("NC/ASM inquired type", byte 1 of `0x66`/`0x67`/`0x68`/`0x69`) a model
 * uses. Each model declares exactly one of these as a function type in its support-function list
 * ([Payload.SupportedFunctions]), and Sound Connect 13.4.0 picks the record the same way: `hv.e`
 * maps `FunctionType` `0x6b` to `NcAsmInquiredType` `0x17` and `0x6d` to `0x19`. Record sizes come
 * from its validators, `fn0.f` (exactly 7 bytes) and `fn0.g` (exactly 9 bytes).
 */
enum class NcAsmType(val byteValue: Byte, val functionType: Byte, val recordSize: Int) {
  /**
   * `MODE_NC_ASM_DUAL_NC_MODE_SWITCH_AND_ASM_SEAMLESS`, the WF-1000XM5's record: `[opcode, 0x17,
   * changeStatus, on, mode, focusOnVoice, ambientLevel]`.
   */
  DUAL(0x17, 0x6b, 7),

  /**
   * `MODE_NC_ASM_DUAL_NC_MODE_SWITCH_AND_ASM_SEAMLESS_NA`, the WF-1000XM6's record: [DUAL] plus
   * `[noiseAdaptive, noiseAdaptiveSensitivity]` for its "Auto Ambient Sound" setting. A real XM6
   * (firmware 2.0.5, austin-karren/xmbuds `knowledge/xm6-mdr-reads.md`) declares `0x6d`, answers
   * `66 19` with `67 19 01 01 01 00 14 01 00`, and answers `66 17` with an all-zero record, so
   * asking it for [DUAL] would read as "off".
   */
  DUAL_NOISE_ADAPTATION(0x19, 0x6d, 9);

  companion object {
    fun fromByte(byte: Byte): NcAsmType? = entries.firstOrNull { it.byteValue == byte }

    /**
     * Picks the record a model declared. A model that declares neither gets [DUAL], the record this
     * app has always sent to the WF-1000XM5.
     */
    fun fromSupportedFunctions(functionTypes: Set<Byte>): NcAsmType =
        entries.firstOrNull { it.functionType in functionTypes } ?: DUAL
  }
}

/**
 * Sensitivity of the WF-1000XM6's noise adaptation ("Auto Ambient Sound"). Values from Sound
 * Connect 13.4.0's `v2.table1.ncasm.param.NoiseAdaptiveSensitivity`.
 */
enum class NoiseAdaptiveSensitivity(val byteValue: Byte) {
  STANDARD(0x00),
  HIGH(0x01),
  LOW(0x02);

  companion object {
    fun fromByte(byte: Byte): NoiseAdaptiveSensitivity? = entries.firstOrNull {
      it.byteValue == byte
    }
  }
}

/**
 * Every user setting one NC/ASM record carries. The earbuds replace the whole record on each set,
 * so a mode change must resend the other fields as the earbuds last reported them; Sound Connect
 * does the same (`s20.e.v` builds the `0x19` set from its full current state).
 * [noiseAdaptive]/[noiseAdaptiveSensitivity] exist only in [NcAsmType.DUAL_NOISE_ADAPTATION].
 */
data class NcAsmSettings(
    val mode: AncMode,
    val focusOnVoice: Boolean = false,
    val ambientLevel: Int = 20,
    val noiseAdaptive: Boolean = false,
    val noiseAdaptiveSensitivity: NoiseAdaptiveSensitivity = NoiseAdaptiveSensitivity.STANDARD,
)
