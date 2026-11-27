package org.qo.services.thuliumGrowth

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.reflect.TypeToken
import org.qo.db.repository.ThuliumGrowthArchiveEntity
import org.qo.db.repository.ThuliumGrowthDbRepository
import org.qo.db.repository.ThuliumGrowthProfileEntity
import org.qo.services.loginService.Login
import org.qo.services.loginService.QqLoginService
import org.qo.services.taServices.TaAccessGuard
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service

data class ThuliumGrowthSyncRequest(
	val username: String? = null,
	val miningDelta: Long = 0L,
	val combatDelta: Long = 0L,
	val dietDelta: Long = 0L,
	val travelDelta: Long = 0L,
	val newFoods: List<String> = emptyList(),
	val newBiomes: List<String> = emptyList(),
)

@Service
class ThuliumGrowthService(
	private val repository: ThuliumGrowthDbRepository,
	private val taAccessGuard: TaAccessGuard,
	private val login: Login,
	private val clock: () -> Long,
) {
	@Autowired
	constructor(
		repository: ThuliumGrowthDbRepository,
		taAccessGuard: TaAccessGuard,
		login: Login,
	) : this(repository, taAccessGuard, login, System::currentTimeMillis)

	data class ServiceResponse(val status: HttpStatus, val body: JsonObject)

	private val gson = Gson()
	private val stringListType = object : TypeToken<List<String>>() {}.type

	suspend fun getOrRolloverForNode(
		nodeTokenHeader: String?,
		authorizationHeader: String?,
		rawName: String?,
	): ServiceResponse {
		if (taAccessGuard.resolveServerIdAcceptingTa(nodeTokenHeader, authorizationHeader) < 0) {
			return error(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "需要有效的服务器节点令牌")
		}
		val username = normalizeUsername(rawName)
			?: return error(HttpStatus.BAD_REQUEST, "INVALID_USERNAME", "用户名格式无效")
		val now = clock()
		val season = ThuliumGrowthRules.seasonForInstant(now)
		val (profile, rolledOver) = repository.inTransaction {
			loadOrRolloverTx(username, season, now, persistInitial = true)
		}
		val archives = repository.listArchives(username, 6)
		return ServiceResponse(
			HttpStatus.OK,
			buildResponseJson(
				exists = true,
				justRolledOver = rolledOver,
				season = season,
				profile = profile,
				archives = archives,
			),
		)
	}

	suspend fun syncDeltaForNode(
		nodeTokenHeader: String?,
		authorizationHeader: String?,
		request: ThuliumGrowthSyncRequest,
	): ServiceResponse {
		if (taAccessGuard.resolveServerIdAcceptingTa(nodeTokenHeader, authorizationHeader) < 0) {
			return error(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "需要有效的服务器节点令牌")
		}
		val username = normalizeUsername(request.username)
			?: return error(HttpStatus.BAD_REQUEST, "INVALID_USERNAME", "用户名格式无效")
		val deltas = listOf(request.miningDelta, request.combatDelta, request.dietDelta, request.travelDelta)
		if (deltas.any { it < 0L || it > MAX_SYNC_DELTA }) {
			return error(HttpStatus.BAD_REQUEST, "INVALID_DELTA", "单次成长增量须在 0 到 $MAX_SYNC_DELTA 之间")
		}
		val sanitizedFoods = sanitizeKeys(request.newFoods)
			?: return error(HttpStatus.BAD_REQUEST, "INVALID_FOOD_KEY", "食物标识格式无效")
		val sanitizedBiomes = sanitizeKeys(request.newBiomes)
			?: return error(HttpStatus.BAD_REQUEST, "INVALID_BIOME_KEY", "群系标识格式无效")

		val now = clock()
		val season = ThuliumGrowthRules.seasonForInstant(now)
		val (updated, rolledOver) = repository.inTransaction {
			val (current, didRollover) = loadOrRolloverTx(username, season, now, persistInitial = true)
			val existingFoods = parseKeyList(current.eatenFoodsJson)
			val existingBiomes = parseKeyList(current.visitedBiomesJson)
			val mergedFoods = mergeBounded(existingFoods, sanitizedFoods, MAX_SEASON_COLLECTION)
			val mergedBiomes = mergeBounded(existingBiomes, sanitizedBiomes, MAX_SEASON_COLLECTION)
			val addedFoodsCount = (mergedFoods.size - existingFoods.size).coerceAtLeast(0)
			val addedBiomesCount = (mergedBiomes.size - existingBiomes.size).coerceAtLeast(0)
			val next = current.copy(
				miningXp = (current.miningXp + request.miningDelta).coerceAtLeast(0L),
				combatXp = (current.combatXp + request.combatDelta).coerceAtLeast(0L),
				dietXp = (current.dietXp + request.dietDelta).coerceAtLeast(0L),
				travelXp = (current.travelXp + request.travelDelta).coerceAtLeast(0L),
				eatenFoodsJson = gson.toJson(mergedFoods),
				visitedBiomesJson = gson.toJson(mergedBiomes),
				totalUniqueFoods = current.totalUniqueFoods + addedFoodsCount,
				totalUniqueBiomes = current.totalUniqueBiomes + addedBiomesCount,
				updatedAt = now,
			)
			repository.upsertProfile(next)
			next to didRollover
		}
		val archives = repository.listArchives(username, 6)
		return ServiceResponse(
			HttpStatus.OK,
			buildResponseJson(
				exists = true,
				justRolledOver = rolledOver,
				season = season,
				profile = updated,
				archives = archives,
			),
		)
	}

	suspend fun getPublicPlayerGrowth(rawName: String?): ServiceResponse {
		val username = normalizeUsername(rawName)
			?: return error(HttpStatus.BAD_REQUEST, "INVALID_USERNAME", "用户名格式无效")
		val now = clock()
		val season = ThuliumGrowthRules.seasonForInstant(now)
		val existing = repository.findProfile(username)
		if (existing == null) {
			return ServiceResponse(
				HttpStatus.OK,
				buildResponseJson(
					exists = false,
					justRolledOver = false,
					season = season,
					profile = emptyProfile(username, season.seasonId, now),
					archives = emptyList(),
				),
			)
		}
		val (settled, rolledOver) = if (existing.seasonId != season.seasonId) {
			repository.inTransaction {
				loadOrRolloverTx(username, season, now, persistInitial = false)
			}
		} else {
			existing to false
		}
		val archives = repository.listArchives(username, 6)
		return ServiceResponse(
			HttpStatus.OK,
			buildResponseJson(
				exists = true,
				justRolledOver = rolledOver,
				season = season,
				profile = settled,
				archives = archives,
			),
		)
	}

	suspend fun getSelfGrowth(userToken: String?): ServiceResponse {
		if (userToken.isNullOrBlank()) {
			return error(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "缺少用户认证令牌")
		}
		val (identity, code) = login.validate(userToken)
		if (code != 0 || identity.isNullOrBlank() || identity.startsWith(QqLoginService.GUEST_PREFIX)) {
			return error(HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "用户认证令牌无效或已过期")
		}
		return getPublicPlayerGrowth(identity)
	}

	suspend fun getLeaderboard(rawTrack: String?, rawLimit: Int?): ServiceResponse {
		val trackKey = rawTrack?.trim()?.lowercase()?.takeIf {
			it in setOf("mining", "combat", "diet", "travel", "overall")
		} ?: "overall"
		val limit = (rawLimit ?: 20).coerceIn(1, 50)
		val season = ThuliumGrowthRules.seasonForInstant(clock())
		val entries = repository.leaderboard(season.seasonId, trackKey, limit)
		val arr = JsonArray()
		entries.forEachIndexed { index, entry ->
			arr.add(JsonObject().apply {
				addProperty("rank", index + 1)
				addProperty("username", entry.username)
				addProperty("score", entry.score)
				addProperty("miningXp", entry.miningXp)
				addProperty("combatXp", entry.combatXp)
				addProperty("dietXp", entry.dietXp)
				addProperty("travelXp", entry.travelXp)
				addProperty("miningLevel", ThuliumGrowthRules.seasonLevelForXp(entry.miningXp))
				addProperty("combatLevel", ThuliumGrowthRules.seasonLevelForXp(entry.combatXp))
				addProperty("dietLevel", ThuliumGrowthRules.seasonLevelForXp(entry.dietXp))
				addProperty("travelLevel", ThuliumGrowthRules.seasonLevelForXp(entry.travelXp))
				addProperty("seasonsParticipated", entry.seasonsParticipated)
			})
		}
		return ServiceResponse(
			HttpStatus.OK,
			JsonObject().apply {
				addProperty("code", 0)
				addProperty("seasonId", season.seasonId)
				addProperty("seasonStartMs", season.startEpochMs)
				addProperty("seasonEndMs", season.endEpochMs)
				addProperty("track", trackKey)
				add("entries", arr)
			},
		)
	}

	private suspend fun loadOrRolloverTx(
		username: String,
		currentSeason: SeasonWindow,
		now: Long,
		persistInitial: Boolean,
	): Pair<ThuliumGrowthProfileEntity, Boolean> {
		val existing = repository.findProfile(username)
		if (existing == null) {
			val initial = emptyProfile(username, currentSeason.seasonId, now)
			if (persistInitial) {
				repository.upsertProfile(initial)
			}
			return initial to false
		}
		if (existing.seasonId == currentSeason.seasonId) {
			return existing to false
		}
		val cycles = ThuliumGrowthRules.cyclesBetween(existing.seasonId, currentSeason.seasonId)
		if (cycles <= 0) {
			return existing to false
		}

		val miningRoll = ThuliumGrowthRules.rolloverTrack(existing.miningXp, existing.miningLegacy, cycles)
		val combatRoll = ThuliumGrowthRules.rolloverTrack(existing.combatXp, existing.combatLegacy, cycles)
		val dietRoll = ThuliumGrowthRules.rolloverTrack(existing.dietXp, existing.dietLegacy, cycles)
		val travelRoll = ThuliumGrowthRules.rolloverTrack(existing.travelXp, existing.travelLegacy, cycles)

		val prevTotalXp = existing.miningXp + existing.combatXp + existing.dietXp + existing.travelXp
		if (prevTotalXp > 0L) {
			repository.insertArchiveIfAbsent(
				ThuliumGrowthArchiveEntity(
					username = existing.username,
					seasonId = existing.seasonId,
					miningXp = existing.miningXp,
					combatXp = existing.combatXp,
					dietXp = existing.dietXp,
					travelXp = existing.travelXp,
					miningLegacyGain = miningRoll.legacyGain,
					combatLegacyGain = combatRoll.legacyGain,
					dietLegacyGain = dietRoll.legacyGain,
					travelLegacyGain = travelRoll.legacyGain,
					settledAt = now,
				),
			)
		}

		val rolled = existing.copy(
			seasonId = currentSeason.seasonId,
			miningXp = miningRoll.seasonXp,
			combatXp = combatRoll.seasonXp,
			dietXp = dietRoll.seasonXp,
			travelXp = travelRoll.seasonXp,
			miningLegacy = miningRoll.legacyPoints,
			combatLegacy = combatRoll.legacyPoints,
			dietLegacy = dietRoll.legacyPoints,
			travelLegacy = travelRoll.legacyPoints,
			inheritedMiningXp = miningRoll.inheritedXp,
			inheritedCombatXp = combatRoll.inheritedXp,
			inheritedDietXp = dietRoll.inheritedXp,
			inheritedTravelXp = travelRoll.inheritedXp,
			eatenFoodsJson = "[]",
			visitedBiomesJson = "[]",
			seasonsParticipated = existing.seasonsParticipated + if (prevTotalXp > 0L) 1 else 0,
			updatedAt = now,
		)
		repository.upsertProfile(rolled)
		return rolled to true
	}

	private fun buildResponseJson(
		exists: Boolean,
		justRolledOver: Boolean,
		season: SeasonWindow,
		profile: ThuliumGrowthProfileEntity,
		archives: List<ThuliumGrowthArchiveEntity>,
	): JsonObject {
		val foods = parseKeyList(profile.eatenFoodsJson)
		val biomes = parseKeyList(profile.visitedBiomesJson)
		val tracks = JsonObject().apply {
			add("mining", trackJson(profile.miningXp, profile.inheritedMiningXp, profile.miningLegacy))
			add("combat", trackJson(profile.combatXp, profile.inheritedCombatXp, profile.combatLegacy))
			add("diet", trackJson(profile.dietXp, profile.inheritedDietXp, profile.dietLegacy))
			add("travel", trackJson(profile.travelXp, profile.inheritedTravelXp, profile.travelLegacy))
		}
		val archiveArray = JsonArray()
		for (archive in archives) {
			archiveArray.add(JsonObject().apply {
				addProperty("seasonId", archive.seasonId)
				addProperty("miningXp", archive.miningXp)
				addProperty("combatXp", archive.combatXp)
				addProperty("dietXp", archive.dietXp)
				addProperty("travelXp", archive.travelXp)
				addProperty("miningLegacyGain", archive.miningLegacyGain)
				addProperty("combatLegacyGain", archive.combatLegacyGain)
				addProperty("dietLegacyGain", archive.dietLegacyGain)
				addProperty("travelLegacyGain", archive.travelLegacyGain)
				addProperty("settledAt", archive.settledAt)
			})
		}
		return JsonObject().apply {
			addProperty("code", 0)
			addProperty("exists", exists)
			addProperty("username", profile.username)
			addProperty("seasonId", season.seasonId)
			addProperty("seasonStartMs", season.startEpochMs)
			addProperty("seasonEndMs", season.endEpochMs)
			addProperty("inheritRatio", ThuliumGrowthRules.INHERIT_RATIO)
			addProperty("legacyRatio", ThuliumGrowthRules.LEGACY_RATIO)
			addProperty("justRolledOver", justRolledOver)
			addProperty("seasonsParticipated", profile.seasonsParticipated)
			addProperty("uniqueFoodsSeason", foods.size)
			addProperty("totalUniqueFoods", profile.totalUniqueFoods)
			addProperty("uniqueBiomesSeason", biomes.size)
			addProperty("totalUniqueBiomes", profile.totalUniqueBiomes)
			add("eatenFoods", gson.toJsonTree(foods))
			add("visitedBiomes", gson.toJsonTree(biomes))
			add("tracks", tracks)
			add("archives", archiveArray)
			addProperty("updatedAt", profile.updatedAt)
		}
	}

	private fun trackJson(seasonXp: Long, inheritedXp: Long, legacyPoints: Long): JsonObject {
		val level = ThuliumGrowthRules.seasonLevelForXp(seasonXp)
		val levelStartXp = ThuliumGrowthRules.xpForSeasonLevel(level)
		val nextLevelXp = if (level >= ThuliumGrowthRules.MAX_SEASON_LEVEL) {
			levelStartXp
		} else {
			ThuliumGrowthRules.xpForSeasonLevel(level + 1)
		}
		val legacyLevel = ThuliumGrowthRules.legacyLevelForPoints(legacyPoints)
		val nextLegacyPoints = if (legacyLevel >= ThuliumGrowthRules.MAX_LEGACY_LEVEL) {
			ThuliumGrowthRules.MAX_LEGACY_POINTS
		} else {
			ThuliumGrowthRules.legacyPointsForLevel(legacyLevel + 1)
		}
		return JsonObject().apply {
			addProperty("seasonXp", seasonXp)
			addProperty("level", level)
			addProperty("levelStartXp", levelStartXp)
			addProperty("nextLevelXp", nextLevelXp)
			addProperty("inheritedXp", inheritedXp)
			addProperty("legacyPoints", legacyPoints)
			addProperty("legacyLevel", legacyLevel)
			addProperty("nextLegacyPoints", nextLegacyPoints)
		}
	}

	private fun emptyProfile(username: String, seasonId: String, now: Long) = ThuliumGrowthProfileEntity(
		username = username,
		seasonId = seasonId,
		miningXp = 0L,
		combatXp = 0L,
		dietXp = 0L,
		travelXp = 0L,
		miningLegacy = 0L,
		combatLegacy = 0L,
		dietLegacy = 0L,
		travelLegacy = 0L,
		inheritedMiningXp = 0L,
		inheritedCombatXp = 0L,
		inheritedDietXp = 0L,
		inheritedTravelXp = 0L,
		eatenFoodsJson = "[]",
		visitedBiomesJson = "[]",
		totalUniqueFoods = 0,
		totalUniqueBiomes = 0,
		seasonsParticipated = 0,
		updatedAt = now,
	)

	private fun normalizeUsername(raw: String?): String? {
		val trimmed = raw?.trim().orEmpty()
		return trimmed.takeIf { USERNAME_REGEX.matches(it) }
	}

	private fun sanitizeKeys(raw: List<String>): List<String>? {
		if (raw.size > MAX_SYNC_KEYS) return null
		val cleaned = ArrayList<String>(raw.size)
		for (item in raw) {
			val normalized = item.trim().lowercase()
			if (normalized.isEmpty() || normalized.length > MAX_KEY_LENGTH || !KEY_REGEX.matches(normalized)) {
				return null
			}
			if (normalized !in cleaned) cleaned += normalized
		}
		return cleaned
	}

	private fun parseKeyList(rawJson: String): List<String> =
		runCatching { gson.fromJson<List<String>>(rawJson, stringListType) }
			.getOrNull()
			.orEmpty()
			.filter { it.isNotBlank() }

	private fun mergeBounded(existing: List<String>, incoming: List<String>, maxSize: Int): List<String> {
		if (incoming.isEmpty() || existing.size >= maxSize) return existing
		val result = LinkedHashSet<String>(existing)
		for (item in incoming) {
			if (result.size >= maxSize) break
			result.add(item)
		}
		return result.toList()
	}

	private fun error(status: HttpStatus, code: String, message: String): ServiceResponse =
		ServiceResponse(
			status,
			JsonObject().apply {
				addProperty("code", code)
				addProperty("message", message)
			},
		)

	companion object {
		private const val MAX_SYNC_DELTA = 50_000L
		private const val MAX_SYNC_KEYS = 64
		private const val MAX_KEY_LENGTH = 96
		private const val MAX_SEASON_COLLECTION = 256
		private val USERNAME_REGEX = Regex("^[A-Za-z0-9_]{3,16}$")
		private val KEY_REGEX = Regex("^[a-z0-9_.:/-]+$")
	}
}
