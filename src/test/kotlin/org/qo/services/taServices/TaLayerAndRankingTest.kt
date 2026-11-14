package org.qo.services.taServices

import com.google.gson.Gson
import com.google.gson.JsonParser
import io.r2dbc.spi.ConnectionFactories
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito
import org.qo.datas.AuthLevel
import org.qo.datas.Mapping
import org.qo.datas.Node
import org.qo.datas.Nodes
import org.qo.datas.ReactiveDatabase
import org.qo.datas.Role
import org.qo.db.repository.LoginSecurityDbRepository
import org.qo.db.repository.RankingDbRepository
import org.qo.db.repository.UserDbRepository
import org.qo.orm.UserORM
import org.qo.redis.Configuration
import org.qo.services.authCentral.AuthCentralService
import org.qo.services.authCentral.ServiceRegistry
import org.qo.services.authCentral.ServiceValidateResult
import org.qo.services.authCentral.SsoTicketStore
import org.qo.services.authCentral.TicketGrantResult
import org.qo.services.gameStatusService.Status
import org.qo.services.loginService.AffiliatedAccountServices
import org.qo.services.loginService.KotshiPrivacyService
import org.qo.services.loginService.Login
import org.qo.services.loginService.RecentLoginService
import org.qo.services.loginService.RecentLoginStore
import org.qo.services.playerStatistics.PlayerStatisticsService
import org.qo.services.rankingServices.RankingKind
import org.qo.services.rankingServices.RankingScope
import org.qo.services.rankingServices.RankingService
import org.qo.utils.UserProcess
import org.qo.utils.UserProcessReactiveStore
import org.springframework.http.HttpStatus
import org.springframework.r2dbc.connection.R2dbcTransactionManager
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.transaction.reactive.TransactionalOperator
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

class TaLayerAndRankingTest {
	private class InMemoryRecentLoginStore : RecentLoginStore {
		private val store = ConcurrentHashMap<String, String>()
		override fun put(key: String, value: String, expiresSeconds: Long): Boolean {
			store[key] = value
			return true
		}

		override fun get(key: String): String? = store[key]
	}

	private suspend fun createDatabase(): ReactiveDatabase {
		val factory = ConnectionFactories.get(
			"r2dbc:h2:mem:///ta_layer_${UUID.randomUUID()};MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
		)
		val database = ReactiveDatabase(
			DatabaseClient.create(factory),
			TransactionalOperator.create(R2dbcTransactionManager(factory)),
		)
		database.execute(
			"""
			CREATE TABLE users (
				uid BIGINT PRIMARY KEY,
				username VARCHAR(64) NOT NULL,
				password VARCHAR(255) NOT NULL,
				frozen BOOLEAN DEFAULT FALSE,
				remain INT DEFAULT 3,
				economy INT DEFAULT 0,
				signed BOOLEAN DEFAULT FALSE,
				playtime INT DEFAULT 0,
				temp BOOLEAN DEFAULT FALSE,
				invite INT DEFAULT 0,
				profile_id VARCHAR(64),
				exp_level INT DEFAULT 0,
				score INT DEFAULT 0,
				damage BIGINT DEFAULT 0,
				last_login BIGINT DEFAULT 0,
				place BIGINT DEFAULT 0,
				destroy BIGINT DEFAULT 0,
				kotshi_query_enabled BOOLEAN DEFAULT TRUE,
				qbot_active_response_enabled BOOLEAN DEFAULT TRUE
			)
			""".trimIndent(),
		)
		database.execute(
			"""
			CREATE TABLE affiliated_account (
				name VARCHAR(64) PRIMARY KEY,
				host VARCHAR(64) NOT NULL,
				password VARCHAR(255) NOT NULL
			)
			""".trimIndent(),
		)
		database.execute(
			"""
			CREATE TABLE login_security (
				username VARCHAR(64) PRIMARY KEY,
				ip VARCHAR(128) NOT NULL,
				time BIGINT NOT NULL
			)
			""".trimIndent(),
		)
		return database
	}

