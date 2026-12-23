package org.qo.services.thuliumGrowth

import org.qo.db.repository.PlayerProgression
import org.qo.db.repository.PlayerProgressionRepository
import org.qo.services.thuliumGrowth.ThuliumGrowthRules.MAX_SEASON_LEVEL
import org.qo.services.thuliumGrowth.ThuliumGrowthRules.MAX_SEASON_XP
import org.qo.services.thuliumGrowth.ThuliumGrowthRules.SEASON_XP_PER_LEVEL
import org.qo.services.taServices.TaAccessGuard
import org.qo.services.loginService.Login
import org.qo.services.loginService.QqLoginService
import org.qo.utils.AuthTokens
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestHeader
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.time.Instant
import java.util.Locale
import java.util.UUID

data class ProgressionBatch(
	val username: String,
	val batchId: String,
	val seasonId: String? = null,
	val miningDelta: Long = 0,
	val combatDelta: Long = 0,
	val oreDelta: Long = 0,
	val careerDelta: Long = 0,
)

data class XpProgress(val seasonXp: Long, val level: Int, val levelStartXp: Long, val nextLevelXp: Long)

data class ProgressionProfile(
	val username: String,
	val exists: Boolean,
	val seasonId: String,
	val seasonStartMs: Long,
	val seasonEndMs: Long,
	val tracks: Map<String, XpProgress>,
	val career: XpProgress,
)

@RestController
@RequestMapping("/qo/thulium/growth/v2")
class PlayerProgressionController(
	private val repository: PlayerProgressionRepository,
	private val guard: TaAccessGuard,
	private val login: Login,
) {
	@PostMapping("/node/sync")
	suspend fun sync(
		@RequestHeader("Token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
		@RequestBody batch: ProgressionBatch,
	): ProgressionProfile {
		val node = guard.resolveServerIdAcceptingTa(token, authorization)
		if (node < 0) throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
		val isThulium = node == THULIUM_SLOT
		val isSurvival = node == SURVIVAL_SLOT && !guard.isTaNodeToken(AuthTokens.resolve(token, authorization))
		if (!isThulium && !isSurvival) throw ResponseStatusException(HttpStatus.FORBIDDEN)
		if (isSurvival && (batch.seasonId != null || batch.miningDelta != 0L || batch.combatDelta != 0L || batch.oreDelta != 0L)) {
			throw ResponseStatusException(HttpStatus.FORBIDDEN)
		}
		val username = normalize(batch.username)
		val batchId = runCatching { UUID.fromString(batch.batchId).toString() }.getOrNull()
		if (batchId == null || batchId != batch.batchId) badRequest("Invalid batchId")
		val deltas = listOf(batch.miningDelta, batch.combatDelta, batch.oreDelta, batch.careerDelta)
		if (deltas.any { it !in 0L..50_000L } || deltas.all { it == 0L }) badRequest("Invalid XP delta")
		if (isThulium && batch.careerDelta != batch.miningDelta + batch.combatDelta + batch.oreDelta) {
			badRequest("Career XP must equal the sum of the awarded tracks")
		}
		val season = currentSeason()
		if (isThulium && (batch.seasonId == null ||
				!SEASON_ID.matches(batch.seasonId) || batch.seasonId > season.seasonId)) {
			badRequest("Invalid seasonId")
		}
		repository.add(username, node, batchId, batch.seasonId, batch.careerDelta, batch.miningDelta, batch.combatDelta, batch.oreDelta)
		return profile(username, season)
	}

	@GetMapping("/player")
	suspend fun player(@RequestParam name: String): ProgressionProfile = profile(normalize(name), currentSeason())

	@GetMapping("/me")
	suspend fun self(
		@RequestHeader("Token", required = false) token: String?,
		@RequestHeader(HttpHeaders.AUTHORIZATION, required = false) authorization: String?,
	): ProgressionProfile {
		val resolved = AuthTokens.resolve(token, authorization) ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
		val (username, code) = login.validate(resolved)
		if (code != 0 || username.isNullOrBlank() || username.startsWith(QqLoginService.GUEST_PREFIX)) {
			throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
		}
		return player(username)
	}

	@GetMapping("/leaderboard")
	suspend fun leaderboard(
		@RequestParam(defaultValue = "overall") track: String,
		@RequestParam(defaultValue = "20") limit: Int,
	): Map<String, Any> {
		val season = currentSeason()
		val selected = track.takeIf { it in setOf("overall", "mining", "combat", "ore", "career") } ?: "overall"
		val entries = repository.leaderboard(season.seasonId, selected, limit).mapIndexed { index, record ->
			mapOf(
				"rank" to index + 1, "username" to record.username, "score" to record.score,
				"miningLevel" to seasonal(record.miningXp).level,
				"combatLevel" to seasonal(record.combatXp).level,
				"oreLevel" to seasonal(record.oreXp).level,
				"careerLevel" to career(record.careerXp).level,
			)
		}
		return mapOf(
			"seasonId" to season.seasonId, "seasonStartMs" to season.startEpochMs, "seasonEndMs" to season.endEpochMs,
			"track" to selected, "entries" to entries,
		)
	}

	private suspend fun profile(username: String, season: SeasonWindow): ProgressionProfile {
		val record = repository.find(username, season.seasonId)
		val xp = record ?: PlayerProgression(username, 0, 0, 0, 0)
		return ProgressionProfile(
			username, record != null, season.seasonId, season.startEpochMs, season.endEpochMs,
			mapOf("mining" to seasonal(xp.miningXp), "combat" to seasonal(xp.combatXp), "ore" to seasonal(xp.oreXp)),
			career(xp.careerXp),
		)
	}

	private fun normalize(name: String): String {
		val trimmed = name.trim()
		if (!USERNAME.matches(trimmed)) badRequest("Invalid username")
		return trimmed.lowercase(Locale.ROOT)
	}

	private fun currentSeason() = ThuliumGrowthRules.seasonForInstant(Instant.now().toEpochMilli())
	private fun seasonal(xp: Long): XpProgress {
		val capped = xp.coerceAtMost(MAX_SEASON_XP)
		val level = (capped / SEASON_XP_PER_LEVEL).toInt()
		return XpProgress(capped, level, level * SEASON_XP_PER_LEVEL, (level + 1).coerceAtMost(MAX_SEASON_LEVEL) * SEASON_XP_PER_LEVEL)
	}
	private fun career(xp: Long): XpProgress {
		val level = (xp / 500).coerceAtMost(Int.MAX_VALUE - 1L).toInt()
		return XpProgress(xp, level, level * 500L, (level + 1L) * 500L)
	}
	private fun badRequest(message: String): Nothing = throw ResponseStatusException(HttpStatus.BAD_REQUEST, message)

	private companion object {
		const val SURVIVAL_SLOT = 1
		const val THULIUM_SLOT = 5
		val USERNAME = Regex("^[A-Za-z0-9_]{3,16}$")
		val SEASON_ID = Regex("""^\d{4}-S[1-3]$""")
	}
}
