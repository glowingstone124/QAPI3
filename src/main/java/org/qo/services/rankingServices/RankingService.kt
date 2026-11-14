package org.qo.services.rankingServices

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.springframework.stereotype.Service

@Service
class RankingService(
	private val store: RankingStore,
) {
	private val gson = Gson()

	suspend fun download(kind: RankingKind, limit: Int = DEFAULT_LIMIT, scope: RankingScope = RankingScope.MAIN): String {
		return gson.toJson(store.read(kind, normalizeLimit(limit), scope))
	}

	suspend fun leaderboards(limit: Int = DEFAULT_LIMIT, scope: RankingScope = RankingScope.MAIN): JsonObject {
		val normalizedLimit = normalizeLimit(limit)
		return JsonObject().apply {
			addProperty("generatedAt", System.currentTimeMillis())
			addProperty("server", scope.id)
			add("rankings", JsonObject().apply {
				RankingKind.entries.forEach { kind ->
					add(kind.id, JsonArray().apply {
						store.read(kind, normalizedLimit, scope).entries.forEachIndexed { index, entry ->
							add(JsonObject().apply {
								addProperty("rank", index + 1)
								addProperty("name", entry.key)
								addProperty("value", entry.value)
								addProperty("unit", kind.unit)
							})
						}
					})
				}
			})
		}
	}

	suspend fun upload(kind: RankingKind, body: String, scope: RankingScope = RankingScope.MAIN): JsonObject {
		val delta = parseBody(body)
		val updated = store.increment(kind, delta, scope)
		return JsonObject().apply {
			addProperty("code", 0)
			addProperty("server", scope.id)
			addProperty("updated", updated)
		}
	}

	private fun parseBody(body: String): Map<String, Long> {
		if (body.isBlank()) return emptyMap()
		val json = JsonParser.parseString(body)
		if (!json.isJsonObject) return emptyMap()
		return json.asJsonObject.entrySet().mapNotNull { (name, value) ->
			if (!value.isJsonPrimitive || !value.asJsonPrimitive.isNumber) return@mapNotNull null
			val amount = value.asLong
			if (name.isBlank() || amount <= 0) return@mapNotNull null
			name to amount
		}.toMap()
	}

	private fun normalizeLimit(limit: Int): Int = limit.coerceIn(1, MAX_LIMIT)

	private companion object {
		const val DEFAULT_LIMIT = 50
		const val MAX_LIMIT = 100
	}
}

interface RankingStore {
	suspend fun read(kind: RankingKind, limit: Int): Map<String, Long>
	suspend fun increment(kind: RankingKind, delta: Map<String, Long>): Int
	suspend fun read(kind: RankingKind, limit: Int, scope: RankingScope): Map<String, Long> = read(kind, limit)
	suspend fun increment(kind: RankingKind, delta: Map<String, Long>, scope: RankingScope): Int = increment(kind, delta)
}

enum class RankingScope(val id: String) {
	MAIN("main"),
	THULIUM("thulium");

	companion object {
		fun fromParam(raw: String?): RankingScope = when (raw?.trim()?.lowercase()) {
			"thulium", "ta", "5" -> THULIUM
			else -> MAIN
		}
	}
}

enum class RankingKind(val id: String, val columnName: String, val unit: String) {
	PLACE("place", "place", "blocks"),
	DESTROY("destroy", "destroy", "blocks"),
	PLAYTIME("playtime", "playtime", "minutes"),
}
