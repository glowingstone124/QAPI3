package org.qo.services.llmServices.tools

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.qo.services.llmServices.LLMChatHistoryService
import org.qo.services.llmServices.LLMToolContext
import org.qo.services.llmServices.estimateLlmTextTokens
import org.qo.services.llmServices.takeLlmTokenPrefix
import org.springframework.stereotype.Component

@Component
class SearchChatHistoryTool(
	private val chatHistoryService: LLMChatHistoryService,
) : Tools {
	override val id = "search_chat_history"
	override val definition = ToolSupport.functionTool(
		name = id,
		description = "检索当前群已经持久化的历史聊天。当用户询问较早讨论、某人以前说过什么、旧决定，或群事实摘要不足以理解接话和指代时使用。查询范围始终限制在当前群；query 留空时返回最新消息。",
		properties = linkedMapOf(
			"query" to ToolSupport.property(type = "string", description = "最多 5 个空格分隔的关键词，按命中数排序并附附近消息；留空时按时间返回最新消息。可与 uid、时间范围组合。"),
			"uid" to ToolSupport.property(type = "integer", description = "可选 QQ uid，只查该成员。"),
			"from_time" to ToolSupport.property(type = "integer", description = "可选起始 Unix 时间戳，支持秒或毫秒。"),
			"to_time" to ToolSupport.property(type = "integer", description = "可选结束 Unix 时间戳，支持秒或毫秒。"),
			"limit" to ToolSupport.property(type = "integer", description = "返回条数，默认 12，最大 30。"),
		),
		required = emptyList()
	)

	override suspend fun execute(args: JsonObject, context: LLMToolContext): String {
		val groupId = context.groupId
			?: return ToolSupport.errorResult("missing_group", "缺少群上下文，无法查询聊天历史")
		val query = args.stringArgument("query").orEmpty().trim()
		val uid = args.argument("uid")?.asLong
		val fromTime = normalizeTimestamp(args.argument("from_time")?.asLong)
		val toTime = normalizeTimestamp(args.argument("to_time")?.asLong)
		val limit = args.argument("limit")?.asInt ?: 12
		val messages = JsonArray()
		var remaining = 1150
		for (record in chatHistoryService.searchContext(groupId, query, uid, fromTime, toTime, limit)) {
			val item = JsonObject().apply {
				addProperty("sourceId", record.sourceId)
				addProperty("uid", record.uid)
				addProperty("name", record.name)
				addProperty("time", record.time)
			}
			val content = takeLlmTokenPrefix(record.content, minOf(250, remaining - estimateLlmTextTokens(item.toString()) - 12))
			if (content.isBlank()) break
			item.addProperty("content", content)
			val cost = estimateLlmTextTokens(item.toString()) + 1
			if (cost > remaining) break
			messages.add(item)
			remaining -= cost
		}
		return ToolSupport.result(id) {
			addProperty("group_id", groupId)
			addProperty("returned", messages.size())
			add("messages", messages)
		}
	}

	private fun normalizeTimestamp(value: Long?): Long? =
		value?.let { if (it in 1..9_999_999_999L) it * 1000 else it }
}
