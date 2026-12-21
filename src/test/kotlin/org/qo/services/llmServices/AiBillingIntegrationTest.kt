package org.qo.services.llmServices

import com.google.gson.JsonParser
import com.google.gson.JsonObject
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.qo.TestApiApplication
import org.qo.datas.ReactiveDatabase
import org.qo.datas.R2dbcDatabaseConfiguration
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import java.math.BigDecimal
import java.time.Instant
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.test.*

@SpringBootTest(classes=[TestApiApplication::class,ReactiveDatabase::class,R2dbcDatabaseConfiguration::class])
class AiBillingIntegrationTest {
    @Autowired lateinit var db: ReactiveDatabase
    lateinit var store: SqlLLMQuotaStore
    lateinit var service: LLMDailyQuotaService
    private val principal=LLMPrincipal(123456,"Tester",LLMSource.WEB,"test")
    private val now=Instant.now()
    @BeforeEach fun setup() = runBlocking {
        store=SqlLLMQuotaStore(db); store.schema(); service=LLMDailyQuotaService(store,90,30,"Asia/Shanghai",personalWeeklyPercent = 100, guestWindowEnabled = false, configuredPromotionMultiplier = 1)
        for(table in listOf("ai_afdian_pending_order","ai_system_usage","ai_usage","ai_credit_ledger","ai_payment_order","ai_purchase_intent","ai_quota_reservation","ai_weekly_usage","ai_quota_account","ai_free_budget")) db.execute("DELETE FROM $table")
    }
    private fun usage(units: Int)=AiQuotaUsage(10,20,0,5,BigDecimal("0.005")*BigDecimal(units),units)
    @Test fun `reserve and actual settle span weekly and paid pools exactly once`() = runBlocking {
        db.execute("INSERT INTO ai_quota_account VALUES (?,800)",listOf(principal.qqUid))
        db.execute("INSERT INTO ai_weekly_usage VALUES (?,?,78)",listOf(principal.qqUid,service.period(now).toString()))
        val r=service.reserve(principal,"cross",now,30,estimatedCost=BigDecimal("0.15")).reservation!!
        assertEquals(782,service.snapshot(principal.qqUid).view.paidCredits)
        val view=service.settle(r,usage(20))
        assertEquals(90,view.used); assertEquals(792,view.paidCredits)
        assertEquals(view,service.settle(r,usage(20)))
        assertTrue(service.refund(r)); assertEquals(792,store.balance(principal.qqUid))
        assertEquals(1,db.one("SELECT COUNT(*) AS n FROM ai_usage") { (it.get("n") as Number).toInt() })
        val cost=db.one("SELECT actual_cost FROM ai_free_budget") { it.get("actual_cost") as BigDecimal }!!
        assertEquals(0,cost.compareTo(BigDecimal("0.06")))
    }
    @Test fun `old week refunds never increase current week usage and paid credits never reset`() = runBlocking {
        db.execute("INSERT INTO ai_quota_account VALUES (?,800)",listOf(principal.qqUid))
        val sunday=Instant.parse("2026-09-06T15:59:59Z")
        val r=service.reserve(principal,"sunday",sunday,100,estimatedCost=BigDecimal("0.5")).reservation!!
        assertEquals(790,store.balance(principal.qqUid))
        val monday=Instant.parse("2026-09-06T16:00:00Z")
        assertEquals(0,service.snapshot(principal.qqUid,true,monday).view.used)
        service.refund(r); service.refund(r)
        assertEquals(800,store.balance(principal.qqUid))
        assertEquals(monday.epochSecond,r.view.resetAtEpochSeconds)
        assertEquals(0,service.snapshot(principal.qqUid,true,monday).view.used)
    }
    @Test fun `same qq identity upgrade retains weekly usage and duplicate ids across sources are rejected`() = runBlocking {
        val qq=principal.copy(source=LLMSource.QQ,hasAccount=false)
        val r=service.reserve(qq,"shared",now,10,estimatedCost=BigDecimal("0.05")).reservation!!
        service.settle(r,usage(10))
        assertEquals(20,service.snapshot(principal.qqUid,false).view.remaining)
        assertEquals(80,service.snapshot(principal.qqUid,true).view.remaining)
        assertEquals(LLMQuotaStatus.DUPLICATE,service.reserve(principal,"shared").status)
    }
    @Test fun `database admission enforces account-specific concurrency without request-rate cap`() = runBlocking {
        val results=(1..11).map { i -> async { service.reserve(principal,"concurrent-$i") } }.awaitAll()
        assertEquals(10,results.count { it.status==LLMQuotaStatus.ACCEPTED })
        assertEquals(1,results.count { it.status==LLMQuotaStatus.RATE_LIMITED })
        results.mapNotNull { it.reservation }.forEach { service.refund(it) }

        val guest = principal.copy(hasAccount=false)
        val guestResults=(1..6).map { i -> async { service.reserve(guest,"guest-concurrent-$i") } }.awaitAll()
        assertEquals(5,guestResults.count { it.status==LLMQuotaStatus.ACCEPTED })
        assertEquals(1,guestResults.count { it.status==LLMQuotaStatus.RATE_LIMITED })
        guestResults.mapNotNull { it.reservation }.forEach { service.refund(it) }

        repeat(20) { i ->
            val result = service.reserve(principal,"repeated-request-$i")
            assertEquals(LLMQuotaStatus.ACCEPTED,result.status)
            result.reservation?.let { service.refund(it) }
        }
    }
    @Test fun `monthly costs do not force thinking calls into paid credits`() = runBlocking {
        val month=now.atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate().withDayOfMonth(1).toString()
        db.execute("INSERT INTO ai_free_budget VALUES (?,90,0)",listOf(month))
        db.execute("INSERT INTO ai_quota_account VALUES (?,800)",listOf(principal.qqUid))
        val r=service.reserve(principal,"paid",mode="thinking",estimatedCost=BigDecimal("0.005")).reservation!!
        val view=service.settle(r,usage(1)); assertEquals(1,view.used); assertEquals(800,view.paidCredits)
        assertEquals(0,db.one("SELECT actual_cost FROM ai_free_budget") { it.get("actual_cost") as BigDecimal }!!.compareTo(BigDecimal("90.005")))
    }

