package io.github.romanvht.byedpi.lab

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * URL-normalization contract of [LlmClient.normalizeBaseUrl] (Task 6, Step 1).
 *
 * The lab accepts whatever the user typed into the «Адрес API» field (LM Studio
 * base URL, possibly with a trailing slash, a full endpoint path, or no scheme)
 * and must always converge on a usable OpenAI-compatible base ending in `/v1`
 * (or the user's custom path). Cases mirror the source implementation exactly.
 */
class LlmUrlTest {

    @Test
    fun emptyFallsBackToLmStudioDefault() {
        assertEquals("http://127.0.0.1:1234/v1", LlmClient.normalizeBaseUrl(""))
        assertEquals("http://127.0.0.1:1234/v1", LlmClient.normalizeBaseUrl("   "))
    }

    @Test
    fun canonicalUrlUnchanged() {
        assertEquals(
            "http://127.0.0.1:1234/v1",
            LlmClient.normalizeBaseUrl("http://127.0.0.1:1234/v1")
        )
    }

    @Test
    fun missingSchemeGetsHttp() {
        assertEquals(
            "http://127.0.0.1:1234/v1",
            LlmClient.normalizeBaseUrl("127.0.0.1:1234")
        )
        assertEquals(
            "http://lmstudio.lan:1234/v1",
            LlmClient.normalizeBaseUrl("lmstudio.lan:1234")
        )
    }

    @Test
    fun trailingSlashesTrimmed() {
        assertEquals(
            "http://127.0.0.1:1234/v1",
            LlmClient.normalizeBaseUrl("http://127.0.0.1:1234/v1/")
        )
        assertEquals(
            "http://127.0.0.1:1234/v1",
            LlmClient.normalizeBaseUrl("http://127.0.0.1:1234///")
        )
    }

    @Test
    fun chatCompletionsSuffixStripped() {
        assertEquals(
            "http://127.0.0.1:1234/v1",
            LlmClient.normalizeBaseUrl("http://127.0.0.1:1234/v1/chat/completions")
        )
    }

    @Test
    fun modelsSuffixStrippedAndV1Appended() {
        assertEquals(
            "http://127.0.0.1:1234/v1",
            LlmClient.normalizeBaseUrl("http://127.0.0.1:1234/v1/models")
        )
        assertEquals(
            "http://127.0.0.1:1234/v1",
            LlmClient.normalizeBaseUrl("http://127.0.0.1:1234/models")
        )
    }

    @Test
    fun bareHostGetsV1() {
        assertEquals(
            "http://192.168.1.50:1234/v1",
            LlmClient.normalizeBaseUrl("http://192.168.1.50:1234")
        )
    }

    @Test
    fun customPathPreserved() {
        assertEquals(
            "http://192.168.1.50:1234/openai",
            LlmClient.normalizeBaseUrl("http://192.168.1.50:1234/openai")
        )
        assertEquals(
            "http://192.168.1.50:1234/openai",
            LlmClient.normalizeBaseUrl("http://192.168.1.50:1234/openai/")
        )
    }

    @Test
    fun httpsSchemePreserved() {
        assertEquals(
            "https://127.0.0.1:1234/v1",
            LlmClient.normalizeBaseUrl("https://127.0.0.1:1234")
        )
    }
}