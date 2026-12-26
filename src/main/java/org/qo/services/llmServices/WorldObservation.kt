package org.qo.services.llmServices

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.qo.datas.Nodes
import org.qo.datas.Role
import org.qo.datas.AuthLevel
import org.qo.utils.AuthTokens
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.*
import org.springframework.web.server.ResponseStatusException
import java.util.UUID

@Service
class WorldObservation {
    data class Query(val id: String, val name: String, val scope: String)
    private class Pending(val server: Int, val query: Query) {
        val result = CompletableDeferred<JsonObject?>()
        var claimed = false
    }

    private val detailScopes = setOf("inventory", "condition", "equipment", "target_mob", "hotbar", "target_block", "connection")
    private val pending = linkedMapOf<String, Pending>()
    private val revision = MutableStateFlow(0L)

    suspend fun observe(server: Int, name: String, scope: String = "scene"): JsonObject? {
        if (server !in setOf(1, 4) || (scope != "scene" && scope !in detailScopes)) return null
        val query = Query(UUID.randomUUID().toString(), name, scope)
        val request = Pending(server, query)
        synchronized(pending) {
            if (pending.size >= 64 || pending.values.any { it.query.name == name }) return null
            pending[query.id] = request
            revision.value++
        }
        try {
            return withTimeoutOrNull(5000) { request.result.await() }
        } finally {
            synchronized(pending) { pending.remove(query.id) }
        }
    }

    suspend fun poll(server: Int): Query? = withTimeoutOrNull(20000) {
        var query: Query? = null
        revision.first {
            synchronized(pending) {
                val next = pending.values.firstOrNull { it.server == server && !it.claimed }
                next?.claimed = true
                query = next?.query
                next != null
            }
        }
        query
    }

    fun complete(server: Int, id: String, scene: JsonObject?): Boolean {
        val request = synchronized(pending) { pending[id]?.takeIf { it.claimed && it.server == server } } ?: return false
        // A previous plugin may return a regular scene even for an unknown scope.
        val scope = request.query.scope
        val filtered = when {
            scene == null -> null
            scope == "scene" -> scene.takeUnless { it.keySet().any { key -> key in detailScopes } }
            scope in detailScopes && scene[scope]?.isJsonObject == true -> JsonObject().apply {
                add(scope, scene[scope])
                scene["captured_at_ms"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.let {
                    add("captured_at_ms", it)
                }
            }
            else -> null
        }
        return request.result.complete(filtered)
    }
}

@RestController
@RequestMapping("/qo/asking/v1/world")
class WorldObservationController(private val nodes: Nodes, private val world: WorldObservation) {
    private fun server(header: String): Int {
        val token = AuthTokens.resolve(null, header) ?: throw ResponseStatusException(HttpStatus.UNAUTHORIZED)
        val node = nodes.getNodeFromToken(token)
        if (node == null || node.role != Role.SERVER || node.effectiveLevel() != AuthLevel.STANDARD || node.id !in setOf(1, 4)) {
            throw ResponseStatusException(HttpStatus.FORBIDDEN)
        }
        return node.id
    }

    @PostMapping("/poll")
    suspend fun poll(@RequestHeader("Authorization") header: String): WorldObservation.Query? = world.poll(server(header))

    @PostMapping("/results")
    suspend fun results(@RequestHeader("Authorization") header: String, @RequestBody body: String) {
        val slot = server(header)
        if (body.length > 4096) throw ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE)
        val result = try { JsonParser.parseString(body).asJsonObject } catch (_: RuntimeException) {
            throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        }
        val id = result.get("id")?.takeIf { it.isJsonPrimitive }?.asString ?: throw ResponseStatusException(HttpStatus.BAD_REQUEST)
        val scene = result.get("scene")?.takeIf { it.isJsonObject }?.asJsonObject
        if (!world.complete(slot, id, scene)) throw ResponseStatusException(HttpStatus.NOT_FOUND)
    }
}
