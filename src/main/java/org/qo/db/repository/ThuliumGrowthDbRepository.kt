package org.qo.db.repository

import io.r2dbc.spi.Row
import org.qo.datas.ReactiveDatabase
import org.springframework.stereotype.Repository

data class ThuliumGrowthProfileEntity(
	val username: String,
	val seasonId: String,
	val miningXp: Long,
	val combatXp: Long,
	val dietXp: Long,
	val travelXp: Long,
	val miningLegacy: Long,
	val combatLegacy: Long,
	val dietLegacy: Long,
	val travelLegacy: Long,
	val inheritedMiningXp: Long,
	val inheritedCombatXp: Long,
	val inheritedDietXp: Long,
	val inheritedTravelXp: Long,
	val eatenFoodsJson: String,
	val visitedBiomesJson: String,
	val totalUniqueFoods: Int,
	val totalUniqueBiomes: Int,
	val seasonsParticipated: Int,
	val updatedAt: Long,
)

data class ThuliumGrowthArchiveEntity(
	val username: String,
	val seasonId: String,
	val miningXp: Long,
	val combatXp: Long,
	val dietXp: Long,
	val travelXp: Long,
	val miningLegacyGain: Long,
	val combatLegacyGain: Long,
	val dietLegacyGain: Long,
	val travelLegacyGain: Long,
	val settledAt: Long,
)

data class ThuliumGrowthLeaderboardEntry(
	val username: String,
	val seasonId: String,
	val score: Long,
	val miningXp: Long,
	val combatXp: Long,
	val dietXp: Long,
	val travelXp: Long,
	val seasonsParticipated: Int,
)

