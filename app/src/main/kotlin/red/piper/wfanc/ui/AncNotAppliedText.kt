package red.piper.wfanc.ui

import androidx.annotation.StringRes
import red.piper.wfanc.R
import red.piper.wfanc.bluetooth.AncNotAppliedReason

/** The text that tells the user why the earbuds kept their noise-control mode. */
@StringRes
internal fun AncNotAppliedReason.messageRes(): Int =
    when (this) {
      AncNotAppliedReason.NO_EARBUD_WORN -> R.string.anc_not_applied_no_earbud
      AncNotAppliedReason.UNAVAILABLE -> R.string.anc_not_applied_unavailable
      AncNotAppliedReason.UNKNOWN -> R.string.anc_not_applied_unknown
    }
