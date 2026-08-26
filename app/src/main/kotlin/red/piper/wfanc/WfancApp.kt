package red.piper.wfanc

import android.app.Application
import red.piper.wfanc.bluetooth.EarbudsRepository

class WfancApp : Application() {
    val earbudsRepository: EarbudsRepository by lazy { EarbudsRepository(applicationContext) }
}
