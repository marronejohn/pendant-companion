package com.pendantcompanion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FactsMergeTest {
    private fun fact(content: String, vararg tags: String, sessions: List<Int> = listOf(7)) =
        FactRecord(content, "system", tags.toList(), "head", sessions)

    @Test fun dedupesSameContentIgnoringCaseAndSpacing() {
        val a = FactsMerge.merge(emptyList(), "2026-12-25", listOf(fact("Prefers email over calls")))
        val b = FactsMerge.merge(a, "2026-12-26", listOf(fact("  prefers   EMAIL over calls ")))
        assertEquals(1, b.size)
        assertEquals("2026-12-26", b[0].lastSeen)
        assertEquals("2026-12-25", b[0].firstSeen)
    }

    @Test fun addsNewFacts() {
        val a = FactsMerge.merge(emptyList(), "2026-12-25", listOf(fact("Likes hiking")))
        val b = FactsMerge.merge(a, "2026-12-26", listOf(fact("Training for a 10k")))
        assertEquals(2, b.size)
    }

    @Test fun unionsSessionsAndTags() {
        val a = FactsMerge.merge(emptyList(), "2026-12-25", listOf(fact("X", "work", sessions = listOf(3))))
        val b = FactsMerge.merge(a, "2026-12-26", listOf(fact("x", "health", "work", sessions = listOf(9))))
        assertEquals(listOf(3, 9), b[0].sessions)
        assertEquals(listOf("work", "health"), b[0].tags)
    }

    @Test fun skipsBlankAndNullContent() {
        val out = FactsMerge.merge(emptyList(), "2026-12-25",
            listOf(fact("null"), fact("   "), fact("")))
        assertTrue(out.isEmpty())
    }

    @Test fun capsTagsAt8() {
        val tags = (1..12).map { "t$it" }
        val out = FactsMerge.merge(emptyList(), "2026-12-25", listOf(fact("f", *tags.toTypedArray())))
        assertEquals(8, out[0].tags.size)
    }
}
