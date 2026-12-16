package com.doraemon.windsend.protocol.sync

/**
 * A new external copy of identical bytes is still a new action. Only a clipboard
 * without a usable revision needs to fall back to comparing content.
 */
sealed interface ClipboardRevision {
    data object AppWrite : ClipboardRevision
    data class External(val timestampMillis: Long) : ClipboardRevision
    data class Unversioned(val fingerprint: ClipboardFingerprint) : ClipboardRevision
}

class ClipboardEchoFilter {
    private var last: ClipboardRevision? = null

    @Synchronized
    fun alreadyObserved(revision: ClipboardRevision): Boolean = when (revision) {
        ClipboardRevision.AppWrite -> true
        is ClipboardRevision.External -> revision == last
        is ClipboardRevision.Unversioned ->
            (last as? ClipboardRevision.Unversioned)?.fingerprint?.semanticallyMatches(revision.fingerprint) == true
    }

    /** Commit the revision of the actual snapshot, never a prediction made before a write. */
    @Synchronized
    fun observe(revision: ClipboardRevision): Boolean {
        val changed = !alreadyObserved(revision)
        last = revision
        return changed
    }

    @Synchronized
    fun clear() {
        last = null
    }
}
