package org.qo.services.llmServices

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LLMGroupDigestCacheTest {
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
