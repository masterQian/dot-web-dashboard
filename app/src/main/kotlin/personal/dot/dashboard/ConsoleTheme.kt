package personal.dot.dashboard

import android.app.Activity
import android.content.SharedPreferences
import android.content.res.Configuration

internal class ConsoleTheme(private val activity: Activity, private val preferences: SharedPreferences) {
    val mode: String get() = preferences.getString("themeMode", "system") ?: "system"
    val palette: String get() = preferences.getString("themePalette", "violet") ?: "violet"
    var dark = false
        private set

    fun apply() {
        dark = isDark(activity.resources.configuration)
        activity.setTheme(if (dark) R.style.ConsoleDark else R.style.ConsoleLight)
        val overlay = when (palette) {
            "blue" -> if (dark) R.style.PaletteBlueDark else R.style.PaletteBlueLight
            "green" -> if (dark) R.style.PaletteGreenDark else R.style.PaletteGreenLight
            "rose" -> if (dark) R.style.PaletteRoseDark else R.style.PaletteRoseLight
            else -> if (dark) R.style.PaletteVioletDark else R.style.PaletteVioletLight
        }
        activity.theme.applyStyle(overlay, true)
    }

    fun setMode(value: String) = change("themeMode", mode, value)
    fun setPalette(value: String) = change("themePalette", palette, value)
    fun followsNewConfiguration(config: Configuration): Boolean = isDark(config) != dark

    private fun change(key: String, current: String, next: String) {
        if (current == next) return
        preferences.edit().putString(key, next).apply()
        activity.recreate()
    }

    private fun isDark(config: Configuration): Boolean = when (mode) {
        "light" -> false
        "dark" -> true
        else -> config.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }
}
