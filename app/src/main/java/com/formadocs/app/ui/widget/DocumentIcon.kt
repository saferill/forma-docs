package com.formadocs.app.ui.widget

import androidx.annotation.DrawableRes
import app.opendocument.core.DocumentType
import app.opendocument.core.FileCategory
import app.opendocument.core.FileType
import app.opendocument.core.Odr
import com.formadocs.app.R
import com.formadocs.app.background.MimeTypeResolver

enum class DocumentCategory {
    ALL,
    DOCS,
    SHEETS,
    SLIDES,
    PDF,
    OTHER,
}

/**
 * Prefer core's recorded file type; older entries use its extension lookup without opening files.
 */
object DocumentIcon {

    fun categoryFor(filename: String, detectedType: FileType? = null): DocumentCategory {
        val type =
            detectedType?.takeUnless { it == FileType.UNKNOWN }
                ?: MimeTypeResolver.parseExtension(filename)?.lowercase()?.let {
                    Odr.fileTypeByFileExtension(it)
                }
                ?: return DocumentCategory.OTHER
        if (type == FileType.PORTABLE_DOCUMENT_FORMAT) return DocumentCategory.PDF
        return when (Odr.documentTypeByFileType(type)) {
            DocumentType.TEXT -> DocumentCategory.DOCS
            DocumentType.SPREADSHEET -> DocumentCategory.SHEETS
            DocumentType.PRESENTATION -> DocumentCategory.SLIDES
            else ->
                if (Odr.fileCategoryByFileType(type) == FileCategory.TEXT) DocumentCategory.DOCS
                else DocumentCategory.OTHER
        }
    }

    @DrawableRes
    fun forDocument(filename: String, detectedType: FileType? = null): Int =
        when (categoryFor(filename, detectedType)) {
            DocumentCategory.PDF -> R.drawable.ic_document_pdf
            DocumentCategory.DOCS -> R.drawable.ic_document_text
            DocumentCategory.SHEETS -> R.drawable.ic_document_spreadsheet
            DocumentCategory.SLIDES -> R.drawable.ic_document_presentation
            DocumentCategory.OTHER,
            DocumentCategory.ALL -> R.drawable.ic_description
        }
}
