package org.qo.services.llmServices

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.qo.TestApiApplication
import org.qo.datas.R2dbcDatabaseConfiguration
import org.qo.datas.ReactiveDatabase
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.math.BigDecimal
import java.time.Instant
import kotlin.test.*

@SpringBootTest(classes = [TestApiApplication::class, ReactiveDatabase::class, R2dbcDatabaseConfiguration::class])
class GuestQuotaWindowIntegrationTest {
	@Autowired lateinit var db: ReactiveDatabase
	private val t = Instant.parse("2026-12-20T15:59:50Z") // ten seconds before Monday, Asia/Shanghai
	private fun policy(store: SqlLLMQuotaStore, enabled: Boolean = true) =
		LLMDailyQuotaService(store, 240, 160, configuredPromotionMultiplier = 1, configuredPilotQuotaGroups = "*", guestWindowEnabled = enabled)
	private fun guest(uid: Long) = LLMPrincipal(uid, "guest", LLMSource.QQ, uid.toString(), hasAccount = false)
	private fun cost(units: Int) = AiQuotaUsage(8, 4, 0, null, BigDecimal("0.005") * units.toBigDecimal(), units)
	private suspend fun count(uid: Long): Int = db.one("SELECT COUNT(*) AS n FROM ai_guest_window_charge WHERE user_id=?", listOf(uid)) { (it.get("n") as Number).toInt() }!!

