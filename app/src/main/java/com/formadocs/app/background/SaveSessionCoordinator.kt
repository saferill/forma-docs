package com.formadocs.app.background

/**
 * Pure-JVM state coordinator for document save lifecycle:
 * - Tracks unique document session IDs so stale callbacks from document A cannot affect document B.
 * - Tracks in-flight background writes independently of session changes so two writes cannot overlap
 *   and an active write is never hidden by resetting flags on navigation.
 * - Freezes editing before requesting the WebView edit payload and handles payload timeouts / late
 *   callbacks cleanly.
 * - Keeps deferred post-save actions (`onSaved`) separate from `onDiscard` and bound to the session.
 */
class SaveSessionCoordinator {

    enum class PayloadResult {
        READY,
        INVALID_PAYLOAD,
        STALE,
    }

    sealed class SaveCompletion {
        /** Save belonged to an earlier document session; UI must not reload or mutate current doc. */
        object StaleSession : SaveCompletion()

        /**
         * Save succeeded for the active document session.
         * If [mutatedAfterSnapshot] is true, new edits arrived after the snapshot was taken:
         * [onSaved] is suppressed (null), the page must NOT be reloaded, and edits stay dirty.
         */
        class CurrentSuccess(
            val onSaved: (() -> Unit)?,
            val mutatedAfterSnapshot: Boolean = false,
        ) : SaveCompletion()

        /** Save failed for the active document session; edits must remain intact. */
        object CurrentFailure : SaveCompletion()
    }

    var sessionId: Long = 1L
        private set

    /**
     * Monotonic edit/annotation mutation counter for the current document session, incremented
     * when Kotlin receives edit/mark change callbacks from WebView.
     * ponytail: Kotlin-side counter only (odrcore JS is upstream native-bundled); late JS events
     * posted after snapshot still advance this counter so post-snapshot edits are never discarded.
     */
    var editRevision: Long = 0L
        private set

    var activeSaveId: Long? = null
        private set

    private var activeSaveSessionId: Long? = null
    private var activeSaveSnapshotRevision: Long? = null

    var pendingPrepareId: Long? = null
        private set

    private var pendingSnapshotRevision: Long? = null

    var editingFrozen: Boolean = false
        private set

    var pendingOperation: SaveOperation? = null
        private set

    private var pendingOnSaved: (() -> Unit)? = null
    private var pendingOnSavedSessionId: Long? = null

    private var nextId: Long = 1L

    val isWriteInProgress: Boolean
        get() = activeSaveId != null

    val isPreparing: Boolean
        get() = pendingPrepareId != null

    val isBusy: Boolean
        get() = isWriteInProgress || isPreparing

    /** Records an edit or PDF annotation mutation in the active document session. */
    fun recordEditMutation() {
        editRevision++
    }

    /** Registers a deferred action to run ONLY if a save succeeds in the current document session. */
    fun setPendingOnSaved(action: (() -> Unit)?) {
        pendingOnSaved = action
        pendingOnSavedSessionId = if (action != null) sessionId else null
    }

    fun clearPendingOnSaved() {
        pendingOnSaved = null
        pendingOnSavedSessionId = null
    }

    /**
     * Starts preparing a save. Freezes editing immediately for edit saves before the async payload
     * request is dispatched. Returns null if a save or prepare is already in flight.
     */
    fun beginPrepare(fullSave: Boolean): Long? {
        if (isBusy) return null

        val id = nextId++
        if (fullSave) {
            pendingOperation = SaveOperation.CopyOriginal
            return id
        }

        pendingPrepareId = id
        editingFrozen = true
        return id
    }

    /** Delivers the async edit payload for [prepareId]. Rejects stale or blank payloads. */
    fun onPayloadReceived(prepareId: Long, payload: String?): PayloadResult {
        if (prepareId != pendingPrepareId) {
            return PayloadResult.STALE
        }
        pendingPrepareId = null

        if (payload.isNullOrBlank()) {
            editingFrozen = false
            pendingOperation = null
            pendingSnapshotRevision = null
            clearPendingOnSaved()
            return PayloadResult.INVALID_PAYLOAD
        }

        pendingOperation = SaveOperation.SaveEdits(payload)
        pendingSnapshotRevision = editRevision
        return PayloadResult.READY
    }

    /** Cancels a hung payload request so editing recovers and any late callback is ignored. */
    fun onPrepareTimeout(prepareId: Long): Boolean {
        if (prepareId != pendingPrepareId) return false
        pendingPrepareId = null
        pendingSnapshotRevision = null
        editingFrozen = false
        pendingOperation = null
        clearPendingOnSaved()
        return true
    }

    /** Restores prepared save state (e.g. after Activity recreation before Save As returned). */
    fun restorePendingOperation(operation: SaveOperation) {
        if (pendingOperation == null && !isWriteInProgress) {
            pendingOperation = operation
            pendingSnapshotRevision = editRevision
        }
    }

    /**
     * Transitions a prepared save into an active background write.
     * Returns a unique [saveId], or null if no operation is prepared or a write is already running.
     */
    fun beginWrite(): Long? {
        if (isWriteInProgress) return null
        val op = pendingOperation ?: return null

        val saveId = nextId++
        activeSaveId = saveId
        activeSaveSessionId = sessionId
        activeSaveSnapshotRevision = pendingSnapshotRevision ?: editRevision
        pendingPrepareId = null
        if (op is SaveOperation.SaveEdits) {
            editingFrozen = true
        }
        return saveId
    }

    /**
     * Cancels a prepared (not yet writing) save — e.g. Save As picker cancelled or unavailable.
     * Unfreezes editing and clears any pending post-save leave action.
     */
    fun cancelPending() {
        if (isWriteInProgress) return
        pendingPrepareId = null
        pendingSnapshotRevision = null
        pendingOperation = null
        editingFrozen = false
        clearPendingOnSaved()
    }

    /**
     * Advances the document session when opening a new document or unloading the current one.
     * Intentionally preserves [activeSaveId] if a background write is still running so we never
     * hide an in-flight write or allow overlapping writes.
     */
    fun onDocumentSessionChanged() {
        sessionId++
        editRevision = 0L
        pendingPrepareId = null
        pendingSnapshotRevision = null
        pendingOperation = null
        editingFrozen = false
        clearPendingOnSaved()
    }

    /** Handles completion of background write [saveId]. */
    fun onWriteFinished(saveId: Long, success: Boolean): SaveCompletion {
        val wasActive = (saveId == activeSaveId)
        val saveSession = if (wasActive) activeSaveSessionId else null
        val snapshotRevision = if (wasActive) activeSaveSnapshotRevision else null
        if (wasActive) {
            activeSaveId = null
            activeSaveSessionId = null
            activeSaveSnapshotRevision = null
        }

        if (!wasActive || saveSession != sessionId) {
            return SaveCompletion.StaleSession
        }

        pendingOperation = null
        pendingSnapshotRevision = null
        editingFrozen = false

        return if (success) {
            val mutatedAfterSnapshot =
                snapshotRevision != null && editRevision != snapshotRevision
            val action =
                if (!mutatedAfterSnapshot && pendingOnSavedSessionId == sessionId) {
                    pendingOnSaved
                } else {
                    null
                }
            clearPendingOnSaved()
            SaveCompletion.CurrentSuccess(
                onSaved = action,
                mutatedAfterSnapshot = mutatedAfterSnapshot,
            )
        } else {
            clearPendingOnSaved()
            SaveCompletion.CurrentFailure
        }
    }
}