    @Test fun `monthly costs above the former cap do not reject QQ calls or their settlement`() = runBlocking {
        val qq = principal.copy(source=LLMSource.QQ)
        val month = now.atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate().withDayOfMonth(1).toString()
        db.execute("INSERT INTO ai_free_budget VALUES (?,100,0)", listOf(month))

        val thinking = service.reserve(qq, "qq:200:1", now, mode="thinking")
        assertEquals(LLMQuotaStatus.ACCEPTED, thinking.status)
        assertEquals(89, thinking.view.remaining)
        assertEquals(0, thinking.view.paidCredits)
        val settled = service.settle(assertNotNull(thinking.reservation), usage(1))
        assertEquals(89, settled.remaining)

        val fast = service.reserve(qq, "qq:100:1", now, mode="fast")
        assertEquals(LLMQuotaStatus.ACCEPTED, fast.status)
        assertEquals(88, fast.view.remaining)
        service.refund(assertNotNull(fast.reservation))
    }

    @Test fun `QQ requests from different groups share admission despite different context sizes`() = runBlocking {
        val qq = principal.copy(source=LLMSource.QQ)
        db.execute("INSERT INTO ai_weekly_usage VALUES (?,?,89)", listOf(qq.qqUid, service.period(now).toString()))
        val services = Mockito.mock(LLMServices::class.java)
        Mockito.`when`(services.dailyQuotaService).thenReturn(service)
        val provider = Mockito.mock(LLMProvider::class.java)
        Mockito.`when`(provider.name).thenReturn("test")
        val pricing = LLMModelPricing(BigDecimal.ONE, BigDecimal("4"), BigDecimal.ZERO)
        for ((group, content) in listOf(100 to "hello", 200 to "群历史".repeat(10000))) {
            val body = JsonObject().apply {
                addProperty("max_tokens", 2048)
                add("messages", JsonParser.parseString("[]"))
                addProperty("context", content)
            }.toString()
            val request = LLMServices.NormalizedRequest("fast", "chat-model", body,
                JsonObject(), "hello", false, LLMReasoningEffort.NONE, pricing=pricing)
            val decision = services.reserveQuota(qq, "qq:$group:2", request, provider)
            assertEquals(LLMQuotaStatus.ACCEPTED, decision.status)
            val reservation = assertNotNull(decision.reservation)
            assertEquals(1, reservation.reservedUnits)
            service.refund(reservation)
        }
        val finalUnit = assertNotNull(service.reserve(qq, "consume-last-unit").reservation)
        service.settle(finalUnit, usage(1))
        assertEquals(LLMQuotaStatus.EXCEEDED, service.reserve(qq, "qq:100:3").status)
        assertEquals(LLMQuotaStatus.EXCEEDED, service.reserve(qq, "qq:200:3").status)
    }

