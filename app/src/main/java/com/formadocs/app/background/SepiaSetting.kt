package com.formadocs.app.background

import android.content.Context

/** Persists whether Warm Paper (Sepia) reading comfort mode is enabled. */
object SepiaSetting {

    private const val PREF_SEPIA_ENABLED = "sepia_reading_mode"

    fun isEnabled(context: Context): Boolean =
        AppPreferences.of(context).getBoolean(PREF_SEPIA_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        AppPreferences.of(context).edit().putBoolean(PREF_SEPIA_ENABLED, enabled).apply()
    }
}
