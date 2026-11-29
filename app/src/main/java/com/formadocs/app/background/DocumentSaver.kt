package com.formadocs.app.background

import android.content.Context
import android.net.Uri
import com.formadocs.app.nonfree.CrashManager
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * Saves on the loader thread with explicit edit-vs-copy operations, explicit target kinds,
 * safe SAF truncate checks, pre-write backup of non-empty targets, and persistent private
 * recovery copies if rollback fails.
 */
class DocumentSaver(
    private val context: Context,
    private val coreLoader: CoreLoader,
    private val crashManager: CrashManager,
) {

    /** Minimal I/O seam for unit-testing SAF provider behaviors without Android framework mocks. */
    internal interface TargetIo {
        fun openInput(): InputStream?

        fun openOutputTruncate(): OutputStream?

        fun openOutputDefault(): OutputStream?
    }

    internal sealed class BackupState {
        object EmptyTarget : BackupState()

        class BackedUp(val handle: RecoveryJournal.Handle, val sizeBytes: Long) : BackupState()

        class Failed(val error: Throwable, val isStorageOrJournalError: Boolean = false) : BackupState()
    }

    fun save(
        document: LoadedDocument,
        target: Uri,
        operation: SaveOperation,
        targetKind: SaveTargetKind = SaveTargetKind.UNKNOWN,
    ): SaveResult {
        var edited: File? = null
        try {
            val fileToSave =
                when (operation) {
                    is SaveOperation.SaveEdits -> {
                        if (operation.payload.isBlank()) {
                            return SaveResult.Failure.WriteFailed(
                                IllegalStateException("empty edit payload")
                            )
                        }
                        coreLoader
                            .writeEdits(
                                document.request,
                                document.file,
                                document.editing,
                                operation.payload,
                            )
                            ?.also { edited = it }
                            ?: return SaveResult.Failure.WriteFailed(
                                RuntimeException("writing the edits failed")
                            )
                    }

                    SaveOperation.CopyOriginal -> {
                        FileCache.getCacheFile(context, document.file.cacheUri)
                            ?: return SaveResult.Failure.WriteFailed(
                                IllegalStateException(
                                    "not a cached file: " + document.file.cacheUri
                                )
                            )
                    }
                }

            val io = contentResolverIo(context, target)
            val recoveryDir = File(context.filesDir, RECOVERY_DIR_NAME)
            return writeWithBackup(
                source = fileToSave,
                io = io,
                recoveryDir = recoveryDir,
                targetKind = targetKind,
                recoveryNameHint = document.file.filename,
                mimeType = document.file.mimeType,
                onLog = { e -> crashManager.log(e) },
            )
        } catch (e: Throwable) {
            crashManager.log(e)
            return SaveResult.Failure.WriteFailed(e)
        } finally {
            edited?.delete()
        }
    }

    internal companion object {
        const val RECOVERY_DIR_NAME = "recovery"

        fun contentResolverIo(context: Context, target: Uri): TargetIo =
            object : TargetIo {
                override fun openInput(): InputStream? =
                    context.contentResolver.openInputStream(target)

                override fun openOutputTruncate(): OutputStream? =
                    context.contentResolver.openOutputStream(target, "wt")

                override fun openOutputDefault(): OutputStream? =
                    context.contentResolver.openOutputStream(target)
            }

        /**
         * Pure-JVM save pipeline with durable pre-overwrite backup & write-ahead journal:
         * 1. Probe & back up target directly into [recoveryDir] (private storage, never cacheDir)
         *    and fsync before committing `BACKUP_READY`.
         *    - Readable non-empty target -> `BackedUp` (even for `NEW_FILE`).
         *    - Readable empty target -> `EmptyTarget`.
         *    - Unreadable target -> allowed ONLY for `NEW_FILE` with `"wt"`; refused (`BackupFailed`)
         *      for `OVERWRITE_EXISTING` / `UNKNOWN`.
         *    - Any storage/journal error (e.g. ENOSPC) -> refused (`BackupFailed`) before touching target.
         * 2. Commit `WRITING` atomically BEFORE opening the SAF target for truncate/write.
         * 3. Write via `"wt"`, or safe default-write fallback (refused if target is unreadable or
         *    `source.length() < existingLength`).
         * 4. Verify bytes via read-back:
         *    - Match -> mark `VERIFIED`, clean up backup+journal, return `SuccessVerified`.
         *    - Unreadable -> mark `UNVERIFIED`, KEEP backup+journal, return `SuccessUnverified`.
         *    - Mismatch or I/O error -> rollback; if rollback fails, mark `FAILED_NEEDS_RECOVERY`
         *      and keep backup+journal in [recoveryDir].
         */
        fun writeWithBackup(
            source: File,
            io: TargetIo,
            recoveryDir: File,
            targetKind: SaveTargetKind = SaveTargetKind.UNKNOWN,
            recoveryNameHint: String? = null,
            mimeType: String? = null,
            onLog: (Throwable) -> Unit = {},
            onBeforeTargetOpen: (() -> Unit)? = null,
        ): SaveResult {
            val backupState = backUpToRecovery(io, recoveryDir, recoveryNameHint, mimeType, onLog)
            val journalHandle: RecoveryJournal.Handle?
            val existingLength: Long
            val targetUnreadableNewFile: Boolean

            when (backupState) {
                BackupState.EmptyTarget -> {
                    journalHandle = null
                    existingLength = 0L
                    targetUnreadableNewFile = false
                }
                is BackupState.BackedUp -> {
                    journalHandle = backupState.handle
                    existingLength = backupState.sizeBytes
                    targetUnreadableNewFile = false
                }
                is BackupState.Failed -> {
                    if (!backupState.isStorageOrJournalError && targetKind == SaveTargetKind.NEW_FILE) {
                        // Write-only provider on a newly created SAF document: no pre-existing
                        // bytes can be read; only proceed if provider supports "wt".
                        journalHandle = null
                        existingLength = 0L
                        targetUnreadableNewFile = true
                    } else {
                        return SaveResult.Failure.BackupFailed
                    }
                }
            }

            // Commit WRITING to journal BEFORE opening target for truncate/write.
            if (journalHandle != null) {
                try {
                    journalHandle.transitionTo(RecoveryJournal.RecoveryState.WRITING)
                } catch (e: Throwable) {
                    onLog(e)
                    journalHandle.cleanup()
                    return SaveResult.Failure.BackupFailed
                }
            }

            onBeforeTargetOpen?.invoke()

            var keepRecovery = false
            try {
                val truncateStream =
                    try {
                        io.openOutputTruncate()
                    } catch (e: Throwable) {
                        onLog(e)
                        null
                    }

                val usedTruncate = truncateStream != null
                if (truncateStream != null) {
                    writeFullyAndClose(source, truncateStream)
                } else {
                    // Provider rejected "wt".
                    // Refuse default-write fallback when:
                    // - target is unreadable (size/contents unknown, even for ACTION_CREATE_DOCUMENT), or
                    // - target has existing bytes longer than the new file (would leave corrupt tail bytes).
                    if (targetUnreadableNewFile || (existingLength > 0L && source.length() < existingLength)) {
                        // Target was never opened for writing; safe to clean up pre-write backup.
                        return SaveResult.Failure.TruncateUnsupported
                    }

                    val defaultStream =
                        io.openOutputDefault()
                            ?: return SaveResult.Failure.WriteFailed(
                                IOException(
                                    "provider returned null output stream for both wt and default write"
                                )
                            )
                    writeFullyAndClose(source, defaultStream)
                }

                // Read-back verification: distinguish verified vs unverified (write-only) vs mismatch.
                when (verifyContentMatches(source, io)) {
                    true -> {
                        try {
                            journalHandle?.transitionTo(RecoveryJournal.RecoveryState.VERIFIED)
                        } catch (e: Throwable) {
                            onLog(e)
                        }
                        return SaveResult.SuccessVerified
                    }
                    null -> {
                        // NEVER auto-delete backup when write result is unverified!
                        if (journalHandle != null) {
                            keepRecovery = true
                            try {
                                journalHandle.transitionTo(RecoveryJournal.RecoveryState.UNVERIFIED)
                            } catch (e: Throwable) {
                                onLog(e)
                            }
                        }
                        return SaveResult.SuccessUnverified
                    }
                    false -> {
                        val mismatch = IOException("post-write read-back content mismatch")
                        if (journalHandle != null) {
                            val restored = restore(io, journalHandle.backupFile, onLog)
                            if (!restored) {
                                keepRecovery = true
                                try {
                                    journalHandle.transitionTo(
                                        RecoveryJournal.RecoveryState.FAILED_NEEDS_RECOVERY
                                    )
                                } catch (e: Throwable) {
                                    onLog(e)
                                }
                                return SaveResult.Failure.RollbackFailed(
                                    journalHandle.backupFile,
                                    mismatch,
                                )
                            }
                            return if (usedTruncate) {
                                SaveResult.Failure.WriteFailed(mismatch)
                            } else {
                                SaveResult.Failure.TruncateUnsupported
                            }
                        }
                        return SaveResult.Failure.WriteFailed(mismatch)
                    }
                }
            } catch (writeError: Throwable) {
                onLog(writeError)
                if (journalHandle != null) {
                    val restored = restore(io, journalHandle.backupFile, onLog)
                    if (!restored) {
                        keepRecovery = true
                        try {
                            journalHandle.transitionTo(
                                RecoveryJournal.RecoveryState.FAILED_NEEDS_RECOVERY
                            )
                        } catch (e: Throwable) {
                            onLog(e)
                        }
                        return SaveResult.Failure.RollbackFailed(
                            journalHandle.backupFile,
                            writeError,
                        )
                    }
                }
                return SaveResult.Failure.WriteFailed(writeError)
            } finally {
                if (!keepRecovery) {
                    journalHandle?.cleanup()
                }
            }
        }

        /**
         * Exports [recoveryFile] to [io]. Never deletes [recoveryFile]; caller decides cleanup
         * only after [RecoveryExportResult.Verified] and explicit user confirmation.
         *
         * Fallback from "wt" to default write is permitted ONLY when the destination is proven
         * empty (0 bytes) via [measureReadableLength], so unknown existing data is never clobbered.
         */
        fun exportRecovery(
            recoveryFile: File,
            io: TargetIo,
            onLog: (Throwable) -> Unit = {},
        ): RecoveryExportResult {
            if (!recoveryFile.exists()) {
                return RecoveryExportResult.Failed(IOException("recovery file missing"))
            }

            return try {
                val truncateStream =
                    try {
                        io.openOutputTruncate()
                    } catch (e: Throwable) {
                        onLog(e)
                        null
                    }

                val outStream =
                    if (truncateStream != null) {
                        truncateStream
                    } else {
                        // Only fall back to default write if target is explicitly proven 0-byte empty.
                        val existing = measureReadableLength(io)
                        if (existing != 0L) {
                            return RecoveryExportResult.Failed(
                                IOException("cannot safely export without truncate on non-empty or unknown target")
                            )
                        }
                        io.openOutputDefault()
                            ?: return RecoveryExportResult.Failed(
                                IOException("provider returned null output stream")
                            )
                    }

                writeFullyAndClose(recoveryFile, outStream)

                when (verifyContentMatches(recoveryFile, io)) {
                    true -> RecoveryExportResult.Verified
                    false ->
                        RecoveryExportResult.Failed(
                            IOException("exported recovery bytes did not match source")
                        )
                    null -> RecoveryExportResult.WrittenUnverified
                }
            } catch (e: Throwable) {
                onLog(e)
                RecoveryExportResult.Failed(e)
            }
        }

        /** Copies [source] to [out], explicitly flushes, and closes [out] so flush/close errors throw. */
        private fun writeFullyAndClose(source: File, out: OutputStream) {
            out.use { stream ->
                StreamUtil.copy(source, stream)
                stream.flush()
            }
        }

        private fun backUpToRecovery(
            io: TargetIo,
            recoveryDir: File,
            displayNameHint: String?,
            mimeType: String?,
            onLog: (Throwable) -> Unit,
        ): BackupState {
            // Probe target readability first so write-only NEW_FILE targets do not create empty journals.
            val input =
                try {
                    io.openInput()
                        ?: return BackupState.Failed(
                            IOException("cannot open target for backup read"),
                            isStorageOrJournalError = false,
                        )
                } catch (e: Throwable) {
                    onLog(e)
                    return BackupState.Failed(e, isStorageOrJournalError = false)
                }

            var handle: RecoveryJournal.Handle? = null
            return try {
                input.use { stream ->
                    handle = RecoveryJournal.begin(recoveryDir, displayNameHint, mimeType)
                    val backupFile = handle!!.backupFile
                    FileOutputStream(backupFile).use { out ->
                        StreamUtil.copy(stream, out)
                        out.flush()
                        out.fd.sync()
                    }
                    val size = backupFile.length()
                    if (size > 0L) {
                        handle!!.transitionTo(RecoveryJournal.RecoveryState.BACKUP_READY)
                        BackupState.BackedUp(handle!!, size)
                    } else {
                        handle!!.cleanup()
                        BackupState.EmptyTarget
                    }
                }
            } catch (e: Throwable) {
                onLog(e)
                handle?.cleanup()
                BackupState.Failed(e, isStorageOrJournalError = true)
            }
        }

        private fun restore(io: TargetIo, backup: File?, onLog: (Throwable) -> Unit): Boolean {
            if (backup == null || !backup.exists()) return false
            return try {
                val out = io.openOutputTruncate() ?: return false
                writeFullyAndClose(backup, out)
                true
            } catch (e: Throwable) {
                onLog(e)
                false
            }
        }

        private fun measureReadableLength(io: TargetIo): Long? =
            try {
                io.openInput()?.use { input ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        total += read
                    }
                    total
                }
            } catch (_: Throwable) {
                null
            }

        /** Returns true if readable bytes match [expected], false if they differ, null if unreadable. */
        private fun verifyContentMatches(expected: File, io: TargetIo): Boolean? {
            try {
                val actualStream = io.openInput() ?: return null
                actualStream.use { actual ->
                    FileInputStream(expected).use { exp ->
                        val bufA = ByteArray(16 * 1024)
                        val bufB = ByteArray(16 * 1024)
                        while (true) {
                            val rExp = exp.read(bufA)
                            val rAct = readExactly(actual, bufB, if (rExp < 0) 1 else rExp)
                            if (rExp < 0) {
                                return rAct == 0
                            }
                            if (rAct != rExp) return false
                            for (i in 0 until rExp) {
                                if (bufA[i] != bufB[i]) return false
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
                return null
            }
        }

        private fun readExactly(input: InputStream, buf: ByteArray, count: Int): Int {
            var total = 0
            while (total < count) {
                val r = input.read(buf, total, count - total)
                if (r < 0) break
                total += r
            }
            return total
        }
    }
}
