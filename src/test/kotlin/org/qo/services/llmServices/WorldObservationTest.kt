package org.qo.services.llmServices

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.*
import org.junit.jupiter.api.Test
import org.mockito.Mockito
import org.qo.datas.Mapping
import org.qo.datas.Nodes
import org.qo.datas.Node
import org.qo.datas.Role
import org.qo.datas.AuthLevel
import org.qo.services.llmServices.tools.GetServerStatusTool
import org.qo.db.repository.UserDbRepository
import org.qo.services.gameStatusService.Status
import org.qo.services.llmServices.tools.ObserveMyWorldTool
import org.qo.services.llmServices.tools.MyConditionTool
import org.qo.services.llmServices.tools.MyConnectionTool
import org.qo.services.llmServices.tools.MyEquipmentTool
import org.qo.services.llmServices.tools.MyHotbarTool
import org.qo.services.llmServices.tools.MyTargetBlockTool
import org.qo.services.llmServices.tools.MyTargetMobTool
import org.springframework.http.MediaType
import org.springframework.test.web.reactive.server.WebTestClient
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.*

class WorldObservationTest {
    @Test fun `private requests route to own account and only the selected server can answer`(): Unit = runBlocking {
        val users = Mockito.mock(UserDbRepository::class.java)
        Mockito.`when`(users.readAsync(42L)).thenReturn(Mapping.Users("Steve", 42L))
        val status = Mockito.mock(Status::class.java)
        val snapshot = JsonParser.parseString("""{"players":[{"name":"Steve"}]}""").asJsonObject
        Mockito.`when`(status.statusMap).thenReturn(ConcurrentHashMap(mapOf(4 to snapshot)))
        val world = WorldObservation()
        val tool = ObserveMyWorldTool(users, status, world)
        val args = JsonObject().apply { addProperty("name", "Alex") }
        for (source in listOf("qq", "web", "minecraft")) {
            val context = LLMToolContext(null, "42", "Alex", source = source, minecraftServerId = 1)
            val slot = if (source == "minecraft") 1 else 4
            val waiting = async(start = CoroutineStart.UNDISPATCHED) { world.poll(slot) }
            val result = async { tool.execute(args, context) }
            val query = assertNotNull(withTimeout(1500) { waiting.await() })
            assertEquals("Steve", query.name)
            assertEquals("scene", query.scope)
            val scene = JsonObject().apply { addProperty("main_hand", "STONE") }
            assertFalse(world.complete(5 - slot, query.id, scene))
            assertTrue(world.complete(slot, query.id, scene))
            assertEquals(scene, JsonParser.parseString(result.await()).asJsonObject["scene"])
            assertFalse(world.complete(slot, query.id, scene))
        }
        val privateChat = LLMToolContext(null, "42", "Steve", source = "qq")
        args.addProperty("scope", "inventory")
        for (reply in listOf("""{"inventory":{"STONE":67}}""", """{"x":999}""")) {
            val result = async { tool.execute(args, privateChat) }
            val query = assertNotNull(withTimeout(1500) { world.poll(4) })
            assertEquals("inventory", query.scope)
            assertTrue(world.complete(4, query.id, JsonParser.parseString(reply).asJsonObject))
            val output = result.await()
            assertContains(output, if (reply.contains("STONE")) "67" else "unavailable")
            assertFalse(output.contains("999"))
        }
        args.addProperty("scope", "unknown")
        assertContains(tool.execute(args, privateChat), "invalid_scope")
        assertContains(tool.execute(args, LLMToolContext(123, "42", "Steve", source = "qq")), "private_only")
        args.remove("scope")
        assertContains(tool.execute(args, LLMToolContext(null, "77", "Steve", source = "web")), "account_required")
    }

