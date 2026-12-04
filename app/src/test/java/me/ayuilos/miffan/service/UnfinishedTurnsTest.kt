package me.ayuilos.miffan.service

import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.uuid.Uuid

class UnfinishedTurnsTest {
    /** What is on disk, shared by the runs of the app a test plays through. */
    private var stored: Set<String>? = null

    private fun run(): UnfinishedTurns {
        val editor = mockk<SharedPreferences.Editor>()
        every { editor.putStringSet(any(), any()) } answers { stored = secondArg<Set<String>>().toSet(); editor }
        every { editor.apply() } returns Unit
        val prefs = mockk<SharedPreferences>()
        every { prefs.edit() } returns editor
        every { prefs.getStringSet(any(), any()) } answers { stored }
        return UnfinishedTurns(prefs)
    }

    @Test
    fun `a turn still under way when the app closed is known to the next run, once`() {
        val finished = Uuid.random()
        val cut = Uuid.random()
        run().apply {
            assertEquals(emptySet<Uuid>(), takeLeftBehind())
            begin(finished)
            begin(cut)
            end(finished)
        }
        assertEquals(setOf(cut), run().takeLeftBehind())
        assertEquals(emptySet<Uuid>(), run().takeLeftBehind())
    }

    @Test
    fun `a conversation stays listed until its last turn ends`() {
        val id = Uuid.random()
        val turns = run()
        turns.begin(id)
        turns.begin(id)
        turns.end(id)
        assertEquals(setOf(id.toString()), stored)
        turns.end(id)
        assertEquals(emptySet<String>(), stored)
        turns.end(id)
        assertEquals(emptySet<String>(), stored)
    }
}
