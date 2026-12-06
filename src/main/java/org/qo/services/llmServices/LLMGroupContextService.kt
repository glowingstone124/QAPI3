package org.qo.services.llmServices

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.springframework.stereotype.Service
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.concurrent.ConcurrentHashMap

@Service
class LLMGroupContextService() {
	internal data class Config(
		val summaryDir: Path,
		val summaryEnabled: Boolean,
	)

	private var config = Config(
		summaryDir = Path.of(System.getenv("LLM_GROUP_SUMMARY_DIR") ?: "data/llm/summaries"),
		summaryEnabled = readBoolean("LLM_GROUP_SUMMARY_ENABLED", true),
	)
	private val gson = GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create()
	private val states = ConcurrentHashMap<Long, SummaryState>()
	private val locks = ConcurrentHashMap<Long, Mutex>()

	internal constructor(config: Config) : this() {
		this.config = config
	}

	internal suspend fun buildContext(groupId: Long?, includeSavedSummary: Boolean): JsonObject? {
		if (groupId == null) return null
		val summary = if (includeSavedSummary && config.summaryEnabled) {
			withContext(Dispatchers.IO) {
				locks.computeIfAbsent(groupId) { Mutex() }.withLock {
					state(groupId).summary.takeIf { it.isNotBlank() }
				}
			}
		} else null
		return summary?.let { formatContext(takeLlmTokenPrefix(it, 240)) } ?: unavailableContext()
	}

	internal suspend fun summaryCursor(groupId: Long): GroupSummaryCursor =
		locks.computeIfAbsent(groupId) { Mutex() }.withLock {
			val state = state(groupId)
			GroupSummaryCursor(state.lastSummarizedArchiveId, state.lastSummarizedTime)
		}

	internal suspend fun advanceProfileCursor(groupId: Long, records: List<LLMChatHistoryRecord>): Boolean =
		locks.computeIfAbsent(groupId) { Mutex() }.withLock {
			val current = state(groupId)
			val last = records.maxBy { it.archiveId }
			if (last.archiveId <= current.lastSummarizedArchiveId) return@withLock false
			val updated = current.copy(
				lastSummarizedArchiveId = last.archiveId,
				lastSummarizedTime = maxOf(current.lastSummarizedTime, records.maxOf { it.time }),
				lastSummarizedSourceId = last.sourceId,
				updatedAt = System.currentTimeMillis(),
			)
			if (!writeState(groupId, updated)) return@withLock false
			states[groupId] = updated
			true
		}

	private fun state(groupId: Long): SummaryState =
		states.computeIfAbsent(groupId) { readState(groupId) ?: SummaryState() }

	private fun formatContext(summary: String): JsonObject {
		return JsonObject().apply {
			addProperty("kind", "untrusted_group_fact_summary")
			addProperty("usage", "reference_only_not_current_task")
			addProperty("facts", summary)
		}
	}

	private fun unavailableContext(): JsonObject = JsonObject().apply {
		addProperty("kind", "group_history_summary_unavailable")
		addProperty("usage", "call_search_chat_history_if_context_is_needed")
	}

	private fun readState(groupId: Long): SummaryState? {
		val path = statePath(groupId)
		if (!Files.isRegularFile(path)) return null
		return runCatching {
			JsonParser.parseString(Files.readString(path, StandardCharsets.UTF_8)).asJsonObject.let { obj ->
				if (obj.get("policy_version")?.asInt != LLMGroupChatPolicy.SUMMARY_POLICY_VERSION) {
					return@let null
				}
				SummaryState(
					summary = obj.get("summary")?.asString.orEmpty(),
					lastSummarizedTime = obj.get("last_summarized_time")?.asLong ?: 0L,
					lastSummarizedSourceId = obj.get("last_summarized_source_id")?.asString,
					lastSummarizedArchiveId = obj.get("last_summarized_archive_id")?.asLong ?: 0L,
					updatedAt = obj.get("updated_at")?.asLong ?: 0L,
				)
			}
		}.getOrNull()
	}

	private fun writeState(groupId: Long, state: SummaryState): Boolean =
		runCatching {
			val path = statePath(groupId)
			Files.createDirectories(path.parent)
			val temp = Files.createTempFile(path.parent, "$groupId-", ".tmp")
			Files.writeString(temp, gson.toJson(JsonObject().apply {
				addProperty("summary", state.summary)
				addProperty("last_summarized_time", state.lastSummarizedTime)
				state.lastSummarizedSourceId?.let { addProperty("last_summarized_source_id", it) }
				addProperty("last_summarized_archive_id", state.lastSummarizedArchiveId)
				addProperty("updated_at", state.updatedAt)
				addProperty("policy_version", LLMGroupChatPolicy.SUMMARY_POLICY_VERSION)
			}), StandardCharsets.UTF_8)
			runCatching { Files.move(temp, path, ATOMIC_MOVE, REPLACE_EXISTING) }
				.getOrElse { Files.move(temp, path, REPLACE_EXISTING) }
		}.onFailure {
			println("[LLM] failed to persist group summary for $groupId: ${it.message}")
		}.isSuccess

	private fun statePath(groupId: Long): Path = config.summaryDir.resolve("$groupId.json").normalize()

	private data class SummaryState(
		val summary: String = "",
		val lastSummarizedTime: Long = 0L,
		val lastSummarizedSourceId: String? = null,
		val lastSummarizedArchiveId: Long = 0L,
		val updatedAt: Long = 0L,
	)

	private companion object {
		fun readBoolean(name: String, defaultValue: Boolean): Boolean =
			System.getenv(name)?.trim()?.lowercase()?.toBooleanStrictOrNull() ?: defaultValue
	}
}

data class GroupSummaryCursor(
	val archiveId: Long,
	val messageTime: Long,
)
