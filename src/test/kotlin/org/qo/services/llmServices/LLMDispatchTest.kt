package org.qo.services.llmServices

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.toList
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.mockito.Mockito
import org.qo.datas.Mapping
import org.qo.datas.Nodes
import org.qo.db.repository.LlmAccessRecordDbRepository
import org.qo.orm.UserORM
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LLMDispatchTest {
	@TempDir lateinit var tempDir: Path
	private val body = """{"messages":[{"role":"user","content":"hello"}],"group_context":[]}"""

	private fun systemText(request: String): String = JsonParser.parseString(request).asJsonObject
		.getAsJsonArray("messages").first().asJsonObject.get("content").asString

	@Test
	fun `private boundaries reach web and QQ independently of QQ style and image requests`() = runBlocking {
		for (source in LLMSource.entries) fixture().use { fixture ->
			Mockito.`when`(fixture.service.toolService.enabled()).thenReturn(true)
			Mockito.`when`(fixture.service.ultraBriefQqUids).thenReturn(setOf(42L))
			val request = """{"messages":[{"role":"user","content":"帮我画一张图"}],"group_context":[],"enable-markdown":true,"qbot_reply_format":"messages_v1"}"""
			assertEquals(200, fixture.dispatch(source, request).status)
			val prompt = systemText(fixture.upstreamBodies.single())
			assertTrue(prompt.contains("工具使用边界"))
			assertEquals(source != LLMSource.MINECRAFT, prompt.contains("私聊中仅可按需查询当前用户本人的游戏现场"))
			assertEquals(source == LLMSource.QQ, prompt.contains("只用一句自然的话回答"))
			assertFalse(prompt.contains("generate_image"))
			assertFalse(prompt.contains("再触发工具调用"))
		}
	}

	@Test
	fun `group summary is reference data for any wording rather than a keyword trigger`() = runBlocking {
		Files.writeString(tempDir.resolve("100.json"), """{"summary":"车站的临时约定","policy_version":3}""")
		fixture().use { fixture ->
			val service = fixture.service
			Mockito.`when`(service.groupContextService).thenReturn(LLMGroupContextService(LLMGroupContextService.Config(tempDir, true)))
			Mockito.`when`(service.chatHistoryService.search(100L, "", limit = 8)).thenReturn(emptyList())
			val requester = LLMServices.LLMRequester(42, "Alice", "qq", groupId = 100)
			val provider = service.providers.current().forMode("fast")
			for (question in listOf("那就按那个来吧", "昨天说过什么？", "What did we decide?")) {
				val normalized = service.normalizeRequest(body.replace("hello", question), false, requester, "fast", provider)
				val messages = JsonParser.parseString(normalized.body).asJsonObject.getAsJsonArray("messages")
				assertTrue(messages.last().toString().contains("车站的临时约定"))
				assertFalse(systemText(normalized.body).contains("车站的临时约定"))
				assertFalse(systemText(normalized.body).contains("私聊中仅可"))
			}
		}
	}

	@Test
	fun `model name cannot inject a persona and failover replaces only the configured style`() = runBlocking {
		fixture().use { fixture ->
			val service = fixture.service
			val original = service.providers.current().forMode("fast")
			fun provider(style: String?) = original.copy(models = original.models.mapValues { (_, config) ->
				config.copy(model = "Luna-DeepSeek", conversationStyle = style)
			})
			val requester = LLMServices.LLMRequester(42, "Alice", "web")
			val plain = service.normalizeRequest(body, false, requester, "fast", provider(null))
			val base = systemText(plain.body)
			assertFalse(base.contains("Luna"))
			assertFalse(base.contains("DeepSeek"))
			val primary = service.normalizeRequest(body, false, requester, "fast", provider("主模型风格"))
			assertEquals("主模型风格\n\n$base", systemText(primary.body))
			val backup = service.commandCodeFallbackRequest(primary, provider("备用风格"))
			assertEquals("备用风格\n\n$base", systemText(backup.body))
			assertEquals(base, systemText(service.commandCodeFallbackRequest(backup, provider(null)).body))
		}
	}

	@Test
	fun `all three entry points settle usage publish the public model and record history`() = runBlocking {
		for (source in LLMSource.entries) {
			fixture().use { fixture ->
				val result = fixture.dispatch(source, body)
				val response = JsonParser.parseString(result.body).asJsonObject
				assertEquals(200, result.status)
				assertEquals("fast", response.get("model").asString)
				assertEquals(99, response.getAsJsonObject("quota").get("remaining").asInt)
				assertEquals(1, fixture.requests)
				assertFalse(Mockito.mockingDetails(fixture.service.toolService).invocations.any { it.method.name.startsWith("logInvalidToolCall") })
				assertEquals(10L, fixture.store.settlements.single().inputTokens)
				assertEquals(5L, fixture.store.settlements.single().outputTokens)
				assertEquals(0, fixture.store.refunds)
				val key = "${source.value}:42"
				assertEquals(key, fixture.history().single()[0])
				assertEquals("answer", fixture.history().single()[2])
			}
		}
	}

	@Test
	fun `auto routing forwards arbitrary configured names and settles selected model pricing`() = runBlocking {
		val configFile = tempDir.resolve("providers-routed.json")
		Files.writeString(configFile, """
			{
			  "defaultProvider": "deepseek",
			  "working": {
			    "fast": {"provider": "deepseek", "model_id": "deepseek-v4.1-flash"},
			    "thinking": {"provider": "kedaya", "model_id": "gpt-6.3-astra"}
			  },
			  "decision": {
			    "endpointUrl": "https://kedaya.example/v1/decisions",
			    "model": "gpt-6.2-sol",
			    "token": "decision-token",
			    "timeoutSeconds": 2
			  },
			  "providers": {
			    "deepseek": {
			      "chatCompletionsUrl": "https://deepseek.example/chat",
			      "responsesUrl": "unavailable",
			      "anthropicUrl": "unavailable",
			      "token": "deepseek-token",
			      "models": {
			        "deepseek-v4.1-flash": {
			          "model": "deepseek-v4.1-flash",
			          "protocol": "chat-completions",
			          "reasoning": {"defaultEffort": "none", "maxEffort": "none"},
			          "pricing": {"inputCnyPerMillion": 1.5, "outputCnyPerMillion": 6, "cachedInputCnyPerMillion": 0.04}
			        }
			      }
			    },
			    "kedaya": {
			      "chatCompletionsUrl": "https://kedaya.example/chat",
			      "responsesUrl": "unavailable",
			      "anthropicUrl": "unavailable",
			      "token": "kedaya-token",
			      "models": {
			        "gpt-6.3-astra": {
			          "model": "gpt-6.3-astra",
			          "protocol": "chat-completions",
			          "reasoning": {"defaultEffort": "medium", "maxEffort": "high"},
			          "pricing": {"inputCnyPerMillion": 10, "outputCnyPerMillion": 40, "cachedInputCnyPerMillion": 1}
			        }
			      }
			    }
			  }
			}
		""".trimIndent())

		Fixture(completion("Routed answer"), HttpStatusCode.OK).use { fixture ->
			fixture.configure(LLMProvider.fromConfig(configFile))
			val result = fixture.service.dispatchCompleteChat(body, "token", "auto", "auto-route-1", "conv-1")

			assertEquals(200, result.status)
			assertEquals("thinking", JsonParser.parseString(result.body).asJsonObject.get("model").asString)
			assertEquals(1, fixture.decisionRequests)
			assertEquals("gpt-6.2-sol", fixture.decisionModels.single())
			assertEquals(1, fixture.requests)
			assertEquals(listOf("kedaya.example"), fixture.usedHosts)
			assertEquals(listOf("gpt-6.3-astra"), fixture.upstreamModels)
			assertEquals(
				"medium",
				JsonParser.parseString(fixture.upstreamBodies.single()).asJsonObject.get("reasoning_effort").asString,
			)
			assertEquals(java.math.BigDecimal("0.0003"), fixture.store.settlements.single().actualCostCny)
			assertEquals(1, fixture.store.settlements.single().chargedUnits)

			val retry = fixture.service.dispatchCompleteChat(body.replace("hello", "new question"), "token", "auto", "auto-route-2", "conv-1")
			assertEquals(200, retry.status)
			assertEquals(1, fixture.decisionRequests)
			assertEquals(2, fixture.requests)
			assertEquals(2, fixture.store.settlements.size)
		}
	}

	@Test
	fun `normal answers with null or empty tool fields succeed without failure archives`(): Unit = runBlocking {
		for (calls in listOf("null", "[]")) {
			val response = JsonParser.parseString(completion("正常回答")).asJsonObject.apply {
				getAsJsonArray("choices")[0].asJsonObject.getAsJsonObject("message")
					.add("tool_calls", JsonParser.parseString(calls))
			}
			fixture(response.toString()).use { fixture ->
				val result = fixture.dispatch(LLMSource.QQ, body)
				assertEquals(200, result.status)
				assertEquals("正常回答", fixture.history().single()[2])
				assertFalse(Mockito.mockingDetails(fixture.service.toolService).invocations.any { it.method.name.startsWith("logInvalidToolCall") })
			}
		}
	}

	@Test
	fun `all three entry points archive unparseable tool calls before returning the error`(): Unit = runBlocking {
		val response = completion("<tool_call>broken\n模型原始输出</tool_call>")
		for (source in LLMSource.entries) {
			fixture(response).use { fixture ->
				val result = fixture.dispatch(source, body)
				assertEquals(502, result.status)
				assertEquals("invalid_tool_call", JsonParser.parseString(result.body).asJsonObject.getAsJsonObject("error").get("code").asString)
				val tools = fixture.service.toolService
				val logged = Mockito.mockingDetails(tools).invocations.single { it.method.name.startsWith("logInvalidToolCall") }.arguments
				assertEquals(response, logged[0])
				val context = logged[1] as LLMToolContext
				assertEquals(source.value, context.source)
				assertEquals("42", context.uid)
				assertEquals("test", logged[3])
				assertEquals("private-model", logged[4])
				assertEquals(1, logged[5])
				assertFalse(Mockito.mockingDetails(tools).invocations.any { it.method.name == "execute" })
				assertTrue(fixture.history().isEmpty())
			}
		}
	}

	@Test
	fun `all three entry points refund an upstream HTTP failure without recording history`() = runBlocking {
		for (source in LLMSource.entries) {
			fixture("""{"error":{"code":"provider_busy"}}""", HttpStatusCode.ServiceUnavailable).use { fixture ->
				val result = fixture.dispatch(source, body)
				assertEquals(503, result.status)
				assertEquals("provider_busy", JsonParser.parseString(result.body).asJsonObject.getAsJsonObject("error").get("code").asString)
				assertEquals(1, fixture.store.refunds)
				assertTrue(fixture.store.settlements.isEmpty())
				assertTrue(fixture.history().isEmpty())
			}
		}
	}

	@Test
	fun `all three entry points reject exhausted quota before sending an upstream request`() = runBlocking {
		for (source in LLMSource.entries) {
			fixture().use { fixture ->
				fixture.store.status = LLMQuotaStatus.EXCEEDED
				val result = fixture.dispatch(source, body)
				assertEquals(429, result.status)
				assertEquals("weekly_quota_exceeded", JsonParser.parseString(result.body).asJsonObject.getAsJsonObject("error").get("code").asString)
				assertEquals(0, fixture.requests)
				assertEquals(0, fixture.store.refunds)
				assertTrue(fixture.store.settlements.isEmpty())
				assertTrue(fixture.history().isEmpty())
			}
		}
	}

	@Test
	fun `short window rejects guest web QQ and streamed chat before reaching any provider`() = runBlocking {
		fixture().use { f ->
			val guest = LLMPrincipal(42, "guest", LLMSource.WEB, "guest:42", hasAccount = false)
			Mockito.`when`(f.service.authenticateWeb("token")).thenReturn(guest)
			Mockito.`when`(f.service.qqPrincipal(42, "Alice")).thenReturn(guest.copy(source = LLMSource.QQ))
			f.store.status = LLMQuotaStatus.FIVE_HOUR_EXCEEDED
			for (entry in listOf(LLMSource.WEB, LLMSource.QQ)) {
				val response = f.dispatch(entry, body)
				assertEquals(429, response.status)
				val error = JsonParser.parseString(response.body).asJsonObject.getAsJsonObject("error")
				assertEquals(GUEST_WINDOW_CODE, error.get("code").asString)
				assertTrue(error.get("message").asString.contains("https://qoriginal.vip/register"))
			}
			val stream = f.service.dispatchStreamChat(body, "token", "fast", "guest-stream")
			assertEquals(429, stream.status)
			assertTrue(stream.chunks.toList().single().contains(GUEST_WINDOW_CODE))
			assertEquals(listOf(16, 16, 16), f.store.guestWindowLimits)
			assertEquals(0, f.requests)
			assertTrue(f.history().isEmpty())
		}
	}

	@Test
	fun `only the QQ entry point formats messages v1 and persists readable text`() = runBlocking {
		val reply = "First\n${LLMBotReplyFormat.BREAK}\nSecond"
		val formattedRequest = JsonParser.parseString(body).asJsonObject.apply {
			addProperty("qbot_reply_format", "messages_v1")
		}.toString()
		for (source in LLMSource.entries) {
			fixture(completion(reply)).use { fixture ->
				val result = fixture.dispatch(source, formattedRequest)
				assertEquals(200, result.status)
				val message = JsonParser.parseString(result.body).asJsonObject.getAsJsonArray("choices")[0].asJsonObject.getAsJsonObject("message")
				if (source == LLMSource.QQ) {
					assertEquals(listOf("First", "Second"), message.getAsJsonArray("qq_messages").map { it.asString })
					assertEquals("First\n\nSecond", fixture.history().single()[2])
				} else {
					assertFalse(message.has("qq_messages"))
				}
			}
		}
	}

	@Test
	fun `web client tool calls are settled without history until the final answer`() = runBlocking {
		val request = """{"tool_execution":"client","tools":[{"type":"function","function":{"name":"build","parameters":{"type":"object"}}}],"messages":[{"role":"user","content":"Build this"}],"group_context":[]}"""
		val toolResponse = """{"model":"private-model","choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"call-1","type":"function","function":{"name":"build","arguments":"{}"}}]}}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}"""
		fixture(toolResponse).use { fixture ->
			val result = fixture.dispatch(LLMSource.WEB, request)
			assertEquals(200, result.status)
			assertTrue(fixture.history().isEmpty())
			assertEquals(1, fixture.store.settlements.size)
			Mockito.verifyNoInteractions(fixture.conversations)
		}
		val continued = JsonParser.parseString(request).asJsonObject.apply {
			val assistant = JsonParser.parseString(toolResponse).asJsonObject.getAsJsonArray("choices")[0].asJsonObject.get("message")
			getAsJsonArray("messages").add(assistant)
			getAsJsonArray("messages").add(JsonParser.parseString("""{"role":"tool","tool_call_id":"call-1","content":"done"}"""))
		}.toString()
		fixture(completion("Built")).use { fixture ->
			val result = fixture.dispatch(LLMSource.WEB, continued)
			assertEquals(200, result.status)
			assertEquals("Build this", (fixture.history().single()[1] as JsonElement).asString)
			assertEquals("Built", fixture.history().single()[2])
			assertEquals(1, fixture.store.settlements.size)
		}
	}

	@Test
	fun `fallback retries server errors and empty responses with the backup model`() = runBlocking {
		for (empty in listOf(false, true)) fixture().use { f ->
			val original = f.service.providers.current()
			val backup = original.copy(name = "backup", chatCompletionsUrl = "https://backup.example/chat",
				models = original.models.mapValues { (_, value) -> value.copy(model = "backup-model") }, fastModel = "backup-model")
			f.configure(original.copy(fallbackProviders = listOf(backup)))
			f.responseHandler = { number -> if (number == 1) {
				if (empty) completion("") to HttpStatusCode.OK else "{}" to HttpStatusCode.ServiceUnavailable
			} else completion("backup answer") to HttpStatusCode.OK }
			val result = f.dispatch(LLMSource.QQ, body)
			assertEquals(200, result.status)
			assertEquals(2, f.requests)
			assertEquals("backup answer", f.history().single()[2])
			assertEquals(1, f.store.settlements.size)
			assertEquals("backup", f.usedProviders.last())
		}
	}

	@Test
	fun `fallback retries unknown provider and model routing errors with the backup model`() = runBlocking {
		val modelErrors = listOf(
			"""{"error":{"message":"unknown provider for model gemini-flash-lite-latest","type":"invalid_request_error"}}""" to HttpStatusCode.BadRequest,
			"""{"error":{"message":"The model gemini-flash-lite-latest does not exist","code":"model_not_found"}}""" to HttpStatusCode.NotFound,
			"""{"error":{"message":"无可用渠道","code":"no_available_channel"}}""" to HttpStatusCode.BadRequest,
		)
		for ((errorBody, statusCode) in modelErrors) fixture().use { f ->
			val original = f.service.providers.current()
			val backup = original.copy(
				name = "backup",
				chatCompletionsUrl = "https://backup.example/chat",
				models = original.models.mapValues { (_, value) -> value.copy(model = "backup-model") },
				fastModel = "backup-model",
			)
			f.configure(original.copy(fallbackProviders = listOf(backup)))
			f.responseHandler = { number ->
				if (number == 1) errorBody to statusCode
				else completion("backup answer") to HttpStatusCode.OK
			}
			val result = f.dispatch(LLMSource.QQ, body)
			assertEquals(200, result.status)
			assertEquals(2, f.requests)
			assertEquals("backup answer", f.history().single()[2])
			assertEquals("backup", f.usedProviders.last())
		}
	}

	@Test
	fun `streaming failover buffers content until backup succeeds`() = runBlocking {
		fixture().use { f ->
			val original = f.service.providers.current()
			val backup = original.copy(name = "backup", chatCompletionsUrl = "https://backup.example/chat")
			f.configure(original.copy(fallbackProviders = listOf(backup)))
			f.responseHandler = { number -> if (number == 1) "{}" to HttpStatusCode.ServiceUnavailable else completion("recovered") to HttpStatusCode.OK }
			val result = f.service.dispatchStreamChat(body, "token", "fast", "stream-id")
			val chunks = result.chunks.toList().joinToString("\n")
			assertEquals(2, f.requests)
			assertTrue(chunks.contains("recovered"))
			assertEquals("recovered", f.history().single()[2])
		}
	}

	@Test
	fun `backup tool receives the actual backup identity after connection failure`() = runBlocking {
		fixture().use { f ->
			val original = f.service.providers.current()
			val backup = original.copy(name = "backup", chatCompletionsUrl = "https://backup.example/chat", fastModel = "backup-model",
				models = original.models.mapValues { (_, value) -> value.copy(model = "backup-model") })
			f.configure(original.copy(fallbackProviders = listOf(backup)))
			Mockito.`when`(f.service.maxToolRounds).thenReturn(2)
			val call = """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c1","type":"function","function":{"name":"get_current_provider","arguments":"{}"}}]}}],"usage":{"prompt_tokens":10,"completion_tokens":5}}"""
			f.responseHandler = { number -> when (number) {
				1 -> throw java.io.IOException("connection failed")
				2 -> call to HttpStatusCode.OK
				else -> completion("answer") to HttpStatusCode.OK
			} }
			assertEquals(200, f.dispatch(LLMSource.QQ, body).status)
			val invocation = Mockito.mockingDetails(f.service.toolService).invocations.first { it.method.name == "execute" }
			val context = invocation.arguments[2] as LLMToolContext
			assertEquals("backup", context.provider)
			assertEquals("backup-model", context.model)
		}
	}

	@Test
	fun `failure after server tool execution does not retry`() = runBlocking {
		fixture().use { f ->
			val original = f.service.providers.current()
			f.configure(original.copy(fallbackProviders = listOf(original.copy(name = "backup"))))
			Mockito.`when`(f.service.maxToolRounds).thenReturn(2)
			val toolCall = """{"choices":[{"finish_reason":"tool_calls","message":{"role":"assistant","content":null,"tool_calls":[{"id":"c1","type":"function","function":{"name":"get_current_provider","arguments":"{}"}}]}}],"usage":{"prompt_tokens":10,"completion_tokens":5}}"""
			f.responseHandler = { number -> if (number == 1) toolCall to HttpStatusCode.OK else "{}" to HttpStatusCode.ServiceUnavailable }
			val result = f.dispatch(LLMSource.QQ, body)
			assertEquals(503, result.status)
			assertEquals(2, f.requests)
			val call = Mockito.mockingDetails(f.service.toolService).invocations.first { it.method.name == "execute" }
			assertEquals("test", (call.arguments[2] as LLMToolContext).provider)
		}
	}

	private fun completion(content: String = "answer"): String =
		"""{"model":"private-model","choices":[{"finish_reason":"stop","message":{"role":"assistant","content":${JsonPrimitive(content)}}}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}"""

	private suspend fun fixture(response: String = completion(), status: HttpStatusCode = HttpStatusCode.OK): Fixture {
		val file = tempDir.resolve("providers.json")
		Files.writeString(file, """
			{"defaultProvider":"test","providers":{"test":{
				"chatCompletionsUrl":"https://example.org/chat","responsesUrl":"unavailable","anthropicUrl":"unavailable","token":"test-token",
				"models":{
					"fast":{"model":"private-model","protocol":"chat-completions","pricing":{"inputCnyPerMillion":1,"outputCnyPerMillion":4}},
					"thinking":{"model":"private-model","protocol":"chat-completions"}
				}
			}}}
		""".trimIndent())
		val fixture = Fixture(response, status)
		fixture.configure(LLMProvider.fromConfig(file))
		return fixture
	}

	private class Fixture(response: String, status: HttpStatusCode) : AutoCloseable {
		val service = Mockito.mock(LLMServices::class.java)
		val store = AccountingStore()
		val conversations = Mockito.mock(LLMConversationService::class.java)
		var requests = 0
		var responseHandler: (Int) -> Pair<String, HttpStatusCode> = { response to status }
		val usedProviders = mutableListOf<String>()
		val usedHosts = mutableListOf<String>()
		val upstreamModels = mutableListOf<String>()
		val upstreamBodies = mutableListOf<String>()
		var decisionRequests = 0
		val decisionModels = mutableListOf<String>()
		private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
		private val client = HttpClient(MockEngine { request ->
			val requestBody = requestBodyText(request.body)
			if (request.url.encodedPath.endsWith("/decisions")) {
				decisionRequests++
				runCatching {
					JsonParser.parseString(requestBody).asJsonObject.get("model")?.asString
				}.getOrNull()?.let(decisionModels::add)
				respond(
					"""{"answers":[{"type":"choice","name":"route","choice":"thinking"}]}""",
					HttpStatusCode.OK,
					headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			} else {
				requests++
				usedHosts.add(request.url.host)
				usedProviders.add(if (request.url.host == "backup.example") "backup" else "test")
				runCatching {
					JsonParser.parseString(requestBody).asJsonObject.get("model")?.asString
				}.getOrNull()?.let(upstreamModels::add)
				if (requestBody.isNotBlank()) upstreamBodies.add(requestBody)
				val (responseBody, code) = responseHandler(requests)
				respond(responseBody, code)
			}
		}) { install(HttpTimeout) }

		private fun requestBodyText(body: Any): String = when (body) {
			is TextContent -> body.text
			is OutgoingContent.ByteArrayContent -> body.bytes().decodeToString()
			else -> ""
		}

		suspend fun configure(provider: LLMProvider) {
			val principal = LLMPrincipal(42, "Alice", LLMSource.WEB, "Alice")
			val providers = Mockito.mock(ReloadableLLMProvider::class.java)
			Mockito.`when`(providers.current()).thenReturn(provider)
			Mockito.`when`(service.providers).thenReturn(providers)
			Mockito.`when`(service.authenticateWeb("token")).thenReturn(principal)
			Mockito.`when`(service.authenticateServerToken("token")).thenReturn(true)
			Mockito.`when`(service.qqPrincipal(42, "Alice")).thenReturn(principal.copy(source = LLMSource.QQ, sourceIdentity = "42"))
			Mockito.`when`(service.modelPresetFromRequest("fast")).thenReturn("fast")
			val nodes = Mockito.mock(Nodes::class.java)
			Mockito.`when`(nodes.getServerFromToken("token")).thenReturn(1)
			Mockito.`when`(service.nodes).thenReturn(nodes)
			val users = Mockito.mock(UserORM::class.java)
			Mockito.`when`(users.readAsync("Player")).thenReturn(Mapping.Users("Player", 42))
			Mockito.`when`(service.userORM).thenReturn(users)
			Mockito.`when`(service.client).thenReturn(client)
			Mockito.`when`(service.dailyQuotaService).thenReturn(LLMDailyQuotaService(store, 100, 100, "Asia/Shanghai", configuredPromotionMultiplier = 1))
			Mockito.`when`(service.chatHistoryService).thenReturn(Mockito.mock(LLMChatHistoryService::class.java))
			Mockito.`when`(service.groupContextService).thenReturn(Mockito.mock(LLMGroupContextService::class.java))
			Mockito.`when`(service.memberProfileService).thenReturn(Mockito.mock(LLMMemberProfileService::class.java))
			Mockito.`when`(service.memberProfileContextService).thenReturn(Mockito.mock(LLMMemberProfileContextService::class.java))
			Mockito.`when`(service.memoryService).thenReturn(Mockito.mock(LLMMemoryService::class.java))
			Mockito.`when`(service.conversationService).thenReturn(conversations)
			Mockito.`when`(conversations.historyMessages(Mockito.anyString())).thenReturn(JsonArray())
			Mockito.`when`(service.ultraBriefQqUids).thenReturn(emptySet())
			Mockito.`when`(service.systemPrompt).thenReturn(ReloadableSystemPrompt(null, null, ""))
			Mockito.`when`(service.webSearchRules(Mockito.anyBoolean())).thenCallRealMethod()
			val tools = Mockito.mock(LLMToolService::class.java)
			Mockito.`when`(tools.definitions()).thenReturn(JsonArray())
			Mockito.`when`(tools.definitions(Mockito.anySet(), Mockito.nullable(String::class.java))).thenReturn(JsonArray())
			Mockito.`when`(tools.usesRemoteSearch()).thenReturn(true)
			Mockito.`when`(service.toolService).thenReturn(tools)
			Mockito.`when`(service.maxToolRounds).thenReturn(1)
			Mockito.`when`(service.initializationScope).thenReturn(scope)
			Mockito.`when`(service.accessRecordSchemaInitializationStarted).thenReturn(AtomicBoolean(true))
			Mockito.`when`(service.accessRecordSchemaReady).thenReturn(CompletableDeferred(Unit))
			Mockito.`when`(service.accessRecordRepository).thenReturn(Mockito.mock(LlmAccessRecordDbRepository::class.java))
		}

		suspend fun dispatch(source: LLMSource, body: String): LLMNonStreamResult = when (source) {
			LLMSource.WEB -> service.dispatchCompleteChat(body, "token", "fast", "request-1")
			LLMSource.QQ -> service.dispatchCompleteBotChat(body, "token", 42, null, "Alice", model = "fast", clientRequestId = "request-1")
			LLMSource.MINECRAFT -> service.dispatchCompleteMinecraftChat(body, "token", "Player", "0,64,0", "20", "fast", "request-1")
		}

		fun history(): List<Array<Any?>> = Mockito.mockingDetails(conversations).invocations
			.filter { it.method.name == "append" }.map { it.arguments }

		override fun close() {
			scope.cancel()
			client.close()
		}
	}

	private class AccountingStore : LLMQuotaStore {
		var status = LLMQuotaStatus.ACCEPTED
		var refunds = 0
		val settlements = mutableListOf<AiQuotaUsage>()
		val guestWindowLimits = mutableListOf<Int>()
		override suspend fun reserve(quotaKey: String, requestKey: String, limit: Int, expiresAtEpochSeconds: Long) =
			LLMQuotaStoreDecision(status, 1)
		override suspend fun reserveUnits(
			principal: LLMPrincipal, quotaKey: String, requestKey: String, limit: Int,
			expiresAt: Long, units: Int, mode: String, provider: String, model: String,
			estimatedCost: java.math.BigDecimal, groupId: Long?, groupLimit: Int, window: GuestWindowPolicy?,
		): LLMQuotaStoreDecision {
			window?.let { guestWindowLimits.add(it.limit) }
			val decision = reserve(quotaKey, requestKey, limit, expiresAt)
			return if (window != null && status == LLMQuotaStatus.FIVE_HOUR_EXCEEDED) {
				decision.copy(fiveHour = FiveHourQuota(window.limit, window.limit.toLong()))
			} else decision
		}
		override suspend fun used(quotaKey: String): Int = 0
		override suspend fun refund(reservation: LLMQuotaReservation): Int = 0.also { refunds++ }
		override suspend fun settle(reservation: LLMQuotaReservation, usage: AiQuotaUsage): LLMQuotaView {
			settlements.add(usage)
			return reservation.view.copy(used = 1, remaining = 99, chargedUnits = usage.chargedUnits)
		}
	}
}
