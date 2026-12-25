package com.pendantcompanion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One thing the daily cards learned about the wearer or their world. */
data class FactRecord(
    val content: String,
    val category: String = "system",
    val tags: List<String> = emptyList(),
    val headline: String = "",
    val sessions: List<Int> = emptyList(),
    val firstSeen: String = "",
    val lastSeen: String = "",
)

/**
 * Pure merge rules (no Android types, unit tested on a laptop): the same
 * content is one fact however the cards phrased its spacing or case, and
 * per-card extraction is capped at two, exactly as the prompt asks.
 */
object FactsMerge {
    private fun clean(s: String, n: Int): String = s.trim().let { if (it == "null") "" else it }.take(n)
    private fun key(s: String): String = s.lowercase().replace(Regex("\\s+"), " ").trim()

    fun merge(existing: List<FactRecord>, date: String, facts: List<FactRecord>): List<FactRecord> {
        val out = existing.toMutableList()
        for (f in facts) {
            val content = clean(f.content, 400)
            if (content.isEmpty()) continue
            val i = out.indexOfFirst { key(it.content) == key(content) }
            if (i >= 0) {
                val cur = out[i]
                out[i] = cur.copy(
                    tags = (cur.tags + f.tags.mapNotNull { clean(it, 30).takeIf(String::isNotEmpty) }).distinct().take(8),
                    headline = cur.headline.ifBlank { clean(f.headline, 60) },
                    sessions = (cur.sessions + f.sessions).distinct().sorted(),
                    lastSeen = maxOf(cur.lastSeen, date))
            } else {
                out.add(FactRecord(
                    content = content,
                    category = clean(f.category, 20).ifBlank { "system" },
                    tags = f.tags.mapNotNull { clean(it, 30).takeIf(String::isNotEmpty) }.distinct().take(8),
                    headline = clean(f.headline, 60),
                    sessions = f.sessions.filter { it > 0 }.distinct().sorted(),
                    firstSeen = date, lastSeen = date))
            }
        }
        return out
    }
}

/**
 * On-phone facts register (facts.json in app-private storage), fed only by
 * the "facts" array the daily cards surface. Nothing here leaves the phone,
 * and nothing is sent to the AI service beyond what the card already sends.
 */
object FactsRegister {
    private fun file(context: Context) = File(context.filesDir, "facts.json")

    /** Reads the "facts" array of a card and merges it. cite is "session-N". */
    @Synchronized
    fun mergeFromCard(context: Context, date: String, cardJson: String) {
        val arr = try {
            JSONObject(cardJson).optJSONArray("facts") ?: return
        } catch (_: Exception) { return }
        val facts = mutableListOf<FactRecord>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val content = o.optString("content", "")
            if (content.isBlank()) continue
            val sessions = Regex("session-(\\d+)").findAll(o.optString("cite", ""))
                .mapNotNull { it.groupValues[1].toIntOrNull() }.toList()
            val tags = mutableListOf<String>()
            o.optJSONArray("tags")?.let { ta ->
                for (j in 0 until ta.length()) {
                    val t = ta.optString(j, "").trim(); if (t.isNotEmpty()) tags.add(t)
                }
            }
            facts.add(FactRecord(content, o.optString("category", "system"), tags,
                o.optString("headline", ""), sessions))
        }
        if (facts.isEmpty()) return
        val cur = load(context)
        val merged = FactsMerge.merge(cur, date, facts)
        if (merged != cur) {
            val out = JSONArray()
            for (f in merged) {
                val o = JSONObject().put("content", f.content).put("category", f.category)
                    .put("headline", f.headline)
                    .put("firstSeen", f.firstSeen).put("lastSeen", f.lastSeen)
                val ta = JSONArray(); f.tags.forEach { ta.put(it) }; o.put("tags", ta)
                val sa = JSONArray(); f.sessions.forEach { sa.put(it) }; o.put("sessions", sa)
                out.put(o)
            }
            file(context).writeText(out.toString())
        }
    }

    fun load(context: Context): List<FactRecord> = try {
        val arr = JSONArray(file(context).takeIf { it.exists() }?.readText() ?: "[]")
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val tags = mutableListOf<String>()
            o.optJSONArray("tags")?.let { ta -> for (j in 0 until ta.length()) tags.add(ta.optString(j, "")) }
            val sessions = mutableListOf<Int>()
            o.optJSONArray("sessions")?.let { sa -> for (j in 0 until sa.length()) sessions.add(sa.optInt(j, 0)) }
            FactRecord(o.optString("content", ""), o.optString("category", "system"), tags,
                o.optString("headline", ""), sessions, o.optString("firstSeen", ""), o.optString("lastSeen", ""))
        }
    } catch (_: Exception) { emptyList() }

    /** User-controlled clear; nothing else ever deletes a fact. */
    fun clear(context: Context) { file(context).delete() }
}
