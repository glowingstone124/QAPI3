package org.qo.services.llmServices

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class LLMChatHistoryServiceTest {
	private val repository = InMemoryChatHistoryRepository()
	private val service = LLMChatHistoryService(repository)

	@Test
	fun `archives idempotently and searches only the requested group`() = runBlocking {
		val groupOne = JsonArray().apply {
			add(message("m1", 1, "Alice", "讨论 Kotlin 协程", 1_700_000_000L))
		}
		service.archiveGroupContext(100, groupOne)
		service.archiveGroupContext(100, groupOne)
		service.archiveGroupContext(200, JsonArray().apply {
			add(message("m2", 2, "Bob", "讨论 Kotlin 服务端", 1_700_000_001L))
		})

		val results = service.search(100, "Kotlin")

		assertEquals(1, results.size)
		assertEquals("Alice", results.single().name)
		assertEquals(1_700_000_000_000L, results.single().time)
	}

	@Test
	fun `accepts live archive request format`() = runBlocking {
		val body = JsonObject().apply {
			add("messages", JsonArray().apply {
				add(message("onebot:9", 9, "Carol", "很久以前的决定", 123_456_789_000L))
			})
		}.toString()

		assertEquals(1, service.archiveRequest(300, body))
		assertTrue(service.search(300, "以前", uid = 9).single().content.contains("决定"))
	}

	@Test
	fun `uses qquid from the archive wire format`() = runBlocking {
		val body = JsonObject().apply {
			add("messages", JsonArray().apply {
				add(JsonObject().apply {
					addProperty("sourceId", "qquid-42")
					addProperty("qquid", 42)
					addProperty("name", "Alice")
					addProperty("content", "跨端身份")
					addProperty("time", 123_456_789_000L)
				})
			})
		}.toString()

		service.archiveRequest(301, body)

		assertEquals(42, service.search(301, "跨端").single().uid)
	}

	@Test
	fun `blank query returns latest messages for ambiguous followups`() = runBlocking {
		service.archiveGroupContext(400, JsonArray().apply {
			add(message("older", 1, "Alice", "第一条", 1_700_000_000L))
			add(message("newer", 2, "Bob", "第二条", 1_700_000_001L))
		})

		val result = service.search(400, "", limit = 1)

		assertEquals("第二条", result.single().content)
	}

	@Test
	fun `quote and search neighbors stay in their group and respect time bounds`() = runBlocking {
		service.archiveGroupContext(100, JsonArray().apply {
			add(message("before", 1, "Alice", "范围外", 1_700_000_000L))
			add(message("anchor", 2, "Bob", "最终决定", 1_700_000_001L))
			add(message("after", 3, "Clara", "周五交付", 1_700_000_002L))
		})
		service.archiveGroupContext(200, JsonArray().apply {
			add(message("anchor", 4, "Dave", "其他群", 1_700_000_001L))
		})

		val quoted = service.quotedContext(100, "anchor")
		assertEquals(listOf("anchor", "before", "after"), quoted.map { it.sourceId })
		val found = service.searchContext(100, "决定", 2, 1_700_000_001_000L, null, 12)
		assertEquals(listOf("anchor", "after"), found.map { it.sourceId })
		assertTrue(service.quotedContext(201, "anchor").isEmpty())
	}

	private fun message(sourceId: String, uid: Long, name: String, content: String, time: Long): JsonObject = JsonObject().apply {
		addProperty("sourceId", sourceId)
		addProperty("uid", uid)
		addProperty("name", name)
		addProperty("content", content)
		addProperty("time", time)
	}

	private class InMemoryChatHistoryRepository : LLMChatHistoryRepository {
		private val records = linkedMapOf<Pair<Long, String>, LLMChatHistoryRecord>()

		override suspend fun insert(records: List<LLMChatHistoryRecord>): Int {
			var inserted = 0
			records.forEach { record ->
				if (this.records.putIfAbsent(record.groupId to record.sourceId, record) == null) inserted++
			}
			return inserted
		}

		override suspend fun search(
			groupId: Long,
			query: String,
			uid: Long?,
			fromTime: Long?,
			toTime: Long?,
			limit: Int,
		): List<LLMChatHistoryRecord> = records.values
			.filter { it.groupId == groupId }
			.filter { query.isBlank() || it.content.contains(query) || it.name.contains(query) }
			.filter { uid == null || it.uid == uid }
			.filter { fromTime == null || it.time >= fromTime }
			.filter { toTime == null || it.time <= toTime }
			.sortedByDescending { it.time }
			.take(limit)

		override suspend fun findBySource(groupId: Long, sourceId: String) = records[groupId to sourceId]

		override suspend fun neighbors(groupId: Long, anchor: LLMChatHistoryRecord, perSide: Int): List<LLMChatHistoryRecord> {
			val group = records.values.filter { it.groupId == groupId }.sortedBy { it.time }
			val before = group.filter { it.time < anchor.time }.takeLast(perSide)
			val after = group.filter { it.time > anchor.time }.take(perSide)
			return before + after
		}

		override suspend fun digestMessages(groupId: Long, fromTime: Long, untilTime: Long, limit: Int) =
			records.values.filter { it.groupId == groupId && it.time in fromTime..<untilTime }.take(limit)

		override suspend fun findGroupIds(limit: Int): List<Long> = records.values
			.map { it.groupId }
			.distinct()
			.take(limit)

		override suspend fun findForSummary(
			groupId: Long,
			afterArchiveId: Long,
			fromTime: Long,
			limit: Int,
		): List<LLMChatHistoryRecord> = records.values
			.filter { it.groupId == groupId }
			.filter { if (afterArchiveId > 0) it.archiveId > afterArchiveId else it.time >= fromTime }
			.sortedBy { it.archiveId }
			.take(limit)
	}
}
