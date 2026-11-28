package com.formadocs.app.background

import android.content.Context
import android.net.Uri

/** Persists the set of document URIs the user pinned/starred on the landing screen. */
object PinnedDocuments {

    private const val PREF_PINNED_URIS = "pinned_document_uris"

    fun getAll(context: Context): Set<String> =
        AppPreferences.of(context).getStringSet(PREF_PINNED_URIS, emptySet())?.toSet()
            ?: emptySet()

    fun toggle(context: Context, uri: Uri): Boolean {
        val key = uri.toString()
        val current = getAll(context).toMutableSet()
        val nowPinned = if (current.contains(key)) {
            current.remove(key)
            false
        } else {
            current.add(key)
            true
        }
        AppPreferences.of(context).edit().putStringSet(PREF_PINNED_URIS, current).apply()
        return nowPinned
    }
}
