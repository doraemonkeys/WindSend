package com.doraemon.windsend.history

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * The receipt exists before the asynchronous insert. Only an explicit, committed deletion
 * revokes it. A failed insert or automatic retention cannot discard a usable local copy.
 */
class IncomingRecord internal constructor(internal val opId: String?) {
    internal var revokedByUser by mutableStateOf(false)
        private set

    internal fun revokeByUser() {
        revokedByUser = true
    }
}
