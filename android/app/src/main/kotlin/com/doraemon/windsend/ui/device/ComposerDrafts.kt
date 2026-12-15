package com.doraemon.windsend.ui.device

import androidx.compose.runtime.Composable
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.mapSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.TextRange

internal data class DraftSnapshot(val text: String, val selection: TextRange)

@Composable
internal fun rememberComposerDrafts(
    onMemoryOnly: (deviceId: String, characterCount: Int) -> Unit,
): ComposerDrafts {
    // Retain plain values across window recreation. Live editors belong to the current window.
    val detached = retain { mutableMapOf<String, DraftSnapshot>() }
    return rememberSaveable(saver = ComposerDrafts.saver(detached, onMemoryOnly)) { ComposerDrafts(detached) }
}

internal class ComposerDrafts(private val detached: MutableMap<String, DraftSnapshot>) {
    private val active = mutableMapOf<String, ComposerDraft>()

    operator fun get(deviceId: String): ComposerDraft? = active[deviceId]

    fun attach(deviceId: String, editor: ComposerDraft) {
        active[deviceId] = editor
        detached.remove(deviceId)?.let(editor::restore)
    }

    fun detach(deviceId: String) {
        val editor = active.remove(deviceId) ?: return
        if (editor.content.isNotEmpty()) detached[deviceId] = editor.snapshot()
    }

    private fun ComposerDraft.snapshot() = DraftSnapshot(content.toString(), selection)

    // Android's saved-state transaction is shared by every screen. Prefer the open draft,
    // never truncate a payload, and keep oversized drafts in memory across rotation.
    fun checkpoint(onMemoryOnly: (String, Int) -> Unit): Map<String, DraftSnapshot> = buildMap {
        var remaining = SAVED_CHARACTER_BUDGET
        fun save(id: String, length: Int, snapshot: () -> DraftSnapshot) {
            if (length == 0) return
            if (length > remaining) {
                onMemoryOnly(id, length)
                return
            }
            put(id, snapshot())
            remaining -= length
        }
        for ((id, editor) in active) save(id, editor.content.length) { editor.snapshot() }
        for ((id, draft) in detached) save(id, draft.text.length) { draft }
    }

    companion object {
        // Budget 256 KiB of UTF-16 across devices, leaving room for the rest of the Activity.
        internal const val SAVED_CHARACTER_BUDGET = 128 * 1024

        fun saver(
            detached: MutableMap<String, DraftSnapshot>,
            onMemoryOnly: (String, Int) -> Unit,
        ) = mapSaver(
            save = { drafts: ComposerDrafts ->
                drafts.checkpoint(onMemoryOnly).mapValues { (_, draft) ->
                    arrayListOf(draft.text, draft.selection.start, draft.selection.end)
                }
            },
            restore = { saved ->
                for ((id, value) in saved) {
                    val (text, start, end) = value as List<*>
                    detached.putIfAbsent(id, DraftSnapshot(text as String, TextRange(start as Int, end as Int)))
                }
                ComposerDrafts(detached)
            },
        )
    }
}
