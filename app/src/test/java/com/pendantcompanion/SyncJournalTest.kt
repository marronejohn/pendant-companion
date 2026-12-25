package com.pendantcompanion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SyncJournalTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test
    fun `append and load roundtrip`() {
        val dir = tmp.newFolder()
        SyncJournal.append(dir, SyncJournal.OP_SAVED, 7, "page_00000007_session3.bin", 512)
        SyncJournal.append(dir, SyncJournal.OP_ERASE_PENDING, 7)
        SyncJournal.append(dir, SyncJournal.OP_ERASED, 7)
        val entries = SyncJournal.load(dir)
        assertEquals(3, entries.size)
        assertEquals("page_00000007_session3.bin", entries[0].file)
        assertEquals(512L, entries[0].len)
        assertTrue(entries[0].ts > 0)
        assertEquals(listOf(SyncJournal.OP_SAVED, SyncJournal.OP_ERASE_PENDING, SyncJournal.OP_ERASED),
            entries.map { it.op })
    }

    @Test
    fun `torn final line from a crash is dropped, earlier lines survive`() {
        val dir = tmp.newFolder()
        SyncJournal.append(dir, SyncJournal.OP_SAVED, 1, "page_00000001_session1.bin", 128)
        // simulate a crash mid-append: a truncated final line without a closing brace
        val f = File(dir, "sync_journal.jsonl")
        f.appendText("{\"op\":\"erase_pending\",\"ind")
        val entries = SyncJournal.load(dir)
        assertEquals(1, entries.size)
        assertEquals(SyncJournal.OP_SAVED, entries[0].op)
        assertEquals(1, entries[0].index)
    }

    @Test
    fun `latest op per index wins when replayed`() {
        val dir = tmp.newFolder()
        SyncJournal.append(dir, SyncJournal.OP_SAVED, 5)
        SyncJournal.append(dir, SyncJournal.OP_ERASE_PENDING, 5)
        // no erased yet: page 5 is still "saved" lineage and its erase is pending
        assertEquals(setOf(5), SyncJournal.savedOrErasedIndices(dir))
        assertEquals(setOf(5), SyncJournal.pendingEraseIndices(dir))
        assertEquals(-1, SyncJournal.maxErasedIndex(dir))
        SyncJournal.append(dir, SyncJournal.OP_ERASED, 5)
        assertEquals(setOf(5), SyncJournal.savedOrErasedIndices(dir))
        assertEquals(emptySet<Int>(), SyncJournal.pendingEraseIndices(dir))
        assertEquals(5, SyncJournal.maxErasedIndex(dir))
    }

    @Test
    fun `floor stops at the first hole so a failed page is never erased`() {
        val durable = setOf(0, 1, 2, 4, 5) // page 3's write failed
        assertEquals(2, SyncJournal.floorFrom(-1) { durable.contains(it) })
        assertEquals(5, SyncJournal.floorFrom(3) { durable.contains(it) })
        assertEquals(-1, SyncJournal.floorFrom(-1) { false })
    }

    @Test
    fun `compact keeps only unresolved erase_pending entries`() {
        val dir = tmp.newFolder()
        SyncJournal.append(dir, SyncJournal.OP_SAVED, 1, "a.bin", 10)
        SyncJournal.append(dir, SyncJournal.OP_ERASED, 1)
        SyncJournal.append(dir, SyncJournal.OP_ERASE_PENDING, 2)
        SyncJournal.append(dir, SyncJournal.OP_SAVED, 3, "b.bin", 20)
        SyncJournal.compact(dir)
        val entries = SyncJournal.load(dir)
        assertEquals(1, entries.size)
        assertEquals(SyncJournal.OP_ERASE_PENDING, entries[0].op)
        assertEquals(2, entries[0].index)
        // the unconfirmed erase keeps the page in the durable lineage (the
        // phone file is the durable copy until the pendant readout confirms)
        assertEquals(setOf(2), SyncJournal.savedOrErasedIndices(dir))
        assertEquals(setOf(2), SyncJournal.pendingEraseIndices(dir))
    }

    @Test
    fun `missing or empty journal reads as nothing recorded`() {
        val dir = tmp.newFolder()
        assertTrue(SyncJournal.load(dir).isEmpty())
        assertEquals(emptySet<Int>(), SyncJournal.pendingEraseIndices(dir))
        assertEquals(-1, SyncJournal.maxErasedIndex(dir))
        File(dir, "sync_journal.jsonl").writeText("")
        assertTrue(SyncJournal.load(dir).isEmpty())
    }
}
