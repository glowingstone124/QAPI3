package org.qo.services.taServices

import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.qo.TestApiApplication
import org.qo.datas.Mapping
import org.qo.datas.Node
import org.qo.datas.Nodes
import org.qo.datas.R2dbcDatabaseConfiguration
import org.qo.datas.ReactiveDatabase
import org.qo.datas.Role
import org.qo.db.repository.UserDbRepository
import org.qo.orm.AffiliatedAccountORM
import org.qo.services.authCentral.AuthCentralController
import org.qo.services.authCentral.AuthCentralService
import org.qo.services.authCentral.TicketGrantResult
import org.qo.services.llmServices.KotshiAccountService
import org.qo.services.loginService.AffiliatedAccountServices
import org.qo.services.loginService.AuthorityNeededServicesController
import org.qo.services.loginService.AuthorityNeededServicesImpl
import org.qo.services.loginService.IPWhitelistServices
import org.qo.services.loginService.Login
import org.qo.services.loginService.PlayerCardCustomizationImpl
import org.qo.services.loginService.RecentLoginService
import org.qo.services.rankingServices.RankingController
import org.qo.services.rankingServices.RankingKind
import org.qo.services.rankingServices.RankingScope
import org.qo.services.rankingServices.RankingService
import org.qo.utils.ReturnInterface
import org.qo.utils.SpringContextUtil
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.autoconfigure.web.reactive.AutoConfigureWebTestClient
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.http.MediaType
import org.springframework.test.context.bean.override.mockito.MockitoBean
import org.springframework.test.web.reactive.server.WebTestClient
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController

@RestController
internal class TaTestStubEndpoints {
	@GetMapping("/qo/download/registry")
	fun registry(): String = """{"ok":true}"""

	@GetMapping("/qo/download/name")
	fun nameLookup(): String = """{"ok":true}"""

	@GetMapping("/qo/kotshi/player")
	fun kotshiPlayer(): String = """{"ok":true}"""

	@GetMapping("/qo/transportation/query")
	fun transportation(): String = """{"ok":true}"""

	@GetMapping("/qo/metro/lines")
	fun metro(): String = """{"ok":true}"""

	@PostMapping("/qo/asking/v1/chat/completions")
	fun kotshiAi(): String = """{"ok":true}"""
}

@SpringBootTest(
	classes = [
		TestApiApplication::class,
		TaRestrictionWebFilter::class,
		TaAccessGuard::class,
		TaAccountController::class,
		TaAccountService::class,
		RankingController::class,
		AuthorityNeededServicesController::class,
		AuthCentralController::class,
		TaTestStubEndpoints::class,
		Nodes::class,
		ReturnInterface::class,
	],
	webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
)
@AutoConfigureWebTestClient
class TaRestrictionWebTest {
	@Autowired
	lateinit var webTestClient: WebTestClient

	@Autowired
	lateinit var nodes: Nodes

	@MockitoBean
	lateinit var login: Login

	@MockitoBean
	lateinit var userDbRepository: UserDbRepository

	@MockitoBean
	lateinit var affiliatedAccountServices: AffiliatedAccountServices

	@MockitoBean
	lateinit var recentLoginService: RecentLoginService

	@MockitoBean
	lateinit var rankingService: RankingService

	@MockitoBean
	lateinit var ipWhitelistServices: IPWhitelistServices

	@MockitoBean
	lateinit var authorityNeededServicesImpl: AuthorityNeededServicesImpl

	@MockitoBean
	lateinit var playerCardCustomizationImpl: PlayerCardCustomizationImpl

	@MockitoBean
	lateinit var kotshiAccountService: KotshiAccountService

	@MockitoBean
	lateinit var authCentralService: AuthCentralService

	private fun taUser(): Mapping.Users = Mapping.Users(
		username = "ta_tester",
		uid = -2_000_000L,
		frozen = false,
		remain = 3,
		economy = 0,
		signed = false,
		playtime = 60,
		temp = true,
		invite = 0,
		password = "hash",
		profile_id = "uuid-ta",
		exp_level = 0,
		score = 0,
		damage = 0L,
		last_login = 0L,
	)

	private fun formalUser(): Mapping.Users = Mapping.Users(
		username = "qo_tester",
		uid = 12345678L,
		frozen = false,
		remain = 3,
		economy = 0,
		signed = true,
		playtime = 300,
		temp = false,
		invite = 2,
		password = "hash",
		profile_id = "uuid-qo",
		exp_level = 10,
		score = 0,
		damage = 0L,
		last_login = 0L,
	)

