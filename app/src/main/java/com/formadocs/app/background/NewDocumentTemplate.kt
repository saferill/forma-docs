package com.formadocs.app.background

import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import com.formadocs.app.R

/** Built-in blank templates shipped in assets/templates/ for creating new files offline. */
enum class NewDocumentTemplate(
    @param:StringRes val labelRes: Int,
    val defaultFileName: String,
    val mimeType: String,
    val assetPath: String,
) {
    DOCX(
        labelRes = R.string.new_doc_word,
        defaultFileName = "Untitled.docx",
        mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        assetPath = "templates/blank.docx",
    ),
    XLSX(
        labelRes = R.string.new_doc_spreadsheet,
        defaultFileName = "Untitled.xlsx",
        mimeType = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        assetPath = "templates/blank.xlsx",
    ),
    PPTX(
        labelRes = R.string.new_doc_presentation,
        defaultFileName = "Untitled.pptx",
        mimeType = "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        assetPath = "templates/blank.pptx",
    ),
    TXT(
        labelRes = R.string.new_doc_text,
        defaultFileName = "Untitled.txt",
        mimeType = "text/plain",
        assetPath = "templates/blank.txt",
    );

    fun writeTo(context: Context, destination: Uri): Boolean =
        try {
            context.assets.open(assetPath).use { input ->
                context.contentResolver.openOutputStream(destination, "wt")?.use { output ->
                    input.copyTo(output)
                    output.flush()
                    true
                } ?: false
            }
        } catch (e: Exception) {
            false
        }
}
