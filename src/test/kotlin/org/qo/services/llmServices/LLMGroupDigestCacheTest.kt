package org.qo.services.llmServices

import com.google.gson.JsonParser
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.mockito.Mockito
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LLMGroupDigestCacheTest {
	@Test
	fun `only administrators can request group digests even when a digest is cached`() = runBlocking {
		val provider = Mockito.mock(LLMProvider::class.java)
		val providers = Mockito.mock(ReloadableLLMProvider::class.java)
		val service = Mockito.mock(LLMServices::class.java)
		val history = Mockito.mock(LLMChatHistoryService::class.java)
		val cache = LLMGroupDigestCache { 0L }
		val clock = Clock.fixed(Instant.parse("2026-12-06T00:00:00Z"), ZoneOffset.UTC)
		val day = LocalDate.of(2026, 12, 6)
		Mockito.`when`(provider.adminUids).thenReturn(setOf(42L))
		Mockito.`when`(providers.current()).thenReturn(provider)
		Mockito.`when`(service.providers).thenReturn(providers)
		Mockito.`when`(service.authenticateServerToken("token")).thenReturn(true)
		Mockito.`when`(service.blockedQqUids).thenReturn(emptySet())
		Mockito.`when`(service.groupDigestCache).thenReturn(cache)
		Mockito.`when`(service.chatHistoryService).thenReturn(history)

		suspend fun assertForbidden(period: String) {
			val result = service.summarizeBotHistory("token", 10, 43, period, clock)
			assertEquals(403, result.status)
			assertEquals("admin_required", JsonParser.parseString(result.body).asJsonObject
				.getAsJsonObject("error").get("code").asString)
		}

		assertForbidden("yesterday")
		cache.summarize(
			10, day,
			loadMessages = { listOf(LLMChatHistoryRecord("message", 10, 2, "Bob", "群决定", 1, 2, 3)) },
			generate = { LLMGroupDigest("群摘要", 1) },
		)
		assertForbidden("today")

		val result = service.summarizeBotHistory("token", 10, 42, "today", clock)
		assertEquals(200, result.status)
		val body = JsonParser.parseString(result.body).asJsonObject
		assertEquals("群摘要", body.get("summary").asString)
		assertTrue(body.get("cached").asBoolean)
		Mockito.verifyNoInteractions(history)
	}

	@Test
	fun `concurrent requests share a digest and only new archive revisions regenerate it`() = runBlocking {
		var now = 0L
		var revision = 3L
		var calls = 0
		val cache = LLMGroupDigestCache { now }
		val today = LocalDate.of(2026, 12, 6)
		suspend fun summarize(group: Long = 10, day: LocalDate = today) = cache.summarize(
			group, day,
			loadMessages = { listOf(LLMChatHistoryRecord("message", group, 2, "Bob", "群决定", 1, 2, revision)) },
			generate = { calls++; LLMGroupDigest("$group/$day/${it.first().archiveId}", 1) },
		)!!

		val first = async { summarize() }
		val concurrent = async { summarize() }
		assertFalse(first.await().cached)
		assertTrue(concurrent.await().cached)
		assertEquals(1, calls)

		now += TimeUnit.MINUTES.toNanos(6)
		assertTrue(summarize().cached)
		assertFalse(summarize(group = 11).cached)
		assertFalse(summarize(day = today.minusDays(1)).cached)
		revision++
		assertFalse(summarize().cached)
		assertEquals(4, calls)
	}
}
