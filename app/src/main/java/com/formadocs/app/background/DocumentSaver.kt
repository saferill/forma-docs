package com.formadocs.app.background

import android.content.Context
import android.net.Uri
import com.formadocs.app.nonfree.CrashManager
import java.io.File
import java.io.FileInputStream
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

        class BackedUp(val file: File) : BackupState()

        class Failed(val error: Throwable) : BackupState()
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
            val tempDir = File(context.cacheDir, "save_tmp")
            return writeWithBackup(
                source = fileToSave,
                io = io,
                tempDir = tempDir,
                recoveryDir = recoveryDir,
                targetKind = targetKind,
                recoveryNameHint = document.file.filename,
                onLog = { e -> crashManager.log(e, target) },
            )
        } catch (e: Throwable) {
            crashManager.log(e, target)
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
         * Pure-JVM save pipeline:
         * 1. Probe & back up target. Even for [SaveTargetKind.NEW_FILE], if readable bytes exist we
         *    back them up and protect them (never blindly assume ACTION_CREATE_DOCUMENT is empty).
         *    If unreadable: allow proceeding ONLY for [SaveTargetKind.NEW_FILE] (write-only new SAF
         *    target); refuse [SaveTargetKind.OVERWRITE_EXISTING] and [SaveTargetKind.UNKNOWN] with
         *    [SaveResult.Failure.BackupFailed].
         * 2. Try "wt" (truncate). If provider rejects "wt", allow default write ONLY when target is
         *    proven empty, is a write-only [SaveTargetKind.NEW_FILE], or `source.length() >= existingLength`.
         *    Flush and close errors always propagate as failures.
         * 3. If write fails mid-way on a backed-up target, roll back via truncate. If rollback fails,
         *    persist backup in [recoveryDir] (private app storage, not cacheDir).
         */
        fun writeWithBackup(
            source: File,
            io: TargetIo,
            tempDir: File,
            recoveryDir: File,
            targetKind: SaveTargetKind = SaveTargetKind.UNKNOWN,
            recoveryNameHint: String? = null,
            onLog: (Throwable) -> Unit = {},
        ): SaveResult {
            val backupState = backUp(io, tempDir, onLog)
            val backupFile: File?
            val existingLength: Long
            val targetUnreadableNewFile: Boolean

            when (backupState) {
                BackupState.EmptyTarget -> {
                    backupFile = null
                    existingLength = 0L
                    targetUnreadableNewFile = false
                }
                is BackupState.BackedUp -> {
                    backupFile = backupState.file
                    existingLength = backupState.file.length()
                    targetUnreadableNewFile = false
                }
                is BackupState.Failed -> {
                    if (targetKind == SaveTargetKind.NEW_FILE) {
                        // Write-only provider on a newly created SAF document: no backup possible,
                        // proceed only for explicitly newly created targets.
                        backupFile = null
                        existingLength = 0L
                        targetUnreadableNewFile = true
                    } else {
                        return SaveResult.Failure.BackupFailed
                    }
                }
            }

            var keepBackupAsRecovery = false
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
                    true -> return SaveResult.SuccessVerified
                    null -> return SaveResult.SuccessUnverified
                    false -> {
                        val mismatch = IOException("post-write read-back content mismatch")
                        if (backupFile != null) {
                            val restored = restore(io, backupFile, onLog)
                            if (!restored) {
                                val recovery =
                                    persistRecoveryCopy(backupFile, recoveryDir, recoveryNameHint)
                                keepBackupAsRecovery = true
                                return SaveResult.Failure.RollbackFailed(recovery, mismatch)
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
                if (backupFile != null) {
                    val restored = restore(io, backupFile, onLog)
                    if (!restored) {
                        val recovery = persistRecoveryCopy(backupFile, recoveryDir, recoveryNameHint)
                        keepBackupAsRecovery = true
                        return SaveResult.Failure.RollbackFailed(recovery, writeError)
                    }
                }
                return SaveResult.Failure.WriteFailed(writeError)
            } finally {
                if (!keepBackupAsRecovery) {
                    backupFile?.delete()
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

        private fun backUp(
            io: TargetIo,
            tempDir: File,
            onLog: (Throwable) -> Unit,
        ): BackupState {
            tempDir.mkdirs()
            val backup = File.createTempFile("save-backup-", ".tmp", tempDir)
            return try {
                val input =
                    io.openInput()
                        ?: throw IOException("cannot open target for backup read")
                StreamUtil.copy(input, backup)
                if (backup.length() > 0L) {
                    BackupState.BackedUp(backup)
                } else {
                    backup.delete()
                    BackupState.EmptyTarget
                }
            } catch (e: Throwable) {
                onLog(e)
                backup.delete()
                BackupState.Failed(e)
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

        private fun persistRecoveryCopy(
            backup: File,
            recoveryDir: File,
            nameHint: String?,
        ): File {
            recoveryDir.mkdirs()
            val safeName =
                (nameHint ?: "document")
                    .replace(Regex("[^A-Za-z0-9._-]"), "_")
                    .take(64)
            val dest = File(recoveryDir, "recovery_${System.currentTimeMillis()}_$safeName")
            if (backup.renameTo(dest)) {
                return dest
            }
            StreamUtil.copy(backup, dest)
            backup.delete()
            return dest
        }
    }
}