    @Test fun `web chat with one credit admits a long request and settles actual cost`() = runBlocking {
        db.execute("INSERT INTO ai_weekly_usage VALUES (?,?,90)", listOf(principal.qqUid, service.period(now).toString()))
        db.execute("INSERT INTO ai_quota_account VALUES (?,1)", listOf(principal.qqUid))
        val services = Mockito.mock(LLMServices::class.java)
        Mockito.`when`(services.dailyQuotaService).thenReturn(service)
        val provider = Mockito.mock(LLMProvider::class.java)
        Mockito.`when`(provider.name).thenReturn("test")
        val pricing = LLMModelPricing(BigDecimal.ONE, BigDecimal("4"), BigDecimal.ZERO)
        val body = JsonObject().apply {
            addProperty("max_tokens", 4096)
            addProperty("context", "large context ".repeat(5000))
        }.toString()
        val request = LLMServices.NormalizedRequest("fast", "chat-model", body,
            JsonObject(), "hello", false, LLMReasoningEffort.NONE, pricing=pricing)
        val decision = services.reserveQuota(principal, "web-last-credit", request, provider)
        assertEquals(LLMQuotaStatus.ACCEPTED, decision.status)
        assertEquals(1, assertNotNull(decision.reservation).reservedUnits)
        assertEquals(0, decision.view.paidCredits)
        val settled = service.settle(assertNotNull(decision.reservation), usage(3))
        assertEquals(92, settled.used)
        assertEquals(-2, settled.remaining)
        assertEquals(0, settled.paidCredits)
        assertEquals(LLMQuotaStatus.EXCEEDED, service.reserve(principal, "web-after-exhaustion").status)
    }

