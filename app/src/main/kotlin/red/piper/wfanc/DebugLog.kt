package red.piper.wfanc

import android.content.Context
import android.util.Log

private const val PREFS_NAME = "settings"
private const val KEY_DEBUG_LOGGING = "debug_logging"

/**
 * Verbose protocol/gesture logging, off by default and toggled from the main screen. Messages are
 * lambdas so a disabled log never formats frame hex dumps. [init] runs in [WfancApp.onCreate],
 * before any service, tile, or activity can log.
 */
object DebugLog {
  @Volatile
  var enabled: Boolean = false
    private set

  fun init(context: Context) {
    enabled = prefs(context).getBoolean(KEY_DEBUG_LOGGING, false)
  }

  fun setEnabled(context: Context, value: Boolean) {
    prefs(context).edit().putBoolean(KEY_DEBUG_LOGGING, value).apply()
    enabled = value
  }

  inline fun d(tag: String, message: () -> String) {
    if (enabled) Log.d(tag, message())
  }

  private fun prefs(context: Context) =
      context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
