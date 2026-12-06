package org.qo.services.llmServices

import com.google.gson.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class LLMRecentGroupMessagesTest {
	@Test
	fun `recent messages retain distinct ids and omit the triggering message`() {
		val summary = JsonObject().apply { addProperty("facts", "群摘要") }
		val context = withRecentGroupMessages(
			summary,
			listOf(
				record("onebot:3", 11, "同名", "当前问题", 3),
				record("onebot:2", 22, "同名", "第二个人发言", 2),
				record("onebot:1", 11, "同名", "第一个人发言", 1),
			),
			currentSourceId = "onebot:3",
			currentUid = 11,
		)!!
		val recent = context.getAsJsonArray("recent_messages")

		assertEquals("群摘要", context.get("facts").asString)
		assertFalse(summary.has("recent_messages"))
		assertEquals(2, recent.size())
		assertEquals(11, recent[0].asJsonObject.get("qquid").asLong)
		assertEquals("onebot:1", recent[0].asJsonObject.get("source_id").asString)
		assertEquals(true, recent[0].asJsonObject.get("is_current_sender").asBoolean)
		assertEquals("第一个人发言", recent[0].asJsonObject.get("text").asString)
		assertEquals(22, recent[1].asJsonObject.get("qquid").asLong)
		assertEquals(false, recent[1].asJsonObject.get("is_current_sender").asBoolean)
		assertEquals("同名", recent[1].asJsonObject.get("nickname").asString)
	}

	@Test
	fun `prioritizes an old quote and its context within the combined prompt budget`() {
		val quote = record("qq-official:old", 99, "引用用户", "旧决定", 1)
		val neighbor = record("qq-official:neighbor", 98, "另一用户", "这周执行", 2)
		val traffic = (25 downTo 3).map { number ->
			record("qq-official:$number", number.toLong(), "user$number", "中".repeat(700), number.toLong())
		}
		val context = withRecentGroupMessages(
			JsonObject().apply { addProperty("facts", "旧".repeat(240)) },
			listOf(quote, neighbor) + traffic, "qq-official:25", 25, quote.sourceId,
		)!!
		val recent = context.getAsJsonArray("recent_messages")
		assertEquals(quote.sourceId, recent[0].asJsonObject.get("source_id").asString)
		assertEquals(true, recent[0].asJsonObject.get("quoted").asBoolean)
		assertEquals(neighbor.sourceId, recent[1].asJsonObject.get("source_id").asString)
		assertFalse(context.toString().contains("qq-official:25"))
		kotlin.test.assertTrue(recent.size() <= 6)
		kotlin.test.assertTrue(estimateLlmTextTokens(context.toString()) <= 1000)
	}

	private fun record(sourceId: String, uid: Long, name: String, content: String, time: Long) =
		LLMChatHistoryRecord(sourceId, 100, uid, name, content, time, time)
}