    @Test fun `summary cost reservations continue beyond the former monthly cap`() = runBlocking {
        val month = now.atZone(java.time.ZoneId.of("Asia/Shanghai")).toLocalDate().withDayOfMonth(1).toString()
        db.execute("INSERT INTO ai_free_budget VALUES (?,100,0)", listOf(month))
        val summary = LLMSummaryConfig("test", "https://example.com/chat", "test", "summary", 4096,
            LLMProtocol.CHAT_COMPLETIONS, "disabled")
        val id = assertNotNull(service.reserveSubsidy("group-summary", summary, BigDecimal("0.01")))
        service.settleSubsidy(id, BigDecimal("0.02"))
        val cost = db.one("SELECT actual_cost FROM ai_free_budget WHERE period=?", listOf(month)) { it.get("actual_cost") as BigDecimal }!!
        assertEquals(0, cost.compareTo(BigDecimal("100.02")))
    }
    @Test fun `verified payment is atomic and replay cannot grant credits twice`() = runBlocking {
        val config = AfdianConfig(packs = listOf(
            CreditPack(5,350,"sku5","https://ifdian.net/order"),
            CreditPack(10,800,"sku10","https://ifdian.net/order"),
            CreditPack(20,1800,"sku20","https://ifdian.net/order"),
        ))
        val payments=AfdianCreditsService(db,store,object:AfdianOrderQuery { override suspend fun query(orderNo:String)=error("not called") },config)
        val intent=payments.intent(principal.qqUid,10)
        val id=intent.get("purchase_intent").asString
        val order=JsonParser.parseString("""{"status":2,"product_type":1,"out_trade_no":"order-123","custom_order_id":"$id","total_amount":"10.00","sku_detail":[{"sku_id":"sku10","count":1}]}""").asJsonObject
        (1..5).map { async { payments.applyVerified(order) } }.awaitAll()
        assertEquals(800,store.balance(principal.qqUid))
        assertEquals(1,db.one("SELECT COUNT(*) AS n FROM ai_payment_order") { (it.get("n") as Number).toInt() })
        order.addProperty("total_amount","9.00")
        assertFailsWith<IllegalArgumentException> { payments.applyVerified(order) }
        assertEquals(800,store.balance(principal.qqUid))
    }

    @Test fun `missing official orders survive service restart and later grant credits exactly once`() = runBlocking {
        var available = false
        lateinit var order: com.google.gson.JsonObject
        val query = object : AfdianOrderQuery {
            override suspend fun query(orderNo: String): com.google.gson.JsonObject {
                if (!available) throw AfdianOrderNotFoundException()
                return order
            }
        }
        val config = AfdianConfig(packs = listOf(CreditPack(10,800,"sku10","https://ifdian.net/order")))
        val payments = AfdianCreditsService(db,store,query,config)
        val id = payments.intent(principal.qqUid,10).get("purchase_intent").asString
        order = JsonParser.parseString("""{"status":2,"product_type":1,"out_trade_no":"delayed-order","custom_order_id":"$id","total_amount":"10.00","sku_detail":[{"sku_id":"sku10","count":1}]}""").asJsonObject
        repeat(5) { payments.processVerifiedNotification("delayed-order") }
        assertEquals(1,db.one("SELECT COUNT(*) AS n FROM ai_afdian_pending_order") { (it.get("n") as Number).toInt() })
        assertEquals(0,store.balance(principal.qqUid))
        assertEquals(0,db.one("SELECT COUNT(*) AS n FROM ai_payment_order") { (it.get("n") as Number).toInt() })
        val restarted = AfdianCreditsService(db,SqlLLMQuotaStore(db),query,config)
        available = true
        assertEquals(1,restarted.retryPendingOrders(Instant.now().epochSecond+31))
        assertEquals(800,store.balance(principal.qqUid))
        assertEquals(0,restarted.retryPendingOrders(Long.MAX_VALUE))
        restarted.processVerifiedNotification("delayed-order")
        assertEquals(800,store.balance(principal.qqUid))
        assertEquals(1,db.one("SELECT COUNT(*) AS n FROM ai_payment_order") { (it.get("n") as Number).toInt() })
        assertEquals(1,db.one("SELECT COUNT(*) AS n FROM ai_credit_ledger WHERE kind='purchase'") { (it.get("n") as Number).toInt() })
    }

