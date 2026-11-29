package com.formadocs.app.background

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.StringReader
import java.io.StringWriter
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties
import java.util.UUID

/**
 * Durable write-ahead journal for pre-overwrite backups in private `filesDir/recovery`.
 *
 * State transitions:
 *   PREPARING_BACKUP -> BACKUP_READY -> WRITING -> (VERIFIED | UNVERIFIED | FAILED_NEEDS_RECOVERY)
 *
 * Crash-safety invariant:
 * - Pre-overwrite backup bytes are written and fsync'd into [recoveryDir] BEFORE the SAF target is
 *   ever opened for write/truncate.
 * - The journal is atomically committed to [RecoveryState.WRITING] BEFORE opening the target stream.
 * - On restart:
 *   - PREPARING_BACKUP / BACKUP_READY / VERIFIED entries had no target mutation (or were verified)
 *     and are cleaned up automatically.
 *   - WRITING / UNVERIFIED / FAILED_NEEDS_RECOVERY entries, as well as any orphaned backup file
 *     whose journal is missing or corrupt, are surfaced to the user for manual SAF export or
 *     explicit deletion. Original user files are NEVER overwritten automatically.
 *
 * ponytail: Uses plain JSON + temp-file fsync + atomic move instead of a DB/Room layer so it runs
 * with zero dependencies on pure JVM tests and Android API 26+.
 */
object RecoveryJournal {

    const val FORMAT_VERSION = 1

    enum class RecoveryState {
        PREPARING_BACKUP,
        BACKUP_READY,
        WRITING,
        VERIFIED,
        UNVERIFIED,
        FAILED_NEEDS_RECOVERY,
    }

    enum class AttentionReason {
        /** Process died or was killed while writing to the target file. */
        INTERRUPTED_WRITE,

        /** Write finished, but provider did not allow read-back verification; backup kept. */
        UNVERIFIED_WRITE,

        /** Write failed and rollback also failed; backup is the last known intact copy. */
        ROLLBACK_FAILED,

        /** Backup file exists on disk, but its journal metadata is missing or unreadable. */
        ORPHANED_OR_CORRUPT,
    }

    data class RecoveryEntry(
        val id: String,
        val backupFile: File,
        val journalFile: File?,
        val reason: AttentionReason,
        val displayName: String,
        val mimeType: String?,
        val backupSizeBytes: Long,
        val updatedAtMs: Long,
    )

    class Handle internal constructor(
        val id: String,
        val backupFile: File,
        val journalFile: File,
        val displayName: String,
        val mimeType: String?,
        private val createdAtMs: Long,
    ) {
        var state: RecoveryState = RecoveryState.PREPARING_BACKUP
            private set

        @Throws(IOException::class)
        fun transitionTo(newState: RecoveryState) {
            val now = System.currentTimeMillis()
            val size = if (backupFile.exists()) backupFile.length() else 0L
            val props =
                Properties().apply {
                    setProperty("v", FORMAT_VERSION.toString())
                    setProperty("id", id)
                    setProperty("state", newState.name)
                    setProperty("displayName", displayName)
                    setProperty("backupFile", backupFile.name)
                    setProperty("backupSizeBytes", size.toString())
                    setProperty("createdAtMs", createdAtMs.toString())
                    setProperty("updatedAtMs", now.toString())
                    if (mimeType != null) {
                        setProperty("mimeType", mimeType)
                    }
                }
            val writer = StringWriter()
            props.store(writer, null)
            writeAtomically(journalFile, writer.toString().toByteArray(Charsets.UTF_8))
            state = newState
        }

        /** Deletes backup + journal (only called when safe: verified or aborted before write). */
        fun cleanup() {
            backupFile.delete()
            journalFile.delete()
            File(journalFile.parentFile, "${journalFile.name}.tmp").delete()
        }
    }

