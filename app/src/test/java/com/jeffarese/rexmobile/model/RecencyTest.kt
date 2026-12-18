package com.jeffarese.rexmobile.model

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The phone's own record of when each block was last opened or sent to, which Home's recent order sorts by. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecencyTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private var now = 1_000_000L

    private fun store() = Recency(context.getSharedPreferences("recency-test", Context.MODE_PRIVATE)) { now }

    @Test
    fun aUseIsNewestAndTimesOnlyGrowWithinOneMillisecond() {
        val recency = Recency { now }
        recency.note("h", "a")
        recency.note("h", "b")
        // Without the clock moving: still in the order they happened, so a sort comes out the same every time.
        assertEquals(listOf("h/b", "h/a"), recency.usedAt.value.entries.sortedByDescending { it.value }.map { it.key })
        assertEquals(now + 1, recency.get("h", "b"))
    }

    @Test
    fun usingABlockAgainBringsItBackToTheFront() {
        val recency = Recency { now }
        recency.note("h", "a")
        now += 5
        recency.note("h", "b")
        now += 5
        recency.note("h", "a")
        assertEquals(listOf("h/a", "h/b"), recency.usedAt.value.entries.sortedByDescending { it.value }.map { it.key })
    }

    @Test
    fun whatThePhoneNeverSawUsedHasNoTime() {
        val recency = Recency { now }
        assertNull(recency.get("h", "never"))
    }

    @Test
    fun onlyTheNewestUsesAreKept() {
        val recency = Recency { now }
        repeat(Recency.MAX + 5) { i ->
            now += 1
            recency.note("h", "b$i")
        }
        assertEquals(Recency.MAX, recency.usedAt.value.size)
        assertEquals(now, recency.get("h", "b${Recency.MAX + 4}"))
        // The oldest five made way for them, and the sixth is the oldest kept.
        assertNull(recency.get("h", "b0"))
        assertNull(recency.get("h", "b4"))
        assertEquals(1_000_006L, recency.get("h", "b5"))
    }

    @Test
    fun usesAreKeptAcrossLaunches() {
        store().note("h", "a")
        now += 30
        store().note("h", "b")
        val reopened = Recency(context.getSharedPreferences("recency-test", Context.MODE_PRIVATE)) { now }
        assertEquals(listOf("h/b", "h/a"), reopened.usedAt.value.entries.sortedByDescending { it.value }.map { it.key })
        assertEquals(now, reopened.get("h", "b"))
    }

    @Test
    fun aClosedBlockIsForgotten() {
        val recency = Recency { now }
        recency.note("h", "a")
        now += 5
        recency.note("h", "b")
        recency.forget(listOf("h/b"))
        assertEquals(setOf("h/a"), recency.usedAt.value.keys)
    }
}