    @Test fun `private tools pin the player and scope and reject unrelated replies`(): Unit = runBlocking {
        val users = Mockito.mock(UserDbRepository::class.java)
        Mockito.`when`(users.readAsync(42L)).thenReturn(Mapping.Users("Steve", 42L))
        val status = Mockito.mock(Status::class.java)
        val snapshot = JsonParser.parseString("""{"players":[{"name":"Steve"}]}""").asJsonObject
        Mockito.`when`(status.statusMap).thenReturn(ConcurrentHashMap(mapOf(4 to snapshot)))
        val world = WorldObservation()
        val observations = ObserveMyWorldTool(users, status, world)
        val tools = mapOf(
            MyEquipmentTool(observations) to "equipment",
            MyConditionTool(observations) to "condition",
            MyTargetMobTool(observations) to "target_mob",
            MyHotbarTool(observations) to "hotbar",
            MyTargetBlockTool(observations) to "target_block",
            MyConnectionTool(observations) to "connection",
        )
        val args = JsonParser.parseString("""{"name":"Alex","scope":"inventory"}""").asJsonObject
        for ((tool, scope) in tools) {
            assertContains(tool.execute(args, LLMToolContext(123, "42", "Alex", source = "qq")), "private_only")
            assertContains(tool.execute(args, LLMToolContext(null, "42", "Alex", source = "minecraft", minecraftServerId = 5)), "offline")
            assertContains(tool.execute(args, LLMToolContext(null, "77", "Alex", source = "web")), "account_required")
            for (source in listOf("minecraft", "qq", "web")) {
                val slot = if (source == "minecraft") 1 else 4
                val context = LLMToolContext(null, "42", "Alex", source = source, minecraftServerId = 1)
                val output = async { tool.execute(args, context) }
                val query = assertNotNull(withTimeout(1500) { world.poll(slot) })
                assertEquals("Steve", query.name)
                assertEquals(scope, query.scope)
                val reply = JsonParser.parseString("""{"x":123,"$scope":{},"captured_at_ms":42}""").asJsonObject
                assertTrue(world.complete(slot, query.id, reply))
                val result = JsonParser.parseString(output.await()).asJsonObject
                assertEquals(tool.id, result["tool"].asString)
                assertEquals(setOf(scope, "captured_at_ms"), result.getAsJsonObject("scene").keySet())
            }
            val pending = async { world.observe(1, "Steve", scope) }
            val query = assertNotNull(withTimeout(1500) { world.poll(1) })
            assertTrue(world.complete(1, query.id, JsonObject().apply { addProperty("x", 123) }))
            assertNull(pending.await())
            val ordinary = async { world.observe(1, "Steve") }
            val ordinaryQuery = assertNotNull(withTimeout(1500) { world.poll(1) })
            assertTrue(world.complete(1, ordinaryQuery.id, JsonObject().apply { add(scope, JsonObject()) }))
            assertNull(ordinary.await())
        }
    }

    @Test fun `status tool keeps player positions out of the model without modifying public status`(): Unit = runBlocking {
        val status = Mockito.mock(Status::class.java)
        val data = JsonParser.parseString("""{"players":[{"name":"Steve","x":100,"health":18}],"onlinecount":1}""").asJsonObject
        Mockito.`when`(status.downloadAsync(1)).thenReturn(data)
        val result = GetServerStatusTool(status).execute(JsonObject(), LLMToolContext(null, "42", "Steve"))
        assertContains(result, "Steve")
        assertFalse(result.contains("100") || result.contains("health"))
        assertTrue(data.getAsJsonArray("players")[0].asJsonObject.has("x"))
    }

    @Test fun `node HTTP exchange rejects wrong slots and expired requests`(): Unit = runBlocking {
        val nodes = Mockito.mock(Nodes::class.java)
        Mockito.`when`(nodes.getNodeFromToken("survival")).thenReturn(Node("survival", 1, Role.SERVER, "survival"))
        Mockito.`when`(nodes.getNodeFromToken("creative")).thenReturn(Node("creative", 4, Role.SERVER, "creative"))
        val world = WorldObservation()
        val client = WebTestClient.bindToController(WorldObservationController(nodes, world)).build()
        fun post(path: String, token: String, body: String = "{}") = client.post().uri("/qo/asking/v1/world/$path")
            .header("Authorization", "Bearer $token").contentType(MediaType.APPLICATION_JSON).bodyValue(body).exchange()
        Mockito.`when`(nodes.getNodeFromToken("ta")).thenReturn(Node("ta", 1, Role.SERVER, "ta", AuthLevel.TA))
        post("poll", "ta").expectStatus().isForbidden
        post("poll", "invalid").expectStatus().isForbidden
        val request = async(start = CoroutineStart.UNDISPATCHED) { world.observe(1, "Steve") }
        val body = post("poll", "survival").expectStatus().isOk.expectBody(String::class.java).returnResult().responseBody
        val id = JsonParser.parseString(body).asJsonObject["id"].asString
        val reply = """{"id":"$id","scene":{"food":18}}"""
        post("results", "creative", reply).expectStatus().isNotFound
        post("results", "survival", reply).expectStatus().isOk
        assertEquals(18, request.await()?.get("food")?.asInt)
        val cancelled = async(start = CoroutineStart.UNDISPATCHED) { world.observe(1, "Steve") }
        val expired = assertNotNull(world.poll(1))
        cancelled.cancelAndJoin()
        assertFalse(world.complete(1, expired.id, JsonObject()))
    }
}
