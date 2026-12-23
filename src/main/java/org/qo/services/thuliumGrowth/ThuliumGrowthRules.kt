package org.qo.services.thuliumGrowth

import java.time.Instant
import java.time.ZoneId

data class SeasonWindow(
	val seasonId: String,
	val startEpochMs: Long,
	val endEpochMs: Long,
)

object ThuliumGrowthRules {
	const val SEASON_XP_PER_LEVEL = 250L
	const val MAX_SEASON_LEVEL = 100
	const val MAX_SEASON_XP = SEASON_XP_PER_LEVEL * MAX_SEASON_LEVEL
	private val zone = ZoneId.of("Asia/Shanghai")

	fun seasonForInstant(epochMs: Long): SeasonWindow {
		val date = Instant.ofEpochMilli(epochMs).atZone(zone)
		val slot = (date.monthValue - 1) / 4
		val start = date.toLocalDate().withDayOfMonth(1).withMonth(slot * 4 + 1).atStartOfDay(zone)
		return SeasonWindow(
			"${date.year}-S${slot + 1}",
			start.toInstant().toEpochMilli(),
			start.plusMonths(4).toInstant().toEpochMilli(),
		)
	}
}
