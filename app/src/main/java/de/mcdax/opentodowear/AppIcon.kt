package de.mcdax.opentodowear

import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.RequiresApi

/** The icon in the launcher: the manifest has one entry for each colour, and only one of them is ever on. */
object AppIcon {
    /** The entry's name in the manifest. Not from a class of the app: those are renamed in a release. */
    fun entry(app: String, colour: Accent): String = "$app.icon.${colour.name}"

    /** What the entry of [colour] has to be set to when [chosen] is shown. Only [Look]'s first choice is on in the manifest. */
    fun state(colour: Accent, chosen: Accent): Int = when {
        (colour == chosen) == (colour == Look().appIcon) -> PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        colour == chosen -> PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        else -> PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    }

    /**
     * For when [activity] is no longer on screen: Android closes an activity whose entry is switched off. Not while it only
     * waits for the keyboard, the voice input or a permission, which stand on top of it.
     */
    fun show(activity: Activity, chosen: Accent) {
        // The system draws the start screen before the app runs, so it has to know the colour in advance.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Api31.splash(activity, chosen.splash)
        val tasks = activity.getSystemService(ActivityManager::class.java).appTasks
        if (tasks.any { (it.taskInfo?.numActivities ?: 0) > 1 }) return
        val packages = activity.packageManager
        // The new one first, so that the app never is without an entry.
        for (colour in Accent.entries.sortedBy { it != chosen }) {
            val entry = ComponentName(activity, entry(activity.packageName, colour))
            val state = state(colour, chosen)
            if (packages.getComponentEnabledSetting(entry) != state) {
                packages.setComponentEnabledSetting(entry, state, PackageManager.DONT_KILL_APP)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private object Api31 {
        fun splash(activity: Activity, theme: Int) = activity.splashScreen.setSplashScreenTheme(theme)
    }
}
