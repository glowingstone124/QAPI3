package org.qo.services.loginService

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.qo.datas.GsonProvider.gson
import org.qo.datas.Mapping
import org.qo.datas.Nodes
import org.qo.utils.ReturnInterface
import org.qo.utils.AuthTokens
import org.qo.services.loginService.IPWhitelistServices.WhitelistReasons
import org.qo.services.llmServices.KotshiAccountService
import org.qo.services.taServices.TaRestrictionWebFilter
import org.qo.orm.UserORM
import org.qo.utils.SerializeUtils.convertToJsonArray
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

val userORM = UserORM()

@RestController
@RequestMapping("/qo/authorization")
class AuthorityNeededServicesController(
	private val login: Login,
	private val ri: ReturnInterface,
	private val ipWhitelistServices: IPWhitelistServices,
	private val authorityNeededServicesImpl: AuthorityNeededServicesImpl,
	private val playerCardCustomizationImpl: PlayerCardCustomizationImpl,
	private val affiliatedAccountServices: AffiliatedAccountServices,
	private val nodes: Nodes,
	private val recentLoginService: RecentLoginService,
	private val kotshiAccountService: KotshiAccountService,
) {
	private fun resolveLoginToken(tokenHeader: String?, authorizationHeader: String?): String? {
		return AuthTokens.resolve(tokenHeader, authorizationHeader)
	}

	private fun missingTokenResponse(): ResponseEntity<String> {
		return ri.GeneralHttpHeader(Return(1, "Missing token.").serialized())
	}

	@PostMapping("/account/frozen")
	suspend fun frozenQOAccount(@RequestHeader authorization: String, @RequestParam uid: Long): ResponseEntity<String> {
		val resolvedToken = AuthTokens.resolve(null, authorization) ?: return missingTokenResponse()
		if(authorityNeededServicesImpl.frozenQOAccount(resolvedToken, uid)) {
			return ri.GeneralHttpHeader("ok")
		} else {
			return ri.GeneralHttpHeader("Failed")
		}
	}

	@PostMapping("/message/upload")
	suspend fun insertWebMessage(
		@RequestBody msg: String,
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?
	): ResponseEntity<String> {
		val resolvedToken = resolveLoginToken(token, authorization) ?: return missingTokenResponse()
		val (code, result) = authorityNeededServicesImpl.insertWebMessage(msg, resolvedToken)
		return ri.GeneralHttpHeader(JsonObject().apply {
			addProperty("code", code)
			addProperty("result", result)
		}.toString())
	}

	@GetMapping("/account")
	suspend fun getAccountInfo(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?
	): ResponseEntity<String> {
		val resolvedToken = resolveLoginToken(token, authorization) ?: return missingTokenResponse()
		return ri.GeneralHttpHeader(authorityNeededServicesImpl.getAccountInfo(resolvedToken))
	}

	@GetMapping("/account/kotshi")
	suspend fun getKotshiAccount(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?
	): ResponseEntity<String> {
		val resolvedToken = resolveLoginToken(token, authorization) ?: return missingTokenResponse()
		if (authorityNeededServicesImpl.isTaSession(resolvedToken) == true) {
			return ri.GeneralHttpHeader(TaRestrictionWebFilter.TA_FORBIDDEN_BODY, HttpStatus.FORBIDDEN)
		}
		val snapshot = kotshiAccountService.snapshot(resolvedToken)
			?: return ri.GeneralHttpHeader("{\"error\":\"Invalid token.\"}", HttpStatus.UNAUTHORIZED)
		return ri.GeneralHttpHeader(snapshot.toJson())
	}

	@PatchMapping("/account/kotshi")
	suspend fun updateKotshiAccount(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestBody body: String,
	): ResponseEntity<String> {
		val resolvedToken = resolveLoginToken(token, authorization) ?: return missingTokenResponse()
		if (authorityNeededServicesImpl.isTaSession(resolvedToken) == true) {
			return ri.GeneralHttpHeader(TaRestrictionWebFilter.TA_FORBIDDEN_BODY, HttpStatus.FORBIDDEN)
		}
		val json = runCatching { JsonParser.parseString(body).asJsonObject }.getOrNull()
		val queryEnabled = (json?.get("kotshi_query_enabled") ?: json?.get("query_enabled"))
			?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
			?.asBoolean
		val activeResponseEnabled = (json?.get("active_response_enabled") ?: json?.get("qbot_active_response_enabled"))
			?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }
			?.asBoolean
		if (queryEnabled == null && activeResponseEnabled == null) {
			return ri.GeneralHttpHeader("{\"error\":\"kotshi_query_enabled or active_response_enabled must be boolean\"}", HttpStatus.BAD_REQUEST)
		}
		val settings = kotshiAccountService.updateSettings(resolvedToken, queryEnabled, activeResponseEnabled)
			?: return ri.GeneralHttpHeader("{\"error\":\"Invalid token.\"}", HttpStatus.UNAUTHORIZED)
		return ri.GeneralHttpHeader(JsonObject().apply {
			addProperty("kotshi_query_enabled", settings.queryEnabled)
			addProperty("active_response_enabled", settings.activeResponseEnabled)
			addProperty("qbot_active_response_enabled", settings.activeResponseEnabled)
		}.toString())
	}

	@PostMapping("/account/card/custom")
	suspend fun uploadCardDiff(
		@RequestBody jsonBody: String,
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?
	): ResponseEntity<String> {
		val resolvedToken = resolveLoginToken(token, authorization) ?: return missingTokenResponse()
		val card = gson.fromJson(jsonBody, Mapping.CardProfile::class.java)
		val result = playerCardCustomizationImpl.updatePlayerAccountCardInfo(resolvedToken, card)
		return ri.GeneralHttpHeader(JsonObject().apply {
			addProperty("result", result.first)
			addProperty("message", result.second)
		}.toString())
	}

	@GetMapping("/account/card")
	suspend fun getAccountCardInfo(@RequestParam profileUuid: String): ResponseEntity<String> {
		val result = playerCardCustomizationImpl.getProfileDetailAsync(profileUuid)
		if (result == null) {
			return ri.GeneralHttpHeader(JsonObject().apply {
				addProperty("error", "no profile found")
				addProperty("code", "1")
			}.toString())
		}
		val jsonObj = JsonParser.parseString(result).asJsonObject.apply { addProperty("code", 0) }
		return ri.GeneralHttpHeader(jsonObj.toString())
	}

	@GetMapping("/ip/query")
	suspend fun getIpInfo(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?
	): ResponseEntity<String> {
		val resolvedToken = resolveLoginToken(token, authorization) ?: return missingTokenResponse()
		return ri.GeneralHttpHeader(authorityNeededServicesImpl.getIpWhitelists(resolvedToken))
	}

	@GetMapping("/ip/add")
	suspend fun insertIntoIpWhitelist(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestParam ip: String
	): ResponseEntity<String> = updateWhitelist(token, authorization, ip, ipWhitelistServices::joinWhitelist)

	@DeleteMapping("/ip/remove")
	suspend fun removeFromIpWhitelist(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestParam ip: String
	): ResponseEntity<String> = updateWhitelist(token, authorization, ip, ipWhitelistServices::leaveWhitelist)

	private suspend fun updateWhitelist(
		token: String?,
		authorization: String?,
		ip: String,
		operation: suspend (String, String) -> WhitelistReasons,
	): ResponseEntity<String> {
		val resolvedToken = resolveLoginToken(token, authorization) ?: return missingTokenResponse()
		val (username, errorCode) = login.validate(resolvedToken)
		if (authorityNeededServicesImpl.doPrecheck(username, errorCode) != null || username == null) {
			return ri.GeneralHttpHeader(Return(1, authorityNeededServicesImpl.getErrorMessage(1)).serialized())
		}
		val result = when (operation(ip, resolvedToken)) {
			WhitelistReasons.SUCCESS -> Return(0, "ok")
			WhitelistReasons.TOKEN_INVALID -> Return(1, authorityNeededServicesImpl.getErrorMessage(1) + "(else)")
			WhitelistReasons.IP_WHITELIST_FULL -> Return(2, "Too many ips")
			WhitelistReasons.IP_NOT_FOUND -> Return(3, "IP not whitelisted")
			WhitelistReasons.INVALID_IP -> Return(4, "Invalid IP address")
		}
		return ri.GeneralHttpHeader(result.serialized())
	}

	@GetMapping("/fortune")
	suspend fun getFortuneForUser(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?
	): ResponseEntity<String> {
		val resolvedToken = resolveLoginToken(token, authorization) ?: return missingTokenResponse()
		return ri.GeneralHttpHeader(authorityNeededServicesImpl.calculateFortune(resolvedToken))
	}

	@PostMapping("/auto-login")
	fun autoLogin(
		@RequestHeader("Token", required = false) token: String?,
		@RequestBody request: AutoLoginRequest
	): ResponseEntity<String> {
		if (token == null || nodes.getServerFromToken(token) < 0) {
			return ri.GeneralHttpHeader(JsonObject().apply {
				addProperty("ok", false)
				addProperty("error", "unauthorized")
			}.toString(), HttpStatus.UNAUTHORIZED)
		}

		return ri.GeneralHttpHeader(JsonObject().apply {
			addProperty("ok", recentLoginService.canAutoLogin(request.username, request.ip))
		}.toString())
	}

	@GetMapping("/cards/obtained")
	suspend fun getPlayerCardList(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?
	): ResponseEntity<String> {
		val returnObj = JsonObject()
		val resolvedToken = resolveLoginToken(token, authorization) ?: return missingTokenResponse()
		val (username, errorCode) = login.validate(resolvedToken)
		if (authorityNeededServicesImpl.doPrecheck(username, errorCode) != null) {
			return ri.GeneralHttpHeader(returnObj.apply {
				addProperty("error", "invalid username")
			}.toString())
		}
		return ReturnInterface().GeneralHttpHeader(
			playerCardCustomizationImpl
				.getPlayerCardListAsJsonAsync(username!!)
				.toString()
		)
	}

	@GetMapping("/cards/info")
	suspend fun getCardInfo(@RequestParam id: Long): ResponseEntity<String> {
		val returnObj = JsonObject()
		val result = playerCardCustomizationImpl.getCardInformationAsync(id) ?: return ri.GeneralHttpHeader(
			returnObj.apply {
				addProperty("error", "card not found")
			}.toString()
		)
		return ri.GeneralHttpHeader(result.toString())
	}

	@GetMapping("/cards/all")
	suspend fun getAllCards(): ResponseEntity<String> {
		return ri.GeneralHttpHeader(playerCardCustomizationImpl.getAllCardsAsync().convertToJsonArray().toString())
	}

	@GetMapping("/avatars/all")
	suspend fun getAllAvatars(): ResponseEntity<String> {
		return ri.GeneralHttpHeader(playerCardCustomizationImpl.getAllAvatars().convertToJsonArray().toString())
	}

	@GetMapping("/affiliated/query")
	suspend fun getAffiliatedAccount(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?
	): ResponseEntity<String> {
		val resolvedToken = resolveLoginToken(token, authorization) ?: return missingTokenResponse()
		if (authorityNeededServicesImpl.isTaSession(resolvedToken) == true) {
			return ri.GeneralHttpHeader(TaRestrictionWebFilter.TA_FORBIDDEN_BODY, HttpStatus.FORBIDDEN)
		}
		return ri.GeneralHttpHeader(affiliatedAccountServices.getAffiliatedAccount(resolvedToken).convertToJsonArray().toString())
	}

	@PostMapping("/affiliated/add")
	suspend fun addAffiliatedAccount(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestBody body: String
	): ResponseEntity<String> {
		val resolvedToken = resolveLoginToken(token, authorization) ?: return missingTokenResponse()
		if (authorityNeededServicesImpl.isTaSession(resolvedToken) == true) {
			return ri.GeneralHttpHeader(TaRestrictionWebFilter.TA_FORBIDDEN_BODY, HttpStatus.FORBIDDEN)
		}
		return ri.GeneralHttpHeader(affiliatedAccountServices.addAffiliatedAccount(resolvedToken, body).toHumanReadableJson())
	}

	@DeleteMapping("/affiliated/remove")
	suspend fun removeAffiliatedAccount(
		@RequestHeader("token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestParam name: String
	): ResponseEntity<String> {
		val resolvedToken = resolveLoginToken(token, authorization) ?: return missingTokenResponse()
		if (authorityNeededServicesImpl.isTaSession(resolvedToken) == true) {
			return ri.GeneralHttpHeader(TaRestrictionWebFilter.TA_FORBIDDEN_BODY, HttpStatus.FORBIDDEN)
		}
		return ri.GeneralHttpHeader(
			affiliatedAccountServices.removeAffiliatedAccount(resolvedToken, name).toHumanReadableJson()
		)
	}
}

data class Return(
	val code: Int,
	val reason: String
) {
	fun serialized(): String {
		val gson = Gson()
		return gson.toJson(this)
	}
}

data class AutoLoginRequest(
	val username: String?,
	val ip: String?
)

fun Boolean.toHumanReadableJson(): String {
	return JsonObject().apply { addProperty("result", this@toHumanReadableJson) }.toString()
}
