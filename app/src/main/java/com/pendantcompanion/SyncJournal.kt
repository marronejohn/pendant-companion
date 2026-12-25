package com.pendantcompanion

import java.io.File

/**
 * Crash-safe write-ahead journal for flash-page syncs.
 *
 * Every state change on the sync/erase path is appended to a JSONL file and
 * fsynced BEFORE the matching pendant action, so a crash at any point leaves
 * a readable record of what this phone durably holds and what erase it was
 * mid-way through. On the next launch the journal is replayed to rebuild:
 *
 *  - the set of pages this phone lineage has durably saved ("saved"/"erased"),
 *  - the highest erase already confirmed ("erased"), and
 *  - erases that were requested but never confirmed ("erase_pending"), which
 *    are never re-sent blindly; they are re-confirmed against the pendant's
 *    own storage readout on the next connection.
 *
 * The file is line-oriented on purpose: a torn final line (crash mid-append)
 * is simply dropped, every earlier complete line survives.
 */
object SyncJournal {
    const val OP_SAVED = "saved"
    const val OP_ERASE_PENDING = "erase_pending"
    const val OP_ERASED = "erased"

    data class Entry(val op: String, val index: Int, val file: String, val len: Long, val ts: Long)

    private fun journalFile(dir: File) = File(dir, "sync_journal.jsonl")

    fun append(dir: File, op: String, index: Int, file: String = "", len: Long = 0) {
        val f = journalFile(dir)
        f.parentFile?.mkdirs()
        val line = "{\"op\":\"$op\",\"index\":$index,\"file\":\"$file\",\"len\":$len,\"ts\":${System.currentTimeMillis()}}\n"
        java.io.FileOutputStream(f, true).use { fos ->
            fos.write(line.toByteArray(Charsets.UTF_8))
            fos.fd.sync()
        }
    }

    /** Parses one JSONL entry; null when the line is malformed. */
    fun parse(line: String): Entry? {
        if (!line.startsWith("{\"op\":\"")) return null
        val end = line.indexOf("\"", 7)
        if (end < 0) return null
        val op = line.substring(7, end)
        val fields = mutableMapOf<String, String>()
        var rest = line.substring(end + 1)
        while (rest.startsWith(",")) {
            rest = rest.substring(1)
            val keyEnd = rest.indexOf("\":") ; if (keyEnd < 0) break
            val key = rest.substring(1, keyEnd)
            rest = rest.substring(keyEnd + 2)
            if (rest.startsWith("\"")) {
                val vEnd = rest.indexOf("\"", 1)
                if (vEnd < 0) { fields[key] = ""; break }
                fields[key] = rest.substring(1, vEnd)
                rest = rest.substring(vEnd + 1)
            } else {
                val vEnd = rest.indexOf(',')
                val vEnd2 = rest.indexOf('}')
                val stop = listOf(vEnd, vEnd2).filter { it >= 0 }.min()
                if (stop == null) { fields[key] = rest; break }
                fields[key] = rest.substring(0, stop)
                rest = rest.substring(stop)
            }
        }
        val index = fields["index"]?.toIntOrNull() ?: return null
        val len = fields["len"]?.toLongOrNull() ?: 0L
        val ts = fields["ts"]?.toLongOrNull() ?: 0L
        return Entry(op, index, fields["file"] ?: "", len, ts)
    }

    /**
     * Reads all entries in order. A torn final line (no closing brace, crash
     * mid-append) is dropped; earlier complete lines always survive.
     */
    fun load(dir: File): List<Entry> {
        val f = journalFile(dir)
        if (!f.exists()) return emptyList()
        val lines = f.readLines().filter { it.isNotBlank() }
        if (lines.isEmpty()) return emptyList()
        val out = mutableListOf<Entry>()
        for (i in lines.indices) {
            val e = parse(lines[i])
            if (e != null) { out.add(e); continue }
            if (i == lines.lastIndex && !lines[i].endsWith("}")) break // torn append
            // malformed mid-file line: skip it, keep replaying
        }
        return out
    }

    /** Latest op per page index, replayed in order. */
    fun latestByIndex(dir: File): Map<Int, Entry> {
        val m = LinkedHashMap<Int, Entry>()
        for (e in load(dir)) m[e.index] = e
        return m
    }

    /** Pages this phone lineage durably holds: saved, or saved with an erase
     *  requested but not yet confirmed (the phone file is the durable copy
     *  either way until the pendant readout confirms the erase). */
    fun savedOrErasedIndices(dir: File): Set<Int> =
        latestByIndex(dir).values.filter {
            it.op == OP_SAVED || it.op == OP_ERASE_PENDING || it.op == OP_ERASED
        }.map { it.index }.toSet()

    /** Highest erase confirmed against the pendant's own storage readout. */
    fun maxErasedIndex(dir: File): Int =
        latestByIndex(dir).values.filter { it.op == OP_ERASED }.maxOfOrNull { it.index } ?: -1

    /** Erases requested but never confirmed. Never re-sent blindly. */
    fun pendingEraseIndices(dir: File): Set<Int> =
        latestByIndex(dir).values.filter { it.op == OP_ERASE_PENDING }.map { it.index }.toSet()

    /**
     * The contiguous erase floor: the highest index N such that every page
     * from start+1 to N is durable. Erasing "up to floor" then can never
     * remove a pendant page this phone does not hold, even when a page write
     * failed in the middle of a batch.
     */
    fun floorFrom(start: Int, isDurable: (Int) -> Boolean): Int {
        var f = start
        while (isDurable(f + 1)) f++
        return f
    }

    /**
     * Compacts the journal to only its unresolved entries (latest op
     * erase_pending). Written through a temp file + rename so compaction
     * itself can never lose the record of an unconfirmed erase.
     */
    fun compact(dir: File) {
        val keep = latestByIndex(dir).values.filter { it.op == OP_ERASE_PENDING }
        val f = journalFile(dir)
        val tmp = File(dir, "sync_journal.jsonl.part")
        java.io.FileOutputStream(tmp).use { fos ->
            for (e in keep.sortedBy { it.index }) {
                val line = "{\"op\":\"${e.op}\",\"index\":${e.index},\"file\":\"${e.file}\",\"len\":${e.len},\"ts\":${e.ts}}\n"
                fos.write(line.toByteArray(Charsets.UTF_8))
            }
            fos.fd.sync()
        }
        if (!tmp.renameTo(f)) tmp.delete()
    }
}
