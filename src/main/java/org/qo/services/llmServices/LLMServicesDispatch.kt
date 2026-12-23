package org.qo.services.llmServices

import com.google.gson.JsonParser
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion

internal suspend fun LLMServices.dispatchCompleteChat(
	body: String,
	token: String,
	model: String,
	clientRequestId: String? = null,
	conversationId: String? = null,
): LLMNonStreamResult {
	val principal = authenticateWeb(token) ?: return LLMNonStreamResult(401, errorJson("invalid_token", "权限验证失败"))
	val providerConfig = providers.current()
	val selectedMode = resolveWebWorkingMode(body, model, providerConfig)
		?: return LLMNonStreamResult(400, errorJson("model_not_available", "请求的模型不可用"))
	val resolvedConvId = conversationId ?: extractConversationId(body)
	val requester = principal.toRequester(conversationId = resolvedConvId, model = selectedMode)
	val provider = providerConfig.forMode(selectedMode)
	return completeAuthenticatedChat(body, principal, requester, selectedMode, provider, "chat", clientRequestId)
}

internal suspend fun LLMServices.dispatchStreamChat(
	body: String,
	token: String,
	model: String,
	clientRequestId: String? = null,
	conversationId: String? = null,
): LLMStreamResult {
	val principal = authenticateWeb(token)
		?: return LLMStreamResult(401, flowOfText(errorJson("invalid_token", "权限验证失败")))
	val providerConfig = providers.current()
	val selectedMode = resolveWebWorkingMode(body, model, providerConfig)
		?: return LLMStreamResult(400, flowOfText(errorJson("model_not_available", "请求的模型不可用")))
	val resolvedConvId = conversationId ?: extractConversationId(body)
	val requester = principal.toRequester(conversationId = resolvedConvId, model = selectedMode)
	val provider = providerConfig.forMode(selectedMode)
	if (provider.apiToken.isBlank() && provider.fallbackProviders.isEmpty()) {
		return LLMStreamResult(500, flowOfText(errorJson("server_error", "LLM 上游令牌未配置")))
	}
	val request = normalizeRequest(body, true, requester, selectedMode, provider)
	val requestId = insertAccessRecord(principal, request.preset, true, requester.groupName)
	val quota = reserveQuota(principal, clientRequestId, request, provider, requester.groupId)
	quotaStreamFailure(quota, principal)?.let {
		updateAccessRecord(requestId, "rejected", errorMessage = quotaErrorMessage(quota.status, principal))
		return it
	}
	val reservation = requireNotNull(quota.reservation)

	val activeRequester = requester.copy(activeProvider = provider.name, activeModel = request.model)
	val chunks = if (provider.fallbackProviders.isNotEmpty()) streamWithFallback(request, activeRequester, requestId, provider, reservation)
	else if (request.clientTools != null) streamClientTools(request, activeRequester, requestId, provider, reservation) else when (provider.protocol(request.preset)) {
		LLMProtocol.RESPONSES -> streamFromResponses(request, activeRequester, requestId, "stream", provider, reservation)
		LLMProtocol.ANTHROPIC -> streamFromAnthropic(request, activeRequester, requestId, "stream", provider, reservation)
		LLMProtocol.GOOGLE -> streamFromGoogle(request, activeRequester, requestId, "stream", provider, reservation)
		LLMProtocol.CHAT_COMPLETIONS -> streamFromUpstream(request, activeRequester, requestId, "stream", provider, reservation)
		LLMProtocol.COMMANDCODE -> streamFromCommandCode(request, activeRequester, requestId, "stream", provider, reservation)
	}
	return LLMStreamResult(
		200,
		chunks.map { publicModel(it, request.preset) }.onCompletion { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { dailyQuotaService.refund(reservation) } },
		quota.view,
	)
}