	private fun createNodes(): Nodes = Nodes().apply {
		nodesData = listOf(
			Node("survival", 0, Role.SERVER, "survival-secret"),
			Node("creative", 4, Role.SERVER, "creative-secret"),
			Node("thulium", 5, Role.TA, "thulium-secret"),
		)
	}

	@Test
	fun `Nodes separates STANDARD and TA tiers and Status writes to slot 5`() = runTest {
		val nodes = createNodes()
		assertEquals(0, nodes.getServerFromToken("survival-secret"))
		assertEquals(-1, nodes.getServerFromToken("thulium-secret"))
		assertEquals(5, nodes.getServerFromToken("thulium-secret", AuthLevel.TA))
		assertEquals(5, nodes.getTaServerId("thulium-secret"))
		assertNull(nodes.getTaServerId("survival-secret"))
		assertTrue(nodes.isTaNodeToken("thulium-secret"))
		assertFalse(nodes.isTaNodeToken("survival-secret"))
		assertEquals(5, nodes.getServerIdByName("Thulium"))

		val mockUserOrm = Mockito.mock(UserORM::class.java)
		Mockito.`when`(mockUserOrm.countAsync()).thenReturn(42L)
		val status = Status(
			userORM = mockUserOrm,
			nodes = nodes,
			heartbeatIntervalMs = 60_000L,
			scope = CoroutineScope(Dispatchers.Default + SupervisorJob()),
		)
		val payload = """{"onlinecount":3,"totalcount":20,"players":["ta_player"],"mspt_3s":12.5,"tick_time":11.8,"game_time":2400}"""
		assertTrue(status.upload(payload, "thulium-secret"))
		assertFalse(status.upload(payload, "wrong-secret"))

		val stored = status.downloadAsync(5)
		assertEquals(3, stored.get("onlinecount").asInt)
		assertEquals(42L, stored.get("totalcount").asLong)
		assertEquals("ta_player", stored.getAsJsonArray("players").get(0).asString)
	}

