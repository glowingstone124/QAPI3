package org.qo.services.rankingServices

import org.qo.datas.Nodes
import org.qo.utils.AuthTokens
import org.qo.utils.ReturnInterface
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController

@RestController
class RankingController(
	private val service: RankingService,
	private val ri: ReturnInterface,
	private val nodes: Nodes,
) {
	@GetMapping("/qo/rankings", "/qo/rankings/")
	suspend fun leaderboards(
		@RequestParam(required = false, defaultValue = "50") limit: Int,
		@RequestParam(required = false, defaultValue = "main") server: String,
	): ResponseEntity<String> {
		val scope = RankingScope.fromParam(server)
		return ri.GeneralHttpHeader(service.leaderboards(limit, scope).toString())
	}

	@GetMapping("/qo/place/download", "/qo/place/download/")
	suspend fun downloadPlace(
		@RequestParam(required = false, defaultValue = "main") server: String,
	): ResponseEntity<String> {
		return ri.GeneralHttpHeader(service.download(RankingKind.PLACE, scope = RankingScope.fromParam(server)))
	}

	@PostMapping("/qo/place/upload", "/qo/place/upload/")
	suspend fun uploadPlace(
		@RequestBody body: String,
		@RequestHeader(value = "Token", required = false) token: String?,
		@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
	): ResponseEntity<String> {
		val scope = resolveUploadScope(token, authorization)
			?: return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("{\"code\":401}")
		return ri.GeneralHttpHeader(service.upload(RankingKind.PLACE, body, scope).toString())
	}

	@GetMapping("/qo/destroy/download", "/qo/destroy/download/")
	suspend fun downloadDestroy(
		@RequestParam(required = false, defaultValue = "main") server: String,
	): ResponseEntity<String> {
		return ri.GeneralHttpHeader(service.download(RankingKind.DESTROY, scope = RankingScope.fromParam(server)))
	}

	@GetMapping("/qo/playtime/download", "/qo/playtime/download/")
	suspend fun downloadPlaytime(
		@RequestParam(required = false, defaultValue = "main") server: String,
	): ResponseEntity<String> {
		return ri.GeneralHttpHeader(service.download(RankingKind.PLAYTIME, scope = RankingScope.fromParam(server)))
	}

	@PostMapping("/qo/destroy/upload", "/qo/destroy/upload/")
	suspend fun uploadDestroy(
		@RequestBody body: String,
		@RequestHeader(value = "Token", required = false) token: String?,
		@RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
	): ResponseEntity<String> {
		val scope = resolveUploadScope(token, authorization)
			?: return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body("{\"code\":401}")
		return ri.GeneralHttpHeader(service.upload(RankingKind.DESTROY, body, scope).toString())
	}

	private fun resolveUploadScope(token: String?, authorization: String?): RankingScope? {
		val resolved = AuthTokens.resolve(token, authorization) ?: return null
		if (nodes.getServerFromToken(resolved) >= 0) return RankingScope.MAIN
		if (nodes.getTaServerId(resolved) != null) return RankingScope.THULIUM
		return null
	}
}
