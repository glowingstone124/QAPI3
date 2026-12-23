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
import kotlinx.coroutines.runBlocking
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
	fun `decision input carries chat history and converts image parts`() {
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

		assertEquals(3, input!!.size())
		assertEquals("assistant", input[1].asJsonObject.get("role").asString)
		assertEquals("It looks like a chart.", input[1].asJsonObject.get("content").asString)
		val image = input[2].asJsonObject.get("content").asJsonArray[1].asJsonObject
		assertEquals("input_image", image.get("type").asString)
		assertEquals("data:image/png;base64,AAAA", image.get("image_url").asString)
		assertEquals("high", image.get("detail").asString)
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
}
