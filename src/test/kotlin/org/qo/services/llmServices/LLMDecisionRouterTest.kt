package org.qo.services.llmServices

import com.google.gson.JsonParser
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.coroutines.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LLMDecisionRouterTest {
	private val chatRequest = """
		{
		  "messages": [
		    {"role": "user", "content": "Explain why this algorithm is quadratic"}
		  ]
		}
	""".trimIndent()

	@Test
	fun `decision request uses the official choice schema and accepts each working mode`() = runBlocking {
		for (expectedRoute in listOf("fast", "thinking")) {
			var sentRequest = ""
			var authorization = ""
			val engine = MockEngine { request ->
				authorization = request.headers[HttpHeaders.Authorization].orEmpty()
				sentRequest = (request.body as TextContent).text
				respond(
					"""{"answers":[{"type":"choice","name":"route","choice":"$expectedRoute","confidence":0.9}]}""",
					HttpStatusCode.OK,
					headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
				)
			}
			HttpClient(engine) { install(HttpTimeout) }.use { client ->
				val selected = chooseWorkingMode(
					client,
					LLMDecisionConfig("https://api.openai.com/v1/decisions", "decision-router", "decision-test-token", 1000),
					chatRequest,
				)
				assertEquals(expectedRoute, selected)
			}

			assertEquals("Bearer decision-test-token", authorization)
			val request = JsonParser.parseString(sentRequest).asJsonObject
			assertEquals("decision-router", request.get("model").asString)
			assertEquals("Explain why this algorithm is quadratic", request.getAsJsonArray("input")[0]
				.asJsonObject.get("content").asString)
			val question = request.getAsJsonArray("questions")[0].asJsonObject
			assertEquals("choice", question.get("type").asString)
			assertEquals("route", question.get("name").asString)
			assertEquals(
				listOf("fast", "thinking"),
				question.getAsJsonArray("choices").map { it.asJsonObject.get("value").asString },
			)
		}
	}

	@Test
	fun `decision sees only latest user text and attachment markers`() {
		val input = decisionInputFromChatRequest(
			"""
				{
				  "messages": [
				    {"role": "user", "content": "What is in this picture?"},
				    {"role": "assistant", "content": "It looks like a chart."},
				    {"role": "user", "content": [
				      {"type": "text", "text": "Please inspect the trend"},
				      {"type": "image_url", "image_url": {"url": "data:image/png;base64,AAAA", "detail": "high"}}
				    ]}
				  ]
				}
			""".trimIndent(),
		)

		assertEquals("Please inspect the trend\n[image]", input!!.single().asJsonObject["content"].asString)
		val longText = "start" + "🌿".repeat(800) + "end"
		val body = """{"messages":[{"role":"user","content":"$longText"}]}"""
		val excerpt = decisionInputFromChatRequest(body)!!.single().asJsonObject["content"].asString
		assertEquals("start" + "🌿".repeat(315) + "…" + "🌿".repeat(188) + "end", excerpt)
	}

	@Test
	fun `invalid answer shape never selects an unconfigured route`() {
		for (body in listOf(
			"not-json",
			"""{"answers":[]}""",
			"""{"answers":[{"type":"refusal","name":"route"}]}""",
			"""{"answers":[{"type":"choice","name":"other","choice":"thinking"}]}""",
			"""{"answers":[{"type":"choice","name":"route","choice":"unknown"}]}""",
		)) {
			assertNull(decisionRouteFromResponse(body))
		}
		assertEquals("thinking", decisionRouteFromResponse(
			"""{"answers":[{"type":"choice","name":"route","choice":"Thinking"}]}""",
		))
	}

	@Test
	fun `decision API failure falls back to fast`() = runBlocking {
		val engine = MockEngine {
			respond("unavailable", HttpStatusCode.ServiceUnavailable)
		}
		HttpClient(engine) { install(HttpTimeout) }.use { client ->
			assertEquals(
				"fast",
				chooseWorkingMode(
					client,
					LLMDecisionConfig("https://api.openai.com/v1/decisions", "decision-router", "decision-test-token", 1000),
					chatRequest,
				),
			)
		}
	}

	@Test
	fun `request with no supported messages skips decision API`() = runBlocking {
		var requests = 0
		val engine = MockEngine {
			requests++
			respond("{}", HttpStatusCode.OK)
		}
		HttpClient(engine) { install(HttpTimeout) }.use { client ->
			assertEquals(
				"fast",
				chooseWorkingMode(
					client,
					LLMDecisionConfig("https://api.openai.com/v1/decisions", "decision-router", "decision-test-token", 1000),
					"""{"messages":[{"role":"tool","content":"result"}]}""",
				),
			)
		}
		assertEquals(0, requests)
	}

	@Test
	fun `auto makes one decision per conversation regardless of wording`() = runBlocking {
		val config = LLMDecisionConfig("https://router.example/decisions", "router", "test", 1000)
		val engine = MockEngine {
			respond("""{"answers":[{"name":"route","type":"choice","choice":"thinking"}]}""")
		}
		HttpClient(engine) { install(HttpTimeout) }.use { client ->
			fun message(text: String) = """{"messages":[{"role":"user","content":"$text"}]}"""
			suspend fun route(body: String) = chooseWorkingMode(client, config, body, 42, "a")
			for (text in listOf("你好！", "Hello", "现在几点？", "我在看什么", "我背包里有什么")) {
				assertEquals("thinking", route(message(text)))
			}
			assertEquals(1, engine.requestHistory.size)
			val question = message("比较这两种方案")
			val next = question.dropLast(2) + """,{"role":"assistant","content":"A"},{"role":"user","content":"继续"}]}"""
			assertEquals("thinking", route(question))
			assertEquals("thinking", route(question))
			assertEquals("thinking", route(next))
			assertEquals("thinking", route(next.replace("继续", "继续，分析边界条件")))
			val image = message("你好").replace("\"你好\"", """[{"type":"text","text":"你好"},{"type":"image_url","image_url":"https://example.org/test.png"}]""")
			assertEquals("thinking", route(image))
			assertEquals(1, engine.requestHistory.size)
			chooseWorkingMode(client, config, question, 43, "a")
			chooseWorkingMode(client, config, question, 42, "b")
			chooseWorkingMode(client, config.copy(model = "other"), question, 42, "a")
			assertEquals(4, engine.requestHistory.size)
		}
	}

	@Test
	fun `concurrent decisions share work and expiry and failure allow retries`(): Unit = runBlocking {
		var now = 0L
		val cache = AutoRouteCache { now }
		val input = chatRequest
		val gate = CompletableDeferred<Unit>()
		var calls = 0
		val requests = List(12) {
			async(start = CoroutineStart.UNDISPATCHED) {
				cache.resolve(1, "same", "turn $it") {
					calls++
					gate.await()
					"thinking"
				}
			}
		}
		gate.complete(Unit)
		assertEquals(List(12) { "thinking" }, requests.awaitAll())
		assertEquals(1, calls)
		assertEquals("thinking", cache.resolve(1, null, input) { "thinking" })
		assertEquals("thinking", cache.resolve(1, null, input) { error("duplicate") })
		assertEquals("fast", cache.resolve(1, null, "different") { "fast" })
		now = 600_000_000_000L
		assertEquals("thinking", cache.resolve(1, "same", "new question") { error("same conversation") })
		assertEquals("fast", cache.resolve(1, null, input) { null })
		assertEquals("thinking", cache.resolve(1, null, input) { "thinking" })
	}
}
