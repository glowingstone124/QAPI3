package org.qo.services.thuliumGrowth

import io.r2dbc.spi.ConnectionFactories
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.mockito.ArgumentMatchers.anyString
import org.mockito.Mockito
import org.qo.datas.Node
import org.qo.datas.Nodes
import org.qo.datas.ReactiveDatabase
import org.qo.datas.Role
import org.qo.db.repository.ThuliumGrowthDbRepository
import org.qo.db.repository.UserDbRepository
import org.qo.services.loginService.Login
import org.qo.services.taServices.TaAccessGuard
import org.springframework.http.HttpStatus
import org.springframework.r2dbc.connection.R2dbcTransactionManager
import org.springframework.r2dbc.core.DatabaseClient
import org.springframework.transaction.reactive.TransactionalOperator
import java.time.ZonedDateTime
import java.util.UUID

class ThuliumGrowthServiceTest {
	private fun createDatabase(): ReactiveDatabase {
		val factory = ConnectionFactories.get(
			"r2dbc:h2:mem:///thulium_growth_${UUID.randomUUID()};MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
		)
		return ReactiveDatabase(
			DatabaseClient.create(factory),
			TransactionalOperator.create(R2dbcTransactionManager(factory)),
		)
	}

	private fun createNodes(): Nodes = Nodes().apply {
		nodesData = listOf(
			Node("survival", 1, Role.SERVER, "survival-secret"),
			Node("thulium", 5, Role.TA, "thulium-secret"),
		)
	}

	private fun epochMs(year: Int, month: Int, day: Int): Long =
		ZonedDateTime.of(year, month, day, 12, 0, 0, 0, ThuliumGrowthRules.ZONE_ID)
			.toInstant()
			.toEpochMilli()

