package com.formadocs.app.background

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DocumentSaverTest {

    private lateinit var tempRoot: File
    private lateinit var tempDir: File
    private lateinit var recoveryDir: File

    @Before
    fun setUp() {
        tempRoot = Files.createTempDirectory("doc-saver-test-").toFile()
        tempDir = File(tempRoot, "tmp")
        recoveryDir = File(tempRoot, "recovery")
    }

    private fun writeSource(content: String): File =
        File(tempRoot, "source-${System.nanoTime()}.bin").apply {
            writeBytes(content.toByteArray())
        }

    private class FakeSafTarget(
        initialContent: ByteArray? = ByteArray(0),
        private val supportsTruncate: Boolean = true,
        private val returnNullOnTruncate: Boolean = false,
        private val returnNullOnDefault: Boolean = false,
        private val unreadable: Boolean = false,
        private val failOpenOutput: Boolean = false,
        private val failWriteAfterBytes: Int? = null,
        private val failFlush: Boolean = false,
        private val failClose: Boolean = false,
        private val failRestore: Boolean = false,
        private val appendOnDefaultWrite: Boolean = false,
        private val corruptReadBack: Boolean = false,
    ) : DocumentSaver.TargetIo {

        var bytes: ByteArray = initialContent?.copyOf() ?: ByteArray(0)
        private var writeAttempts = 0

        override fun openInput(): InputStream? {
            if (unreadable) return null
            val data =
                if (corruptReadBack && writeAttempts > 0 && bytes.isNotEmpty()) {
                    bytes.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
                } else {
                    bytes.copyOf()
                }
            return ByteArrayInputStream(data)
        }

        override fun openOutputTruncate(): OutputStream? {
            if (failOpenOutput) throw IOException("failed to open output stream")
            if (returnNullOnTruncate) return null
            if (!supportsTruncate) throw IllegalArgumentException("mode wt not supported")
            val attempt = ++writeAttempts
            if (attempt > 1 && failRestore) throw IOException("rollback write failed")
            val failAt = if (attempt == 1) failWriteAfterBytes else null
            return FakeOutputStream(truncate = true, failAfter = failAt)
        }

        override fun openOutputDefault(): OutputStream? {
            if (failOpenOutput) throw IOException("failed to open output stream")
            if (returnNullOnDefault) return null
            val attempt = ++writeAttempts
            val failAt = if (attempt == 1) failWriteAfterBytes else null
            return FakeOutputStream(truncate = false, failAfter = failAt)
        }

        private inner class FakeOutputStream(
            private val truncate: Boolean,
            private val failAfter: Int?,
        ) : OutputStream() {
            private val buffer = ByteArrayOutputStream()
            private var written = 0

            override fun write(b: Int) {
                if (failAfter != null && written >= failAfter) {
                    bytes = buffer.toByteArray()
                    throw IOException("simulated mid-write failure")
                }
                buffer.write(b)
                written++
            }

            override fun write(b: ByteArray, off: Int, len: Int) {
                for (i in 0 until len) write(b[off + i].toInt())
            }

            override fun flush() {
                if (failFlush) throw IOException("simulated flush failure")
            }

            override fun close() {
                if (failClose) throw IOException("simulated close failure")
                val incoming = buffer.toByteArray()
                bytes =
                    when {
                        truncate -> incoming
                        appendOnDefaultWrite -> bytes + incoming
                        incoming.size >= bytes.size -> incoming
                        else -> incoming + bytes.copyOfRange(incoming.size, bytes.size)
                    }
            }
        }
    }

    // --- writeWithBackup: Target kinds & SAF behaviors ---

    @Test
    fun newFile_emptyAndWritable_succeedsVerified() {
        val target = FakeSafTarget(initialContent = ByteArray(0), supportsTruncate = true)
        val source = writeSource("BRAND_NEW_CONTENT")

        val result =
            DocumentSaver.writeWithBackup(
                source,
                target,
                tempDir,
                recoveryDir,
                targetKind = SaveTargetKind.NEW_FILE,
            )

        assertTrue(result is SaveResult.SuccessVerified)
        assertArrayEquals("BRAND_NEW_CONTENT".toByteArray(), target.bytes)
    }

    @Test
    fun newFile_writeOnlyWithTruncate_returnsSuccessUnverifiedAndWritesFullBytes() {
        val target = FakeSafTarget(initialContent = ByteArray(0), unreadable = true, supportsTruncate = true)
        val source = writeSource("WRITE_ONLY_NEW_FILE_BYTES")

        val result =
            DocumentSaver.writeWithBackup(
                source,
                target,
                tempDir,
                recoveryDir,
                targetKind = SaveTargetKind.NEW_FILE,
            )

        assertTrue(result is SaveResult.SuccessUnverified)
        assertArrayEquals("WRITE_ONLY_NEW_FILE_BYTES".toByteArray(), target.bytes)
    }

    @Test
    fun newFile_writeOnlyRejectingTruncate_refusedRatherThanBlindDefaultWrite() {
        val hiddenExisting = "HIDDEN_UNREADABLE_CONTENT".toByteArray()
        val target =
            FakeSafTarget(
                initialContent = hiddenExisting,
                unreadable = true,
                supportsTruncate = false,
            )
        val source = writeSource("SHORT")

        val result =
            DocumentSaver.writeWithBackup(
                source,
                target,
                tempDir,
                recoveryDir,
                targetKind = SaveTargetKind.NEW_FILE,
            )

        assertTrue(result is SaveResult.Failure.TruncateUnsupported)
        assertArrayEquals(hiddenExisting, target.bytes)
    }

    @Test
    fun newFile_unexpectedlyNonEmptyAndRejectsTruncate_protectsExistingBytes() {
        val existing = "UNEXPECTED_EXISTING_LONGER_DATA".toByteArray()
        val target = FakeSafTarget(initialContent = existing, supportsTruncate = false)
        val source = writeSource("SHORT")

        val result =
            DocumentSaver.writeWithBackup(
                source,
                target,
                tempDir,
                recoveryDir,
                targetKind = SaveTargetKind.NEW_FILE,
            )

        assertTrue(result is SaveResult.Failure.TruncateUnsupported)
        assertArrayEquals(existing, target.bytes)
    }

    @Test
    fun overwriteExisting_truncateSupported_shorterFileReplacesCleanly() {
        val target =
            FakeSafTarget(
                initialContent = "LONG_OLD_DOCUMENT_CONTENT".toByteArray(),
                supportsTruncate = true,
            )
        val source = writeSource("SHORT_NEW")

        val result =
            DocumentSaver.writeWithBackup(
                source,
                target,
                tempDir,
                recoveryDir,
                targetKind = SaveTargetKind.OVERWRITE_EXISTING,
            )

        assertTrue(result is SaveResult.SuccessVerified)
        assertArrayEquals("SHORT_NEW".toByteArray(), target.bytes)
        assertTrue(recoveryDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun overwriteExisting_truncateRejected_shorterFileRefusedAndOriginalUntouched() {
        val original = "ORIGINAL_LONGER_DOCUMENT_BYTES".toByteArray()
        val target = FakeSafTarget(initialContent = original, supportsTruncate = false)
        val source = writeSource("SHORT")

        val result =
            DocumentSaver.writeWithBackup(
                source,
                target,
                tempDir,
                recoveryDir,
                targetKind = SaveTargetKind.OVERWRITE_EXISTING,
            )

        assertTrue(result is SaveResult.Failure.TruncateUnsupported)
        assertArrayEquals(original, target.bytes)
    }

    @Test
    fun overwriteExisting_truncateRejected_longerFileVerifiedAndSucceeds() {
        val target = FakeSafTarget(initialContent = "OLD".toByteArray(), supportsTruncate = false)
        val source = writeSource("LONGER_UPDATED_CONTENT")

        val result =
            DocumentSaver.writeWithBackup(
                source,
                target,
                tempDir,
                recoveryDir,
                targetKind = SaveTargetKind.OVERWRITE_EXISTING,
            )

        assertTrue(result is SaveResult.SuccessVerified)
        assertArrayEquals("LONGER_UPDATED_CONTENT".toByteArray(), target.bytes)
    }

    @Test
    fun overwriteExisting_readBackMismatchAfterTruncate_rollsBackAndFails() {
        val original = "ORIGINAL_GOOD_BYTES".toByteArray()
        val target =
            FakeSafTarget(
                initialContent = original,
                supportsTruncate = true,
                corruptReadBack = true,
            )
        val source = writeSource("NEW_BYTES_CORRUPTED_ON_READBACK")

        val result =
            DocumentSaver.writeWithBackup(
                source,
                target,
                tempDir,
                recoveryDir,
                targetKind = SaveTargetKind.OVERWRITE_EXISTING,
            )

        assertTrue(result is SaveResult.Failure.WriteFailed)
        assertArrayEquals(original, target.bytes)
        assertTrue(recoveryDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun overwriteExisting_readBackMismatchAndRollbackFails_persistsRecoveryCopy() {
        val original = "ORIGINAL_MUST_SURVIVE".toByteArray()
        val target =
            FakeSafTarget(
                initialContent = original,
                supportsTruncate = true,
                corruptReadBack = true,
                failRestore = true,
            )
        val source = writeSource("CORRUPTED_WRITE")

        val result =
            DocumentSaver.writeWithBackup(
                source,
                target,
                tempDir,
                recoveryDir,
                targetKind = SaveTargetKind.OVERWRITE_EXISTING,
                recoveryNameHint = "important.odt",
            )

        assertTrue(result is SaveResult.Failure.RollbackFailed)
        val recovery = (result as SaveResult.Failure.RollbackFailed).recoveryFile
        assertTrue(recovery.exists())
        assertArrayEquals(original, recovery.readBytes())
    }

    @Test
    fun overwriteExisting_appendingProvider_detectedAndPreservesRecoveryCopy() {
        val original = "OLD".toByteArray()
        val target =
            FakeSafTarget(
                initialContent = original,
                supportsTruncate = false,
                appendOnDefaultWrite = true,
            )
        val source = writeSource("LONGER_CONTENT")

        val result =
            DocumentSaver.writeWithBackup(
                source,
                target,
                tempDir,
                recoveryDir,
                targetKind = SaveTargetKind.OVERWRITE_EXISTING,
                recoveryNameHint = "doc.docx",
            )

        assertTrue(result is SaveResult.Failure.RollbackFailed)
        val recovery = (result as SaveResult.Failure.RollbackFailed).recoveryFile
        assertTrue(recovery.exists())
        assertEquals(recoveryDir.canonicalFile, recovery.parentFile?.canonicalFile)
        assertArrayEquals(original, recovery.readBytes())
    }

    @Test
    fun unknownOrExistingTarget_unreadable_refusesOverwrite() {
        val original = "SECRET_ORIGINAL".toByteArray()
        val target = FakeSafTarget(initialContent = original, unreadable = true)
        val source = writeSource("NEW_CONTENT")

        val rUnknown =
            DocumentSaver.writeWithBackup(
                source,
                target,
                tempDir,
                recoveryDir,
                targetKind = SaveTargetKind.UNKNOWN,
            )
        val rExisting =
            DocumentSaver.writeWithBackup(
                source,
                target,
                tempDir,
                recoveryDir,
                targetKind = SaveTargetKind.OVERWRITE_EXISTING,
            )

        assertTrue(rUnknown is SaveResult.Failure.BackupFailed)
        assertTrue(rExisting is SaveResult.Failure.BackupFailed)
        assertArrayEquals(original, target.bytes)
    }

    @Test
    fun midWriteFailure_rollsBackOriginalBytes() {
        val original = "ORIGINAL_INTACT_CONTENT".toByteArray()
        val target =
            FakeSafTarget(
                initialContent = original,
                supportsTruncate = true,
                failWriteAfterBytes = 5,
                failRestore = false,
            )
        val source = writeSource("NEW_DOCUMENT_THAT_FAILS_HALFWAY")

        val result =
            DocumentSaver.writeWithBackup(
                source,
                target,
                tempDir,
                recoveryDir,
                targetKind = SaveTargetKind.OVERWRITE_EXISTING,
            )

        assertTrue(result is SaveResult.Failure.WriteFailed)
        assertArrayEquals(original, target.bytes)
        assertTrue(recoveryDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun midWriteAndRollbackFailure_persistsRecoveryCopyOutsideCache() {
        val original = "IMPORTANT_ORIGINAL_DATA".toByteArray()
        val target =
            FakeSafTarget(
                initialContent = original,
                supportsTruncate = true,
                failWriteAfterBytes = 4,
                failRestore = true,
            )
        val source = writeSource("NEW_DATA_FAILING_MIDWAY")

        val result =
            DocumentSaver.writeWithBackup(
                source,
                target,
                tempDir,
                recoveryDir,
                targetKind = SaveTargetKind.OVERWRITE_EXISTING,
                recoveryNameHint = "report.docx",
            )

        assertTrue(result is SaveResult.Failure.RollbackFailed)
        val recoveryFile = (result as SaveResult.Failure.RollbackFailed).recoveryFile
        assertTrue(recoveryFile.exists())
        assertEquals(recoveryDir.canonicalFile, recoveryFile.parentFile?.canonicalFile)
        assertFalse(recoveryFile.canonicalPath.startsWith(tempDir.canonicalPath))
        assertArrayEquals(original, recoveryFile.readBytes())
    }

    // --- exportRecovery: null stream, copy/flush/close errors, verification ---

    @Test
    fun exportRecovery_verifiedSuccess_writesExactBytesAndKeepsRecoveryUntilUserDeletes() {
        val recovery = writeSource("RECOVERED_DOCUMENT_BYTES")
        val target = FakeSafTarget(initialContent = ByteArray(0), supportsTruncate = true)

        val result = DocumentSaver.exportRecovery(recovery, target)

        assertTrue(result is RecoveryExportResult.Verified)
        assertArrayEquals("RECOVERED_DOCUMENT_BYTES".toByteArray(), target.bytes)
        // Must NOT auto-delete recovery copy inside exportRecovery
        assertTrue(recovery.exists())
    }

    @Test
    fun exportRecovery_nullOutputStream_failsAndPreservesRecoveryCopy() {
        val recovery = writeSource("KEEP_ME_SAFE")
        val target =
            FakeSafTarget(
                initialContent = ByteArray(0),
                returnNullOnTruncate = true,
                returnNullOnDefault = true,
            )

        val result = DocumentSaver.exportRecovery(recovery, target)

        assertTrue(result is RecoveryExportResult.Failed)
        assertTrue(recovery.exists())
        assertArrayEquals("KEEP_ME_SAFE".toByteArray(), recovery.readBytes())
    }

    @Test
    fun exportRecovery_openOutputThrows_failsAndPreservesRecoveryCopy() {
        val recovery = writeSource("KEEP_ME_SAFE")
        val target = FakeSafTarget(initialContent = ByteArray(0), failOpenOutput = true)

        val result = DocumentSaver.exportRecovery(recovery, target)

        assertTrue(result is RecoveryExportResult.Failed)
        assertTrue(recovery.exists())
    }

    @Test
    fun exportRecovery_copyThrows_failsAndPreservesRecoveryCopy() {
        val recovery = writeSource("KEEP_ME_SAFE_LONGER")
        val target = FakeSafTarget(initialContent = ByteArray(0), failWriteAfterBytes = 4)

        val result = DocumentSaver.exportRecovery(recovery, target)

        assertTrue(result is RecoveryExportResult.Failed)
        assertTrue(recovery.exists())
    }

    @Test
    fun exportRecovery_flushOrCloseThrows_failsAndPreservesRecoveryCopy() {
        val recovery = writeSource("KEEP_ME_SAFE")
        val targetFlush = FakeSafTarget(initialContent = ByteArray(0), failFlush = true)
        val targetClose = FakeSafTarget(initialContent = ByteArray(0), failClose = true)

        assertTrue(DocumentSaver.exportRecovery(recovery, targetFlush) is RecoveryExportResult.Failed)
        assertTrue(DocumentSaver.exportRecovery(recovery, targetClose) is RecoveryExportResult.Failed)
        assertTrue(recovery.exists())
    }

    @Test
    fun exportRecovery_unreadableTarget_returnsWrittenUnverifiedAndKeepsRecoveryCopy() {
        val recovery = writeSource("WRITE_ONLY_RECOVERY")
        val target = FakeSafTarget(initialContent = ByteArray(0), supportsTruncate = true, unreadable = true)

        val result = DocumentSaver.exportRecovery(recovery, target)

        assertTrue(result is RecoveryExportResult.WrittenUnverified)
        assertArrayEquals("WRITE_ONLY_RECOVERY".toByteArray(), target.bytes)
        assertTrue(recovery.exists())
    }

    @Test
    fun exportRecovery_readBackMismatch_failsAndKeepsRecoveryCopy() {
        val recovery = writeSource("EXPECTED_RECOVERY_DATA")
        val target =
            FakeSafTarget(
                initialContent = ByteArray(0),
                supportsTruncate = true,
                corruptReadBack = true,
            )

        val result = DocumentSaver.exportRecovery(recovery, target)

        assertTrue(result is RecoveryExportResult.Failed)
        assertTrue(recovery.exists())
    }
}
