package com.formadocs.app.background

import java.io.File

/** Explicit save intent so a missing edit payload can never be mistaken for an original-file copy. */
sealed class SaveOperation {
    data class SaveEdits(val payload: String) : SaveOperation()

    object CopyOriginal : SaveOperation()
}

/** Explicit context of the SAF destination URI so write-only new files and overwrites are handled safely. */
enum class SaveTargetKind {
    /** Destination just created by ACTION_CREATE_DOCUMENT. */
    NEW_FILE,

    /** Destination known to be an existing file being overwritten. */
    OVERWRITE_EXISTING,

    /** Destination state cannot be confirmed; treat conservatively like an overwrite. */
    UNKNOWN,
}

/** Structured save outcome surfaced from [DocumentSaver] to [DocumentLoader] and UI. */
sealed class SaveResult {
    /** Bytes were written, flushed, closed, and verified byte-for-byte via read-back. */
    object SuccessVerified : SaveResult()

    /** Bytes were written, flushed, and closed, but provider did not allow read-back verification. */
    object SuccessUnverified : SaveResult()

    sealed class Failure : SaveResult() {
        /** Provider refused truncate ("wt") on a non-empty target where overwriting risks corruption. */
        object TruncateUnsupported : Failure()

        /** Existing or unknown target could not be backed up before overwriting. */
        object BackupFailed : Failure()

        /** Write failed and rollback also failed; [recoveryFile] holds the last copy in private storage. */
        class RollbackFailed(val recoveryFile: File, val cause: Throwable) : Failure()

        /** Write or edit serialization failed; target was either untouched or rolled back cleanly. */
        class WriteFailed(val cause: Throwable) : Failure()
    }
}

/** Outcome of exporting a private recovery copy to a user-chosen SAF destination. */
sealed class RecoveryExportResult {
    /** Bytes were written, flushed, closed, and verified byte-for-byte via read-back. */
    object Verified : RecoveryExportResult()

    /** Bytes were written, flushed, and closed, but provider did not allow read-back verification. */
    object WrittenUnverified : RecoveryExportResult()

    /** Export failed (null stream, I/O error on copy/flush/close, or read-back mismatch). */
    class Failed(val cause: Throwable) : RecoveryExportResult()
}