    /** Creates a new unique operation handle and commits [RecoveryState.PREPARING_BACKUP]. */
    @Throws(IOException::class)
    fun begin(
        recoveryDir: File,
        displayNameHint: String?,
        mimeType: String? = null,
    ): Handle {
        if (!recoveryDir.exists() && !recoveryDir.mkdirs()) {
            throw IOException("cannot create recovery directory")
        }
        val id = UUID.randomUUID().toString()
        val safeName = sanitizeDisplayName(displayNameHint)
        val backupFile = File(recoveryDir, "backup_$id.bin")
        val journalFile = File(recoveryDir, "journal_$id.json")
        val handle =
            Handle(
                id = id,
                backupFile = backupFile,
                journalFile = journalFile,
                displayName = safeName,
                mimeType = mimeType,
                createdAtMs = System.currentTimeMillis(),
            )
        handle.transitionTo(RecoveryState.PREPARING_BACKUP)
        return handle
    }

    /**
     * Scans [recoveryDir] on startup:
     * - Automatically cleans up safe leftover states (`PREPARING_BACKUP`, `BACKUP_READY`, `VERIFIED`)
     *   and stray `.tmp` files.
     * - Returns all recovery copies that still need user attention (newest first), including any
     *   backup file whose journal is missing or corrupt.
     * - Never deletes a backup that needs attention.
     */
    fun scanPending(recoveryDir: File): List<RecoveryEntry> {
        if (!recoveryDir.exists() || !recoveryDir.isDirectory) return emptyList()

        val files = recoveryDir.listFiles() ?: return emptyList()
        val entries = mutableListOf<RecoveryEntry>()
        val claimedBackups = mutableSetOf<String>()

        // 1. Clean stray temporary files from interrupted atomic metadata writes
        for (f in files) {
            if (f.isFile && f.name.endsWith(".tmp")) {
                f.delete()
            }
        }

        // 2. Inspect journal_*.json files
        for (journal in files) {
            if (!journal.isFile || !journal.name.startsWith("journal_") || !journal.name.endsWith(".json")) {
                continue
            }
            val parsed = parseJournal(journal)
            if (parsed == null) {
                // Corrupt journal: try to match its paired backup_<id>.bin if present
                val inferredId = journal.name.removePrefix("journal_").removeSuffix(".json")
                val pairedBackup = File(recoveryDir, "backup_$inferredId.bin")
                if (pairedBackup.isFile && pairedBackup.length() > 0L) {
                    claimedBackups.add(pairedBackup.name)
                    entries.add(
                        RecoveryEntry(
                            id = inferredId,
                            backupFile = pairedBackup,
                            journalFile = journal,
                            reason = AttentionReason.ORPHANED_OR_CORRUPT,
                            displayName = "document",
                            mimeType = null,
                            backupSizeBytes = pairedBackup.length(),
                            updatedAtMs = pairedBackup.lastModified(),
                        )
                    )
                } else {
                    // Corrupt journal with no backup bytes on disk: safe to remove
                    journal.delete()
                }
                continue
            }

            val backup = File(recoveryDir, parsed.backupFileName)
            when (parsed.state) {
                RecoveryState.PREPARING_BACKUP,
                RecoveryState.BACKUP_READY,
                RecoveryState.VERIFIED -> {
                    // Target was never opened (or write was verified): safe to clean up
                    backup.delete()
                    journal.delete()
                }

                RecoveryState.WRITING,
                RecoveryState.UNVERIFIED,
                RecoveryState.FAILED_NEEDS_RECOVERY -> {
                    if (backup.isFile && backup.length() > 0L) {
                        claimedBackups.add(backup.name)
                        val reason =
                            when (parsed.state) {
                                RecoveryState.WRITING -> AttentionReason.INTERRUPTED_WRITE
                                RecoveryState.UNVERIFIED -> AttentionReason.UNVERIFIED_WRITE
                                RecoveryState.FAILED_NEEDS_RECOVERY -> AttentionReason.ROLLBACK_FAILED
                                else -> AttentionReason.ORPHANED_OR_CORRUPT
                            }
                        entries.add(
                            RecoveryEntry(
                                id = parsed.id,
                                backupFile = backup,
                                journalFile = journal,
                                reason = reason,
                                displayName = parsed.displayName,
                                mimeType = parsed.mimeType,
                                backupSizeBytes = backup.length(),
                                updatedAtMs = parsed.updatedAtMs,
                            )
                        )
                    } else {
                        // Backup file is gone; nothing left to export
                        journal.delete()
                    }
                }
            }
        }

        // 3. Surface any orphaned backup_*.bin or legacy recovery_* files without a valid journal
        for (f in files) {
            if (!f.isFile || f.length() <= 0L) continue
            if (f.name in claimedBackups) continue
            val isOrphanBackup = f.name.startsWith("backup_") && f.name.endsWith(".bin")
            val isLegacyRecovery = f.name.startsWith("recovery_")
            if (isOrphanBackup || isLegacyRecovery) {
                val id =
                    if (isOrphanBackup) f.name.removePrefix("backup_").removeSuffix(".bin")
                    else f.name
                val name =
                    if (isLegacyRecovery) {
                        // recovery_<timestamp>_<safeName>
                        f.name.removePrefix("recovery_").substringAfter('_', "document")
                    } else {
                        "document"
                    }
                entries.add(
                    RecoveryEntry(
                        id = id,
                        backupFile = f,
                        journalFile = null,
                        reason = AttentionReason.ORPHANED_OR_CORRUPT,
                        displayName = sanitizeDisplayName(name),
                        mimeType = null,
                        backupSizeBytes = f.length(),
                        updatedAtMs = f.lastModified(),
                    )
                )
            }
        }

        return entries.sortedByDescending { it.updatedAtMs }
    }

