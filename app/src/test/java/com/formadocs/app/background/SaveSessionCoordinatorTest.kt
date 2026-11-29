package com.formadocs.app.background

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SaveSessionCoordinatorTest {

    @Test
    fun prepareEditSave_freezesEditingBeforePayloadArrives() {
        val coord = SaveSessionCoordinator()
        assertFalse(coord.editingFrozen)

        val prepareId = coord.beginPrepare(fullSave = false)
        assertNotNull(prepareId)
        assertTrue(coord.editingFrozen)
        assertTrue(coord.isPreparing)

        // Second concurrent prepare while frozen must be rejected
        assertNull(coord.beginPrepare(fullSave = false))
    }

    @Test
    fun nullOrBlankPayload_rejectsSaveUnfreezesEditingAndClearsPendingOnSaved() {
        val coord = SaveSessionCoordinator()
        var ran = false
        coord.setPendingOnSaved { ran = true }

        val id1 = coord.beginPrepare(fullSave = false)!!
        assertEquals(
            SaveSessionCoordinator.PayloadResult.INVALID_PAYLOAD,
            coord.onPayloadReceived(id1, null),
        )
        assertFalse(coord.editingFrozen)
        assertNull(coord.pendingOperation)

        val id2 = coord.beginPrepare(fullSave = false)!!
        assertEquals(
            SaveSessionCoordinator.PayloadResult.INVALID_PAYLOAD,
            coord.onPayloadReceived(id2, "   "),
        )
        assertFalse(coord.editingFrozen)
        assertNull(coord.pendingOperation)
        assertFalse(ran)
    }

    @Test
    fun prepareTimeout_unfreezesEditingAndIgnoresLateCallback() {
        val coord = SaveSessionCoordinator()
        val prepareId = coord.beginPrepare(fullSave = false)!!

        assertTrue(coord.onPrepareTimeout(prepareId))
        assertFalse(coord.editingFrozen)
        assertFalse(coord.isPreparing)

        // Late callback from timed-out WebView request must be ignored
        assertEquals(
            SaveSessionCoordinator.PayloadResult.STALE,
            coord.onPayloadReceived(prepareId, """[{"op":"insert"}]"""),
        )
        assertNull(coord.pendingOperation)
    }

    @Test
    fun doubleSave_blockedWhileWriteInProgress() {
        val coord = SaveSessionCoordinator()
        val prepareId = coord.beginPrepare(fullSave = false)!!
        assertEquals(
            SaveSessionCoordinator.PayloadResult.READY,
            coord.onPayloadReceived(prepareId, """[{"op":"edit"}]"""),
        )

        val saveId = coord.beginWrite()
        assertNotNull(saveId)
        assertTrue(coord.isWriteInProgress)

        // Attempt second prepare or second write while first write is in flight
        assertNull(coord.beginPrepare(fullSave = false))
        assertNull(coord.beginWrite())
    }

    @Test
    fun staleSaveFromDocA_afterSwitchingToDocB_doesNotAffectDocBOrRunLeave() {
        val coord = SaveSessionCoordinator()
        var docALeaveRan = false
        coord.setPendingOnSaved { docALeaveRan = true }

        val prepareId = coord.beginPrepare(fullSave = false)!!
        coord.onPayloadReceived(prepareId, """[{"op":"a"}]""")
        val saveIdA = coord.beginWrite()!!

        // Switch to Document B while Save A is still running in background
        coord.onDocumentSessionChanged()
        // Active write must NOT be hidden while still running!
        assertTrue(coord.isWriteInProgress)
        // Overlapping write on Doc B must still be prevented until Save A finishes
        assertNull(coord.beginPrepare(fullSave = false))

        // Delayed Save A finishes (success)
        val completion = coord.onWriteFinished(saveIdA, success = true)
        assertTrue(completion is SaveSessionCoordinator.SaveCompletion.StaleSession)
        assertFalse(docALeaveRan)
        assertFalse(coord.isWriteInProgress)

        // Now Doc B can save normally
        assertNotNull(coord.beginPrepare(fullSave = false))
    }

    @Test
    fun staleSaveFailureFromDocA_afterSwitchingToDocB_isIgnored() {
        val coord = SaveSessionCoordinator()
        val prepareId = coord.beginPrepare(fullSave = false)!!
        coord.onPayloadReceived(prepareId, """[{"op":"a"}]""")
        val saveIdA = coord.beginWrite()!!

        coord.onDocumentSessionChanged()

        val completion = coord.onWriteFinished(saveIdA, success = false)
        assertTrue(completion is SaveSessionCoordinator.SaveCompletion.StaleSession)
        assertFalse(coord.isWriteInProgress)
    }

    @Test
    fun cancelSaveAsOrPickerUnavailable_unfreezesAndClearsPendingOnSaved() {
        val coord = SaveSessionCoordinator()
        var staleLeaveRan = false
        coord.setPendingOnSaved { staleLeaveRan = true }

        val prepareId = coord.beginPrepare(fullSave = false)!!
        coord.onPayloadReceived(prepareId, """[{"op":"edit"}]""")

        // User cancels Save As picker or ActivityNotFoundException occurs
        coord.cancelPending()
        assertFalse(coord.editingFrozen)
        assertNull(coord.pendingOperation)

        // A later normal Save must NOT trigger the cancelled leave action
        val nextPrepare = coord.beginPrepare(fullSave = false)!!
        coord.onPayloadReceived(nextPrepare, """[{"op":"edit2"}]""")
        val saveId = coord.beginWrite()!!
        val completion = coord.onWriteFinished(saveId, success = true)
        assertTrue(completion is SaveSessionCoordinator.SaveCompletion.CurrentSuccess)
        assertNull((completion as SaveSessionCoordinator.SaveCompletion.CurrentSuccess).onSaved)
        assertFalse(staleLeaveRan)
    }

    @Test
    fun editModeClose_saveWithNullOnSaved_doesNotInvokeDiscardAction() {
        val coord = SaveSessionCoordinator()
        // EditActionModeCallback passes onSaved = null (only onDiscard calls discardEdits)
        coord.setPendingOnSaved(null)

        val prepareId = coord.beginPrepare(fullSave = false)!!
        coord.onPayloadReceived(prepareId, """[{"op":"edit"}]""")
        val saveId = coord.beginWrite()!!
        val completion = coord.onWriteFinished(saveId, success = true)

        assertTrue(completion is SaveSessionCoordinator.SaveCompletion.CurrentSuccess)
        assertNull((completion as SaveSessionCoordinator.SaveCompletion.CurrentSuccess).onSaved)
    }

    @Test
    fun externalIntentSaveSuccess_runsPendingOnSavedAction() {
        val coord = SaveSessionCoordinator()
        var openedNewDoc = false
        coord.setPendingOnSaved { openedNewDoc = true }

        val prepareId = coord.beginPrepare(fullSave = false)!!
        coord.onPayloadReceived(prepareId, """[{"op":"edit"}]""")
        val saveId = coord.beginWrite()!!
        val completion = coord.onWriteFinished(saveId, success = true)

        assertTrue(completion is SaveSessionCoordinator.SaveCompletion.CurrentSuccess)
        val onSaved = (completion as SaveSessionCoordinator.SaveCompletion.CurrentSuccess).onSaved
        assertNotNull(onSaved)
        onSaved!!.invoke()
        assertTrue(openedNewDoc)
    }

    @Test
    fun externalIntentSaveFailure_doesNotRunPendingOnSavedAndUnfreezesEditing() {
        val coord = SaveSessionCoordinator()
        var openedNewDoc = false
        coord.setPendingOnSaved { openedNewDoc = true }

        val prepareId = coord.beginPrepare(fullSave = false)!!
        coord.onPayloadReceived(prepareId, """[{"op":"edit"}]""")
        val saveId = coord.beginWrite()!!
        val completion = coord.onWriteFinished(saveId, success = false)

        assertTrue(completion is SaveSessionCoordinator.SaveCompletion.CurrentFailure)
        assertFalse(openedNewDoc)
        assertFalse(coord.editingFrozen)
    }

    // --- Mutation tracking: edits & PDF annotations before/after snapshot ---

    @Test
    fun editBeforeSnapshot_completesCleanlyAndRunsOnSaved() {
        val coord = SaveSessionCoordinator()
        var left = false
        coord.setPendingOnSaved { left = true }

        coord.recordEditMutation()
        val prepareId = coord.beginPrepare(fullSave = false)!!
        coord.onPayloadReceived(prepareId, """[{"op":"edit1"}]""")
        val saveId = coord.beginWrite()!!
        val completion = coord.onWriteFinished(saveId, success = true)

        assertTrue(completion is SaveSessionCoordinator.SaveCompletion.CurrentSuccess)
        val success = completion as SaveSessionCoordinator.SaveCompletion.CurrentSuccess
        assertFalse(success.mutatedAfterSnapshot)
        assertNotNull(success.onSaved)
        success.onSaved!!.invoke()
        assertTrue(left)
    }

    @Test
    fun editAfterSnapshotDuringWrite_flagsMutatedAndSuppressesOnSaved() {
        val coord = SaveSessionCoordinator()
        var navigatedAway = false
        coord.setPendingOnSaved { navigatedAway = true }

        coord.recordEditMutation()
        val prepareId = coord.beginPrepare(fullSave = false)!!
        coord.onPayloadReceived(prepareId, """[{"op":"edit1"}]""")
        val saveId = coord.beginWrite()!!

        // Late edit or IME commit arrives while write is running
        coord.recordEditMutation()

        val completion = coord.onWriteFinished(saveId, success = true)
        assertTrue(completion is SaveSessionCoordinator.SaveCompletion.CurrentSuccess)
        val success = completion as SaveSessionCoordinator.SaveCompletion.CurrentSuccess
        assertTrue(success.mutatedAfterSnapshot)
        assertNull(success.onSaved)
        assertFalse(navigatedAway)
    }

    @Test
    fun lateEditCallbackBetweenPayloadAndBeginWrite_detectedOnSaveCompletion() {
        val coord = SaveSessionCoordinator()
        coord.recordEditMutation()

        val prepareId = coord.beginPrepare(fullSave = false)!!
        coord.onPayloadReceived(prepareId, """[{"op":"edit1"}]""")

        // Late JS editChange arrives while Save As picker is open (before beginWrite)
        coord.recordEditMutation()

        val saveId = coord.beginWrite()!!
        val completion = coord.onWriteFinished(saveId, success = true)
        assertTrue(completion is SaveSessionCoordinator.SaveCompletion.CurrentSuccess)
        assertTrue((completion as SaveSessionCoordinator.SaveCompletion.CurrentSuccess).mutatedAfterSnapshot)
    }

    @Test
    fun firstSaveHasPostSnapshotEdit_thenSecondSaveCapturesLatestAndCompletesCleanly() {
        val coord = SaveSessionCoordinator()

        // Save #1 with edit1, then edit2 arrives mid-write
        coord.recordEditMutation()
        val p1 = coord.beginPrepare(fullSave = false)!!
        coord.onPayloadReceived(p1, """[{"op":"edit1"}]""")
        val s1 = coord.beginWrite()!!
        coord.recordEditMutation() // edit2 arrives after snapshot 1

        val c1 = coord.onWriteFinished(s1, success = true) as SaveSessionCoordinator.SaveCompletion.CurrentSuccess
        assertTrue(c1.mutatedAfterSnapshot)
        assertFalse(coord.editingFrozen)

        // Save #2 (overwrite or Save As) captures cumulative operations [edit1, edit2]
        val p2 = coord.beginPrepare(fullSave = false)!!
        coord.onPayloadReceived(p2, """[{"op":"edit1"},{"op":"edit2"}]""")
        val s2 = coord.beginWrite()!!
        val c2 = coord.onWriteFinished(s2, success = true) as SaveSessionCoordinator.SaveCompletion.CurrentSuccess

        assertFalse(c2.mutatedAfterSnapshot)
        assertFalse(coord.isWriteInProgress)
    }

    @Test
    fun saveFailsAfterEdit_preservesRevisionAndAllowsRetry() {
        val coord = SaveSessionCoordinator()
        coord.recordEditMutation()
        val revBefore = coord.editRevision

        val p1 = coord.beginPrepare(fullSave = false)!!
        coord.onPayloadReceived(p1, """[{"op":"edit1"}]""")
        val s1 = coord.beginWrite()!!
        val c1 = coord.onWriteFinished(s1, success = false)

        assertTrue(c1 is SaveSessionCoordinator.SaveCompletion.CurrentFailure)
        assertEquals(revBefore, coord.editRevision)
        assertFalse(coord.editingFrozen)

        // Retry succeeds cleanly
        val p2 = coord.beginPrepare(fullSave = false)!!
        coord.onPayloadReceived(p2, """[{"op":"edit1"}]""")
        val s2 = coord.beginWrite()!!
        val c2 = coord.onWriteFinished(s2, success = true) as SaveSessionCoordinator.SaveCompletion.CurrentSuccess
        assertFalse(c2.mutatedAfterSnapshot)
    }

    @Test
    fun pdfAnnotationMutationAfterSnapshot_alsoSuppressesReloadAndNavigation() {
        val coord = SaveSessionCoordinator()
        var closedDoc = false
        coord.setPendingOnSaved { closedDoc = true }

        // First PDF mark (onMarksChanged -> recordEditMutation)
        coord.recordEditMutation()
        val p1 = coord.beginPrepare(fullSave = false)!!
        coord.onPayloadReceived(p1, """[{"mark":1}]""")
        val s1 = coord.beginWrite()!!

        // Second PDF mark arrives after snapshot
        coord.recordEditMutation()

        val c1 = coord.onWriteFinished(s1, success = true) as SaveSessionCoordinator.SaveCompletion.CurrentSuccess
        assertTrue(c1.mutatedAfterSnapshot)
        assertNull(c1.onSaved)
        assertFalse(closedDoc)
    }
}
