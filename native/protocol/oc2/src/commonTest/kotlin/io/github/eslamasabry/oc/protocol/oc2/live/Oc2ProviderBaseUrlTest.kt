package io.github.eslamasabry.oc.protocol.oc2.live

import io.github.eslamasabry.oc.protocol.oc2.wire.Oc2ProviderInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

class Oc2ProviderBaseUrlTest {
    private fun provider(json: String): Oc2ProviderInfo {
        val obj = Json.parseToJsonElement(json).jsonObject
        return requireNotNull(Oc2ProviderInfo.fromJson(obj))
    }

    @Test
    fun `keeps package and only the baseURL from provider settings`() {
        val p =
            provider(
                """{"id":"box","name":"Box","activation":"enabled","package":"aisdk:@ai-sdk/openai-compatible",
                   "settings":{"baseURL":"https://llm.example.com/v1","headers":{"Authorization":"Bearer secret-token-value"}}}"""
            )
        assertEquals("aisdk:@ai-sdk/openai-compatible", p.packageName)
        assertEquals("https://llm.example.com/v1", p.baseUrl)
        val mapped = Oc2SessionSelection.catalogProvider(p)
        assertEquals("aisdk:@ai-sdk/openai-compatible", mapped.packageName)
        assertEquals("https://llm.example.com/v1", mapped.baseUrl)
    }

    @Test
    fun `a provider without settings has no base URL`() {
        val p = provider("""{"id":"openai","name":"OpenAI","activation":"enabled","package":"aisdk:@ai-sdk/openai"}""")
        assertNull(p.baseUrl)
        assertNull(Oc2SessionSelection.catalogProvider(p).baseUrl)
    }
}