internal suspend fun LLMServices.dispatchCompleteBotChat(
	body: String,
	token: String,
	qqUid: Long,
	qqGroupId: Long?,
	qqName: String?,
	qqMessageId: Long? = null,
	model: String,
	clientRequestId: String? = null,
	qqGroupName: String? = null,
): LLMNonStreamResult {
	if (!authenticateServerToken(token)) {
		return LLMNonStreamResult(401, errorJson("invalid_token", "Bot token 验证失败"))
	}
	val principal = qqPrincipal(qqUid, qqName)
		?: return LLMNonStreamResult(403, errorJson("blocked_user", "该用户暂时不能使用此功能"))
	val modelPreset = modelPresetFromRequest(model)
		?: return LLMNonStreamResult(400, errorJson("model_not_available", "请求的模型不可用"))
	val decodedGroupName = qqGroupName?.takeIf { it.isNotBlank() }?.let { decodeHeader(it) }
		?: extractGroupNameFromBody(body)
		?: qqGroupId?.let { "group:$it" }
	val requester = principal.toRequester(groupId = qqGroupId, groupName = decodedGroupName, messageId = qqMessageId)
	val provider = providers.current().forMode(modelPreset)
	return completeAuthenticatedChat(body, principal, requester, modelPreset, provider, "bot", clientRequestId)
}

private suspend fun LLMServices.resolveWebWorkingMode(
	body: String,
	requestedModel: String,
	providerConfig: LLMProvider,
): String? {
	val normalized = requestedModel.trim().lowercase()
	return when (normalized) {
		"auto" -> chooseWorkingMode(body, providerConfig)
		else -> modelPresetFromRequest(normalized)
	}
}

internal suspend fun LLMServices.dispatchCompleteMinecraftChat(
	body: String,
	token: String,
	minecraftName: String,
	minecraftCoordinate: String,
	minecraftHP: String,
	model: String,
	clientRequestId: String? = null,
): LLMNonStreamResult {
	val serverId = authenticatedServerId(token)
		?: return LLMNonStreamResult(401, errorJson("invalid_token", "Minecraft token 验证失败"))
	val playerName = minecraftName.trim()
	if (playerName.isBlank()) {
		return LLMNonStreamResult(400, errorJson("bad_request", "缺少 Minecraft 玩家名"))
	}
	val user = userORM.readAsync(playerName)
		?: return LLMNonStreamResult(404, errorJson("user_not_found", "玩家未绑定 QO/QQ 账号"))
	if (user.isTaAccount()) return LLMNonStreamResult(403, errorJson("ta_restricted", "Kotshi AI 面向 QO 本体正式成员开放"))
	if (user.frozen == true) {
		return LLMNonStreamResult(403, errorJson("account_frozen", "账号已被冻结"))
	}

	val groupId = minecraftGroupId(serverId)
	val serverGroupName = groupId?.let { "group:$it" } ?: "minecraft:$serverId"
	val principal = LLMPrincipal(
		user.uid,
		"$playerName/qq:${user.uid}",
		LLMSource.MINECRAFT,
		playerName,
		hasAccount = true,
	)
	val requester = principal.toRequester(
		groupId = groupId,
		groupName = serverGroupName,
		conversationSource = groupId?.let { LLMSource.QQ.value } ?: LLMSource.MINECRAFT.value,
		minecraftRelated = LLMServices.MinecraftRelated(
			minecraftCoordinate,
			minecraftHP,
		)
	)
	val provider = providers.current().forMode(model)
	return completeAuthenticatedChat(body, principal, requester, model, provider, "minecraft", clientRequestId)
}

