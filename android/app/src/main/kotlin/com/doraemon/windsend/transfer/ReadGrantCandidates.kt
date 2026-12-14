package com.doraemon.windsend.transfer

/**
 * A file:// upload uses the app's existing file access. Only content:// sources can
 * require a temporary read grant and justify a redeliverable service start.
 */
class ReadGrantCandidates private constructor(val uris: Set<String>) {
    companion object {
        private const val CONTENT_URI_PREFIX = "content://"
        val None = ReadGrantCandidates(emptySet())

        fun fromSources(sourceUris: List<String>): ReadGrantCandidates {
            if (sourceUris.isEmpty()) return None
            val candidates = buildSet {
                sourceUris.filterTo(this) { it.startsWith(CONTENT_URI_PREFIX, ignoreCase = true) }
            }
            return ReadGrantCandidates(candidates)
        }

        internal fun pending(
            transfers: Collection<ReadGrantCandidates>,
            submitted: Set<String>,
        ): ReadGrantCandidates {
            if (submitted.isEmpty() && transfers.size == 1) return transfers.first()
            val missing = buildSet {
                for (transfer in transfers) transfer.uris.filterNotTo(this) { it in submitted }
            }
            return ReadGrantCandidates(missing)
        }
    }
}
