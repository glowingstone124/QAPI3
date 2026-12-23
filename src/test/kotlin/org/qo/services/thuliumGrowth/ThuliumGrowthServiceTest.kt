package org.qo.services.thuliumGrowth

import io.r2dbc.spi.ConnectionFactories
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.mockito.Mockito.mock
import org.qo.datas.Node
import org.qo.datas.Nodes
import org.qo.datas.ReactiveDatabase
import org.qo.datas.Role
import org.qo.db.repository.PlayerProgressionRepository
import org.qo.db.repository.UserDbRepository
import org.qo.services.loginService.Login
import org.qo.services.taServices.TaAccessGuard
import org.springframework.http.HttpStatus
import org.springframework.r2dbc.connection.R2dbcTransactionManager
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.transaction.reactive.TransactionalOperator
import org.springframework.web.server.ResponseStatusException
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ThuliumGrowthServiceTest {
	@Test
	fun `concurrent retries apply once and Survival can only advance career`() = runTest {
		val factory = ConnectionFactories.get(
			"r2dbc:h2:mem:///progression_${UUID.randomUUID()};MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
		)
		val database = ReactiveDatabase(DatabaseClient.create(factory), TransactionalOperator.create(R2dbcTransactionManager(factory)))
		val nodes = Nodes().apply {
			nodesData = listOf(
				Node("survival", 1, Role.SERVER, "survival-secret"),
				Node("creative", 4, Role.SERVER, "creative-secret"),
				Node("thulium", 5, Role.TA, "thulium-secret"),
			)
		}
		val login = mock(Login::class.java)
		val controller = PlayerProgressionController(
			PlayerProgressionRepository(database), TaAccessGuard(nodes, login, mock(UserDbRepository::class.java)), login,
		)
		val season = ThuliumGrowthRules.seasonForInstant(System.currentTimeMillis()).seasonId
		val thulium = ProgressionBatch("Alice", UUID.randomUUID().toString(), season, 25_000, 250, 500, 25_750)
		val survival = ProgressionBatch("ALICE", UUID.randomUUID().toString(), careerDelta = 250)
		awaitAll(
			async { controller.sync("thulium-secret", null, thulium) },
			async { controller.sync("thulium-secret", null, thulium) },
			async { controller.sync("survival-secret", null, survival) },
		)
		assertEquals(HttpStatus.FORBIDDEN, assertFailsWith<ResponseStatusException> {
			controller.sync("survival-secret", null, thulium)
		}.statusCode)
		assertEquals(HttpStatus.FORBIDDEN, assertFailsWith<ResponseStatusException> {
			controller.sync("creative-secret", null, survival)
		}.statusCode)
		val progress = controller.player("Alice")
		assertEquals(mapOf("mining" to 100, "combat" to 1, "ore" to 2), progress.tracks.mapValues { it.value.level })
		assertEquals(26_000L, progress.career.seasonXp)
		assertEquals(52, progress.career.level)
		controller.sync("thulium-secret", null, thulium.copy(batchId = UUID.randomUUID().toString(), seasonId = "2025-S1"))
		val next = controller.player("Alice")
		assertEquals(progress.tracks, next.tracks)
		assertEquals(51_750L, next.career.seasonXp)
		assertEquals("career", controller.leaderboard("career", 10)["track"])
		controller.sync("thulium-secret", null, ProgressionBatch("Alice", UUID.randomUUID().toString(), season,
			miningDelta = 500, careerDelta = 500))
		val miningLeaders = controller.leaderboard("mining", 10)["entries"] as List<*>
		assertEquals(25_000L, (miningLeaders.single() as Map<*, *>)["score"])
		assertEquals(52_250L, controller.player("Alice").career.seasonXp)
	}

	@Test
	fun `seasons change on the first day of January May and September at local midnight`() {
		val before = Instant.parse("2026-08-31T15:59:59Z").toEpochMilli()
		val after = Instant.parse("2026-08-31T16:00:00Z").toEpochMilli()
		assertEquals("2026-S2", ThuliumGrowthRules.seasonForInstant(before).seasonId)
		assertEquals("2026-S3", ThuliumGrowthRules.seasonForInstant(after).seasonId)
	}
}
