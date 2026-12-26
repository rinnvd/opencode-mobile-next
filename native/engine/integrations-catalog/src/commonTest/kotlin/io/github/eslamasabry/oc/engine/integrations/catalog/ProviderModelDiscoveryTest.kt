package io.github.eslamasabry.oc.engine.integrations.catalog

import io.github.eslamasabry.oc.core.model.CatalogProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProviderModelDiscoveryTest {
    private fun provider(
        id: String = "box",
        pkg: String? = CUSTOM_PROVIDER_PACKAGE,
        base: String? = "https://llm.example.com/v1",
    ) = CatalogProvider(id, id, true, null, packageName = pkg, baseUrl = base)

    @Test
    fun `compatible packages need a safe explicit address`() {
        assertEquals(ProviderEndpoint("https://llm.example.com/v1", null), modelProviderEndpoint(provider()))
        assertEquals(
            ProviderEndpoint("http://127.0.0.1:8080/v1", null),
            modelProviderEndpoint(provider(base = "HTTP://127.0.0.1:8080/v1")),
        )
        assertEquals(
            ModelProviderRefusal.AddressInvalid,
            modelProviderEndpoint(provider(base = null)).refusal,
        )
        assertEquals(
            ModelProviderRefusal.AddressInvalid,
            modelProviderEndpoint(provider(base = "https://user:pw@llm.example.com/v1")).refusal,
        )
        assertEquals(
            ModelProviderRefusal.AddressInvalid,
            modelProviderEndpoint(provider(base = "ftp://llm.example.com/v1")).refusal,
        )
        assertEquals(
            ModelProviderRefusal.AddressInvalid,
            modelProviderEndpoint(provider(pkg = "aisdk:@ai-sdk/openai-compatible", base = " ")).refusal,
        )
    }

    @Test
    fun `openai package is kept to the official api origin`() {
        assertEquals(
            ProviderEndpoint("https://api.openai.com/v1", null),
            modelProviderEndpoint(provider(pkg = "aisdk:@ai-sdk/openai", base = null)),
        )
        assertEquals(
            ProviderEndpoint("https://api.openai.com/v1", null),
            modelProviderEndpoint(provider(pkg = "aisdk:@ai-sdk/openai", base = null).copy(baseUrl = "https://api.openai.com/v1/")),
        )
        assertEquals(
            ModelProviderRefusal.UnsupportedProvider,
            modelProviderEndpoint(provider(pkg = "aisdk:@ai-sdk/openai", base = "https://chatgpt.com/backend-api/codex")).refusal,
        )
        assertEquals(
            ModelProviderRefusal.AddressInvalid,
            modelProviderEndpoint(provider(pkg = "aisdk:@ai-sdk/openai", base = "nonsense")).refusal,
        )
    }

    @Test
    fun `unsupported packages and bad provider ids never qualify`() {
        assertEquals(
            ModelProviderRefusal.UnsupportedProvider,
            modelProviderEndpoint(provider(pkg = "aisdk:@ai-sdk/anthropic")).refusal,
        )
        assertEquals(ModelProviderRefusal.UnsupportedProvider, modelProviderEndpoint(provider(pkg = null)).refusal)
        assertEquals(
            ModelProviderRefusal.UnsupportedProvider,
            modelProviderEndpoint(provider(id = "bad/id")).refusal,
        )
    }

    @Test
    fun `models url joins without doubling slashes`() {
        assertEquals("https://llm.example.com/v1/models", modelsUrl("https://llm.example.com/v1/"))
        assertEquals("http://127.0.0.1:8080/models", modelsUrl("http://127.0.0.1:8080"))
    }

    @Test
    fun `standard data array keeps order dedupes and classifies`() {
        val body =
            """{"object":"list","data":[
                {"id":"gpt-4.1","object":"model","owned_by":"x"},
                {"id":"text-embedding-3-small","object":"model"},
                {"id":"gpt-4.1","object":"model"},
                {"id":"whisper-1"},
                {"id":"bad id"},
                {"id":"dall-e-3"},
                {"id":"qwen3-coder"}
            ]}"""
        val models = parseModelDiscovery(body)!!
        assertEquals(
            listOf(
                DiscoveredModel("gpt-4.1", true),
                DiscoveredModel("text-embedding-3-small", false),
                DiscoveredModel("whisper-1", false),
                DiscoveredModel("dall-e-3", false),
                DiscoveredModel("qwen3-coder", true),
            ),
            models,
        )
        assertEquals(listOf("gpt-4.1", "qwen3-coder"), defaultChatSelection(models))
    }

    @Test
    fun `accepts top-level arrays and models arrays and string rows`() {
        assertEquals(
            listOf(DiscoveredModel("a", true), DiscoveredModel("b", true)),
            parseModelDiscovery("""["a","b",{"id":"a"}]"""),
        )
        val models =
            parseModelDiscovery(
                """{"models":[{"id":"chat-model","type":"chat"},"m2",{"id":"img-1","type":"image"},{"name":"fallback-model"}]}"""
            )!!
        assertEquals(
            listOf(
                DiscoveredModel("chat-model", true),
                DiscoveredModel("m2", true),
                DiscoveredModel("img-1", false),
                DiscoveredModel("fallback-model", true),
            ),
            models,
        )
    }

    @Test
    fun `empty or unreadable bodies parse to empty or null but never throw`() {
        assertEquals(emptyList(), parseModelDiscovery("""{"data":[]}"""))
        assertNull(parseModelDiscovery("not json"))
        assertNull(parseModelDiscovery("{}"))
        assertNull(parseModelDiscovery("""{"data":"nope"}"""))
    }

    @Test
    fun `caps model lists and drops invalid ids`() {
        val rows = (0 until MAX_DISCOVERY_MODELS + 20).joinToString(",") { """"m-$it"""" }
        val parsed = parseModelDiscovery("""{"data":[$rows]}""")!!
        assertEquals(MAX_DISCOVERY_MODELS, parsed.size)
        assertTrue(validDiscoveredModelId("a".repeat(128)))
        assertFalse(validDiscoveredModelId("a".repeat(129)))
        assertFalse(validDiscoveredModelId("a#b"))
        assertFalse(validDiscoveredModelId("a\tb"))
        assertFalse(validDiscoveredModelId(""))
    }

    @Test
    fun `state codecs round trip without leaking keys into preferences`() {
        val managed =
            mapOf(
                "box" to
                    ManagedModels(
                        models = listOf("m1", "m2"),
                        pendingFirstPrompt = true,
                        retriesLeft = 1,
                        packageName = CUSTOM_PROVIDER_PACKAGE,
                        baseUrl = "https://llm.example.com/v1",
                        managedAtMs = 42,
                    )
            )
        val prefs = encodeManagedModels(managed)
        assertEquals(managed, parseManagedModels(prefs))
        assertFalse(prefs.contains("sk-secret"))
        assertEquals(emptyMap(), parseManagedModels("not json"))

        val keys = mapOf("box" to "sk-secret-value")
        assertEquals(keys, parseKeyMap(encodeKeyMap(keys)))
        assertEquals(emptyMap(), parseKeyMap(null))

        val prior =
            mapOf(
                "box" to
                    PriorModels(
                        existed = true,
                        hadModels = true,
                        modelsJson = """{"old":{"options":{"headers":{"X-Key":"secret"}}}}""",
                    )
            )
        assertEquals(prior, parsePriorModels(encodePriorModels(prior)))
        assertNotNull(parsePriorModels(encodePriorModels(prior))["box"]?.modelsJson)
    }

    @Test
    fun `model fetch status maps answers and never accepts a redirect`() {
        assertNull(modelFetchStatus(200))
        assertEquals(ModelFetchRefusal.Redirected, modelFetchStatus(301))
        assertEquals(ModelFetchRefusal.Redirected, modelFetchStatus(302))
        assertEquals(ModelFetchRefusal.Unauthorized, modelFetchStatus(401))
        assertEquals(ModelFetchRefusal.Forbidden, modelFetchStatus(403))
        assertEquals(ModelFetchRefusal.NotFound, modelFetchStatus(404))
        assertEquals(ModelFetchRefusal.RateLimited, modelFetchStatus(429))
        assertEquals(ModelFetchRefusal.Server, modelFetchStatus(503))
        assertEquals(ModelFetchRefusal.BadReply, modelFetchStatus(418))
    }
}
