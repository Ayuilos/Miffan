package me.ayuilos.miffan.service

import android.content.SharedPreferences
import androidx.core.content.edit
import kotlin.uuid.Uuid

/**
 * The conversations with a turn under way, kept on disk. What is still listed when the app starts was cut short by
 * the app closing; [ChatService] tells the owner so in that thread.
 */
class UnfinishedTurns(private val prefs: SharedPreferences) {
    private val turns = HashMap<Uuid, Int>()

    @Synchronized
    fun begin(conversationId: Uuid) {
        turns.merge(conversationId, 1, Int::plus)
        write()
    }

    @Synchronized
    fun end(conversationId: Uuid) {
        val left = (turns[conversationId] ?: return) - 1
        if (left > 0) turns[conversationId] = left else turns.remove(conversationId)
        write()
    }

    /** The turns the app's last run left unfinished. Asked once, before any turn of this run begins. */
    @Synchronized
    fun takeLeftBehind(): Set<Uuid> {
        val left = prefs.getStringSet(KEY, null).orEmpty().mapNotNullTo(HashSet()) { runCatching { Uuid.parse(it) }.getOrNull() }
        write()
        return left
    }

    private fun write() = prefs.edit { putStringSet(KEY, turns.keys.mapTo(HashSet()) { it.toString() }) }

    private companion object {
        const val KEY = "conversations"
    }
}
