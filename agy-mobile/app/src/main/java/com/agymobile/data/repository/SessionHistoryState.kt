package com.agymobile.data.repository

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Coordinates history writes with epoch resets; revisions are accessed while holding [mutex]. */
internal class SessionHistoryState {
    val mutex = Mutex()
    var revision = 0L
        private set

    fun invalidate() {
        revision++
    }

    fun isCurrent(capturedRevision: Long): Boolean = revision == capturedRevision

    /** Admits a completed refresh atomically, so a reset cannot interleave with its writes. */
    suspend fun applyIfCurrent(capturedRevision: Long, apply: suspend () -> Unit): Boolean = mutex.withLock {
        if (!isCurrent(capturedRevision)) return@withLock false
        apply()
        true
    }
}
