package org.qo.services.llmServices

import com.google.gson.JsonObject
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.TimeUnit

internal class LLMGroupDigestCache(
	private val nowNanos: () -> Long = System::nanoTime,
) {
	private data class Key(val groupId: Long, val day: LocalDate)
	private data class Entry(val revision: Long, val generatedAt: Long, val digest: LLMGroupDigest, val partial: Boolean)
	internal data class Result(val digest: LLMGroupDigest, val partial: Boolean, val cached: Boolean)

	private val locks = List(64) { Mutex() }
	private val values = LinkedHashMap<Key, Entry>(256, 0.75f, true)

	suspend fun summarize(
		groupId: Long,
		day: LocalDate,
		loadMessages: suspend () -> List<LLMChatHistoryRecord>,
		generate: suspend (List<LLMChatHistoryRecord>) -> LLMGroupDigest?,
	): Result? {
		val key = Key(groupId, day)
		return locks[Math.floorMod(key.hashCode(), locks.size)].withLock {
			val previous = synchronized(values) { values[key] }
			if (previous != null && nowNanos() - previous.generatedAt < TimeUnit.MINUTES.toNanos(5)) {
				return@withLock Result(previous.digest, previous.partial, cached = true)
			}
			val messages = loadMessages()
			if (messages.isEmpty()) return@withLock Result(LLMGroupDigest("这一天还没有已归档的群消息。", 0), false, false)
			val revision = messages.maxOf { it.archiveId }
			if (previous != null && previous.revision == revision) {
				return@withLock Result(previous.digest, previous.partial, cached = true)
			}
			val digest = generate(messages.take(200)) ?: return@withLock null
			val partial = digest.messagesUsed < messages.size
			synchronized(values) {
				values[key] = Entry(revision, nowNanos(), digest, partial)
				if (values.size > 256) values.remove(values.keys.first())
			}
			Result(digest, partial, cached = false)
		}
	}
}

private val groupDigestZone = ZoneId.of("Asia/Shanghai")

internal suspend fun LLMServices.summarizeBotHistory(
	token: String,
	groupId: Long,
	uid: Long,
	period: String,
	clock: Clock = Clock.systemUTC(),
): LLMNonStreamResult {
	if (!authenticateServerToken(token)) {
		return LLMNonStreamResult(401, errorJson("invalid_token", "Bot token 验证失败"))
	}
	if (uid <= 0 || uid in blockedQqUids) {
		return LLMNonStreamResult(403, errorJson("blocked_user", "该用户暂时不能使用此功能"))
	}
	if (uid !in providers.current().adminUids) {
		return LLMNonStreamResult(403, errorJson("admin_required", "仅管理员可调用群摘要"))
	}
	if (groupId <= 0 || period !in setOf("today", "yesterday")) {
		return LLMNonStreamResult(400, errorJson("bad_request", "群摘要支持 today 或 yesterday"))
	}
	val today = LocalDate.now(clock.withZone(groupDigestZone))
	val day = if (period == "yesterday") today.minusDays(1) else today
	val from = day.atStartOfDay(groupDigestZone).toInstant().toEpochMilli()
	val until = day.plusDays(1).atStartOfDay(groupDigestZone).toInstant().toEpochMilli()
	val result = groupDigestCache.summarize(
		groupId = groupId,
		day = day,
		loadMessages = { chatHistoryService.digestMessages(groupId, from, until) },
		generate = { messages -> generateGroupDigest(messages) },
	) ?: return LLMNonStreamResult(503, errorJson("summary_unavailable", "暂时无法生成群摘要，请稍后重试"))
	return LLMNonStreamResult(200, JsonObject().apply {
		addProperty("date", day.toString())
		addProperty("summary", result.digest.summary)
		addProperty("messages_used", result.digest.messagesUsed)
		addProperty("partial", result.partial)
		addProperty("cached", result.cached)
	}.toString())
}
