package org.qo.services.thuliumGrowth

import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.math.floor
import kotlin.math.pow

enum class GrowthTrack(val id: String) {
	MINING("mining"),
	COMBAT("combat"),
	DIET("diet"),
	TRAVEL("travel"),
	;

	companion object {
		fun fromId(raw: String?): GrowthTrack? =
			entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) }
	}
}

data class SeasonWindow(
	val seasonId: String,
	val startEpochMs: Long,
	val endEpochMs: Long,
)

data class TrackRolloverResult(
	val seasonXp: Long,
	val inheritedXp: Long,
	val legacyPoints: Long,
	val legacyGain: Long,
)

object ThuliumGrowthRules {
	const val MAX_SEASON_LEVEL = 30
	const val MAX_LEGACY_LEVEL = 10
	const val INHERIT_RATIO = 0.28
	const val LEGACY_RATIO = 0.20
	val ZONE_ID: ZoneId = ZoneId.of("Asia/Shanghai")
	private val SEASON_ID_REGEX = Regex("""^(\d{4})-S([1-3])$""")

	val MAX_LEGACY_POINTS: Long = legacyPointsForLevel(MAX_LEGACY_LEVEL)

	fun xpForSeasonLevel(level: Int): Long {
		if (level <= 0) return 0L
		val clamped = level.coerceAtMost(MAX_SEASON_LEVEL).toLong()
		return 120L * clamped + 35L * clamped * clamped
	}

	fun seasonLevelForXp(xp: Long): Int {
		if (xp <= 0L) return 0
		var level = 0
		for (candidate in 1..MAX_SEASON_LEVEL) {
			if (xp >= xpForSeasonLevel(candidate)) {
				level = candidate
			} else {
				break
			}
		}
		return level
	}

	fun legacyPointsForLevel(level: Int): Long {
		if (level <= 0) return 0L
		val clamped = level.coerceAtMost(MAX_LEGACY_LEVEL).toLong()
		return 1500L * clamped + 600L * clamped * clamped
	}

	fun legacyLevelForPoints(points: Long): Int {
		if (points <= 0L) return 0
		var level = 0
		for (candidate in 1..MAX_LEGACY_LEVEL) {
			if (points >= legacyPointsForLevel(candidate)) {
				level = candidate
			} else {
				break
			}
		}
		return level
	}

	fun seasonForInstant(epochMs: Long): SeasonWindow {
		val zdt = Instant.ofEpochMilli(epochMs).atZone(ZONE_ID)
		val year = zdt.year
		val month = zdt.monthValue
		val (slot, startMonth, endYear, endMonth) = when {
			month <= 4 -> listOf(1, 1, year, 5)
			month <= 8 -> listOf(2, 5, year, 9)
			else -> listOf(3, 9, year + 1, 1)
		}
		val start = ZonedDateTime.of(year, startMonth, 1, 0, 0, 0, 0, ZONE_ID)
		val end = ZonedDateTime.of(endYear, endMonth, 1, 0, 0, 0, 0, ZONE_ID)
		return SeasonWindow(
			seasonId = "$year-S$slot",
			startEpochMs = start.toInstant().toEpochMilli(),
			endEpochMs = end.toInstant().toEpochMilli(),
		)
	}

	fun seasonIndex(seasonId: String): Int {
		val match = SEASON_ID_REGEX.matchEntire(seasonId.trim())
			?: throw IllegalArgumentException("Invalid seasonId: $seasonId")
		val year = match.groupValues[1].toInt()
		val slot = match.groupValues[2].toInt()
		return year * 3 + (slot - 1)
	}

	fun cyclesBetween(fromSeasonId: String, toSeasonId: String): Int =
		(seasonIndex(toSeasonId) - seasonIndex(fromSeasonId)).coerceAtLeast(0)

	fun rolloverTrack(
		prevSeasonXp: Long,
		prevLegacyPoints: Long,
		cyclesElapsed: Int,
	): TrackRolloverResult {
		val safeXp = prevSeasonXp.coerceAtLeast(0L)
		val safeLegacy = prevLegacyPoints.coerceIn(0L, MAX_LEGACY_POINTS)
		if (cyclesElapsed <= 0) {
			return TrackRolloverResult(
				seasonXp = safeXp,
				inheritedXp = 0L,
				legacyPoints = safeLegacy,
				legacyGain = 0L,
			)
		}
		val inheritedXp = floor(safeXp.toDouble() * INHERIT_RATIO.pow(cyclesElapsed.toDouble()))
			.toLong()
			.coerceAtLeast(0L)
		val rawLegacyGain = floor(safeXp.toDouble() * LEGACY_RATIO)
			.toLong()
			.coerceAtLeast(0L)
		val nextLegacy = (safeLegacy + rawLegacyGain).coerceAtMost(MAX_LEGACY_POINTS)
		val appliedLegacyGain = (nextLegacy - safeLegacy).coerceAtLeast(0L)
		return TrackRolloverResult(
			seasonXp = inheritedXp,
			inheritedXp = inheritedXp,
			legacyPoints = nextLegacy,
			legacyGain = appliedLegacyGain,
		)
	}
}
