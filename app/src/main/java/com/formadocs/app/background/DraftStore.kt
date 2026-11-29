package com.formadocs.app.background

import java.io.File
import java.io.StringReader
import java.io.StringWriter
import java.util.Properties
import java.util.UUID

/**
 * Private, versioned storage for pending edit payloads in `filesDir/drafts` so large payloads are
 * never placed in Android `Bundle` (avoiding TransactionTooLargeException during theme changes,
 * Activity recreation, or Save As picker round-trips).
 *
 * Security & safety invariants:
 * - Refuses to persist drafts for password-protected / encrypted documents (never writes plaintext
 *   edits of encrypted docs to disk and never stores document passwords).
 * - Never auto-overwrites user documents on restore; callers only restore pending save state or
 *   prompt the user explicitly.
 * - Handles storage-full / I/O errors gracefully by returning null rather than crashing lifecycle.
 */
object DraftStore {

    const val DRAFTS_DIR_NAME = "drafts"
    const val FORMAT_VERSION = 1

    data class Draft(
        val id: String,
        val displayName: String,
        val payload: String,
        val updatedAtMs: Long,
    )

    /**
     * Atomically writes [payload] to `draft_<uuid>.json` inside [draftsDir].
     * Returns the small draft ID (safe to store in a Bundle), or null if [isEncrypted] is true,
     * [payload] is blank, or storage I/O fails (e.g. ENOSPC).
     */
    fun saveDraft(
        draftsDir: File,
        payload: String,
        displayNameHint: String?,
        isEncrypted: Boolean,
        existingDraftId: String? = null,
        onLog: (Throwable) -> Unit = {},
    ): String? {
        if (isEncrypted || payload.isBlank()) return null

        val id =
            existingDraftId?.takeIf { isValidId(it) }
                ?: UUID.randomUUID().toString()
        val dest = File(draftsDir, "draft_$id.meta")
        val props =
            Properties().apply {
                setProperty("v", FORMAT_VERSION.toString())
                setProperty("id", id)
                setProperty("displayName", RecoveryJournal.sanitizeDisplayName(displayNameHint))
                setProperty("updatedAtMs", System.currentTimeMillis().toString())
                setProperty("payload", payload)
            }

        return try {
            val writer = StringWriter()
            props.store(writer, null)
            RecoveryJournal.writeAtomically(dest, writer.toString().toByteArray(Charsets.UTF_8))
            id
        } catch (e: Throwable) {
            onLog(e)
            null
        }
    }

    /** Reads a version-checked draft by [draftId], or returns null if missing/corrupt/unsupported. */
    fun readDraft(draftsDir: File, draftId: String?): Draft? {
        if (draftId == null || !isValidId(draftId)) return null
        val file = File(draftsDir, "draft_$draftId.meta")
        if (!file.isFile) return null
        return try {
            val props = Properties().apply { load(StringReader(file.readText(Charsets.UTF_8))) }
            if (props.getProperty("v")?.toIntOrNull() != FORMAT_VERSION) return null
            val payload = props.getProperty("payload")?.takeIf { it.isNotBlank() } ?: return null
            val displayName = RecoveryJournal.sanitizeDisplayName(props.getProperty("displayName"))
            val updatedAtMs = props.getProperty("updatedAtMs")?.toLongOrNull() ?: file.lastModified()
            Draft(id = draftId, displayName = displayName, payload = payload, updatedAtMs = updatedAtMs)
        } catch (_: Throwable) {
            null
        }
    }

    fun deleteDraft(draftsDir: File, draftId: String?) {
        if (draftId == null || !isValidId(draftId)) return
        File(draftsDir, "draft_$draftId.meta").delete()
        File(draftsDir, "draft_$draftId.meta.tmp").delete()
    }

    private fun isValidId(id: String): Boolean =
        id.isNotBlank() && id.length <= 64 && id.all { it.isLetterOrDigit() || it == '-' }
}