	@BeforeEach
	fun setUp(): Unit = runBlocking {
		nodes.nodesData = listOf(
			Node("survival", 0, Role.SERVER, "standard-node-secret"),
			Node("thulium", 5, Role.TA, "ta-node-secret"),
		)
		Mockito.`when`(login.validate("ta-user-token")).thenReturn(Pair("ta_tester", 0))
		Mockito.`when`(login.validate("qo-user-token")).thenReturn(Pair("qo_tester", 0))
		Mockito.`when`(userDbRepository.readAsync("ta_tester")).thenReturn(taUser())
		Mockito.`when`(userDbRepository.readAsync("qo_tester")).thenReturn(formalUser())
		Mockito.`when`(authorityNeededServicesImpl.isTaSession("ta-user-token")).thenReturn(true)
		Mockito.`when`(authorityNeededServicesImpl.isTaSession("qo-user-token")).thenReturn(false)
		Mockito.`when`(authorityNeededServicesImpl.getAccountInfo("ta-user-token")).thenReturn("""{"username":"ta_tester","uid":null,"account_type":"ta"}""")
		Mockito.`when`(rankingService.leaderboards(50, RankingScope.THULIUM))
			.thenReturn(JsonParser.parseString("""{"server":"thulium","rankings":{"place":{"ta_tester":10}}}""").asJsonObject)
		Mockito.`when`(rankingService.leaderboards(50, RankingScope.MAIN))
			.thenReturn(JsonParser.parseString("""{"server":"main","rankings":{"place":{"qo_tester":99}}}""").asJsonObject)
		Mockito.`when`(rankingService.upload(RankingKind.PLACE, """{"ta_tester":5}""", RankingScope.THULIUM))
			.thenReturn(com.google.gson.JsonObject().apply { addProperty("result", true); addProperty("server", "thulium") })
		Mockito.`when`(rankingService.upload(RankingKind.PLACE, """{"qo_tester":7}""", RankingScope.MAIN))
			.thenReturn(com.google.gson.JsonObject().apply { addProperty("result", true); addProperty("server", "main") })
		Mockito.`when`(authCentralService.grantTicket("ta-user-token", "https://ai.qoriginal.vip/"))
			.thenReturn(TicketGrantResult.TaRestricted)
	}

	@Test
	fun `restricted routes return friendly 403 for TA user and TA node without saying no permission`() {
		val taTokenUrls = listOf(
			"/qo/download/registry",
			"/qo/download/name",
			"/qo/kotshi/player",
			"/qo/transportation/query",
			"/qo/metro/lines",
			"/qo/authorization/affiliated/query",
			"/qo/authorization/account/kotshi",
		)
		for (url in taTokenUrls) {
			val body = webTestClient.get()
				.uri(url)
				.header("Authorization", "Bearer ta-user-token")
				.exchange()
				.expectStatus().isForbidden
				.expectBody(String::class.java)
				.returnResult()
				.responseBody!!
			assertTrue(body.contains("ta_restricted"), "Missing ta_restricted on $url: $body")
			assertTrue(body.contains("QO 本体"), "Expected QO-main guidance on $url: $body")
			assertFalse(body.contains("没有权限") || body.contains("无权"), "Should not be blunt on $url: $body")
		}

		// TA node token is also restricted from querybind / metro / kotshi / affiliated
		webTestClient.get()
			.uri("/qo/kotshi/player")
			.header("Token", "ta-node-secret")
			.exchange()
			.expectStatus().isForbidden
			.expectBody()
			.jsonPath("$.error").isEqualTo("ta_restricted")

		webTestClient.post()
			.uri("/qo/asking/v1/chat/completions")
			.header("Authorization", "Bearer ta-user-token")
			.contentType(MediaType.APPLICATION_JSON)
			.bodyValue("{}")
			.exchange()
			.expectStatus().isForbidden
			.expectBody()
			.jsonPath("$.error").isEqualTo("ta_restricted")

		// Formal QO user passes the filter on the same paths
		webTestClient.get()
			.uri("/qo/metro/lines")
			.header("Authorization", "Bearer qo-user-token")
			.exchange()
			.expectStatus().isOk

		// AuthCentral Kotshi SSO rejects TA warmly
		val ssoBody = webTestClient.post()
			.uri("/qo/auth/ticket/grant")
			.header("Authorization", "Bearer ta-user-token")
			.contentType(MediaType.APPLICATION_JSON)
			.bodyValue("""{"service":"https://ai.qoriginal.vip/"}""")
			.exchange()
			.expectStatus().isForbidden
			.expectBody(String::class.java)
			.returnResult()
			.responseBody!!
		assertTrue(ssoBody.contains("Kotshi AI"))
		assertTrue(ssoBody.contains("QO 本体"))
		assertFalse(ssoBody.contains("没有权限"))
	}

