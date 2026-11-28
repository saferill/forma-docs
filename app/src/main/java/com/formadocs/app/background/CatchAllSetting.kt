package com.formadocs.app.background

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/** Enables exactly one manifest alias: all file types or supported document types. */
object CatchAllSetting {

    private const val PREF_CATCH_ALL_ENABLED = "catch_all_enabled"

    private const val CATCH_ALL_COMPONENT = "com.formadocs.app.MainActivity.CATCH_ALL"
    private const val STRICT_CATCH_COMPONENT = "com.formadocs.app.MainActivity.STRICT_CATCH"

    /**
     * Puts the aliases back in the state the stored setting asks for. On every launch, not just the
     * landing screen: an upgrade from different alias defaults is only corrected here, and the app
     * is regularly started straight into a document by an external intent.
     */
    fun applyOnLaunch(context: Context): Boolean {
        val enabled = isEnabled(context)

        apply(context, enabled)

        return enabled
    }

    fun isEnabled(context: Context): Boolean =
        // on unless the user turned it off - the switch on the landing screen is how they do
        AppPreferences.of(context).getBoolean(PREF_CATCH_ALL_ENABLED, true)

    fun setEnabled(context: Context, enabled: Boolean) {
        AppPreferences.of(context).edit().putBoolean(PREF_CATCH_ALL_ENABLED, enabled).apply()

        apply(context, enabled)
    }

    private fun apply(context: Context, enabled: Boolean) {
        toggleComponent(context, CATCH_ALL_COMPONENT, enabled)
        toggleComponent(context, STRICT_CATCH_COMPONENT, !enabled)
    }

    private fun toggleComponent(context: Context, className: String, enabled: Boolean) {
        val newState =
            if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else PackageManager.COMPONENT_ENABLED_STATE_DISABLED

        context.packageManager.setComponentEnabledSetting(
            ComponentName(context, className),
            newState,
            PackageManager.DONT_KILL_APP,
        )
    }
}