	@Test
	fun `growth init sync dual-track 4-month rollover idempotency legacy cap and leaderboard work`() = runTest {
		val db = createDatabase()
		val repo = ThuliumGrowthDbRepository(db)
		val nodes = createNodes()
		val login = Mockito.mock(Login::class.java)
		Mockito.`when`(login.validate(anyString())).thenAnswer { inv ->
			when (inv.getArgument<String>(0)) {
				"ta-user-tok" -> "Alice" to 0
				"guest-tok" -> "qq:123456" to 0
				else -> null to 1
			}
		}
		val userRepo = Mockito.mock(UserDbRepository::class.java)
		val guard = TaAccessGuard(nodes, login, userRepo)
		var nowMs = epochMs(2026, 2, 15) // 2026-S1
		val service = ThuliumGrowthService(repo, guard, login) { nowMs }

		// Reject invalid token
		val unauth = service.getOrRolloverForNode("bad-token", null, "Alice")
		assertEquals(HttpStatus.UNAUTHORIZED, unauth.status)

		// Reject out-of-range delta
		val badDelta = service.syncDeltaForNode(
			"thulium-secret",
			null,
			ThuliumGrowthSyncRequest(username = "Alice", miningDelta = 60_000L),
		)
		assertEquals(HttpStatus.BAD_REQUEST, badDelta.status)

		// Initialize player in 2026-S1
		val initResp = service.getOrRolloverForNode("thulium-secret", null, "Alice")
		assertEquals(HttpStatus.OK, initResp.status)
		assertEquals("2026-S1", initResp.body.get("seasonId").asString)
		assertFalse(initResp.body.get("justRolledOver").asBoolean)

		// Sync deltas and food/biome deduplication
		val sync1 = service.syncDeltaForNode(
			"thulium-secret",
			null,
			ThuliumGrowthSyncRequest(
				username = "Alice",
				miningDelta = 10_000L,
				combatDelta = 5_000L,
				dietDelta = 2_000L,
				travelDelta = 1_000L,
				newFoods = listOf("minecraft:bread", "minecraft:cooked_beef", "minecraft:bread"),
				newBiomes = listOf("minecraft:plains", "minecraft:forest"),
			),
		)
		assertEquals(HttpStatus.OK, sync1.status)
		assertEquals(2, sync1.body.get("uniqueFoodsSeason").asInt)
		assertEquals(2, sync1.body.get("totalUniqueFoods").asInt)
		assertEquals(2, sync1.body.get("uniqueBiomesSeason").asInt)
		assertEquals(2, sync1.body.get("totalUniqueBiomes").asInt)

		// Duplicate foods do not inflate totalUniqueFoods
		val sync2 = service.syncDeltaForNode(
			"thulium-secret",
			null,
			ThuliumGrowthSyncRequest(
				username = "Alice",
				newFoods = listOf("minecraft:bread", "minecraft:golden_carrot"),
				newBiomes = listOf("minecraft:plains"),
			),
		)
		assertEquals(3, sync2.body.get("uniqueFoodsSeason").asInt)
		assertEquals(3, sync2.body.get("totalUniqueFoods").asInt)

		// Bob joins for leaderboard check
		service.syncDeltaForNode(
			"thulium-secret",
			null,
			ThuliumGrowthSyncRequest(username = "Bob", miningDelta = 4_000L),
		)
		val lb1 = service.getLeaderboard("mining", 10)
		assertEquals(2, lb1.body.getAsJsonArray("entries").size())
		assertEquals("Alice", lb1.body.getAsJsonArray("entries").get(0).asJsonObject.get("username").asString)

		// Advance clock by 4 months into 2026-S2 (1 cycle)
		nowMs = epochMs(2026, 6, 1)
		val rolled = service.getOrRolloverForNode("thulium-secret", null, "Alice")
		assertEquals(HttpStatus.OK, rolled.status)
		assertTrue(rolled.body.get("justRolledOver").asBoolean)
		assertEquals("2026-S2", rolled.body.get("seasonId").asString)
		assertEquals(1, rolled.body.get("seasonsParticipated").asInt)
		assertEquals(0, rolled.body.get("uniqueFoodsSeason").asInt)
		assertEquals(3, rolled.body.get("totalUniqueFoods").asInt)

		val miningTrack = rolled.body.getAsJsonObject("tracks").getAsJsonObject("mining")
		// 10_000 * 0.28 = 2_800, legacy = 10_000 * 0.20 = 2_000
		assertEquals(2_800L, miningTrack.get("seasonXp").asLong)
		assertEquals(2_800L, miningTrack.get("inheritedXp").asLong)
		assertEquals(2_000L, miningTrack.get("legacyPoints").asLong)
		assertEquals(1, rolled.body.getAsJsonArray("archives").size())

		// Calling again in same season is idempotent
		val repeat = service.getOrRolloverForNode("thulium-secret", null, "Alice")
		assertFalse(repeat.body.get("justRolledOver").asBoolean)
		assertEquals(2_800L, repeat.body.getAsJsonObject("tracks").getAsJsonObject("mining").get("seasonXp").asLong)
		assertEquals(1, repeat.body.getAsJsonArray("archives").size())

		// Skip 2 cycles directly (2026-S2 -> 2027-S1)
		nowMs = epochMs(2027, 2, 10)
		val multiSkip = service.getOrRolloverForNode("thulium-secret", null, "Alice")
		assertTrue(multiSkip.body.get("justRolledOver").asBoolean)
		assertEquals("2027-S1", multiSkip.body.get("seasonId").asString)
		val skippedMining = multiSkip.body.getAsJsonObject("tracks").getAsJsonObject("mining")
		// 2_800 * 0.28^2 = 219.52 -> 219; legacy = 2000 + 2800 * 0.20 = 2560
		assertEquals(219L, skippedMining.get("seasonXp").asLong)
		assertEquals(2560L, skippedMining.get("legacyPoints").asLong)

		// /me allows TA user token and rejects guest token
		val selfOk = service.getSelfGrowth("ta-user-tok")
		assertEquals(HttpStatus.OK, selfOk.status)
		assertEquals("Alice", selfOk.body.get("username").asString)
		val selfGuest = service.getSelfGrowth("guest-tok")
		assertEquals(HttpStatus.UNAUTHORIZED, selfGuest.status)
	}

	@Test
	fun `legacy points cap is enforced at level 10`() {
		val maxCap = ThuliumGrowthRules.MAX_LEGACY_POINTS
		val result = ThuliumGrowthRules.rolloverTrack(
			prevSeasonXp = 100_000L,
			prevLegacyPoints = maxCap - 500L,
			cyclesElapsed = 1,
		)
		assertEquals(maxCap, result.legacyPoints)
		assertEquals(500L, result.legacyGain)
		assertEquals(ThuliumGrowthRules.MAX_LEGACY_LEVEL, ThuliumGrowthRules.legacyLevelForPoints(result.legacyPoints))
	}
}