	@Test
	fun `rankings and ta endpoints honor node levels and QCommunity overview remains accessible to TA`() {
		// QCommunity account overview still works for TA user
		webTestClient.get()
			.uri("/qo/authorization/account")
			.header("token", "ta-user-token")
			.exchange()
			.expectStatus().isOk
			.expectBody()
			.jsonPath("$.account_type").isEqualTo("ta")

		// Separate leaderboards: ?server=thulium vs ?server=main
		webTestClient.get()
			.uri("/qo/rankings?limit=50&server=thulium")
			.exchange()
			.expectStatus().isOk
			.expectBody()
			.jsonPath("$.server").isEqualTo("thulium")
			.jsonPath("$.rankings.place.ta_tester").isEqualTo(10)

		webTestClient.get()
			.uri("/qo/rankings?limit=50&server=main")
			.exchange()
			.expectStatus().isOk
			.expectBody()
			.jsonPath("$.server").isEqualTo("main")
			.jsonPath("$.rankings.place.qo_tester").isEqualTo(99)

		// Upload place delta routes automatically by node level
		webTestClient.post()
			.uri("/qo/place/upload")
			.header("Token", "ta-node-secret")
			.contentType(MediaType.APPLICATION_JSON)
			.bodyValue("""{"ta_tester":5}""")
			.exchange()
			.expectStatus().isOk
			.expectBody()
			.jsonPath("$.server").isEqualTo("thulium")

		webTestClient.post()
			.uri("/qo/place/upload")
			.header("Token", "standard-node-secret")
			.contentType(MediaType.APPLICATION_JSON)
			.bodyValue("""{"qo_tester":7}""")
			.exchange()
			.expectStatus().isOk
			.expectBody()
			.jsonPath("$.server").isEqualTo("main")

		// TA upgrade status & playtime check
		webTestClient.get()
			.uri("/qo/authorization/ta/status")
			.header("Authorization", "Bearer ta-user-token")
			.exchange()
			.expectStatus().isOk
			.expectBody()
			.jsonPath("$.playtime").isEqualTo(60)
			.jsonPath("$.required_playtime").isEqualTo(180)
			.jsonPath("$.can_upgrade").isEqualTo(false)

		webTestClient.post()
			.uri("/qo/authorization/ta/bind-qq")
			.header("Authorization", "Bearer ta-user-token")
			.contentType(MediaType.APPLICATION_JSON)
			.bodyValue("""{"qq":555666777}""")
			.exchange()
			.expectStatus().isForbidden
			.expectBody()
			.jsonPath("$.code").isEqualTo("INSUFFICIENT_PLAYTIME")
	}
}

@SpringBootTest(
	classes = [
		TestApiApplication::class,
		ReactiveDatabase::class,
		R2dbcDatabaseConfiguration::class,
		SpringContextUtil::class,
		AffiliatedAccountORM::class,
	],
)
class TaAffiliatedOrmGuardTest {
	@Autowired
	lateinit var database: ReactiveDatabase

	@Autowired
	lateinit var orm: AffiliatedAccountORM

	@Test
	fun `TA account cannot create affiliated account even with positive invite count`(): Unit = runBlocking {
		database.execute("DROP TABLE IF EXISTS affiliated_account")
		database.execute("DROP TABLE IF EXISTS users")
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
				last_login BIGINT DEFAULT 0
			)
			""".trimIndent(),
		)
		database.execute("CREATE TABLE affiliated_account (name VARCHAR(64) PRIMARY KEY, host VARCHAR(64) NOT NULL, password VARCHAR(255) NOT NULL)")
		database.execute(
			"INSERT INTO users (uid, username, password, temp, invite) VALUES (-3000001, 'ta_host', 'h', TRUE, 5)",
		)
		database.execute(
			"INSERT INTO users (uid, username, password, temp, invite) VALUES (200001, 'qo_host', 'h', FALSE, 1)",
		)

		assertFalse(orm.createUsingInviteAsync(AffiliatedAccountServices.AffiliatedAccount("ta_sub", "ta_host", "p")))
		assertTrue(orm.createUsingInviteAsync(AffiliatedAccountServices.AffiliatedAccount("qo_sub", "qo_host", "p")))
	}
}
