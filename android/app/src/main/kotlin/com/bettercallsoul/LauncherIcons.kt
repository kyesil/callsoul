package com.bettercallsoul

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes

/**
 * The home screen icons to choose from. Each is an activity-alias of MainActivity with its own icon,
 * and exactly one of them is enabled; [Clear], the white one, is the one the manifest enables. Its
 * alias keeps the name it had when it showed the glass icon, which is gone, so that phones that had
 * the glass icon get the white one without losing their home screen entry.
 */
enum class LauncherIcon(val alias: String, @DrawableRes val preview: Int, @StringRes val label: Int) {
    Clear(".LauncherGlass", R.drawable.launcher_clear, R.string.icon_clear),
    Green(".LauncherGreen", R.drawable.launcher_green, R.string.icon_green),
    Blue(".LauncherBlue", R.drawable.launcher_blue, R.string.icon_blue),
    Orange(".LauncherOrange", R.drawable.launcher_orange, R.string.icon_orange),
}

/** The white icon's own alias from before; only ever switched off now, see [LauncherIcons.moveOld]. */
private const val OLD_CLEAR = ".LauncherClear"

object LauncherIcons {
    /** Enables [icon]'s alias and disables the others, without closing the app. */
    fun apply(context: Context, icon: LauncherIcon) {
        val packages = context.packageManager
        // The new one first, so there is never a moment without a launcher entry.
        val ordered = listOf(icon) + LauncherIcon.entries.filter { it != icon }
        for (entry in ordered) {
            val component = ComponentName(context, "com.bettercallsoul" + entry.alias)
            val state = if (entry == icon) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            if (packages.getComponentEnabledSetting(component) != state) {
                runCatching { packages.setComponentEnabledSetting(component, state, PackageManager.DONT_KILL_APP) }
            }
        }
        val old = ComponentName(context, "com.bettercallsoul$OLD_CLEAR")
        if (packages.getComponentEnabledSetting(old) != PackageManager.COMPONENT_ENABLED_STATE_DISABLED) {
            runCatching { packages.setComponentEnabledSetting(old, PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP) }
        }
    }

    /**
     * A phone that chose the white icon before had it on an alias of its own: the white icon moves to
     * its new alias. The glass icon's alias needs nothing; it shows the white icon now.
     */
    fun moveOld(context: Context): Boolean {
        val old = ComponentName(context, "com.bettercallsoul$OLD_CLEAR")
        if (context.packageManager.getComponentEnabledSetting(old) != PackageManager.COMPONENT_ENABLED_STATE_ENABLED) return false
        apply(context, LauncherIcon.Clear)
        return true
    }
}
