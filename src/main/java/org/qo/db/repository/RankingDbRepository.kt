package org.qo.db.repository

import org.qo.datas.ReactiveDatabase
import org.qo.services.rankingServices.RankingKind
import org.qo.services.rankingServices.RankingScope
import org.qo.services.rankingServices.RankingStore
import org.springframework.stereotype.Repository

@Repository
class RankingDbRepository(
	private val database: ReactiveDatabase,
) : RankingStore {
	private val schema = SchemaInitializer()

	suspend fun ensureSchema() {
		schema.ensure {
			database.execute(
				"""
				CREATE TABLE IF NOT EXISTS thulium_rankings (
					username VARCHAR(64) PRIMARY KEY,
					place BIGINT NOT NULL DEFAULT 0,
					destroy BIGINT NOT NULL DEFAULT 0,
					playtime BIGINT NOT NULL DEFAULT 0,
					updated_at BIGINT NOT NULL DEFAULT 0
				)
				""".trimIndent(),
			)
		}
	}

	override suspend fun read(kind: RankingKind, limit: Int): Map<String, Long> =
		read(kind, limit, RankingScope.MAIN)

	override suspend fun read(kind: RankingKind, limit: Int, scope: RankingScope): Map<String, Long> {
		val sql = when (scope) {
			RankingScope.MAIN ->
				"SELECT username, ${kind.columnName} FROM users WHERE COALESCE(temp, false) = false AND uid >= 0 AND ${kind.columnName} > 0 ORDER BY ${kind.columnName} DESC, username ASC LIMIT ?"
			RankingScope.THULIUM -> {
				ensureSchema()
				"SELECT username, ${kind.columnName} FROM thulium_rankings WHERE ${kind.columnName} > 0 ORDER BY ${kind.columnName} DESC, username ASC LIMIT ?"
			}
		}
		return database.all(sql, listOf(limit.coerceIn(1, 100))) { row ->
			row.get("username", String::class.java)!! to ((row.get(kind.columnName) as? Number)?.toLong() ?: 0L)
		}.associateTo(linkedMapOf()) { it }
	}

	override suspend fun increment(kind: RankingKind, delta: Map<String, Long>): Int =
		increment(kind, delta, RankingScope.MAIN)

	override suspend fun increment(kind: RankingKind, delta: Map<String, Long>, scope: RankingScope): Int {
		if (delta.isEmpty()) return 0
		return when (scope) {
			RankingScope.MAIN -> {
				val sql = "UPDATE users SET ${kind.columnName} = COALESCE(${kind.columnName}, 0) + ? WHERE username = ?"
				database.inTransaction {
					delta.entries.sumOf { (username, amount) ->
						if (amount > 0 && database.execute(sql, listOf(amount, username)) > 0) 1 else 0
					}
				}
			}
			RankingScope.THULIUM -> {
				ensureSchema()
				val now = System.currentTimeMillis()
				val updateSql =
					"UPDATE thulium_rankings SET ${kind.columnName} = COALESCE(${kind.columnName}, 0) + ?, updated_at = ? WHERE username = ?"
				val insertSql =
					"INSERT INTO thulium_rankings (username, ${kind.columnName}, updated_at) VALUES (?, ?, ?)"
				database.inTransaction {
					delta.entries.sumOf { (username, amount) ->
						if (amount <= 0) {
							0
						} else {
							val updated = database.execute(updateSql, listOf(amount, now, username))
							if (updated == 0L) {
								database.execute(insertSql, listOf(username, amount, now))
							}
							1
						}
					}
				}
			}
		}
	}
}
