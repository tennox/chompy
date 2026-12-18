package com.jeffarese.rexmobile.model

import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * When the person last opened or typed in each block on this phone, in block ID to milliseconds since the
 * epoch: what Home's "Recently used" order sorts by. Rex says nothing about when a pane was last used —
 * a session, window or block in its view carries no timestamp, and the server's focus history is the
 * calling client's own way back, not a record of when — so this is the phone's account of what it saw,
 * and only that. A pane opened on the desktop, or before the app kept this, has no time and comes after
 * those that do. Block IDs are never reused, so an entry goes once its block does, and only the newest
 * [MAX] are kept. Without [prefs] it is kept in memory only.
 */
class Recency(
    private val prefs: SharedPreferences? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _usedAt = MutableStateFlow(load())

    /** Block ID ("hostId/blockId", as Home's board keys it) to when it was last used, in epoch milliseconds. */
    val usedAt: StateFlow<Map<String, Long>> = _usedAt

    /** When the person last used the block [hostId]/[blockId], or null if they never have while this kept count. */
    fun get(hostId: String, blockId: String): Long? = _usedAt.value[idOf(hostId, blockId)]

    /**
     * The person opened the pane or sent to it, so it is now the most recently used. Times only ever grow,
     * so two uses in the same millisecond still come out in the order they happened, and a clock set back
     * doesn't reorder what came before it.
     */
    fun note(hostId: String, blockId: String) {
        val id = idOf(hostId, blockId)
        if (id.any { it == '\n' || it == '\t' }) return
        val newest = _usedAt.value.values.maxOrNull() ?: 0L
        val at = maxOf(clock(), newest + 1)
        val next = linkedMapOf(id to at)
        _usedAt.value.entries.sortedByDescending { it.value }.forEach { (other, was) ->
            if (other != id && next.size < MAX) next[other] = was
        }
        store(next)
    }

    /** Forget the blocks named in [ids]: the ones that closed, as Home's shortcuts forget them. */
    fun forget(ids: Collection<String>) {
        if (ids.isEmpty()) return
        val drop = ids.toSet()
        val kept = _usedAt.value.filterKeys { it !in drop }
        if (kept.size != _usedAt.value.size) store(kept)
    }

    private fun store(entries: Map<String, Long>) {
        _usedAt.value = entries
        val p = prefs ?: return
        p.edit().putString(KEY, entries.entries.sortedByDescending { it.value }.joinToString("\n") { "${it.key}\t${it.value}" }).apply()
    }

    private fun load(): Map<String, Long> {
        val saved = prefs?.getString(KEY, null).orEmpty()
        if (saved.isEmpty()) return emptyMap()
        return saved.split('\n').mapNotNull { line ->
            val at = line.substringAfterLast('\t', "").toLongOrNull() ?: return@mapNotNull null
            val id = line.substringBeforeLast('\t').takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            id to at
        }.sortedByDescending { it.second }.take(MAX).toMap(LinkedHashMap())
    }

    companion object {
        private const val KEY = "used"
        /** Blocks come and go: only the most recently used are worth keeping. */
        const val MAX = 60

        internal fun idOf(hostId: String, blockId: String) = "$hostId/$blockId"
    }
}
