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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class RecoveryJournalAndDraftTest {

    private lateinit var rootDir: File
    private lateinit var recoveryDir: File
    private lateinit var draftsDir: File

    @Before
    fun setUp() {
        rootDir = Files.createTempDirectory("recovery-journal-test-").toFile()
        recoveryDir = File(rootDir, "recovery")
        draftsDir = File(rootDir, "drafts")
    }

    private fun writeSource(content: String): File =
        File(rootDir, "src-${System.nanoTime()}.bin").apply {
            writeBytes(content.toByteArray())
        }

    // --- Process death at each stage of backup -> journal -> write ---

    @Test
    fun processDeathBeforeBackupReady_cleanedUpOnRestartAndNotShownAsRecovery() {
        val handle = RecoveryJournal.begin(recoveryDir, "notes.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
        handle.backupFile.writeBytes("PARTIAL".toByteArray())
        // Process dies while state is still PREPARING_BACKUP (target was never opened)

        val pending = RecoveryJournal.scanPending(recoveryDir)
        assertTrue(pending.isEmpty())
        assertFalse(handle.backupFile.exists())
        assertFalse(handle.journalFile.exists())
    }

    @Test
    fun processDeathAfterBackupReadyBeforeWrite_cleanedUpOnRestartAndNotShownAsRecovery() {
        val handle = RecoveryJournal.begin(recoveryDir, "budget.xlsx")
        handle.backupFile.writeBytes("ORIGINAL_BYTES".toByteArray())
        handle.transitionTo(RecoveryJournal.RecoveryState.BACKUP_READY)
        // Process dies before target is opened for truncate/write

        val pending = RecoveryJournal.scanPending(recoveryDir)
        assertTrue(pending.isEmpty())
        assertFalse(handle.backupFile.exists())
        assertFalse(handle.journalFile.exists())
    }

    @Test
    fun processDeathDuringWrite_recoveryFoundAfterRestartWithoutOverwritingOriginal() {
        val originalBytes = "CRITICAL_ORIGINAL_DOCUMENT".toByteArray()
        var targetBytes = originalBytes.copyOf()
        val io =
            object : DocumentSaver.TargetIo {
                override fun openInput(): InputStream = ByteArrayInputStream(targetBytes.copyOf())

                override fun openOutputTruncate(): OutputStream {
                    // Simulate truncate + crash mid-write (Error bypasses catch(Throwable) only if we throw?
                    // Here we throw a custom crash error after truncating targetBytes!)
                    targetBytes = ByteArray(0)
                    throw SimulatedProcessDeathError()
                }

                override fun openOutputDefault(): OutputStream? = null
            }

        val source = writeSource("NEW_EDITED_DOCUMENT")
        try {
            DocumentSaver.writeWithBackup(
                source = source,
                io = io,
                recoveryDir = recoveryDir,
                targetKind = SaveTargetKind.OVERWRITE_EXISTING,
                recoveryNameHint = "contract.docx",
                mimeType = "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                onBeforeTargetOpen = {
                    // Verify backup & WRITING journal are ALREADY durable BEFORE target is opened!
                    val preOpenEntries = RecoveryJournal.scanPending(recoveryDir)
                    assertEquals(1, preOpenEntries.size)
                    assertEquals(RecoveryJournal.AttentionReason.INTERRUPTED_WRITE, preOpenEntries[0].reason)
                    assertArrayEquals(originalBytes, preOpenEntries[0].backupFile.readBytes())
                    // Simulate target truncation + abrupt SIGKILL (bypasses Kotlin finally blocks)
                    targetBytes = ByteArray(0)
                    throw SimulatedProcessDeathError()
                },
            )
        } catch (_: SimulatedProcessDeathError) {
            // Expected simulated crash
        }

        // Simulate app restart: scanPending must find the interrupted write backup intact
        val afterRestart = RecoveryJournal.scanPending(recoveryDir)
        assertEquals(1, afterRestart.size)
        val entry = afterRestart[0]
        assertEquals(RecoveryJournal.AttentionReason.INTERRUPTED_WRITE, entry.reason)
        assertEquals("contract.docx", entry.displayName)
        assertArrayEquals(originalBytes, entry.backupFile.readBytes())

        // Deferring (scanning again without deleting) MUST NOT delete the backup or touch targetBytes
        val afterDefer = RecoveryJournal.scanPending(recoveryDir)
        assertEquals(1, afterDefer.size)
        assertTrue(entry.backupFile.exists())
        assertEquals(0, targetBytes.size) // Never auto-overwrites original file!
    }

    @Test
    fun storageFullOrUnwritableRecoveryDir_refusesOverwriteAndLeavesTargetUntouched() {
        val original = "DO_NOT_TOUCH_ME".toByteArray()
        var targetOpenedForWrite = false
        val io =
            object : DocumentSaver.TargetIo {
                override fun openInput(): InputStream = ByteArrayInputStream(original.copyOf())

                override fun openOutputTruncate(): OutputStream {
                    targetOpenedForWrite = true
                    return ByteArrayOutputStream()
                }

                override fun openOutputDefault(): OutputStream {
                    targetOpenedForWrite = true
                    return ByteArrayOutputStream()
                }
            }

        // Pass a regular file where recoveryDir should be so mkdirs/write fails (simulating ENOSPC/I/O error)
        val blockedDir = File(rootDir, "not-a-dir").apply { writeText("blocker") }
        val source = writeSource("NEW_DATA")

        val result =
            DocumentSaver.writeWithBackup(
                source = source,
                io = io,
                recoveryDir = blockedDir,
                targetKind = SaveTargetKind.OVERWRITE_EXISTING,
                recoveryNameHint = "doc.odt",
            )

        assertTrue(result is SaveResult.Failure.BackupFailed)
        assertFalse(targetOpenedForWrite)
    }

    @Test
    fun unverifiedWriteResult_preservesBackupAndSurfacesAfterRestart() {
        val original = "ORIGINAL_BEFORE_UNVERIFIED_SAVE".toByteArray()
        var readCalls = 0
        var writtenBytes = ByteArray(0)
        val io =
            object : DocumentSaver.TargetIo {
                override fun openInput(): InputStream? {
                    readCalls++
                    // First read (backup) succeeds; post-write read-back is refused (null)
                    return if (readCalls == 1) ByteArrayInputStream(original.copyOf()) else null
                }

                override fun openOutputTruncate(): OutputStream =
                    object : ByteArrayOutputStream() {
                        override fun close() {
                            writtenBytes = toByteArray()
                        }
                    }

                override fun openOutputDefault(): OutputStream? = null
            }

        val source = writeSource("UPDATED_BYTES")
        val result =
            DocumentSaver.writeWithBackup(
                source = source,
                io = io,
                recoveryDir = recoveryDir,
                targetKind = SaveTargetKind.OVERWRITE_EXISTING,
                recoveryNameHint = "slides.pptx",
            )

        assertTrue(result is SaveResult.SuccessUnverified)
        assertArrayEquals("UPDATED_BYTES".toByteArray(), writtenBytes)

        // Backup MUST be kept when write is UNVERIFIED
        val pending = RecoveryJournal.scanPending(recoveryDir)
        assertEquals(1, pending.size)
        assertEquals(RecoveryJournal.AttentionReason.UNVERIFIED_WRITE, pending[0].reason)
        assertArrayEquals(original, pending[0].backupFile.readBytes())
    }

    @Test
    fun multipleRecoveries_haveUniqueIdsAndNeverOverwriteEachOther() {
        val h1 = RecoveryJournal.begin(recoveryDir, "same_name.docx")
        h1.backupFile.writeBytes("DOC_ONE".toByteArray())
        h1.transitionTo(RecoveryJournal.RecoveryState.WRITING)

        val h2 = RecoveryJournal.begin(recoveryDir, "same_name.docx")
        h2.backupFile.writeBytes("DOC_TWO".toByteArray())
        h2.transitionTo(RecoveryJournal.RecoveryState.FAILED_NEEDS_RECOVERY)

        assertNotEquals(h1.id, h2.id)
        val pending = RecoveryJournal.scanPending(recoveryDir)
        assertEquals(2, pending.size)
        val contents = pending.map { it.backupFile.readText() }.toSet()
        assertEquals(setOf("DOC_ONE", "DOC_TWO"), contents)
    }

    @Test
    fun corruptOrMissingMetadata_preservesBackupAsOrphanedOrCorrupt() {
        recoveryDir.mkdirs()

        // 1. Corrupt journal paired with valid backup_<id>.bin
        val backup1 = File(recoveryDir, "backup_corrupt-id.bin").apply { writeBytes("KEEP_ONE".toByteArray()) }
        File(recoveryDir, "journal_corrupt-id.json").writeText("{not valid json")

        // 2. Orphaned backup_<id>.bin with no journal at all
        val backup2 = File(recoveryDir, "backup_orphan-id.bin").apply { writeBytes("KEEP_TWO".toByteArray()) }

        // 3. Legacy recovery_<ts>_<name> file
        val legacy = File(recoveryDir, "recovery_1700000000_old.odt").apply { writeBytes("KEEP_THREE".toByteArray()) }

        val pending = RecoveryJournal.scanPending(recoveryDir)
        assertEquals(3, pending.size)
        assertTrue(pending.all { it.reason == RecoveryJournal.AttentionReason.ORPHANED_OR_CORRUPT })
        assertTrue(backup1.exists())
        assertTrue(backup2.exists())
        assertTrue(legacy.exists())
    }

    @Test
    fun failedExport_keepsRecoveryEntryAndExplicitDeleteRemovesBothFiles() {
        val handle = RecoveryJournal.begin(recoveryDir, "memo.docx")
        handle.backupFile.writeBytes("SAFE_BACKUP".toByteArray())
        handle.transitionTo(RecoveryJournal.RecoveryState.FAILED_NEEDS_RECOVERY)

        val entry = RecoveryJournal.scanPending(recoveryDir).single()
        val failingTarget =
            object : DocumentSaver.TargetIo {
                override fun openInput(): InputStream? = null

                override fun openOutputTruncate(): OutputStream = throw IOException("export failed")

                override fun openOutputDefault(): OutputStream = throw IOException("export failed")
            }

        val exportResult = DocumentSaver.exportRecovery(entry.backupFile, failingTarget)
        assertTrue(exportResult is RecoveryExportResult.Failed)
        assertEquals(1, RecoveryJournal.scanPending(recoveryDir).size)

        // Only explicit delete removes backup + journal
        assertTrue(RecoveryJournal.deleteEntry(entry))
        assertTrue(RecoveryJournal.scanPending(recoveryDir).isEmpty())
    }

    // --- DraftStore tests (Tahap 2C) ---

    @Test
    fun draftStore_savesReadsAndDeletesVersionedDraftWithoutBundle() {
        val largePayload = "A".repeat(256 * 1024)
        val draftId =
            DraftStore.saveDraft(
                draftsDir = draftsDir,
                payload = largePayload,
                displayNameHint = "large.docx",
                isEncrypted = false,
            )
        assertNotNull(draftId)

        val loaded = DraftStore.readDraft(draftsDir, draftId)
        assertNotNull(loaded)
        assertEquals(largePayload, loaded!!.payload)
        assertEquals("large.docx", loaded.displayName)

        DraftStore.deleteDraft(draftsDir, draftId)
        assertNull(DraftStore.readDraft(draftsDir, draftId))
    }

    @Test
    fun draftStore_refusesEncryptedDocumentAndWritesNothingToDisk() {
        val draftId =
            DraftStore.saveDraft(
                draftsDir = draftsDir,
                payload = """[{"op":"secret"}]""",
                displayNameHint = "secret.docx",
                isEncrypted = true,
            )
        assertNull(draftId)
        assertTrue(draftsDir.listFiles().isNullOrEmpty())
    }

    @Test
    fun draftStore_storageFailureReturnsNullWithoutThrowing() {
        val blockedDir = File(rootDir, "drafts-blocker").apply { writeText("blocker") }
        val draftId =
            DraftStore.saveDraft(
                draftsDir = blockedDir,
                payload = """[{"op":"edit"}]""",
                displayNameHint = "doc.odt",
                isEncrypted = false,
            )
        assertNull(draftId)
    }

    private class SimulatedProcessDeathError : Error("simulated abrupt process death")
}
