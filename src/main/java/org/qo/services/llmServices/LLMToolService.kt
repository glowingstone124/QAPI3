package org.qo.services.llmServices

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.qo.services.llmServices.tools.ToolSupport
import org.qo.services.llmServices.tools.Tools
import org.qo.services.llmServices.tools.DuckDuckGoWebSearchTool
import org.qo.services.llmServices.tools.RemoteWebFetchTool
import org.springframework.stereotype.Service

@Service
class LLMToolService(
	private val registeredTools: List<Tools>,
	private val search: DuckDuckGoWebSearchTool,
	private val webFetch: RemoteWebFetchTool,
) {
	private val qoGroupId = System.getenv("LLM_QO_GROUP_ID")?.trim()?.toLongOrNull()
	private val failureLog = LLMToolFailureLog()
	private val qoScopedToolIds = setOf(
		"get_server_status",
		"get_player_rankings",
		"query_metro_lines",
		"search_minecraft_knowledge",
	)
	private val gson: Gson = GsonBuilder().disableHtmlEscaping().create()
	private val tools: List<Tools> by lazy {
		val order = listOf(
			"get_server_status",
			"get_qo_player_profile",
			"observe_my_world",
			"get_my_equipment",
			"get_my_condition",
			"inspect_my_target_mob",
			"get_my_hotbar",
			"inspect_my_target_block",
			"get_my_connection",
			"get_current_date",
			"get_player_rankings",
			"query_metro_lines",
			"search_minecraft_knowledge",
			"search_chat_history",
			"get_member_profile",
			"upsert_member_profile",
			"forget_member_profile_field",
			"add_memory",
			"search_memory",
			"forget_memory",
			"get_remain_balance",
			"get_user_quota",
			"set_msg_emoji_like",
			"generate_image",
		)
		val byId = registeredTools.associateBy { it.id }
		order.map { id -> byId[id] ?: error("Missing definition for tool: $id") }
	}

	fun enabled(): Boolean = readBoolean("LLM_TOOLS_ENABLED", true)
	fun usesRemoteSearch(): Boolean = true

	fun definitions(excludedIds: Set<String> = emptySet(), source: String? = null): JsonArray = JsonArray().apply {
		val effectiveExcluded = if (source != LLMSource.QQ.value) {
			excludedIds + "generate_image"
		} else {
			excludedIds
		}
		if (enabled() && "get_current_provider" !in effectiveExcluded) add(ToolSupport.functionTool(
			"get_current_provider", "获取当前请求实际使用的提供商和模型，包括故障切换后的提供商。", emptyMap()
		))
		if (enabled()) tools.filterNot { it.id in effectiveExcluded }.forEach { add(it.definition.deepCopy()) }
		if (search.id !in effectiveExcluded) add(search.definition.deepCopy())
		if (webFetch.id !in effectiveExcluded) add(webFetch.definition.deepCopy())
	}

	suspend fun execute(name: String, rawArguments: String?, context: LLMToolContext, excludedIds: Set<String> = emptySet()): String {
		if (name in excludedIds) {
			val result = errorResult("tool_unavailable", "该工具在当前模型渠道不可用")
			logFailure(name, rawArguments, context, result)
			return result
		}
		if (name == "get_current_provider" && enabled()) {
			return if (context.provider == null) errorResult("provider_unavailable", "当前提供商不可用") else
				ToolSupport.result(name) { addProperty("provider", context.provider); addProperty("model", context.model) }
		}
		if (name == search.id) {
			val result = search.execute(parseArguments(rawArguments), context)
			if (isFailure(result)) logFailure(name, rawArguments, context, result)
			return result
		}
		if (name == webFetch.id) {
			val result = webFetch.execute(parseArguments(rawArguments), context)
			if (isFailure(result)) logFailure(name, rawArguments, context, result)
			return result
		}
		if (name == "generate_image" && context.source != LLMSource.QQ.value) {
			val result = errorResult("qq_only_tool", "图片生成工具当前仅对 QQ 用户开放")
			logFailure(name, rawArguments, context, result)
			return result
		}
		val isMinecraftRequest = context.source == LLMSource.MINECRAFT.value
		if (name in qoScopedToolIds && !isMinecraftRequest && (qoGroupId == null || context.groupId != qoGroupId)) {
			val result = errorResult("qo_group_required", "该工具只能在 QO 官方群中使用")
			logFailure(name, rawArguments, context, result)
			return result
		}
		val args = parseArguments(rawArguments)
		val result = runCatching {
			tools.firstOrNull { it.id == name }
				?.execute(args, context)
				?: errorResult("unknown_tool", "未知工具：$name")
		}.getOrElse { errorResult("tool_error", it.message ?: "工具执行失败") }
		if (isFailure(result)) {
			logFailure(name, rawArguments, context, result)
		}
		return result
	}

	private fun isFailure(result: String): Boolean =
		runCatching { JsonParser.parseString(result).asJsonObject.has("error") }.getOrDefault(false)

	private fun logFailure(name: String, rawArguments: String?, context: LLMToolContext, result: String) {
		val parsed = runCatching { JsonParser.parseString(result).asJsonObject }.getOrNull()
		failureLog.record(
			context = context,
			stage = "execute",
			error = runCatching { parsed?.get("error")?.asString }.getOrNull() ?: "unknown",
			message = runCatching { parsed?.get("message")?.asString }.getOrNull() ?: "工具执行失败",
			tool = name,
			details = if (name == "add_memory" || name == "upsert_member_profile") mapOf("result" to result)
				else linkedMapOf("arguments" to (rawArguments ?: "{}"), "result" to result),
		)
	}

	internal fun logInvalidToolCall(
		responseBody: String,
		context: LLMToolContext,
		requestSource: String,
		provider: String,
		model: String,
		round: Int,
	) = failureLog.recordInvalidToolCall(responseBody, context, requestSource, provider, model, round)

	private fun parseArguments(rawArguments: String?): JsonObject {
		if (rawArguments.isNullOrBlank()) {
			return JsonObject()
		}
		return runCatching { JsonParser.parseString(rawArguments).asJsonObject }
			.getOrDefault(JsonObject())
	}

	private fun errorResult(code: String, message: String): String =
		gson.toJson(JsonObject().apply {
			addProperty("error", code)
			addProperty("message", message)
		})

	private fun readBoolean(name: String, defaultValue: Boolean): Boolean =
		System.getenv(name)?.trim()?.lowercase()?.toBooleanStrictOrNull() ?: defaultValue
}

data class LLMToolContext(
	val groupId: Long?,
	val uid: String?,
	val name: String?,
	val currentMessage: String? = null,
	val currentMessageId: Long? = null,
	val source: String? = null,
	val conversationKey: String? = null,
	val provider: String? = null,
	val model: String? = null,
	val minecraftServerId: Int? = null,
)
