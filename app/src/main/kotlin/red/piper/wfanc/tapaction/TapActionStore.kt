package red.piper.wfanc.tapaction

import android.content.Context
import red.piper.wfanc.bluetooth.TapGesture

private const val PREFS_NAME = "tap_actions"
private const val KEY_ENABLED = "enabled"

private fun packageKey(gesture: TapGesture) = "pkg_${gesture.name}"

/**
 * Persists which app (by package name) each [TapGesture] should launch, plus whether the background
 * listener ([TapActionService]) is turned on at all. Plain `SharedPreferences`: the whole config is
 * a flag and up to eight package-name strings, not worth a heavier storage layer.
 */
class TapActionStore(context: Context) {
  private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  var enabled: Boolean
    get() = prefs.getBoolean(KEY_ENABLED, false)
    set(value) {
      prefs.edit().putBoolean(KEY_ENABLED, value).apply()
    }

  fun packageFor(gesture: TapGesture): String? = prefs.getString(packageKey(gesture), null)

  fun setPackageFor(gesture: TapGesture, packageName: String?) {
    prefs
        .edit()
        .apply {
          if (packageName == null) {
            remove(packageKey(gesture))
          } else {
            putString(packageKey(gesture), packageName)
          }
        }
        .apply()
  }
}
