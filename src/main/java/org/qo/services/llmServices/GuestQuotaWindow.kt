package org.qo.services.llmServices

import com.google.gson.JsonNull
import com.google.gson.JsonObject
import org.qo.datas.ReactiveDatabase

/** Effective personal entitlement; never scales paid balances, usage already incurred, or group grants. */
internal fun percentageUnits(units: Long, percent: Int, roundToNearest: Boolean = false): Int {
	if (units == 0L) return 0
	val scaled = (units * percent + if (roundToNearest) 50L else 0L) / 100L
	return scaled.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
}

const val FIVE_HOURS_SECONDS = 5L * 60 * 60
const val GUEST_WINDOW_CODE = "quota_5h_exceeded"
const val GUEST_WINDOW_MESSAGE = "访客 5 小时额度不足。可等待窗口重置，或注册正式 QO 账号解除 5 小时限制：https://qoriginal.vip/register"

data class GuestWindowPolicy(val limit: Int, val fixedNow: Long?)

data class FiveHourQuota(
	/** No limit means that a registered QO account is exempt. */
	val limit: Int? = null,
	val used: Long = 0,
	val startedAt: Long? = null,
) {
	val remaining: Long? get() = limit?.let { (it - used).coerceAtLeast(0) }
	val resetAt: Long? get() = startedAt?.plus(FIVE_HOURS_SECONDS)

	fun toJson(): JsonObject = JsonObject().apply {
		addProperty("exempt", limit == null)
		if (limit != null) {
			addProperty("limit", limit)
			addProperty("used", used)
			addProperty("remaining", remaining)
			resetAt?.let { addProperty("reset_at", it) } ?: add("reset_at", JsonNull.INSTANCE)
		}
	}
}

/**
 * Each debit belongs to the fixed window of its original admission. The primary key lets a
 * lookup cover only one user's recent windows, and the unique reference makes replays safe.
 * All mutations run inside the caller's existing account-locked transaction.
 */
internal class GuestQuotaLedger(private val db: ReactiveDatabase) {
	data class Sample(val view: FiveHourQuota, val now: Long)

	suspend fun sample(uid: Long, policy: GuestWindowPolicy): Sample {
		// Production uses the DB clock after the UID lock, not a timestamp from before waiting for it.
		val now = policy.fixedNow ?: db.one("SELECT UNIX_TIMESTAMP() AS epoch") { (it.get("epoch") as Number).toLong() }!!
		val current = db.one(
			"""SELECT window_start, SUM(units) AS used FROM ai_guest_window_charge
				WHERE user_id=? AND window_start>? GROUP BY window_start ORDER BY window_start DESC LIMIT 1""",
			listOf(uid, now - FIVE_HOURS_SECONDS),
		) { row -> FiveHourQuota(policy.limit, (row.get("used") as Number).toLong(), (row.get("window_start") as Number).toLong()) }
			?: FiveHourQuota(policy.limit)
		return Sample(current, now)
	}

	suspend fun admit(uid: Long, key: String, period: String, sample: Sample, units: Int): FiveHourQuota {
		val current = sample.view
		val start = current.startedAt ?: sample.now
		db.execute("INSERT INTO ai_guest_window_charge (user_id,window_start,request_key,period,units) VALUES (?,?,?,?,?)",
			listOf(uid, start, key, period, units))
		return current.copy(used = current.used + units, startedAt = start)
	}

	/** Untagged work predating rollout, and work admitted as a QO account, has no row. */
	suspend fun setUnits(uid: Long, key: String, units: Int) {
		db.execute("UPDATE ai_guest_window_charge SET units=? WHERE user_id=? AND request_key=?", listOf(units, uid, key))
	}

	suspend fun imageDebit(uid: Long, key: String): Pair<String, Int>? = db.one(
		"SELECT period,units FROM ai_guest_window_charge WHERE user_id=? AND request_key=?",
		listOf(uid, key),
	) { it.get("period", String::class.java)!! to (it.get("units") as Number).toInt() }

	suspend fun usageInWindow(uid: Long, start: Long): Long = db.one(
		"SELECT COALESCE(SUM(units),0) AS used FROM ai_guest_window_charge WHERE user_id=? AND window_start=?",
		listOf(uid, start),
	) { (it.get("used") as Number).toLong() } ?: 0L
}