    /** Explicitly deletes a recovery entry's backup and journal files after user confirmation. */
    fun deleteEntry(entry: RecoveryEntry): Boolean {
        val backupDeleted = !entry.backupFile.exists() || entry.backupFile.delete()
        entry.journalFile?.delete()
        return backupDeleted
    }

    private data class ParsedJournal(
        val id: String,
        val state: RecoveryState,
        val displayName: String,
        val mimeType: String?,
        val backupFileName: String,
        val updatedAtMs: Long,
    )

    private fun parseJournal(file: File): ParsedJournal? {
        return try {
            val props = Properties().apply { load(StringReader(file.readText(Charsets.UTF_8))) }
            if (props.getProperty("v")?.toIntOrNull() != FORMAT_VERSION) return null
            val id = props.getProperty("id")?.takeIf { it.isNotBlank() } ?: return null
            val stateStr = props.getProperty("state") ?: return null
            val state = RecoveryState.values().firstOrNull { it.name == stateStr } ?: return null
            val backupFileName =
                props.getProperty("backupFile")
                    ?.takeIf { it.isNotBlank() && !it.contains('/') && !it.contains('\\') }
                    ?: return null
            val displayName = sanitizeDisplayName(props.getProperty("displayName"))
            val mimeType = props.getProperty("mimeType")?.takeIf { it.isNotBlank() }
            val updatedAtMs = props.getProperty("updatedAtMs")?.toLongOrNull() ?: file.lastModified()
            ParsedJournal(id, state, displayName, mimeType, backupFileName, updatedAtMs)
        } catch (_: Throwable) {
            null
        }
    }

    internal fun sanitizeDisplayName(name: String?): String =
        (name ?: "document")
            .replace(Regex("[^A-Za-z0-9._ -]"), "_")
            .trim()
            .take(80)
            .ifBlank { "document" }

    /**
     * Writes [data] to a temp sibling, flushes, fsyncs the file descriptor, and atomically moves it
     * onto [dest]. Guarantees [dest] is either the old or the complete new file on power loss,
     * subject to underlying filesystem/storage durability.
     */
    @Throws(IOException::class)
    internal fun writeAtomically(dest: File, data: ByteArray) {
        val parent = dest.parentFile ?: throw IOException("destination has no parent directory")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IOException("cannot create directory: ${parent.name}")
        }
        val tmp = File(parent, "${dest.name}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(data)
                out.flush()
                out.fd.sync()
            }
            try {
                Files.move(
                    tmp.toPath(),
                    dest.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: Throwable) {
                Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } catch (e: Throwable) {
            tmp.delete()
            throw if (e is IOException) e else IOException("atomic write failed", e)
        }
    }
}
