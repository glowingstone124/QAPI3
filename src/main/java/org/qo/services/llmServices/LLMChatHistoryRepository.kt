package org.qo.services.llmServices

import jakarta.annotation.PreDestroy
import org.qo.datas.ReactiveDatabase
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Repository

interface LLMChatHistoryRepository {
	suspend fun insert(records: List<LLMChatHistoryRecord>): Int
	suspend fun search(
		groupId: Long,
		query: String,
		uid: Long?,
		fromTime: Long?,
		toTime: Long?,
		limit: Int
	): List<LLMChatHistoryRecord>

	suspend fun findBySource(groupId: Long, sourceId: String): LLMChatHistoryRecord?
	suspend fun neighbors(groupId: Long, anchor: LLMChatHistoryRecord, perSide: Int): List<LLMChatHistoryRecord>
	suspend fun digestMessages(groupId: Long, fromTime: Long, untilTime: Long, limit: Int): List<LLMChatHistoryRecord>
	suspend fun findGroupIds(limit: Int): List<Long>
	suspend fun findForSummary(
		groupId: Long,
		afterArchiveId: Long,
		fromTime: Long,
		limit: Int
	): List<LLMChatHistoryRecord>
}

@Repository
class R2dbcLLMChatHistoryRepository(
	private val database: ReactiveDatabase,
) : LLMChatHistoryRepository {
	private val schema = StartupSchemaInitializer("LLM chat history table init failed")

	@EventListener(ApplicationReadyEvent::class)
	fun initializeSchema() = schema.start {
		database.execute(
			"""
			CREATE TABLE IF NOT EXISTS llm_chat_history (
				id BIGINT AUTO_INCREMENT PRIMARY KEY,
				source_id VARCHAR(80) NOT NULL,
				group_id BIGINT NOT NULL,
				uid BIGINT NOT NULL,
				name VARCHAR(160) NOT NULL,
				content TEXT NOT NULL,
				message_time BIGINT NOT NULL,
				created_at BIGINT NOT NULL,
				UNIQUE KEY uk_llm_chat_source (group_id, source_id),
				INDEX idx_llm_chat_group_time (group_id, message_time),
				INDEX idx_llm_chat_group_uid_time (group_id, uid, message_time)
			)
			""".trimIndent()
		)
	}

	@PreDestroy
	fun shutdown() = schema.close()

	override suspend fun insert(records: List<LLMChatHistoryRecord>): Int {
		if (records.isEmpty()) return 0
		schema.await()
		return records.chunked(200).sumOf { batch ->
			val placeholders = batch.joinToString(", ") { "(?, ?, ?, ?, ?, ?, ?)" }
			database.execute(
				"""
				INSERT IGNORE INTO llm_chat_history
				(source_id, group_id, uid, name, content, message_time, created_at)
				VALUES $placeholders
				""".trimIndent(),
				batch.flatMap { record ->
					listOf(
						record.sourceId,
						record.groupId,
						record.uid,
						record.name,
						record.content,
						record.time,
						record.createdAt,
					)
				}
			).toInt()
		}
	}

	override suspend fun search(
		groupId: Long,
		query: String,
		uid: Long?,
		fromTime: Long?,
		toTime: Long?,
		limit: Int,
	): List<LLMChatHistoryRecord> {
		schema.await()
		val clauses = mutableListOf("group_id = ?")
		val bindings = mutableListOf<Any?>(groupId)
		val terms = query.split(' ').filter { it.isNotBlank() }.distinct().take(5)
		val match = "(content LIKE ? ESCAPE '!' OR name LIKE ? ESCAPE '!')"
		val patterns = terms.map(::containsPattern)
		if (terms.isNotEmpty()) {
			clauses += terms.joinToString(" OR ", prefix = "(", postfix = ")") { match }
			for (pattern in patterns) {
				bindings += pattern
				bindings += pattern
			}
		}
		if (uid != null) {
			clauses += "uid = ?"
			bindings += uid
		}
		if (fromTime != null) {
			clauses += "message_time >= ?"
			bindings += fromTime
		}
		if (toTime != null) {
			clauses += "message_time <= ?"
			bindings += toTime
		}
		val relevanceOrder = if (patterns.size > 1) {
			for (pattern in patterns) {
				bindings += pattern
				bindings += pattern
			}
			patterns.joinToString(" + ", prefix = "(", postfix = ") DESC, ") { "CASE WHEN $match THEN 1 ELSE 0 END" }
		} else ""
		bindings += limit.coerceIn(1, 50)
		return database.all(
			"""
			SELECT id, source_id, group_id, uid, name, content, message_time, created_at
			FROM llm_chat_history
			WHERE ${clauses.joinToString(" AND ")}
			ORDER BY ${relevanceOrder}message_time DESC, id DESC
			LIMIT ?
			""".trimIndent(),
			bindings,
			::toRecord,
		)
	}

	override suspend fun findBySource(groupId: Long, sourceId: String): LLMChatHistoryRecord? {
		schema.await()
		return database.one(
			"""
			SELECT id, source_id, group_id, uid, name, content, message_time, created_at
			FROM llm_chat_history WHERE group_id = ? AND source_id = ?
			""".trimIndent(),
			listOf(groupId, sourceId),
			::toRecord,
		)
	}

	override suspend fun neighbors(groupId: Long, anchor: LLMChatHistoryRecord, perSide: Int): List<LLMChatHistoryRecord> {
		schema.await()
		val result = mutableListOf<LLMChatHistoryRecord>()
		for (after in listOf(false, true)) {
			val comparison = if (after) ">" else "<"
			val direction = if (after) "ASC" else "DESC"
			result += database.all(
				"""
				SELECT id, source_id, group_id, uid, name, content, message_time, created_at
				FROM llm_chat_history
				WHERE group_id = ? AND (message_time $comparison ? OR (message_time = ? AND id $comparison ?))
				ORDER BY message_time $direction, id $direction
				LIMIT ?
				""".trimIndent(),
				listOf(groupId, anchor.time, anchor.time, anchor.archiveId, perSide.coerceIn(1, 2)),
				::toRecord,
			)
		}
		return result
	}

	override suspend fun digestMessages(groupId: Long, fromTime: Long, untilTime: Long, limit: Int): List<LLMChatHistoryRecord> {
		schema.await()
		return database.all(
			"""
			SELECT id, source_id, group_id, uid, name, content, message_time, created_at
			FROM llm_chat_history
			WHERE group_id = ? AND message_time >= ? AND message_time < ?
			  AND content <> '.summary' AND content NOT LIKE '.summary %'
			  AND (uid <> 0 OR content NOT LIKE '____-__-__ 群摘要%')
			ORDER BY message_time DESC, id DESC
			LIMIT ?
			""".trimIndent(),
			listOf(groupId, fromTime, untilTime, limit),
			::toRecord,
		)
	}

	private fun containsPattern(term: String): String =
		"%" + term.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%"

	override suspend fun findGroupIds(limit: Int): List<Long> {
		schema.await()
		return database.all(
			"""
			SELECT group_id
			FROM llm_chat_history
			GROUP BY group_id
			ORDER BY MAX(id) DESC
			LIMIT ?
			""".trimIndent(),
			listOf(limit.coerceIn(1, 10_000)),
		) { row -> row.get("group_id", java.lang.Long::class.java)!!.toLong() }
	}

	override suspend fun findForSummary(
		groupId: Long,
		afterArchiveId: Long,
		fromTime: Long,
		limit: Int,
	): List<LLMChatHistoryRecord> {
		schema.await()
		val cursorClause = if (afterArchiveId > 0) "id > ?" else "message_time >= ?"
		val cursorValue = if (afterArchiveId > 0) afterArchiveId else fromTime.coerceAtLeast(0)
		return database.all(
			"""
			SELECT id, source_id, group_id, uid, name, content, message_time, created_at
			FROM llm_chat_history
			WHERE group_id = ? AND $cursorClause
			ORDER BY id ASC
			LIMIT ?
			""".trimIndent(),
			listOf(groupId, cursorValue, limit.coerceIn(1, 2000)),
			::toRecord,
		)
	}

	private fun toRecord(row: io.r2dbc.spi.Row): LLMChatHistoryRecord = LLMChatHistoryRecord(
		sourceId = row.get("source_id", String::class.java)!!,
		groupId = row.get("group_id", java.lang.Long::class.java)!!.toLong(),
		uid = row.get("uid", java.lang.Long::class.java)!!.toLong(),
		name = row.get("name", String::class.java)!!,
		content = row.get("content", String::class.java)!!,
		time = row.get("message_time", java.lang.Long::class.java)!!.toLong(),
		createdAt = row.get("created_at", java.lang.Long::class.java)!!.toLong(),
		archiveId = row.get("id", java.lang.Long::class.java)?.toLong() ?: 0L,
	)
}
