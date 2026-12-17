package red.piper.wfanc.bluetooth

import java.io.IOException

/** Why the earbuds left the noise-control mode as it was. */
enum class AncNotAppliedReason {
  /** No earbud is in an ear; the WF-1000XM6 drops noise-control writes then. */
  NO_EARBUD_WORN,

  /**
   * The earbuds reported that noise control cannot be used right now ([Payload.AncAvailability]).
   */
  UNAVAILABLE,

  /** The earbuds gave no reason. */
  UNKNOWN,
}

/**
 * The earbuds accepted a noise-control write but did not switch to [requested]; [actual] is what
 * they report now, or `null` if they did not answer the read-back. Callers show [reason] to the
 * user instead of a mode that never took effect.
 */
class AncNotAppliedException(
    val requested: AncMode,
    val actual: AncMode?,
    val reason: AncNotAppliedReason,
) : IOException("the earbuds run $actual, not $requested ($reason)")

/**
 * Picks the most helpful [AncNotAppliedReason]. One worn earbud is no reason: a WF-1000XM6 with one
 * earbud worn switches itself to Ambient Sound, but still applies a request for Noise Cancelling
 * (tested on firmware 2.0.5, with the other earbud in its case and with it just out of the ear).
 */
fun ancNotAppliedReason(wearing: WearState, available: Boolean?): AncNotAppliedReason =
    when {
      wearing.noneWorn -> AncNotAppliedReason.NO_EARBUD_WORN
      available == false -> AncNotAppliedReason.UNAVAILABLE
      else -> AncNotAppliedReason.UNKNOWN
    }