    @Test fun `missing official orders retry only when due with capped backoff and no credits`() = runBlocking {
        var queries = 0
        val payments = AfdianCreditsService(db,store,object : AfdianOrderQuery {
            override suspend fun query(orderNo: String): com.google.gson.JsonObject {
                queries++
                throw AfdianOrderNotFoundException()
            }
        },AfdianConfig())
        payments.processVerifiedNotification("missing-order")
        assertEquals(0,payments.retryPendingOrders(0))
        assertEquals(1,queries)
        val due = db.one("SELECT next_attempt_at FROM ai_afdian_pending_order") { (it.get("next_attempt_at") as Number).toLong() }!!
        assertEquals(0,payments.retryPendingOrders(due))
        assertEquals(2,queries)
        assertEquals(due+30,db.one("SELECT next_attempt_at FROM ai_afdian_pending_order") { (it.get("next_attempt_at") as Number).toLong() })
        assertEquals(0,payments.retryPendingOrders(due+29))
        assertEquals(2,queries)
        db.execute("UPDATE ai_afdian_pending_order SET attempts=20,next_attempt_at=0")
        payments.retryPendingOrders(due+30)
        assertEquals(due+3630,db.one("SELECT next_attempt_at FROM ai_afdian_pending_order") { (it.get("next_attempt_at") as Number).toLong() })
        assertEquals(0,db.one("SELECT COUNT(*) AS n FROM ai_credit_ledger") { (it.get("n") as Number).toInt() })
    }

    @Test fun `deferred orders with invalid purchase amount require review without granting credits`() = runBlocking {
        var available = false
        lateinit var order: com.google.gson.JsonObject
        val payments = AfdianCreditsService(db,store,object : AfdianOrderQuery {
            override suspend fun query(orderNo: String): com.google.gson.JsonObject {
                if (!available) throw AfdianOrderNotFoundException()
                return order
            }
        },AfdianConfig(packs=listOf(CreditPack(10,800,"sku10","https://ifdian.net/order"))))
        val id = payments.intent(principal.qqUid,10).get("purchase_intent").asString
        payments.processVerifiedNotification("invalid-order")
        order = JsonParser.parseString("""{"status":2,"product_type":1,"out_trade_no":"invalid-order","custom_order_id":"$id","total_amount":"9.00","sku_detail":[{"sku_id":"sku10","count":1}]}""").asJsonObject
        available = true
        assertEquals(0,payments.retryPendingOrders(Instant.now().epochSecond+31))
        assertEquals("review",db.one("SELECT status FROM ai_afdian_pending_order") { it.get("status",String::class.java) })
        assertEquals(0,payments.retryPendingOrders(Long.MAX_VALUE))
        assertEquals(0,store.balance(principal.qqUid))
        assertEquals(0,db.one("SELECT COUNT(*) AS n FROM ai_payment_order") { (it.get("n") as Number).toInt() })
    }

    @Test fun `connectivity notifications acknowledge receipt without querying or granting credits`() = runBlocking {
        var queried = false
        val payments = AfdianCreditsService(db, store, object : AfdianOrderQuery {
            override suspend fun query(orderNo: String): com.google.gson.JsonObject {
                queried = true
                error("Connectivity notification must not query orders")
            }
        }, AfdianConfig())
        val controller = AfdianWebhookController(payments)
        for (body in listOf("{}", """{"ec":200,"em":"ok"}""", """{"data":{"type":"test"}}""")) {
            assertEquals(200, JsonParser.parseString(controller.webhook(body)).asJsonObject.get("ec").asInt)
        }
        assertFalse(queried)
        assertEquals(0, db.one("SELECT COUNT(*) AS n FROM ai_credit_ledger") { (it.get("n") as Number).toInt() })
        assertEquals(0, db.one("SELECT COUNT(*) AS n FROM ai_payment_order") { (it.get("n") as Number).toInt() })
        assertEquals(0, db.one("SELECT COUNT(*) AS n FROM ai_quota_account") { (it.get("n") as Number).toInt() })
    }