private suspend fun LLMServices.completeAuthenticatedChat(
	body: String,
	principal: LLMPrincipal,
	requester: LLMServices.LLMRequester,
	model: String,
	provider: LLMProvider,
	source: String,
	clientRequestId: String?,
): LLMNonStreamResult {
	if (provider.apiToken.isBlank() && provider.fallbackProviders.isEmpty()) {
		return LLMNonStreamResult(500, errorJson("server_error", "LLM 上游令牌未配置"))
	}
	val request = normalizeRequest(body, false, requester, model, provider)
	val requestId = insertAccessRecord(principal, request.preset, false, requester.groupName)
	val quota = reserveQuota(principal, clientRequestId, request, provider, requester.groupId)
	quotaFailure(quota, principal)?.let {
		updateAccessRecord(requestId, "rejected", errorMessage = it.body.take(512))
		return it
	}
	val reservation = requireNotNull(quota.reservation)

	var modelSucceeded = false
	return try {
		val (statusCode, rawText, actualRequest, actualProvider) = completeWithFallback(request, requester, source, provider)
		modelSucceeded = statusCode in 200..299
		val usage = parseUsage(rawText)
		val settled = if (modelSucceeded) settleUsage(reservation, usage, actualRequest, actualProvider, requester.conversationId) else null
		val formatted = if (modelSucceeded && principal.source == LLMSource.QQ && request.botReplyMessages)
			LLMBotReplyFormat.formatResponse(rawText) else rawText
		val text = if (settled != null) publicModel(attachQuota(formatted, settled), request.preset) else formatted
		updateAccessRecord(
			requestId,
			if (modelSucceeded) "completed" else "failed",
			usage,
			text.take(512),
			groupName = requester.groupName,
			qqUid = requester.uid,
		)
		val assistantContent = extractAssistantContent(rawText)
		val toolCalls = extractToolCalls(rawText)
		val hasContent = !assistantContent.isNullOrBlank() || toolCalls.isNotEmpty()
		if (!hasContent) {
			LLMEmptyResponseLog.record(
				stage = "$source/complete",
				request = actualRequest,
				requester = requester,
				provider = actualProvider.name,
				model = actualRequest.model,
				statusCode = statusCode,
				rawResponse = rawText,
				reason = if (rawText.isBlank()) "blank_upstream_response" else if (!modelSucceeded) "upstream_error" else "empty_assistant_content",
				accessRecordId = requestId,
				clientRequestId = clientRequestId,
			)
		}
		if (modelSucceeded) {
			if (principal.source != LLMSource.WEB || request.clientTools == null || extractToolCalls(rawText).isEmpty()) {
				recordConversation(requester, request.userContent, text, actualProvider)
			}
		} else {
			refundUsage(reservation, usage, actualRequest, actualProvider, requester.conversationId)
		}
		LLMNonStreamResult(statusCode, text, settled ?: quota.view)
	} catch (e: Exception) {
		LLMErrorLog.record("$source/complete", e, provider.name, requester, requestId)
		if (!modelSucceeded) kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { dailyQuotaService.refund(reservation) }
		updateAccessRecord(
			requestId,
			"failed",
			errorMessage = e.message,
			groupName = requester.groupName,
			qqUid = requester.uid,
		)
		LLMNonStreamResult(502, errorJson("upstream_error", e.message ?: "LLM 上游请求失败"), quota.view)
	}
}

internal fun LLMServices.extractGroupNameFromBody(body: String): String? = runCatching {
	val obj = JsonParser.parseString(body).asJsonObject
	(obj.get("group_name") ?: obj.get("groupName"))?.takeIf { !it.isJsonNull }?.asString?.takeIf { it.isNotBlank() }
}.getOrNull()

internal fun LLMPrincipal.toRequester(
	groupId: Long? = null,
	groupName: String? = null,
	messageId: Long? = null,
	conversationSource: String = source.value,
	minecraftRelated: LLMServices.MinecraftRelated? = null,
	conversationId: String? = null,
	model: String = "fast",
): LLMServices.LLMRequester = LLMServices.LLMRequester(
	uid = qqUid,
	name = displayName,
	source = source.value,
	groupId = groupId,
	groupName = groupName,
	messageId = messageId,
	conversationSource = conversationSource,
	minecraftRelated = minecraftRelated,
	conversationId = conversationId,
	model = model,
)
