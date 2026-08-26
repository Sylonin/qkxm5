package red.piper.wfanc.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import red.piper.wfanc.R

/** A label/percentage line shared by [MainActivity]'s battery card and [BatteryInfoActivity]'s panel. */
@Composable
fun BatteryRow(label: String, percent: Int?) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(label)
        Text(percent?.let { "$it%" } ?: stringResource(R.string.battery_unknown))
    }
}