	@Test
	fun `TA register login playtime ranking separation and 3h QQ upgrade work end-to-end`() = runTest {
		val previousRedisState = Configuration.EnableRedis
		Configuration.EnableRedis = false
		try {
		val db = createDatabase()
		val userRepo = UserDbRepository(db)
		val rankingRepo = RankingDbRepository(db)
		val rankingService = RankingService(rankingRepo)
		val store = UserProcessReactiveStore(userRepo, LoginSecurityDbRepository(db), rankingRepo)
		val nodes = createNodes()

		val login = Mockito.mock(Login::class.java)
		val tokenUsers = ConcurrentHashMap<String, String>()
		var seq = 0
		Mockito.`when`(login.generateToken(anyInt())).thenAnswer {
			"tok-${++seq}-${UUID.randomUUID()}"
		}
		Mockito.`when`(login.validate(anyString())).thenAnswer { inv ->
			val tok = inv.getArgument<String>(0)
			val user = tokenUsers[tok]
			if (user != null) Pair(user, 0) else Pair(null, 1)
		}

		val affiliatedServices = Mockito.mock(AffiliatedAccountServices::class.java)
		Mockito.`when`(affiliatedServices.validateAffiliatedAccountAsync("sub_player"))
			.thenReturn(Pair(true, AffiliatedAccountServices.AffiliatedAccount("sub_player", "formal_host", "hash")))
		Mockito.`when`(affiliatedServices.validateAffiliatedAccountAsync(org.mockito.ArgumentMatchers.argThat { it != "sub_player" } ?: ""))
			.thenReturn(Pair(false, null))
		Mockito.`when`(affiliatedServices.validateAffiliatedAccountReactive("new_ta_player"))
			.thenReturn(reactor.core.publisher.Mono.just(Pair(false, null)))

		val statsService = Mockito.mock(PlayerStatisticsService::class.java)
		Mockito.`when`(statsService.getPlayerStatisticsJsonReactive("new_ta_player"))
			.thenReturn(reactor.core.publisher.Mono.just(com.google.gson.JsonObject()))
		val userProcess = UserProcess(login, store, KotshiPrivacyService(db))
		UserProcess::class.java.getDeclaredField("affiliatedAccountServices").apply {
			isAccessible = true
			set(userProcess, affiliatedServices)
		}
		UserProcess::class.java.getDeclaredField("playerStatisticsService").apply {
			isAccessible = true
			set(userProcess, statsService)
		}
		val taAccessGuard = TaAccessGuard(nodes, login, userRepo)
		val recentLoginService = RecentLoginService(InMemoryRecentLoginStore())
		val taService = TaAccountService(userRepo, login, affiliatedServices, recentLoginService, taAccessGuard)
		val authCentral = AuthCentralService(
			login = login,
			serviceRegistry = ServiceRegistry(""),
			ticketStore = SsoTicketStore(),
			userDbRepository = userRepo,
		)

		// Formal QO user on main server
		db.execute(
			"""
			INSERT INTO users (uid, username, password, frozen, remain, economy, signed, playtime, temp, invite, profile_id, exp_level, score, last_login, place, destroy)
			VALUES (100001, 'formal_player', '${UserProcess.computePassword("FormalPass1!", true)}', FALSE, 3, 0, TRUE, 50, FALSE, 2, 'uuid-1', 10, 0, 0, 200, 80)
			""".trimIndent(),
		)

		// 1. Affiliated player cannot log into Thulium
		val affiliatedLogin = taService.loginPlayer("thulium-secret", null, "sub_player", "anypass123", "1.2.3.4")
		assertEquals(HttpStatus.FORBIDDEN, affiliatedLogin.status)
		assertEquals("AFFILIATED_NOT_ALLOWED", affiliatedLogin.body.get("code").asString)

		// 2. Unregistered TA player status & registration
		val preStatus = taService.getPlayerStatus("thulium-secret", null, "new_ta_player")
		assertEquals(HttpStatus.OK, preStatus.status)
		assertFalse(preStatus.body.get("registered").asBoolean)

		val regResp = taService.registerTaAccount("thulium-secret", null, "new_ta_player", "Pass123456", "5.6.7.8")
		assertEquals(HttpStatus.OK, regResp.status)
		assertTrue(regResp.body.get("result").asBoolean)
		assertEquals("ta", regResp.body.get("account_type").asString)
		assertTrue(regResp.body.get("temp").asBoolean)
		val taToken = regResp.body.get("token").asString
		tokenUsers[taToken] = "new_ta_player"

		val registeredUser = userRepo.readAsync("new_ta_player")!!
		assertTrue(registeredUser.uid < -1L)
		assertTrue(registeredUser.isTaAccount())

		// queryReg should not expose synthetic UID as QQ and marks ta=true
		val queryRegJson = JsonParser.parseString(userProcess.queryReg("new_ta_player").block()!!).asJsonObject
		assertTrue(queryRegJson.get("ta").asBoolean)
		assertEquals("ta", queryRegJson.get("account_type").asString)
		assertEquals(-1L, queryRegJson.get("qq").asLong)

		// 3. TA login with wrong vs right password
		val wrongLogin = taService.loginPlayer("thulium-secret", null, "new_ta_player", "WrongPass!", "5.6.7.8")
		assertEquals(HttpStatus.UNAUTHORIZED, wrongLogin.status)
		val okLogin = taService.loginPlayer("thulium-secret", null, "new_ta_player", "Pass123456", "5.6.7.8")
		assertEquals(HttpStatus.OK, okLogin.status)
		assertEquals("ta", okLogin.body.get("account_type").asString)

		// 4. Playtime & block ranking separation between twin servers (MAIN) and Thulium (THULIUM)
		store.incrementPlaytime("new_ta_player", 120, thulium = true).block()
		store.incrementPlaytime("formal_player", 35, thulium = true).block()
		rankingService.upload(RankingKind.PLACE, """{"new_ta_player":42,"formal_player":19}""", RankingScope.THULIUM)
		rankingService.upload(RankingKind.DESTROY, """{"new_ta_player":15}""", RankingScope.THULIUM)

		val mainPlaytime = JsonParser.parseString(rankingService.download(RankingKind.PLAYTIME, 50, RankingScope.MAIN)).asJsonObject
		assertEquals(50L, mainPlaytime.get("formal_player").asLong) // unchanged by Thulium!
		assertFalse(mainPlaytime.has("new_ta_player")) // TA never appears on MAIN leaderboard!

		val thuliumPlaytime = JsonParser.parseString(rankingService.download(RankingKind.PLAYTIME, 50, RankingScope.THULIUM)).asJsonObject
		assertEquals(120L, thuliumPlaytime.get("new_ta_player").asLong)
		assertEquals(35L, thuliumPlaytime.get("formal_player").asLong)

		val thuliumPlace = JsonParser.parseString(rankingService.download(RankingKind.PLACE, 50, RankingScope.THULIUM)).asJsonObject
		assertEquals(42L, thuliumPlace.get("new_ta_player").asLong)
		val mainPlace = JsonParser.parseString(rankingService.download(RankingKind.PLACE, 50, RankingScope.MAIN)).asJsonObject
		assertEquals(200L, mainPlace.get("formal_player").asLong)
		assertFalse(mainPlace.has("new_ta_player"))

		// 5. AuthCentral SSO: allows QCommunity with null uid, blocks Kotshi AI for TA
		val aiBlocked = authCentral.grantTicket(taToken, "https://ai.qoriginal.vip/chat")
		assertEquals(TicketGrantResult.TaRestricted, aiBlocked)

		val qcGranted = authCentral.grantTicket(taToken, "https://app.qoriginal.vip/callback")
		assertTrue(qcGranted is TicketGrantResult.Success)
		val validatedQc = authCentral.validateTicket((qcGranted as TicketGrantResult.Success).ticket, "https://app.qoriginal.vip/callback")
		assertTrue(validatedQc is ServiceValidateResult.Success)
		val successQc = validatedQc as ServiceValidateResult.Success
		assertEquals("ta", successQc.accountType)
		assertNull(successQc.uid)

		// 6. Upgrade gate < 180 minutes fails with 403 INSUFFICIENT_PLAYTIME
		val tooEarlyUpgrade = taService.requestQqUpgrade(taToken, 88887777L)
		assertEquals(HttpStatus.FORBIDDEN, tooEarlyUpgrade.status)
		assertEquals("INSUFFICIENT_PLAYTIME", tooEarlyUpgrade.body.get("code").asString)

		// Reach 180 minutes
		store.incrementPlaytime("new_ta_player", 60, thulium = true).block()
		val upgradeReq = taService.requestQqUpgrade(taToken, 88887777L)
		assertEquals(HttpStatus.OK, upgradeReq.status)
		assertEquals("PENDING_GROUP_APPROVAL", upgradeReq.body.get("code").asString)
		val approveToken = upgradeReq.body.get("token").asString
		assertEquals(".approve-register $approveToken", upgradeReq.body.get("command").asString)

		// Simulate group approval via UserProcess.validateMinecraftUser
		val approved = userProcess.validateMinecraftUser(approveToken, 88887777L).block()
		assertTrue(approved == true)

		val upgradedUser = userRepo.readAsync("new_ta_player")!!
		assertFalse(upgradedUser.isTaAccount())
		assertEquals(88887777L, upgradedUser.uid)
		assertEquals(180, upgradedUser.playtime)
		assertNotEquals(registeredUser.uid, upgradedUser.uid)

		val postUpgradeStatus = taService.getUpgradeStatus(taToken)
		assertEquals("qo", postUpgradeStatus.body.get("account_type").asString)
		assertFalse(postUpgradeStatus.body.get("temp").asBoolean)
		assertEquals(88887777L, postUpgradeStatus.body.get("uid").asLong)

		// Now Kotshi AI ticket succeeds!
		val aiAllowed = authCentral.grantTicket(taToken, "https://ai.qoriginal.vip/chat")
		assertTrue(aiAllowed is TicketGrantResult.Success)
		} finally {
			Configuration.EnableRedis = previousRedisState
		}
	}
}