    @Test fun `regular sponsorship test orders are acknowledged without querying or granting credits`() = runBlocking {
        val payments = AfdianCreditsService(db, store, object : AfdianOrderQuery {
            override suspend fun query(orderNo: String): com.google.gson.JsonObject = error("Sponsorship test must not query orders")
        }, AfdianConfig())
        val body = """{"ec":200,"em":"ok","data":{"type":"order","order":{
            "out_trade_no":"202106232138371083454010626","user_id":"adf397fe8374811eaacee52540025c377",
            "plan_id":"a45353328af911eb973052540025c377","month":1,"total_amount":"5.00","show_amount":"5.00",
            "status":2,"remark":"","redeem_id":"","product_type":0,"discount":"0.00","sku_detail":[],
            "address_person":"","address_phone":"","address_address":""}}}"""
        assertEquals(200, JsonParser.parseString(AfdianWebhookController(payments).webhook(body)).asJsonObject.get("ec").asInt)
        assertEquals(0, db.one("SELECT COUNT(*) AS n FROM ai_credit_ledger") { (it.get("n") as Number).toInt() })
        assertEquals(0, db.one("SELECT COUNT(*) AS n FROM ai_payment_order") { (it.get("n") as Number).toInt() })
        assertEquals(0, db.one("SELECT COUNT(*) AS n FROM ai_quota_account") { (it.get("n") as Number).toInt() })
    }

    @Test fun `an order cannot masquerade as a connectivity notification to bypass verification`() = runBlocking {
        var queried = false
        val payments = AfdianCreditsService(db, store, object : AfdianOrderQuery {
            override suspend fun query(orderNo: String): com.google.gson.JsonObject {
                queried = true
                error("Invalid signatures must not query orders")
            }
        }, AfdianConfig())
        val controller = AfdianWebhookController(payments)
        for (body in listOf("""{"data":{"type":"order","order":{"out_trade_no":"fake"}}}""",
            """{"data":{"type":"order","order":{"out_trade_no":"fake","product_type":1}}}""",
            """{"data":{"type":"test","order":{}}}""", """{"data":{"order":"invalid"}}""", "[]", "null", "not-json")) {
            val error = assertFailsWith<org.springframework.web.server.ResponseStatusException> { controller.webhook(body) }
            assertEquals(400, error.statusCode.value())
        }
        assertFalse(queried)
        assertEquals(0, db.one("SELECT COUNT(*) AS n FROM ai_credit_ledger") { (it.get("n") as Number).toInt() })
    }
    @Test fun `cost counts cache and reasoning output once and unit conversion rounds up`() {
        val price=LLMModelPricing(BigDecimal("1"),BigDecimal("2"),BigDecimal("0.1"))
        assertEquals(BigDecimal("0.00031"),price.cost(100,150,100))
        for((cost,units) in listOf("0.004" to 1,"0.009" to 2,"0.025" to 5,"0.10" to 20)) assertEquals(units,LLMDailyQuotaService.units(BigDecimal(cost)))
    }

    @Test fun `failed calls refund both pools but record real cost precisely once`() = runBlocking {
        db.execute("INSERT INTO ai_quota_account VALUES (?,800)", listOf(principal.qqUid))
        db.execute("INSERT INTO ai_weekly_usage VALUES (?,?,89)", listOf(principal.qqUid, service.period(now).toString()))
        val r = service.reserve(principal, "failed", now, 3, estimatedCost=BigDecimal("0.015")).reservation!!
        val failed = AiQuotaUsage(10, 20, 0, null, BigDecimal("0.004"), 0)
        service.refundUsage(r, failed)
        service.refundUsage(r, failed)
        assertEquals(89, service.snapshot(principal.qqUid).view.used)
        assertEquals(800, store.balance(principal.qqUid))
        val cost = db.one("SELECT actual_cost FROM ai_free_budget") { it.get("actual_cost") as BigDecimal }!!
        assertEquals(0, cost.compareTo(BigDecimal("0.001333333333")))
        assertEquals(0, db.one("SELECT charged_units FROM ai_usage") { (it.get("charged_units") as Number).toInt() })
    }

