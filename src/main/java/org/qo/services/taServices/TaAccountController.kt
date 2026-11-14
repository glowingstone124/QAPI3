package org.qo.services.taServices

import org.qo.utils.AuthTokens
import org.qo.utils.ReturnInterface
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

data class TaCredentialsRequest(
	val name: String? = null,
	val password: String? = null,
	val ip: String? = null,
)

data class TaBindQqRequest(
	val qq: Long? = null,
)

@RestController
class TaAccountController(
	private val taAccountService: TaAccountService,
	private val ri: ReturnInterface,
) {
	@GetMapping("/qo/ta/player/status")
	suspend fun getPlayerStatus(
		@RequestHeader(value = "Token", required = false) token: String?,
		@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestParam name: String,
	): ResponseEntity<String> {
		val resp = taAccountService.getPlayerStatus(token, authorization, name)
		return ri.GeneralHttpHeader(resp.body.toString(), resp.status)
	}

	@PostMapping("/qo/ta/register", consumes = ["application/json"])
	suspend fun register(
		@RequestHeader(value = "Token", required = false) token: String?,
		@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestBody body: TaCredentialsRequest,
	): ResponseEntity<String> {
		val resp = taAccountService.registerTaAccount(token, authorization, body.name, body.password, body.ip)
		return ri.GeneralHttpHeader(resp.body.toString(), resp.status)
	}

	@PostMapping("/qo/ta/login", consumes = ["application/json"])
	suspend fun login(
		@RequestHeader(value = "Token", required = false) token: String?,
		@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestBody body: TaCredentialsRequest,
	): ResponseEntity<String> {
		val resp = taAccountService.loginPlayer(token, authorization, body.name, body.password, body.ip)
		return ri.GeneralHttpHeader(resp.body.toString(), resp.status)
	}

	@GetMapping("/qo/authorization/ta/status")
	suspend fun getUpgradeStatus(
		@RequestHeader(value = "token", required = false) token: String?,
		@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
	): ResponseEntity<String> {
		val userToken = AuthTokens.resolve(token, authorization)
		val resp = taAccountService.getUpgradeStatus(userToken)
		return ri.GeneralHttpHeader(resp.body.toString(), resp.status)
	}

	@PostMapping("/qo/authorization/ta/bind-qq", consumes = ["application/json"])
	suspend fun bindQq(
		@RequestHeader(value = "token", required = false) token: String?,
		@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestBody body: TaBindQqRequest,
	): ResponseEntity<String> {
		val userToken = AuthTokens.resolve(token, authorization)
		val resp = taAccountService.requestQqUpgrade(userToken, body.qq)
		return ri.GeneralHttpHeader(resp.body.toString(), resp.status)
	}
}
