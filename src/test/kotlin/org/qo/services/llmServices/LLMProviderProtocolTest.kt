package org.qo.services.llmServices

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LLMProviderProtocolTest {
    @TempDir lateinit var tempDir: Path

    private fun configuration(): JsonObject = JsonParser.parseString("""
        {
          "defaultProvider": "mixed",
          "working": {
            "fast": {"provider": "mixed", "model_id": "everyday"},
            "thinking": {"provider": "mixed", "model_id": "reasoner"}
          },
          "summary": {"provider": "mixed", "model_id": "claude"},
          "providers": {
            "mixed": {
              "chatCompletionsUrl": "https://gateway.example/chat",
              "responsesUrl": "https://gateway.example/responses",
              "anthropicUrl": "https://gateway.example/messages",
              "token": "test-token",
              "models": {
                "everyday": {"model": "shared-model", "protocol": "chat-completions"},
                "reasoner": {"model": "shared-model", "protocol": "responses", "reasoning": {"defaultEffort": "medium", "maxEffort": "high"}},
                "claude": {"model": "claude-model", "protocol": "anthropic", "thinkingMode": "adaptive"}
              }
            }
          }
        }
    """).asJsonObject

    private fun load(root: JsonObject): LLMProvider {
        val file = tempDir.resolve("providers.json")
        Files.writeString(file, root.toString())
        return LLMProvider.fromConfig(file)
    }

    private fun provider(root: JsonObject) = root.getAsJsonObject("providers").getAsJsonObject("mixed")

    @Test fun `conversation style is optional and scoped to the configured model id`() {
        val root = configuration()
        val models = provider(root).getAsJsonObject("models")
        val everyday = models.getAsJsonObject("everyday")
        everyday.addProperty("conversationStyle", "  自然口语  ")
        val loaded = load(root)
        assertEquals("自然口语", loaded.modelConfig("fast").conversationStyle)
        assertNull(loaded.modelConfig("thinking").conversationStyle)
        everyday.addProperty("conversationStyle", "   ")
        assertNull(load(root).modelConfig("fast").conversationStyle)
        everyday.addProperty("conversationStyle", true)
        assertFailsWith<IllegalArgumentException> { load(root) }
    }

    @Test fun `each preset selects its own protocol even with the same upstream model`() {
        val loaded = load(configuration())
        assertEquals(LLMProtocol.CHAT_COMPLETIONS, loaded.protocol("fast"))
        assertEquals(LLMProtocol.RESPONSES, loaded.protocol("thinking"))
        assertEquals(LLMProtocol.ANTHROPIC, loaded.protocol("claude"))
        assertEquals("claude-model", loaded.modelName("claude"))
        assertEquals("https://gateway.example/messages", loaded.summary.endpointUrl)
        assertEquals(LLMProtocol.ANTHROPIC, loaded.summary.protocol)
        assertEquals("adaptive", loaded.summary.thinkingMode)
        assertNull(loaded.balanceRelated.balanceUrl)
    }

    @Test fun `capability routes select different providers with their own prices`() {
        val root = configuration()
        val google = provider(root).deepCopy()
        google.getAsJsonObject("models").getAsJsonObject("reasoner").apply {
            addProperty("model", "smart-model")
            add("pricing", JsonParser.parseString("""{"inputCnyPerMillion":2,"outputCnyPerMillion":6}"""))
        }
        root.getAsJsonObject("providers").add("google", google)
        root.getAsJsonObject("working").add(
            "thinking",
            JsonParser.parseString("""{"provider":"google","model_id":"reasoner"}"""),
        )
        val snapshot = load(root)
        assertEquals("mixed", snapshot.forMode("fast").name)
        assertEquals("google", snapshot.forMode("thinking").name)
        assertEquals("smart-model", snapshot.forMode("thinking").modelName("thinking"))
        assertEquals(java.math.BigDecimal("6"), snapshot.forMode("thinking").modelConfig("thinking").pricing!!.outputCnyPerMillion)
        assertEquals(LLMReasoningEffort.MEDIUM, snapshot.forMode("thinking").modelConfig("thinking").defaultReasoningEffort)
    }

    @Test fun `all three endpoints are required including unused endpoints`() {
        for (key in listOf("responsesUrl", "chatCompletionsUrl", "anthropicUrl")) {
            val root = configuration()
            provider(root).remove(key)
            assertFailsWith<IllegalArgumentException> { load(root) }
        }
    }

    @Test fun `commandcode endpoint is optional until a model selects it`() {
        val root = configuration()
        assertEquals("unavailable", load(root).commandCodeUrl)
        provider(root).getAsJsonObject("models").getAsJsonObject("everyday").addProperty("protocol", "commandcode")
        assertFailsWith<IllegalArgumentException> { load(root) }
        provider(root).addProperty("commandCodeUrl", "https://api.commandcode.ai/alpha/generate")
        val loaded = load(root)
        assertEquals(LLMProtocol.COMMANDCODE, loaded.protocol("fast"))
        assertEquals("https://api.commandcode.ai/alpha/generate", loaded.endpoint(LLMProtocol.COMMANDCODE))
    }

    @Test fun `google endpoint is optional until a model selects it`() {
        val root = configuration()
        assertEquals("unavailable", load(root).googleUrl)
        provider(root).getAsJsonObject("models").getAsJsonObject("everyday").addProperty("protocol", "google")
        assertFailsWith<IllegalArgumentException> { load(root) }
        provider(root).addProperty("googleUrl", "https://generativelanguage.googleapis.com/v1beta")
        val loaded = load(root)
        assertEquals(LLMProtocol.GOOGLE, loaded.protocol("fast"))
        assertEquals("https://generativelanguage.googleapis.com/v1beta", loaded.endpoint(LLMProtocol.GOOGLE))

        provider(root).getAsJsonObject("models").getAsJsonObject("everyday").addProperty("protocol", "gemini")
        val loadedGemini = load(root)
        assertEquals(LLMProtocol.GOOGLE, loadedGemini.protocol("fast"))
    }

    @Test fun `deprecated root commandcode switch is ignored`() {
        val root = configuration()
        root.addProperty("enableCommandCode", true)
        assertEquals("mixed", load(root).name)
    }

    @Test fun `fallback providers are ordered validated and survive routes`() {
        val root = configuration()
        val providers = root.getAsJsonObject("providers")
        providers.add("backup", provider(root).deepCopy())
        providers.add("third", provider(root).deepCopy())
        root.add("fallbackProviders", JsonParser.parseString("[\"backup\",\"third\"]"))
        root.getAsJsonObject("working").add(
            "fast",
            JsonParser.parseString("""{"provider":"third","model_id":"everyday"}"""),
        )
        val loaded = load(root)
        assertEquals(listOf("backup", "third"), loaded.forMode("fast").fallbackProviders.map { it.name })
        root.add("fallbackProviders", JsonParser.parseString("[\"backup\",\"backup\"]"))
        assertFailsWith<IllegalArgumentException> { load(root) }
        root.add("fallbackProviders", JsonParser.parseString("[\"missing\"]"))
        assertFailsWith<IllegalArgumentException> { load(root) }
    }

    @Test fun `unused endpoints accept unavaliable but selected endpoints fail configuration`() {
        val root = configuration()
        val obj = provider(root)
        obj.getAsJsonObject("models").remove("claude")
        root.remove("summary")
        obj.addProperty("anthropicUrl", "unavaliable")
        assertEquals("unavaliable", load(root).anthropicUrl)
        assertFailsWith<IllegalArgumentException> { load(root).endpoint(LLMProtocol.ANTHROPIC) }
        obj.addProperty("responsesUrl", "unavaliable")
        assertTrue(assertFailsWith<IllegalArgumentException> { load(root) }.message!!.contains("reasoner"))
    }

    @Test fun `invalid unselected providers are rejected`() {
        val root = configuration()
        val invalid = provider(root).deepCopy()
        invalid.remove("anthropicUrl")
        root.getAsJsonObject("providers").add("invalid", invalid)
        assertFailsWith<IllegalArgumentException> { load(root) }
    }

    @Test fun `models must explicitly declare a known protocol`() {
        for (value in listOf(null, "unknown")) {
            val root = configuration()
            val model = provider(root).getAsJsonObject("models").getAsJsonObject("everyday")
            if (value == null) model.remove("protocol") else model.addProperty("protocol", value)
            assertFailsWith<IllegalArgumentException> { load(root) }
        }
        val root = configuration()
        provider(root).getAsJsonObject("models").addProperty("everyday", "legacy-model")
        assertFailsWith<IllegalArgumentException> { load(root) }
    }

    @Test fun `summary must use a declared model with an explicit protocol`() {
        val root = configuration()
        root.getAsJsonObject("summary").addProperty("model_id", "undeclared-summary")
        assertFailsWith<IllegalArgumentException> { load(root) }
    }

    @Test fun `summary does not resolve an upstream model name as a model_id`() {
        val root = configuration()
        root.getAsJsonObject("summary").addProperty("model_id", "shared-model")
        assertFailsWith<IllegalArgumentException> { load(root) }
    }

    @Test fun `provider compact settings are read from the compact object`() {
        val root = configuration()
        provider(root).add("compact", JsonParser.parseString("""{"triggerTurns":30}"""))

        assertEquals(30, load(root).compact.triggerTurns)
    }

    @Test fun `model reasoning range rejects a default above its configured maximum`() {
        val root = configuration()
        provider(root).getAsJsonObject("models").getAsJsonObject("reasoner")
            .getAsJsonObject("reasoning").addProperty("maxEffort", "low")
        assertFailsWith<IllegalArgumentException> { load(root) }
    }

    @Test fun `decision model names pass through without an official model allowlist`() {
        val root = configuration()
        root.add(
            "decision",
            JsonParser.parseString(
                """{"endpointUrl":"https://gateway.example/v1/decisions","model":"custom-router","token":"decision-token"}""",
            ),
        )

        assertEquals("custom-router", load(root).decision?.model)
    }

    @Test fun `protocol endpoint changes are reloaded and invalid updates retain snapshot`() {
        val root = configuration()
        val file = tempDir.resolve("providers.json")
        Files.writeString(file, root.toString())
        ReloadableLLMProvider(file, reloadDelayMs = 10, pollIntervalMs = 25).use { providers ->
            providers.start()
            val fast = provider(root).getAsJsonObject("models").getAsJsonObject("everyday")
            fast.addProperty("protocol", "anthropic")
            Files.writeString(file, root.toString())
            val deadline = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < deadline && providers.current().protocol("fast") != LLMProtocol.ANTHROPIC) Thread.sleep(10)
            val snapshot = providers.current()
            assertEquals(LLMProtocol.ANTHROPIC, snapshot.protocol("fast"))
            provider(root).addProperty("anthropicUrl", "unavaliable")
            Files.writeString(file, root.toString())
            Thread.sleep(100)
            assertEquals(snapshot, providers.current())
        }
    }
}
