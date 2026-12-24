package org.qo.services.llmServices.tools

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import org.qo.db.repository.UserDbRepository
import org.qo.services.gameStatusService.Status
import org.qo.services.llmServices.LLMToolContext
import org.qo.services.llmServices.WorldObservation
import org.springframework.stereotype.Component

@Component
class ObserveMyWorldTool(
    private val users: UserDbRepository,
    private val status: Status,
    private val world: WorldObservation,
) : Tools {
    override val id = "observe_my_world"
    override val definition = ToolSupport.functionTool(id,
        "按需查询本人在线 Minecraft 现场，包括准星六格内方块及状态、受电强度和光照、脚下方块、附近视线可达的生物、主手、位置、朝向、生命、饥饿、群系、光照和天气。仅游戏内、QQ 私聊及 Kotshi 可用。",
        mapOf("scope" to ToolSupport.property("string", "默认 scene 查看现场。inventory 仅统计本人主背包和快捷栏的物品类型和总数，不含装备、副手或容器内部。").apply {
            add("enum", JsonArray().apply { add("scene"); add("inventory") })
        }))

    override suspend fun execute(args: JsonObject, context: LLMToolContext): String {
        if (context.groupId != null || context.source !in setOf("minecraft", "qq", "web")) {
            return ToolSupport.errorResult("private_only", "请私聊查询本人游戏现场")
        }
        val scope = args.argument("scope") ?: com.google.gson.JsonPrimitive("scene")
        if (!scope.isJsonPrimitive || scope.asString !in setOf("scene", "inventory")) {
            return ToolSupport.errorResult("invalid_scope", "请选择 scene 或 inventory")
        }
        val uid = context.uid?.toLongOrNull()?.takeIf { it > 0 }
        val user = uid?.let { users.readAsync(it) }?.takeIf { !it.isTaAccount() && it.frozen != true }
            ?: return ToolSupport.errorResult("account_required", "需要已绑定的正式账号")
        val slot = if (context.source == "minecraft") context.minecraftServerId else onlineServer(user.username)
        if (slot == null || (slot != 1 && slot != 4)) return ToolSupport.errorResult("offline", "无法确定本人在线服务器")
        val scene = world.observe(slot, user.username, scope.asString)
            ?: return ToolSupport.errorResult("unavailable", "未取得实时现场，请稍后重试")
        return ToolSupport.result(id) {
            addProperty("server_id", slot)
            add("scope", scope)
            add("scene", scene)
        }
    }

    private fun onlineServer(name: String): Int? {
        for (slot in listOf(1, 4)) {
            val players = status.statusMap[slot]?.get("players")?.takeIf { it.isJsonArray } ?: continue
            for (player in players.asJsonArray) {
                if (player.isJsonObject && player.asJsonObject.get("name")?.asString.equals(name, true)) return slot
            }
        }
        return null
    }
}
