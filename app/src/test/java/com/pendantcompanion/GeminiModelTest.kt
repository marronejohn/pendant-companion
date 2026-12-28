package com.pendantcompanion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONArray
import org.json.JSONObject

class GeminiModelTest {

    /** Builds a /v1beta/models catalogue the way Google returns it. */
    private fun catalogue(entries: List<Pair<String, List<String>>>): String {
        val arr = JSONArray()
        for ((name, methods) in entries) {
            val o = JSONObject()
            o.put("name", if (name.startsWith("models/")) name else "models/$name")
            o.put("supportedGenerationMethods", JSONArray(methods))
            arr.put(o)
        }
        return JSONObject().put("models", arr).toString()
    }

    @Test
    fun `prefers the newest flash-lite even over a newer full flash`() {
        val c = catalogue(listOf(
            "gemini-3.8-flash" to listOf("generateContent"),
            "gemini-3.5-flash-lite" to listOf("generateContent"),
            "gemini-2.5-flash" to listOf("generateContent"),
        ))
        assertEquals("gemini-3.5-flash-lite", ReflectionAi.pickGeminiModel(c))
    }

    @Test
    fun `falls back to the newest flash when no flash-lite exists`() {
        val c = catalogue(listOf(
            "gemini-3.5-flash" to listOf("generateContent"),
            "gemini-2.5-flash" to listOf("generateContent"),
            "gemini-2.0-flash" to listOf("generateContent"),
        ))
        assertEquals("gemini-3.5-flash", ReflectionAi.pickGeminiModel(c))
    }

    @Test
    fun `skips image audio embedding models and ones without generateContent`() {
        val c = catalogue(listOf(
            "gemini-2.5-flash-image" to listOf("generateContent"),
            "gemini-2.5-flash-native-audio-preview" to listOf("generateContent"),
            "text-embedding-004" to listOf("generateContent"),
            "gemini-2.5-flash-lite" to listOf("countTokens"),
            "gemini-3.5-flash-lite" to listOf("generateContent", "countTokens"),
        ))
        assertEquals("gemini-3.5-flash-lite", ReflectionAi.pickGeminiModel(c))
    }

    @Test
    fun `handles the models- prefix and null on nothing suitable`() {
        val c = catalogue(listOf("gemma-3-27b" to listOf("generateContent")))
        assertNull(ReflectionAi.pickGeminiModel(c))
        assertNull(ReflectionAi.pickGeminiModel("{}"))
        assertNull(ReflectionAi.pickGeminiModel("not json"))
    }

    @Test
    fun `newest version wins within a family`() {
        val c = catalogue(listOf(
            "gemini-3.1-flash-lite" to listOf("generateContent"),
            "gemini-3.5-flash-lite" to listOf("generateContent"),
        ))
        assertEquals("gemini-3.5-flash-lite", ReflectionAi.pickGeminiModel(c))
    }

    @Test
    fun `retired-model detection`() {
        assertTrue(ReflectionAi.geminiModelLooksRetired("gemini-2.5-flash"))
        assertTrue(ReflectionAi.geminiModelLooksRetired("GEMINI-2.5-FLASH-LITE"))
        assertTrue(ReflectionAi.geminiModelLooksRetired(""))
    }

    @Test
    fun `current default is not flagged retired`() {
        assertFalse(ReflectionAi.geminiModelLooksRetired("gemini-3.5-flash-lite"))
    }

    @Test
    fun `openai picker prefers grok fast over the flagship on xai`() {
        val c = """{"data":[{"id":"grok-4.7"},{"id":"grok-4-fast"},{"id":"grok-embed"},{"id":"grok-imagine-image"}]}"""
        assertEquals("grok-4-fast", ReflectionAi.pickOpenAiCompatibleModel(c, "https://api.x.ai/v1"))
    }

    @Test
    fun `openai picker prefers gpt-oss on groq and openrouter`() {
        val c = """{"data":[{"id":"llama-3.3-70b-versatile"},{"id":"openai/gpt-oss-120b"},{"id":"whisper-large-v3"}]}"""
        assertEquals("openai/gpt-oss-120b", ReflectionAi.pickOpenAiCompatibleModel(c, "https://api.groq.com/openai/v1"))
    }

    @Test
    fun `openai picker takes a free id or first chat model otherwise`() {
        val c = """{"data":[{"id":"some/embedding-model"},{"id":"vendor/model-a"},{"id":"vendor/model-b:free"}]}"""
        assertEquals("vendor/model-b:free", ReflectionAi.pickOpenAiCompatibleModel(c, "https://example.com/v1"))
        assertEquals("vendor/model-a", ReflectionAi.pickOpenAiCompatibleModel("""{"data":[{"id":"vendor/model-a"},{"id":"vendor/model-b"}]}""", "https://example.com/v1"))
        assertNull(ReflectionAi.pickOpenAiCompatibleModel("{}", "https://example.com/v1"))
    }
}
