package org.qo.db.repository

import io.r2dbc.spi.Row
import org.qo.datas.ReactiveDatabase
import org.qo.services.thuliumGrowth.ThuliumGrowthRules.MAX_SEASON_XP
import org.springframework.stereotype.Repository

data class PlayerProgression(
	val username: String,
	val careerXp: Long,
	val miningXp: Long,
	val combatXp: Long,
	val oreXp: Long,
	val score: Long = 0,
)

@Repository
class PlayerProgressionRepository(private val database: ReactiveDatabase) {
	private val schema = SchemaInitializer()

	private suspend fun ensureTables() = schema.ensure {
		database.execute("""
			CREATE TABLE IF NOT EXISTS player_career_xp (
				username VARCHAR(32) PRIMARY KEY,
				xp BIGINT NOT NULL DEFAULT 0
			)
		""".trimIndent())
		database.execute("""
			CREATE TABLE IF NOT EXISTS thulium_season_xp (
				username VARCHAR(32) NOT NULL,
				season_id VARCHAR(16) NOT NULL,
				mining_xp BIGINT NOT NULL DEFAULT 0,
				combat_xp BIGINT NOT NULL DEFAULT 0,
				ore_xp BIGINT NOT NULL DEFAULT 0,
				PRIMARY KEY (username, season_id),
				INDEX (season_id)
			)
		""".trimIndent())
		database.execute("""
			CREATE TABLE IF NOT EXISTS player_progression_batch (
				username VARCHAR(32) NOT NULL,
				node_id INT NOT NULL,
				batch_id VARCHAR(36) NOT NULL,
				PRIMARY KEY (username, node_id, batch_id)
			)
		""".trimIndent())
	}

	suspend fun add(
		username: String, nodeId: Int, batchId: String, seasonId: String?,
		careerXp: Long, miningXp: Long, combatXp: Long, oreXp: Long,
	) {
		ensureTables()
		database.inTransaction {
			database.execute(
				"INSERT INTO player_career_xp (username) VALUES (?) ON DUPLICATE KEY UPDATE username=username",
				listOf(username),
			)
			database.one("SELECT username FROM player_career_xp WHERE username=? FOR UPDATE", listOf(username)) { true }
			val batch = listOf(username, nodeId, batchId)
			val recorded = database.one(
				"SELECT 1 FROM player_progression_batch WHERE username=? AND node_id=? AND batch_id=?", batch,
			) { true }
			if (recorded == null) {
				database.execute("INSERT INTO player_progression_batch VALUES (?, ?, ?)", batch)
				database.execute("UPDATE player_career_xp SET xp=xp+? WHERE username=?", listOf(careerXp, username))
				if (seasonId != null && (miningXp > 0 || combatXp > 0 || oreXp > 0)) {
					database.execute(
						"""
						INSERT INTO thulium_season_xp (username, season_id, mining_xp, combat_xp, ore_xp)
						VALUES (?, ?, LEAST($MAX_SEASON_XP, ?), LEAST($MAX_SEASON_XP, ?), LEAST($MAX_SEASON_XP, ?))
						ON DUPLICATE KEY UPDATE mining_xp=LEAST($MAX_SEASON_XP, mining_xp+?),
						combat_xp=LEAST($MAX_SEASON_XP, combat_xp+?), ore_xp=LEAST($MAX_SEASON_XP, ore_xp+?)
						""".trimIndent(),
						listOf(username, seasonId, miningXp, combatXp, oreXp, miningXp, combatXp, oreXp),
					)
				}
			}
		}
	}

	suspend fun find(username: String, seasonId: String): PlayerProgression? {
		ensureTables()
		return database.one(
			"""
			SELECT c.username, c.xp, s.mining_xp, s.combat_xp, s.ore_xp FROM player_career_xp c
			LEFT JOIN thulium_season_xp s ON s.username=c.username AND s.season_id=?
			WHERE c.username=?
			""".trimIndent(),
			listOf(seasonId, username),
		) { map(it) }
	}

	suspend fun leaderboard(seasonId: String, track: String, limit: Int): List<PlayerProgression> {
		ensureTables()
		val score = when (track) {
			"mining" -> "s.mining_xp"
			"combat" -> "s.combat_xp"
			"ore" -> "s.ore_xp"
			"career" -> "c.xp"
			else -> "(s.mining_xp+s.combat_xp+s.ore_xp)"
		}
		return database.all(
			"""
			SELECT c.username, c.xp, s.mining_xp, s.combat_xp, s.ore_xp, $score AS score
			FROM player_career_xp c LEFT JOIN thulium_season_xp s ON s.username=c.username AND s.season_id=?
			WHERE $score > 0 ORDER BY score DESC, c.username ASC LIMIT ${limit.coerceIn(1, 50)}
			""".trimIndent(),
			listOf(seasonId),
		) { map(it, it.long("score")) }
	}

	private fun map(row: Row, score: Long = 0) = PlayerProgression(
		checkNotNull(row.get("username", String::class.java)), row.long("xp"),
		row.long("mining_xp"), row.long("combat_xp"), row.long("ore_xp"), score,
	)

	private fun Row.long(column: String): Long = (get(column) as? Number)?.toLong() ?: 0
}
