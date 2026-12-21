package org.qo.services.llmServices

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.qo.services.llmServices.tools.GetUserQuotaTool
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class GetUserQuotaToolTest {
	@Test
	fun `tool returns remaining quota and guest details when user is not registered`() = runBlocking {
		val store = InMemoryQuotaStore()
		val quotaService = LLMDailyQuotaService(store, 50, 20, "Asia/Shanghai", personalWeeklyPercent = 100, guestWindowEnabled = false, configuredPromotionMultiplier = 1)
		val now = Instant.now()
		val tool = GetUserQuotaTool(quotaService)

		// Reserve 5 turns as guest
		val principal = LLMPrincipal(123456L, "tester", LLMSource.QQ, "123456", hasAccount = false)
		for (i in 1..5) {
			quotaService.reserve(principal, "req-$i", now)
		}

		val context = LLMToolContext(groupId = 100L, uid = "123456", name = "tester")
		val resultJson = tool.execute(JsonObject(), context)
		val result = JsonParser.parseString(resultJson).asJsonObject

		assertEquals("get_user_quota", result.get("tool").asString)
		assertEquals(123456L, result.get("uid").asLong)
		assertEquals(20, result.get("limit").asInt)
		assertEquals(5, result.get("used").asInt)
		assertEquals(15, result.get("remaining").asInt)
		assertFalse(result.get("has_qo_account").asBoolean)
		assertEquals("游客", result.get("account_type").asString)
		assertTrue(result.has("tip"))
	}

	@Test
	fun `tool supports querying target_uid from args`() = runBlocking {
		val store = InMemoryQuotaStore()
		val quotaService = LLMDailyQuotaService(store, 50, 20, "Asia/Shanghai", personalWeeklyPercent = 100, guestWindowEnabled = false, configuredPromotionMultiplier = 1)
		val now = Instant.now()
		val tool = GetUserQuotaTool(quotaService)

		val targetPrincipal = LLMPrincipal(888888L, "other", LLMSource.QQ, "888888", hasAccount = false)
		quotaService.reserve(targetPrincipal, "req-target-1", now)

		val context = LLMToolContext(groupId = 100L, uid = "123456", name = "tester")
		val args = JsonObject().apply { addProperty("target_uid", "888888") }
		val resultJson = tool.execute(args, context)
		val result = JsonParser.parseString(resultJson).asJsonObject

		assertEquals("forbidden", result.get("error").asString)
	}

	@Test
	fun `tool returns group quota fields when executed in group context`() = runBlocking {
		val store = InMemoryQuotaStore()
		val quotaService = LLMDailyQuotaService(
			store, 50, 20, "Asia/Shanghai",
			personalWeeklyPercent = 100, guestWindowEnabled = false, configuredPromotionMultiplier = 1,
			configuredGroupWeeklyLimit = 500,
			configuredPilotQuotaGroups = "*",
		)
		val tool = GetUserQuotaTool(quotaService)

		val context = LLMToolContext(groupId = 946085440L, uid = "123456", name = "tester")
		val resultJson = tool.execute(JsonObject(), context)
		val result = JsonParser.parseString(resultJson).asJsonObject

		assertEquals("get_user_quota", result.get("tool").asString)
		assertEquals(123456L, result.get("uid").asLong)
		assertEquals(20, result.get("limit").asInt)
		assertEquals(0, result.get("used").asInt)
		assertEquals(20, result.get("remaining").asInt)
		assertTrue(result.has("group_limit"))
		assertEquals(500, result.get("group_limit").asInt)
		assertEquals(0, result.get("group_used").asInt)
		assertEquals(500, result.get("group_remaining").asInt)
	}

	@Test
	fun `tool omits group quota fields when executed in private context`() = runBlocking {
		val store = InMemoryQuotaStore()
		val quotaService = LLMDailyQuotaService(
			store, 50, 20, "Asia/Shanghai",
			personalWeeklyPercent = 100, guestWindowEnabled = false, configuredPromotionMultiplier = 1,
			configuredGroupWeeklyLimit = 500,
			configuredPilotQuotaGroups = "*",
		)
		val tool = GetUserQuotaTool(quotaService)

		val context = LLMToolContext(groupId = null, uid = "123456", name = "tester")
		val resultJson = tool.execute(JsonObject(), context)
		val result = JsonParser.parseString(resultJson).asJsonObject

		assertEquals("get_user_quota", result.get("tool").asString)
		assertEquals(123456L, result.get("uid").asLong)
		assertFalse(result.has("group_limit"))
		assertFalse(result.has("group_used"))
		assertFalse(result.has("group_remaining"))
	}

	@Test
	fun `tool returns missing_uid error when context has no uid and args is empty`() = runBlocking {
		val quotaService = LLMDailyQuotaService(InMemoryQuotaStore(), 50, 20, "Asia/Shanghai", personalWeeklyPercent = 100, guestWindowEnabled = false, configuredPromotionMultiplier = 1)
		val tool = GetUserQuotaTool(quotaService)

		val context = LLMToolContext(groupId = 100L, uid = null, name = "tester")
		val resultJson = tool.execute(JsonObject(), context)
		val result = JsonParser.parseString(resultJson).asJsonObject

		assertEquals("missing_uid", result.get("error").asString)
	}

	private class InMemoryQuotaStore : LLMQuotaStore {
		private val counts = mutableMapOf<String, Int>()
		private val requests = mutableMapOf<String, String>()

				override suspend fun reserve(
			quotaKey: String,
			requestKey: String,
			limit: Int,
			expiresAtEpochSeconds: Long,
		): LLMQuotaStoreDecision? {
			val current = counts[quotaKey] ?: 0
			if (requestKey in requests) {
				return LLMQuotaStoreDecision(LLMQuotaStatus.DUPLICATE, current)
			}
			if (current >= limit) {
				return LLMQuotaStoreDecision(LLMQuotaStatus.EXCEEDED, current)
			}
			requests[requestKey] = "reserved"
			counts[quotaKey] = current + 1
			return LLMQuotaStoreDecision(LLMQuotaStatus.ACCEPTED, current + 1)
		}

				override suspend fun refund(reservation: LLMQuotaReservation): Int? = null

				override suspend fun used(quotaKey: String): Int? = counts[quotaKey] ?: 0
	}
}
