package com.formadocs.app.background

import android.content.Context
import android.net.Uri

/**
 * Remembers the last reading position per document URI in [AppPreferences]:
 * - WebView documents store vertical scroll fraction (0f..1f)
 * - FastPdfView documents store the last visible 0-based page index
 */
object ReadingPositions {

    private const val PREFIX_SCROLL = "reading_scroll_"
    private const val PREFIX_PDF_PAGE = "reading_pdf_page_"

    fun saveScrollFraction(context: Context, uri: Uri, fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        AppPreferences.of(context)
            .edit()
            .putFloat(PREFIX_SCROLL + uri.toString().hashCode(), clamped)
            .apply()
    }

    fun getScrollFraction(context: Context, uri: Uri): Float =
        AppPreferences.of(context).getFloat(PREFIX_SCROLL + uri.toString().hashCode(), 0f)

    fun savePdfPage(context: Context, uri: Uri, pageIndex: Int) {
        AppPreferences.of(context)
            .edit()
            .putInt(PREFIX_PDF_PAGE + uri.toString().hashCode(), pageIndex.coerceAtLeast(0))
            .apply()
    }

    fun getPdfPage(context: Context, uri: Uri): Int =
        AppPreferences.of(context).getInt(PREFIX_PDF_PAGE + uri.toString().hashCode(), 0)
}
