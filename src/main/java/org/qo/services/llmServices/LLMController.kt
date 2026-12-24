package org.qo.services.llmServices

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flowOf
import org.qo.utils.AuthTokens
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.http.codec.ServerSentEvent
import org.qo.services.loginService.KotshiPrivacyService
import org.springframework.beans.factory.annotation.Value
import org.springframework.util.PatternMatchUtils
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/qo/asking")
class LLMController(
	private val llmServices: LLMServices,
	private val kotshiConversationService: KotshiConversationService? = null,
	private val tokenStatisticsService: LLMTokenStatisticsService? = null,
	private val kotshiPrivacyService: KotshiPrivacyService? = null,
	@Value("\${qapi.llm.web-allowed-origin-patterns:https://qoriginal.vip,https://*.qoriginal.vip,http://localhost:*,http://127.0.0.1:*}")
	allowedWebOriginPatterns: String,
) {
	private val gson = com.google.gson.GsonBuilder()
		.setFieldNamingPolicy(com.google.gson.FieldNamingPolicy.LOWER_CASE_WITH_UNDERSCORES)
		.disableHtmlEscaping()
		.create()
	private val allowedWebOriginPatterns = allowedWebOriginPatterns
		.split(',')
		.map(String::trim)
		.filter(String::isNotEmpty)
		.toTypedArray()

	@PostMapping(
		"/v1/chat/completions",
		produces = [MediaType.APPLICATION_JSON_VALUE, MediaType.TEXT_EVENT_STREAM_VALUE]
	)
	suspend fun chatCompletions(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestHeader(HttpHeaders.ORIGIN, required = false) origin: String?,
		@RequestHeader("X-Request-ID", required = false) requestId: String?,
		@RequestHeader("X-Conversation-ID", required = false) conversationIdHeader: String?,
		@RequestParam(name = "model", required = false) model: String? = null,
		@RequestParam(name = "conversation_id", required = false) conversationIdParam: String?,
		@RequestBody body: String,
	): ResponseEntity<*> {
		val requestToken = AuthTokens.resolve(token, authorization)
			?: return jsonResponse(
				"""{"error":{"message":"缺少或无效的令牌","type":"invalid_token","code":"invalid_token"}}""",
				HttpStatus.UNAUTHORIZED
			)
		rejectIfTa(requestToken)?.let { return it }

		val conversationId = conversationIdParam?.takeIf { it.isNotBlank() }
			?: conversationIdHeader?.takeIf { it.isNotBlank() }
			?: runCatching {
				val obj = com.google.gson.JsonParser.parseString(body).asJsonObject
				(obj.get("conversation_id")
					?: obj.get("conversationId"))?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
			}.getOrNull()

		val stream = runCatching {
			com.google.gson.JsonParser.parseString(body).asJsonObject.get("stream")?.asBoolean == true
		}.getOrDefault(false)
		if (stream && !isAllowedWebOrigin(origin)) {
			return jsonResponse(
				"""{"error":{"message":"不允许的 Web 来源","type":"origin_not_allowed","code":"origin_not_allowed"}}""",
				HttpStatus.FORBIDDEN,
			)
		}
		val requestedMode = model
			?: runCatching { com.google.gson.JsonParser.parseString(body).asJsonObject.get("model")?.asString }.getOrNull()
			?: "auto"
		val normalizedMode = requestedMode.trim().lowercase()
		if (normalizedMode !in setOf("auto", "fast", "thinking")) return jsonResponse(
			"""{"error":{"code":"invalid_model","message":"请选择 Auto、Fast 或 Thinking"}}""",
			HttpStatus.BAD_REQUEST
		)
		val useModel = normalizedMode
			.takeIf { it == "auto" }
			?: llmServices.modelPresetFromRequest(normalizedMode)
			?: return jsonResponse(
				"""{"error":{"message":"请求的模型不存在","type":"invalid_model","code":"invalid_model"}}""",
				HttpStatus.BAD_REQUEST
			)
		return if (stream) {
			val result = runCatching {
				llmServices.streamChat(
					body,
					requestToken,
					useModel,
					requestId,
					conversationId
				)
			}.getOrElse {
				LLMStreamResult(
					400,
					flowOf("""{"error":{"message":"${it.message ?: "请求格式错误"}","type":"bad_request","code":"bad_request"}}""")
				)
			}
			if (result.status >= 400) {
				jsonResponse(result.chunks.firstOrNull().orEmpty(), HttpStatus.valueOf(result.status), result.quota)
			} else {
				streamResponse(result)
			}
		} else {
			val result = runCatching {
				llmServices.completeChat(
					body,
					requestToken,
					useModel,
					requestId,
					conversationId
				)
			}.getOrElse {
				LLMNonStreamResult(
					400,
					"""{"error":{"message":"${it.message ?: "请求格式错误"}","type":"bad_request","code":"bad_request"}}"""
				)
			}
			jsonResponse(result.body, HttpStatus.valueOf(result.status), result.quota)
		}
	}

	private fun isAllowedWebOrigin(origin: String?): Boolean {
		if (origin.isNullOrBlank() || allowedWebOriginPatterns.isEmpty()) return false
		return PatternMatchUtils.simpleMatch(allowedWebOriginPatterns, origin.trim())
	}

	@GetMapping("/v1/quota", produces = [MediaType.APPLICATION_JSON_VALUE])
	suspend fun quota(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
	): ResponseEntity<String> {
		val requestToken = AuthTokens.resolve(token, authorization)
			?: return jsonResponse(
				"""{"error":{"message":"缺少或无效的令牌","type":"invalid_token","code":"invalid_token"}}""",
				HttpStatus.UNAUTHORIZED
			)
		rejectIfTa(requestToken)?.let { return it }
		val result = llmServices.quotaStatus(requestToken)
		return jsonResponse(result.body, HttpStatus.valueOf(result.status), result.quota)
	}

	@GetMapping("/v1/quota/bot", produces = [MediaType.APPLICATION_JSON_VALUE])
	suspend fun botQuota(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestHeader("X-QQ-UID", required = false) headerUid: Long?,
		@RequestHeader("X-QQ-Group-ID", required = false) headerGroupId: Long?,
		@RequestHeader("X-QQ-Name", required = false) qqName: String?,
		@RequestParam("uid", required = false) paramUid: Long?,
		@RequestParam("group_id", required = false) paramGroupId: Long?,
	): ResponseEntity<String> {
		val requestToken = AuthTokens.resolve(token, authorization)
			?: return jsonResponse(
				"""{"error":{"message":"缺少或无效的令牌","type":"invalid_token","code":"invalid_token"}}""",
				HttpStatus.UNAUTHORIZED
			)
		rejectIfTa(requestToken)?.let { return it }
		val qqUid = headerUid ?: paramUid ?: return jsonResponse(
			"""{"error":{"message":"缺少用户 UID","type":"missing_uid","code":"missing_uid"}}""",
			HttpStatus.BAD_REQUEST
		)
		val qqGroupId = headerGroupId ?: paramGroupId
		val result = llmServices.botQuotaStatus(requestToken, qqUid, qqGroupId, qqName)
		return jsonResponse(result.body, HttpStatus.valueOf(result.status), result.quota)
	}

	@GetMapping("/v1/bot/active-response", produces = [MediaType.APPLICATION_JSON_VALUE])
	suspend fun getBotActiveResponse(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestHeader("X-QQ-UID", required = false) headerUid: Long?,
		@RequestParam("uid", required = false) paramUid: Long?,
	): ResponseEntity<String> {
		val requestToken = AuthTokens.resolve(token, authorization)
			?: return jsonResponse(
				"""{"error":{"message":"缺少或无效的令牌","type":"invalid_token","code":"invalid_token"}}""",
				HttpStatus.UNAUTHORIZED
			)
		rejectIfTa(requestToken)?.let { return it }
		val targetUid = headerUid ?: paramUid ?: return jsonResponse(
			"""{"error":{"message":"缺少用户 UID","type":"missing_uid","code":"missing_uid"}}""",
			HttpStatus.BAD_REQUEST
		)
		val enabled = kotshiPrivacyService?.isActiveResponseEnabledByUid(targetUid) ?: true
		return jsonResponse(
			JsonObject().apply {
				addProperty("uid", targetUid)
				addProperty("active_response_enabled", enabled)
				addProperty("qbot_active_response_enabled", enabled)
			}.toString(),
			HttpStatus.OK
		)
	}

	@PostMapping("/v1/bot/active-response", produces = [MediaType.APPLICATION_JSON_VALUE])
	suspend fun setBotActiveResponse(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestHeader("X-QQ-UID", required = false) headerUid: Long?,
		@RequestBody body: String,
	): ResponseEntity<String> {
		val requestToken = AuthTokens.resolve(token, authorization)
			?: return jsonResponse(
				"""{"error":{"message":"缺少或无效的令牌","type":"invalid_token","code":"invalid_token"}}""",
				HttpStatus.UNAUTHORIZED
			)
		rejectIfTa(requestToken)?.let { return it }
		val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
		val targetUid = headerUid ?: json?.get("uid")?.asLong ?: return jsonResponse(
			"""{"error":{"message":"缺少用户 UID","type":"missing_uid","code":"missing_uid"}}""",
			HttpStatus.BAD_REQUEST
		)
		val enabled = (json?.get("active_response_enabled") ?: json?.get("qbot_active_response_enabled") ?: json?.get("enabled"))
			?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
			?.asBoolean ?: return jsonResponse(
				"""{"error":{"message":"active_response_enabled must be boolean","type":"invalid_param","code":"invalid_param"}}""",
				HttpStatus.BAD_REQUEST
			)
		kotshiPrivacyService?.updateActiveResponseByUid(targetUid, enabled)
		return jsonResponse(
			JsonObject().apply {
				addProperty("uid", targetUid)
				addProperty("active_response_enabled", enabled)
				addProperty("qbot_active_response_enabled", enabled)
			}.toString(),
			HttpStatus.OK
		)
	}

	@PostMapping("/v1/chat/completions/bot", produces = [MediaType.APPLICATION_JSON_VALUE])
	suspend fun botChatCompletions(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestHeader("X-QQ-UID") qqUid: Long,
		@RequestHeader("X-QQ-Group-ID", required = false) qqGroupId: Long?,
		@RequestHeader("X-QQ-Group-Name", required = false) qqGroupName: String?,
		@RequestHeader("X-QQ-Name", required = false) qqName: String?,
		@RequestHeader("X-QQ-Message-ID", required = false) qqMessageId: String?,
		@RequestHeader("X-Request-ID", required = false) requestId: String?,
		@RequestParam(name = "model", required = false, defaultValue = "fast") model: String = "fast",
		@RequestBody body: String,
		@RequestHeader("X-QBot-Reply-Format", required = false) replyFormat: String? = null,
	): ResponseEntity<String> {
		val requestToken = AuthTokens.resolve(token, authorization)
			?: return jsonResponse(
				"""{"error":{"message":"缺少或无效的令牌","type":"invalid_token","code":"invalid_token"}}""",
				HttpStatus.UNAUTHORIZED
			)
		rejectIfTa(requestToken)?.let { return it }

		val result = runCatching {
			llmServices.completeBotChat(
				body = LLMBotReplyFormat.withRequestedFormat(body, replyFormat),
				token = requestToken,
				qqUid = qqUid,
				qqGroupId = qqGroupId,
				qqName = qqName,
				qqMessageId = qqMessageId?.toLongOrNull(),
				model = model,
				clientRequestId = requestId,
				qqGroupName = qqGroupName,
			)
		}.getOrElse {
			LLMNonStreamResult(
				400,
				"""{"error":{"message":"${it.message ?: "请求格式错误"}","type":"bad_request","code":"bad_request"}}"""
			)
		}
		return jsonResponse(result.body, HttpStatus.valueOf(result.status), result.quota)
	}

	@PostMapping("/v1/chat/history", produces = [MediaType.APPLICATION_JSON_VALUE])
	suspend fun archiveBotChatHistory(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestHeader("X-QQ-Group-ID") qqGroupId: Long,
		@RequestBody body: String,
	): ResponseEntity<String> {
		val requestToken = AuthTokens.resolve(token, authorization)
			?: return jsonResponse(
				"""{"error":{"message":"缺少或无效的令牌","type":"invalid_token","code":"invalid_token"}}""",
				HttpStatus.UNAUTHORIZED
			)
		rejectIfTa(requestToken)?.let { return it }
		val result = runCatching { llmServices.archiveBotChatHistory(requestToken, qqGroupId, body) }.getOrElse {
			LLMNonStreamResult(
				400,
				"""{"error":{"message":"${it.message ?: "请求格式错误"}","type":"bad_request","code":"bad_request"}}"""
			)
		}
		return jsonResponse(result.body, HttpStatus.valueOf(result.status), result.quota)
	}

	@PostMapping("/v1/chat/history/summary", produces = [MediaType.APPLICATION_JSON_VALUE])
	suspend fun summarizeBotHistory(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestHeader("X-QQ-Group-ID") groupId: Long,
		@RequestHeader("X-QQ-UID") uid: Long,
		@RequestParam(name = "period", defaultValue = "today") period: String,
	): ResponseEntity<String> {
		val requestToken = AuthTokens.resolve(token, authorization)
			?: return jsonResponse(llmServices.errorJson("invalid_token", "缺少或无效的令牌"), HttpStatus.UNAUTHORIZED)
		rejectIfTa(requestToken)?.let { return it }
		val result = llmServices.summarizeBotHistory(requestToken, groupId, uid, period)
		return jsonResponse(result.body, HttpStatus.valueOf(result.status))
	}

	@PostMapping("/v1/chat/rating", produces = [MediaType.APPLICATION_JSON_VALUE])
	suspend fun rateChatCandidates(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestHeader("X-QQ-Group-ID", required = false) headerGroupId: Long?,
		@RequestParam(name = "model", required = false, defaultValue = "fast") model: String = "fast",
		@RequestBody body: String,
	): ResponseEntity<String> {
		val requestToken = AuthTokens.resolve(token, authorization)
			?: return jsonResponse(
				llmServices.errorJson("invalid_token", "缺少或无效的令牌"),
				HttpStatus.UNAUTHORIZED
			)
		val groupId = headerGroupId ?: runCatching {
			JsonParser.parseString(body).takeIf { it.isJsonObject }?.asJsonObject?.get("group_id")?.takeIf { !it.isJsonNull }?.asLong
		}.getOrNull() ?: 0L

		val result = runCatching {
			llmServices.rateChatCandidates(requestToken, groupId, body, model)
		}.getOrElse {
			LLMNonStreamResult(
				400,
				llmServices.errorJson("bad_request", it.message ?: "评级请求失败")
			)
		}
		return jsonResponse(result.body, HttpStatus.valueOf(result.status), result.quota)
	}

	@PostMapping("/v1/chat/completions/minecraft", produces = [MediaType.APPLICATION_JSON_VALUE])
	suspend fun minecraftChatCompletions(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestHeader("X-Minecraft-Name") minecraftName: String,
		@RequestHeader("X-Minecraft-Coordinate", defaultValue = "") minecraftDim: String,
		@RequestHeader("X-Minecraft-HP", defaultValue = "") minecraftHP: String,
		@RequestHeader("X-Request-ID", required = false) requestId: String?,
		@RequestParam(name = "model", required = false, defaultValue = "fast") model: String = "fast",
		@RequestBody body: String
	): ResponseEntity<String> {
		val requestToken = AuthTokens.resolve(token, authorization)
			?: return jsonResponse(
				"""{"error":{"message":"缺少或无效的令牌","type":"invalid_token","code":"invalid_token"}}""",
				HttpStatus.UNAUTHORIZED
			)
		rejectIfTa(requestToken)?.let { return it }
		val useModel = llmServices.modelPresetFromRequest(model)
			?: return jsonResponse(
				"""{"error":{"message":"请求的模型不存在","type":"invalid_model","code":"invalid_model"}}""",
				HttpStatus.BAD_REQUEST
			)
		val result = runCatching {
			llmServices.completeMinecraftChat(
				body,
				requestToken,
				minecraftName,
				minecraftDim,
				minecraftHP,
				useModel,
				requestId
			)
		}.getOrElse {
			LLMNonStreamResult(
				400,
				"""{"error":{"message":"${it.message ?: "请求格式错误"}","type":"bad_request","code":"bad_request"}}"""
			)
		}
		return jsonResponse(result.body, HttpStatus.valueOf(result.status), result.quota)
	}

	@PostMapping("/ask", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
	suspend fun handleResponse(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestHeader("X-Request-ID", required = false) requestId: String?,
		@RequestParam(name = "model", required = false, defaultValue = "fast") model: String = "fast",
		@RequestBody body: String
	): ResponseEntity<*> {
		val requestToken = AuthTokens.resolve(token, authorization)
		if (requestToken.isNullOrBlank()) {
			return jsonResponse(
				"""{"error":{"message":"缺少或无效的令牌","type":"invalid_token","code":"invalid_token"}}""",
				HttpStatus.UNAUTHORIZED
			)
		}
		rejectIfTa(requestToken)?.let { return it }
		val useModel = llmServices.modelPresetFromRequest(model)
			?: return jsonResponse(
				"""{"error":{"message":"请求的模型不存在","type":"invalid_model","code":"invalid_model"}}""",
				HttpStatus.BAD_REQUEST
			)
		val requestBody = llmServices.buildPromptRequest(body, true, useModel)
		val result = llmServices.streamChat(requestBody, requestToken, useModel, requestId)
		if (result.status >= 400) {
			return jsonResponse(result.chunks.firstOrNull().orEmpty(), HttpStatus.valueOf(result.status), result.quota)
		}
		return streamResponse(result)
	}

	@GetMapping("/v1/stats/tokens/groups", produces = [MediaType.APPLICATION_JSON_VALUE])
	suspend fun listGroupTokenStats(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestParam(name = "limit", required = false, defaultValue = "100") limit: Int = 100,
	): ResponseEntity<String> {
		val requestToken = AuthTokens.resolve(token, authorization)
			?: return jsonResponse(
				"""{"error":{"message":"缺少或无效的令牌","type":"invalid_token","code":"invalid_token"}}""",
				HttpStatus.UNAUTHORIZED
			)
		rejectIfTa(requestToken)?.let { return it }
		if (!authenticateRequest(requestToken)) {
			return jsonResponse(
				"""{"error":{"message":"权限验证失败","type":"invalid_token","code":"invalid_token"}}""",
				HttpStatus.UNAUTHORIZED
			)
		}
		val statsService = tokenStatisticsService
			?: return jsonResponse(
				"""{"error":{"message":"统计服务未启用","type":"service_unavailable","code":"service_unavailable"}}""",
				HttpStatus.SERVICE_UNAVAILABLE
			)
		val list = statsService.listGroupStats(limit.coerceIn(1, 1000))
		return ResponseEntity.ok(gson.toJson(list))
	}

	@GetMapping("/v1/stats/tokens/groups/{groupName}", produces = [MediaType.APPLICATION_JSON_VALUE])
	suspend fun getGroupTokenStats(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@PathVariable("groupName") groupName: String,
	): ResponseEntity<String> {
		val requestToken = AuthTokens.resolve(token, authorization)
			?: return jsonResponse(
				"""{"error":{"message":"缺少或无效的令牌","type":"invalid_token","code":"invalid_token"}}""",
				HttpStatus.UNAUTHORIZED
			)
		rejectIfTa(requestToken)?.let { return it }
		if (!authenticateRequest(requestToken)) {
			return jsonResponse(
				"""{"error":{"message":"权限验证失败","type":"invalid_token","code":"invalid_token"}}""",
				HttpStatus.UNAUTHORIZED
			)
		}
		val statsService = tokenStatisticsService
			?: return jsonResponse(
				"""{"error":{"message":"统计服务未启用","type":"service_unavailable","code":"service_unavailable"}}""",
				HttpStatus.SERVICE_UNAVAILABLE
			)
		val stats = statsService.getGroupStats(groupName)
			?: return jsonResponse(
				"""{"error":{"message":"未找到该群的统计数据","type":"not_found","code":"not_found"}}""",
				HttpStatus.NOT_FOUND
			)
		return ResponseEntity.ok(gson.toJson(stats))
	}

	@GetMapping("/v1/stats/tokens/users", produces = [MediaType.APPLICATION_JSON_VALUE])
	suspend fun listUserTokenStats(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestParam(name = "limit", required = false, defaultValue = "100") limit: Int = 100,
	): ResponseEntity<String> {
		val requestToken = AuthTokens.resolve(token, authorization)
			?: return jsonResponse(
				"""{"error":{"message":"缺少或无效的令牌","type":"invalid_token","code":"invalid_token"}}""",
				HttpStatus.UNAUTHORIZED
			)
		rejectIfTa(requestToken)?.let { return it }
		if (!authenticateRequest(requestToken)) {
			return jsonResponse(
				"""{"error":{"message":"权限验证失败","type":"invalid_token","code":"invalid_token"}}""",
				HttpStatus.UNAUTHORIZED
			)
		}
		val statsService = tokenStatisticsService
			?: return jsonResponse(
				"""{"error":{"message":"统计服务未启用","type":"service_unavailable","code":"service_unavailable"}}""",
				HttpStatus.SERVICE_UNAVAILABLE
			)
		val list = statsService.listUserStats(limit.coerceIn(1, 1000))
		return ResponseEntity.ok(gson.toJson(list))
	}

	@GetMapping("/v1/stats/tokens/users/{qqUid}", produces = [MediaType.APPLICATION_JSON_VALUE])
	suspend fun getUserTokenStats(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@PathVariable("qqUid") qqUid: Long,
	): ResponseEntity<String> {
		val requestToken = AuthTokens.resolve(token, authorization)
			?: return jsonResponse(
				"""{"error":{"message":"缺少或无效的令牌","type":"invalid_token","code":"invalid_token"}}""",
				HttpStatus.UNAUTHORIZED
			)
		rejectIfTa(requestToken)?.let { return it }
		if (!authenticateUserAccess(requestToken, qqUid)) {
			return jsonResponse(
				"""{"error":{"message":"权限验证失败","type":"forbidden","code":"forbidden"}}""",
				HttpStatus.FORBIDDEN
			)
		}
		val statsService = tokenStatisticsService
			?: return jsonResponse(
				"""{"error":{"message":"统计服务未启用","type":"service_unavailable","code":"service_unavailable"}}""",
				HttpStatus.SERVICE_UNAVAILABLE
			)
		val stats = statsService.getUserStats(qqUid)
			?: return jsonResponse(
				"""{"error":{"message":"未找到该用户的统计数据","type":"not_found","code":"not_found"}}""",
				HttpStatus.NOT_FOUND
			)
		return ResponseEntity.ok(gson.toJson(stats))
	}

	private suspend fun rejectIfTa(token: String): ResponseEntity<String>? {
		if (llmServices.isTaToken(token) != true) return null
		return jsonResponse(
			"""{"error":{"message":"Kotshi AI 面向 QO 本体正式成员开放，在 Thulium 游玩满 3 小时并在个人中心绑定 QQ 加入 QO 官方群即可成为正式账号体验。","type":"ta_restricted","code":"ta_restricted"}}""",
			HttpStatus.FORBIDDEN
		)
	}

	private suspend fun authenticateRequest(token: String): Boolean {
		if (llmServices.authenticateServerToken(token)) return true
		if (llmServices.authenticateWeb(token) != null) return true
		if (llmServices.authenticate(token) != null) return true
		return false
	}

	private suspend fun authenticateUserAccess(token: String, targetQqUid: Long): Boolean {
		if (llmServices.authenticateServerToken(token)) return true
		val webPrincipal = llmServices.authenticateWeb(token)
		if (webPrincipal != null && webPrincipal.qqUid == targetQqUid) return true
		val user = llmServices.authenticate(token)
		if (user != null && user.uid == targetQqUid) return true
		return false
	}

	private fun streamResponse(result: LLMStreamResult): ResponseEntity<Flow<ServerSentEvent<String>>> =
		LLMResponseHelper.streamResponse(result)

	private fun jsonResponse(body: String, status: HttpStatus, quota: LLMQuotaView? = null): ResponseEntity<String> =
		LLMResponseHelper.jsonResponse(body, status, quota)
}