    @Test fun `known pending usage reconciles into negative weekly quota without credits and cannot charge twice`() = runBlocking {
        val r = service.reserve(principal, "pending", now, 5, estimatedCost=BigDecimal("0.025")).reservation!!
        service.retain(r, usage(100))
        service.refund(r)
        assertEquals(5, service.snapshot(principal.qqUid).view.used)
        assertEquals(1, store.reconcileKnownUsage(principal.qqUid))
        assertEquals(0, store.reconcileKnownUsage(principal.qqUid))
        assertEquals(100, service.snapshot(principal.qqUid).view.used)
        assertEquals(-10, service.snapshot(principal.qqUid).view.remaining)
        assertEquals(0, store.balance(principal.qqUid))
    }

    @Test fun `an admitted QQ turn overdraws weekly quota once and blocks both groups until reset`() = runBlocking {
        val qq = principal.copy(source=LLMSource.QQ)
        db.execute("INSERT INTO ai_weekly_usage VALUES (?,?,89)", listOf(qq.qqUid, service.period(now).toString()))
        db.execute("INSERT INTO ai_quota_account VALUES (?,2)", listOf(qq.qqUid))
        val reservation = assertNotNull(service.reserve(qq, "qq:100:overdraw", now).reservation)
        val settled = service.settle(reservation, usage(5))
        assertEquals(92, settled.used)
        assertEquals(-2, settled.remaining)
        assertEquals(0, settled.paidCredits)
        assertEquals(5, settled.chargedUnits)
        assertEquals(settled, service.settle(reservation, usage(5)))
        service.refund(reservation)
        assertEquals(-2, service.snapshot(qq.qqUid, now).view.remaining)
        assertEquals(LLMQuotaStatus.EXCEEDED, service.reserve(qq, "qq:100:next", now).status)
        assertEquals(LLMQuotaStatus.EXCEEDED, service.reserve(qq, "qq:200:next", now).status)
        assertEquals(90, service.snapshot(qq.qqUid, java.time.Instant.ofEpochSecond(settled.resetAtEpochSeconds)).view.remaining)
        assertEquals(1, db.one("SELECT COUNT(*) AS n FROM ai_usage") { (it.get("n") as Number).toInt() })
    }
    @Test fun `api signing matches official example and webhook RSA rejects tampering`() {
        assertEquals("a4acc28b81598b7e5d84ebdc3e91710c",AfdianSignature.api("123","{\"a\":333}",1624339905,"abc"))
        val pair=KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val order=JsonParser.parseString("""{"out_trade_no":"order","user_id":"buyer","plan_id":"plan","total_amount":"5.00"}""").asJsonObject
        val signature=Signature.getInstance("SHA256withRSA").apply { initSign(pair.private); update("orderbuyerplan5.00".toByteArray()) }.sign()
        val pem="-----BEGIN PUBLIC KEY-----\n"+Base64.getEncoder().encodeToString(pair.public.encoded)+"\n-----END PUBLIC KEY-----"
        assertTrue(AfdianSignature.verify(order,Base64.getEncoder().encodeToString(signature),pem))
        order.addProperty("total_amount","20.00")
        assertFalse(AfdianSignature.verify(order,Base64.getEncoder().encodeToString(signature),pem))
        // Check the supplied production key can be parsed, too.
        val encoded=AfdianSignature.PUBLIC_KEY.substringAfter("-----BEGIN PUBLIC KEY-----").substringBefore("-----END PUBLIC KEY-----").replace(Regex("\\s"),"")
        java.security.KeyFactory.getInstance("RSA").generatePublic(java.security.spec.X509EncodedKeySpec(Base64.getDecoder().decode(encoded)))
    }