	@Test fun `Spring enables the guest limit by default and accepts an explicit opt out`() {
		val runner = ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(PropertyPlaceholderAutoConfiguration::class.java))
			.withUserConfiguration(LLMDailyQuotaService::class.java)
			.withBean(LLMQuotaStore::class.java, { SqlLLMQuotaStore(db) })
			.withPropertyValues("qapi.llm.promotion.multiplier=1")
		runner.run { context ->
			val service = context.getBean(LLMDailyQuotaService::class.java)
			runBlocking {
				val visitor = guest(510005)
				assertEquals(FiveHourQuota(26), service.snapshot(visitor.qqUid, false, t).view.fiveHour)
				assertTrue(service.deductQuota(visitor.qqUid, 26, "img:default", false, t).success)
				assertEquals(LLMQuotaStatus.FIVE_HOUR_EXCEEDED, service.reserve(visitor, "default-block", t).status)
				assertNotNull(service.reserve(visitor.copy(hasAccount = true), "registered", t).reservation)
			}
		}
		runner.withPropertyValues("qapi.llm.guest-five-hour.enabled=false").run { context ->
			val service = context.getBean(LLMDailyQuotaService::class.java)
			runBlocking {
				val visitor = guest(510006)
				assertNull(service.snapshot(visitor.qqUid, false, t).view.fiveHour)
				assertTrue(service.deductQuota(visitor.qqUid, 27, "img:opt-out", false, t).success)
			}
		}
	}

	@Test fun `effective grants and eligibility come from user and not the payment pool or entry point`() = runBlocking {
		val store = SqlLLMQuotaStore(db)
		val service = policy(store)
		val guest = guest(510001)
		val pre = service.snapshot(guest.qqUid, false, t).view
		assertEquals(128, pre.limit)
		assertEquals(FiveHourQuota(26), pre.fiveHour)
		assertTrue(pre.toQuotaJson().getAsJsonObject("quota_5h").get("reset_at").isJsonNull)
		assertEquals(0, count(guest.qqUid))
		db.execute("INSERT INTO ai_quota_account VALUES (?,300)", listOf(guest.qqUid))
		val group = 510001L
		val r = service.reserve(guest, "group", t, groupId = group).reservation!!
		val image = service.deductQuota(guest.qqUid, 25, "img:fresh", false, t, group)
		assertTrue(image.success)
		assertEquals(25, image.groupDeducted)
		val denied = service.reserve(guest.copy(source = LLMSource.WEB), "denied", t.plusSeconds(1))
		assertEquals(LLMQuotaStatus.FIVE_HOUR_EXCEEDED, denied.status)
		assertEquals(26L, denied.view.fiveHour!!.used)
		assertEquals(t.epochSecond + FIVE_HOURS_SECONDS, denied.view.fiveHour!!.resetAt)
		assertEquals(300, denied.view.paidCredits)
		assertEquals(2, count(guest.qqUid))
		assertEquals(LLMQuotaStatus.DUPLICATE, service.reserve(guest, "group", t).status)
		val member = guest.copy(source = LLMSource.MINECRAFT, hasAccount = true)
		val memberRes = service.reserve(member, "linked", t.plusSeconds(2)).reservation!!
		assertEquals(192, memberRes.view.limit)
		assertEquals("""{"exempt":true}""", memberRes.view.toQuotaJson().getAsJsonObject("quota_5h").toString())
		service.settle(memberRes, cost(1))
		assertEquals(2, count(guest.qqUid))
		// Admission isn't a hard cap on provider cost. This still belongs to the original guest, not the newly linked account.
		val settled = service.settle(r, cost(4))
		assertEquals(29L, settled.fiveHour!!.used)
		assertEquals(0L, settled.fiveHour!!.remaining)
		assertEquals(300, store.balance(guest.qqUid))
	}

	@Test fun `window survives Mondays original receipts settle and refund once across rotation and flag changes`() = runBlocking {
		val store = SqlLLMQuotaStore(db)
		val service = policy(store)
		val guest = guest(510002)
		val group = 510002L
		val before = service.reserve(guest, "known", t, groupId = group).reservation!!
		val abandoned = service.reserve(guest, "orphan", t).reservation!!
		val refund = service.reserve(guest, "rollback", t).reservation!!
		val image = service.deductQuota(guest.qqUid, 8, "img:before", false, t)
		assertTrue(image.success)
		service.retain(before, cost(5))
		service.retain(abandoned, null)
		val monday = t.plusSeconds(20)
		assertEquals(0, service.snapshot(guest.qqUid, false, monday).view.used)
		assertEquals(11, service.snapshot(guest.qqUid, false, monday).view.fiveHour!!.used)
		val boundary = t.plusSeconds(FIVE_HOURS_SECONDS)
		assertNull(service.snapshot(guest.qqUid, false, boundary).view.fiveHour!!.startedAt)
		val fresh = service.reserve(guest, "next", boundary).reservation!!
		assertEquals(boundary.epochSecond, fresh.view.fiveHour!!.startedAt)
		val restarted = SqlLLMQuotaStore(db)
		val disabled = policy(restarted, false)
		assertNull(disabled.snapshot(guest.qqUid, false, boundary).view.fiveHour)
		repeat(2) { assertTrue(disabled.refundQuota(guest.qqUid, image.weeklyDeducted, image.paidDeducted, "img:before", boundary)) }
		repeat(2) { assertTrue(disabled.refund(refund)) }
		assertEquals(1, restarted.reconcileKnownUsage(guest.qqUid))
		assertEquals(0, restarted.reconcileKnownUsage(guest.qqUid))
		assertEquals(1, restarted.cancelZombiePending(guest.qqUid, Instant.now().epochSecond + 1900))
		assertEquals(0, restarted.cancelZombiePending(guest.qqUid, Instant.now().epochSecond + 1900))
		assertEquals(5, restarted.groupUsed(group, service.period(t).toString()))
		assertEquals(0, restarted.used(before.quotaKey))
		assertEquals(1, restarted.used(fresh.quotaKey))
		assertEquals(5, GuestQuotaLedger(db).usageInWindow(guest.qqUid, t.epochSecond))
		assertEquals(1, service.snapshot(guest.qqUid, false, boundary).view.fiveHour!!.used)
	}

	@Test fun `concurrent web and qq visitors cannot both spend the final five hour unit`() = runBlocking {
		val store = SqlLLMQuotaStore(db)
		val service = policy(store)
		val guest = guest(510003)
		// No explicit clock: use the real SQL clock after taking the account lock.
		val first = service.reserve(guest, "fill").reservation!!
		service.settle(first, cost(25))
		val requests = (0 until 8).map { n -> async {
			service.reserve(guest.copy(source = if (n % 2 == 0) LLMSource.QQ else LLMSource.WEB), "race:$n")
		} }.awaitAll()
		assertEquals(1, requests.count { it.status == LLMQuotaStatus.ACCEPTED })
		assertEquals(7, requests.count { it.status == LLMQuotaStatus.FIVE_HOUR_EXCEEDED })
		assertEquals(26, service.snapshot(guest.qqUid, false).view.fiveHour!!.used)
	}

	@Test fun `guest paying solely with paid credits is still paced and denied image leaves no debit`() = runBlocking {
		val store = SqlLLMQuotaStore(db)
		val service = policy(store)
		val guest = guest(510004)
		store.schema()
		val period = service.period(t).toString()
		db.execute("INSERT INTO ai_weekly_usage VALUES (?,?,128)", listOf(guest.qqUid,period))
		db.execute("INSERT INTO ai_quota_account VALUES (?,60)",listOf(guest.qqUid))
		val r = service.reserve(guest, "paid", t).reservation!!
		service.settle(r, cost(26))
		val denied = service.deductQuota(guest.qqUid, 25, "img:denied", false, t)
		assertFalse(denied.success)
		assertEquals(GUEST_WINDOW_CODE, denied.errorCode)
		assertContains(denied.error!!, "https://qoriginal.vip/register")
		assertEquals(34, store.balance(guest.qqUid))
		assertEquals(1, count(guest.qqUid))
	}

	@Test fun `percentages at zero tiny and maximal configuration preserve bounds`() {
		val store = SqlLLMQuotaStore(db)
		val zero = LLMDailyQuotaService(store, 0, 0)
		assertEquals(0, zero.effectiveLimit(false, t))
		assertEquals(0, zero.effectiveLimit(true, t))
		assertEquals(1, percentageUnits(1, 20, true))
		assertEquals(26, percentageUnits(128, 20, true))
		val high = LLMDailyQuotaService(store, Int.MAX_VALUE, Int.MAX_VALUE, configuredPromotionMultiplier = Int.MAX_VALUE)
		assertEquals(1_717_986_917, high.effectiveLimit(true, Instant.EPOCH))
	}
}
