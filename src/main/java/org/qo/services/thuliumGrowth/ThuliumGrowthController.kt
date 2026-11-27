package org.qo.services.thuliumGrowth

import org.qo.utils.AuthTokens
import org.qo.utils.ReturnInterface
import org.springframework.http.HttpHeaders
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/qo/thulium/growth")
class ThuliumGrowthController(
	private val service: ThuliumGrowthService,
	private val ri: ReturnInterface,
) {
	@GetMapping("/node/player")
	suspend fun getNodePlayer(
		@RequestHeader(value = "Token", required = false) token: String?,
		@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestParam name: String,
	): ResponseEntity<String> {
		val resp = service.getOrRolloverForNode(token, authorization, name)
		return ri.GeneralHttpHeader(resp.body.toString(), resp.status)
	}

	@PostMapping("/node/sync", consumes = ["application/json"])
	suspend fun syncNodeDelta(
		@RequestHeader(value = "Token", required = false) token: String?,
		@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestBody body: ThuliumGrowthSyncRequest,
	): ResponseEntity<String> {
		val resp = service.syncDeltaForNode(token, authorization, body)
		return ri.GeneralHttpHeader(resp.body.toString(), resp.status)
	}

	@GetMapping("/player")
	suspend fun getPublicPlayer(
		@RequestParam name: String,
	): ResponseEntity<String> {
		val resp = service.getPublicPlayerGrowth(name)
		return ri.GeneralHttpHeader(resp.body.toString(), resp.status)
	}

	@GetMapping("/me")
	suspend fun getSelf(
		@RequestHeader(value = "token", required = false) token: String?,
		@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
	): ResponseEntity<String> {
		val resolved = AuthTokens.resolve(token, authorization)
		val resp = service.getSelfGrowth(resolved)
		return ri.GeneralHttpHeader(resp.body.toString(), resp.status)
	}

	@GetMapping("/leaderboard")
	suspend fun getLeaderboard(
		@RequestParam(required = false, defaultValue = "overall") track: String,
		@RequestParam(required = false, defaultValue = "20") limit: Int,
	): ResponseEntity<String> {
		val resp = service.getLeaderboard(track, limit)
		return ri.GeneralHttpHeader(resp.body.toString(), resp.status)
	}
}