    @Test fun `deductCredits consumes credits transactionally and records in ledger with refund on rollback`() = runBlocking {
        val uid = 778899L
        db.execute("INSERT INTO ai_quota_account (user_id, paid_credits) VALUES (?, 30)", listOf(uid))

        // Deduction of 25 credits succeeds
        val res1 = store.deductCredits(uid, 25, "img:test:1", "image")
        assertTrue(res1.success)
        assertEquals(5, res1.remainingCredits)
        assertEquals(5, store.balance(uid))

        val ledgerRow = db.one("SELECT * FROM ai_credit_ledger WHERE user_id=? AND reference_id='img:test:1'", listOf(uid)) {
            Triple((it.get("delta") as Number).toInt(), it.get("kind", String::class.java)!!, it.get("reference_id", String::class.java)!!)
        }!!
        assertEquals(-25, ledgerRow.first)
        assertEquals("image", ledgerRow.second)

        // Attempting to deduct 25 more credits fails due to insufficient balance (5 < 25)
        val res2 = store.deductCredits(uid, 25, "img:test:2", "image")
        assertFalse(res2.success)
        assertEquals(5, res2.remainingCredits)
        assertEquals(5, store.balance(uid))

        // Refund the initial 25 credits
        val refunded = store.refundCredits(uid, 25, "img:test:1", "refund")
        assertTrue(refunded)
        assertEquals(30, store.balance(uid))

        val refundLedgerRow = db.one("SELECT * FROM ai_credit_ledger WHERE user_id=? AND kind='refund'", listOf(uid)) {
            (it.get("delta") as Number).toInt()
        }!!
        assertEquals(25, refundLedgerRow)
    }

    @Test fun `deductQuota prioritizes weekly units and falls back to paid credits with split refund`() = runBlocking {
        val uid = 889900L
        val period = service.period(now).toString()
        val limit = 90
        db.execute("INSERT INTO ai_weekly_usage (user_id, period, used) VALUES (?, ?, 80)", listOf(uid, period))
        db.execute("INSERT INTO ai_quota_account (user_id, paid_credits) VALUES (?, 20)", listOf(uid))

        // Deduct 25: 10 from weekly units, 15 from paid credits
        val res = store.deductQuota(uid, period, limit, 25, "img:test:split", "image")
        assertTrue(res.success)
        assertEquals(10, res.weeklyDeducted)
        assertEquals(15, res.paidDeducted)
        assertEquals(5, res.remainingCredits)

        val used = db.one("SELECT used FROM ai_weekly_usage WHERE user_id=? AND period=?", listOf(uid, period)) {
            (it.get("used") as Number).toInt()
        }!!
        assertEquals(90, used)
        assertEquals(5, store.balance(uid))

        val ledgerRow = db.one("SELECT delta FROM ai_credit_ledger WHERE user_id=? AND reference_id='img:test:split'", listOf(uid)) {
            (it.get("delta") as Number).toInt()
        }!!
        assertEquals(-15, ledgerRow)

        // Another deduction of 25: 0 weekly units left, only 5 paid credits left -> fails
        val failRes = store.deductQuota(uid, period, limit, 25, "img:test:fail", "image")
        assertFalse(failRes.success)
        assertEquals(0, failRes.weeklyDeducted)
        assertEquals(0, failRes.paidDeducted)
        assertEquals(5, failRes.remainingCredits)

        // Refund the split deduction
        val refunded = store.refundQuota(uid, period, res.weeklyDeducted, res.paidDeducted, "img:test:split", "refund")
        assertTrue(refunded)

        val restoredUsed = db.one("SELECT used FROM ai_weekly_usage WHERE user_id=? AND period=?", listOf(uid, period)) {
            (it.get("used") as Number).toInt()
        }!!
        assertEquals(80, restoredUsed)
        assertEquals(20, store.balance(uid))

        val refundLedgerRow = db.one("SELECT delta FROM ai_credit_ledger WHERE user_id=? AND kind='refund'", listOf(uid)) {
            (it.get("delta") as Number).toInt()
        }!!
        assertEquals(15, refundLedgerRow)
    }
}