@Repository
class ThuliumGrowthDbRepository(
	private val database: ReactiveDatabase,
) {
	private val schema = SchemaInitializer()

	private val createProfileTableSql = """
		CREATE TABLE IF NOT EXISTS thulium_growth_profile (
			username VARCHAR(32) NOT NULL PRIMARY KEY,
			season_id VARCHAR(16) NOT NULL,
			mining_xp BIGINT NOT NULL DEFAULT 0,
			combat_xp BIGINT NOT NULL DEFAULT 0,
			diet_xp BIGINT NOT NULL DEFAULT 0,
			travel_xp BIGINT NOT NULL DEFAULT 0,
			mining_legacy BIGINT NOT NULL DEFAULT 0,
			combat_legacy BIGINT NOT NULL DEFAULT 0,
			diet_legacy BIGINT NOT NULL DEFAULT 0,
			travel_legacy BIGINT NOT NULL DEFAULT 0,
			inherited_mining_xp BIGINT NOT NULL DEFAULT 0,
			inherited_combat_xp BIGINT NOT NULL DEFAULT 0,
			inherited_diet_xp BIGINT NOT NULL DEFAULT 0,
			inherited_travel_xp BIGINT NOT NULL DEFAULT 0,
			eaten_foods_json TEXT NOT NULL,
			visited_biomes_json TEXT NOT NULL,
			total_unique_foods INT NOT NULL DEFAULT 0,
			total_unique_biomes INT NOT NULL DEFAULT 0,
			seasons_participated INT NOT NULL DEFAULT 0,
			updated_at BIGINT NOT NULL DEFAULT 0
		)
	""".trimIndent()

	private val createArchiveTableSql = """
		CREATE TABLE IF NOT EXISTS thulium_growth_season_archive (
			username VARCHAR(32) NOT NULL,
			season_id VARCHAR(16) NOT NULL,
			mining_xp BIGINT NOT NULL DEFAULT 0,
			combat_xp BIGINT NOT NULL DEFAULT 0,
			diet_xp BIGINT NOT NULL DEFAULT 0,
			travel_xp BIGINT NOT NULL DEFAULT 0,
			mining_legacy_gain BIGINT NOT NULL DEFAULT 0,
			combat_legacy_gain BIGINT NOT NULL DEFAULT 0,
			diet_legacy_gain BIGINT NOT NULL DEFAULT 0,
			travel_legacy_gain BIGINT NOT NULL DEFAULT 0,
			settled_at BIGINT NOT NULL DEFAULT 0,
			PRIMARY KEY (username, season_id)
		)
	""".trimIndent()

	suspend fun ensureTables() = schema.ensure {
		database.execute(createProfileTableSql)
		database.execute(createArchiveTableSql)
	}

	suspend fun <T> inTransaction(block: suspend () -> T): T {
		ensureTables()
		return database.inTransaction(block)
	}

	suspend fun findProfile(username: String): ThuliumGrowthProfileEntity? {
		ensureTables()
		return database.one(
			"""
			SELECT username, season_id,
				mining_xp, combat_xp, diet_xp, travel_xp,
				mining_legacy, combat_legacy, diet_legacy, travel_legacy,
				inherited_mining_xp, inherited_combat_xp, inherited_diet_xp, inherited_travel_xp,
				eaten_foods_json, visited_biomes_json,
				total_unique_foods, total_unique_biomes, seasons_participated, updated_at
			FROM thulium_growth_profile
			WHERE username = ?
			LIMIT 1
			""".trimIndent(),
			listOf(username),
			::mapProfile,
		)
	}

	suspend fun upsertProfile(profile: ThuliumGrowthProfileEntity) {
		ensureTables()
		val existing = database.one(
			"SELECT 1 FROM thulium_growth_profile WHERE username = ? LIMIT 1",
			listOf(profile.username),
		) { true }
		if (existing == null) {
			database.execute(
				"""
				INSERT INTO thulium_growth_profile (
					username, season_id,
					mining_xp, combat_xp, diet_xp, travel_xp,
					mining_legacy, combat_legacy, diet_legacy, travel_legacy,
					inherited_mining_xp, inherited_combat_xp, inherited_diet_xp, inherited_travel_xp,
					eaten_foods_json, visited_biomes_json,
					total_unique_foods, total_unique_biomes, seasons_participated, updated_at
				) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
				""".trimIndent(),
				listOf(
					profile.username,
					profile.seasonId,
					profile.miningXp,
					profile.combatXp,
					profile.dietXp,
					profile.travelXp,
					profile.miningLegacy,
					profile.combatLegacy,
					profile.dietLegacy,
					profile.travelLegacy,
					profile.inheritedMiningXp,
					profile.inheritedCombatXp,
					profile.inheritedDietXp,
					profile.inheritedTravelXp,
					profile.eatenFoodsJson,
					profile.visitedBiomesJson,
					profile.totalUniqueFoods,
					profile.totalUniqueBiomes,
					profile.seasonsParticipated,
					profile.updatedAt,
				),
			)
		} else {
			database.execute(
				"""
				UPDATE thulium_growth_profile
				SET season_id = ?,
					mining_xp = ?, combat_xp = ?, diet_xp = ?, travel_xp = ?,
					mining_legacy = ?, combat_legacy = ?, diet_legacy = ?, travel_legacy = ?,
					inherited_mining_xp = ?, inherited_combat_xp = ?, inherited_diet_xp = ?, inherited_travel_xp = ?,
					eaten_foods_json = ?, visited_biomes_json = ?,
					total_unique_foods = ?, total_unique_biomes = ?, seasons_participated = ?, updated_at = ?
				WHERE username = ?
				""".trimIndent(),
				listOf(
					profile.seasonId,
					profile.miningXp,
					profile.combatXp,
					profile.dietXp,
					profile.travelXp,
					profile.miningLegacy,
					profile.combatLegacy,
					profile.dietLegacy,
					profile.travelLegacy,
					profile.inheritedMiningXp,
					profile.inheritedCombatXp,
					profile.inheritedDietXp,
					profile.inheritedTravelXp,
					profile.eatenFoodsJson,
					profile.visitedBiomesJson,
					profile.totalUniqueFoods,
					profile.totalUniqueBiomes,
					profile.seasonsParticipated,
					profile.updatedAt,
					profile.username,
				),
			)
		}
	}

	suspend fun insertArchiveIfAbsent(archive: ThuliumGrowthArchiveEntity): Boolean {
		ensureTables()
		val existing = database.one(
			"SELECT 1 FROM thulium_growth_season_archive WHERE username = ? AND season_id = ? LIMIT 1",
			listOf(archive.username, archive.seasonId),
		) { true }
		if (existing != null) return false
		database.execute(
			"""
			INSERT INTO thulium_growth_season_archive (
				username, season_id,
				mining_xp, combat_xp, diet_xp, travel_xp,
				mining_legacy_gain, combat_legacy_gain, diet_legacy_gain, travel_legacy_gain,
				settled_at
			) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
			""".trimIndent(),
			listOf(
				archive.username,
				archive.seasonId,
				archive.miningXp,
				archive.combatXp,
				archive.dietXp,
				archive.travelXp,
				archive.miningLegacyGain,
				archive.combatLegacyGain,
				archive.dietLegacyGain,
				archive.travelLegacyGain,
				archive.settledAt,
			),
		)
		return true
	}

	suspend fun listArchives(username: String, limit: Int = 6): List<ThuliumGrowthArchiveEntity> {
		ensureTables()
		val clamped = limit.coerceIn(1, 24)
		return database.all(
			"""
			SELECT username, season_id,
				mining_xp, combat_xp, diet_xp, travel_xp,
				mining_legacy_gain, combat_legacy_gain, diet_legacy_gain, travel_legacy_gain,
				settled_at
			FROM thulium_growth_season_archive
			WHERE username = ?
			ORDER BY settled_at DESC, season_id DESC
			LIMIT $clamped
			""".trimIndent(),
			listOf(username),
			::mapArchive,
		)
	}

	suspend fun leaderboard(seasonId: String, track: String, limit: Int): List<ThuliumGrowthLeaderboardEntry> {
		ensureTables()
		val clamped = limit.coerceIn(1, 50)
		val scoreExpr = when (track.lowercase()) {
			"mining" -> "mining_xp"
			"combat" -> "combat_xp"
			"diet" -> "diet_xp"
			"travel" -> "travel_xp"
			else -> "(mining_xp + combat_xp + diet_xp + travel_xp)"
		}
		return database.all(
			"""
			SELECT username, season_id,
				$scoreExpr AS score,
				mining_xp, combat_xp, diet_xp, travel_xp,
				seasons_participated
			FROM thulium_growth_profile
			WHERE season_id = ? AND $scoreExpr > 0
			ORDER BY score DESC, updated_at ASC
			LIMIT $clamped
			""".trimIndent(),
			listOf(seasonId),
		) { row ->
			ThuliumGrowthLeaderboardEntry(
				username = row.get("username", String::class.java) ?: "",
				seasonId = row.get("season_id", String::class.java) ?: seasonId,
				score = row.longVal("score"),
				miningXp = row.longVal("mining_xp"),
				combatXp = row.longVal("combat_xp"),
				dietXp = row.longVal("diet_xp"),
				travelXp = row.longVal("travel_xp"),
				seasonsParticipated = row.intVal("seasons_participated"),
			)
		}
	}

	private fun mapProfile(row: Row): ThuliumGrowthProfileEntity = ThuliumGrowthProfileEntity(
		username = row.get("username", String::class.java) ?: "",
		seasonId = row.get("season_id", String::class.java) ?: "",
		miningXp = row.longVal("mining_xp"),
		combatXp = row.longVal("combat_xp"),
		dietXp = row.longVal("diet_xp"),
		travelXp = row.longVal("travel_xp"),
		miningLegacy = row.longVal("mining_legacy"),
		combatLegacy = row.longVal("combat_legacy"),
		dietLegacy = row.longVal("diet_legacy"),
		travelLegacy = row.longVal("travel_legacy"),
		inheritedMiningXp = row.longVal("inherited_mining_xp"),
		inheritedCombatXp = row.longVal("inherited_combat_xp"),
		inheritedDietXp = row.longVal("inherited_diet_xp"),
		inheritedTravelXp = row.longVal("inherited_travel_xp"),
		eatenFoodsJson = row.get("eaten_foods_json", String::class.java) ?: "[]",
		visitedBiomesJson = row.get("visited_biomes_json", String::class.java) ?: "[]",
		totalUniqueFoods = row.intVal("total_unique_foods"),
		totalUniqueBiomes = row.intVal("total_unique_biomes"),
		seasonsParticipated = row.intVal("seasons_participated"),
		updatedAt = row.longVal("updated_at"),
	)

	private fun mapArchive(row: Row): ThuliumGrowthArchiveEntity = ThuliumGrowthArchiveEntity(
		username = row.get("username", String::class.java) ?: "",
		seasonId = row.get("season_id", String::class.java) ?: "",
		miningXp = row.longVal("mining_xp"),
		combatXp = row.longVal("combat_xp"),
		dietXp = row.longVal("diet_xp"),
		travelXp = row.longVal("travel_xp"),
		miningLegacyGain = row.longVal("mining_legacy_gain"),
		combatLegacyGain = row.longVal("combat_legacy_gain"),
		dietLegacyGain = row.longVal("diet_legacy_gain"),
		travelLegacyGain = row.longVal("travel_legacy_gain"),
		settledAt = row.longVal("settled_at"),
	)

	private fun Row.longVal(column: String): Long =
		(get(column) as? Number)?.toLong() ?: 0L

	private fun Row.intVal(column: String): Int =
		(get(column) as? Number)?.toInt() ?: 0
}
