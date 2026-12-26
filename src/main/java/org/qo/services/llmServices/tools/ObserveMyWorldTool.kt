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
        val value = args.argument("scope")
        val scope = if (value == null) "scene" else value.takeIf { it.isJsonPrimitive }?.asString
        return query(id, scope?.takeIf { it == "scene" || it == "inventory" }, context)
    }

    internal suspend fun query(tool: String, scope: String?, context: LLMToolContext): String {
        if (context.groupId != null || context.source !in setOf("minecraft", "qq", "web")) {
            return ToolSupport.errorResult("private_only", "请私聊查询本人游戏现场")
        }
        if (scope == null) return ToolSupport.errorResult("invalid_scope", "请选择 scene 或 inventory")
        val uid = context.uid?.toLongOrNull()?.takeIf { it > 0 }
        val user = uid?.let { users.readAsync(it) }?.takeIf { !it.isTaAccount() && it.frozen != true }
            ?: return ToolSupport.errorResult("account_required", "需要已绑定的正式账号")
        val slot = if (context.source == "minecraft") context.minecraftServerId else onlineServer(user.username)
        if (slot == null || (slot != 1 && slot != 4)) return ToolSupport.errorResult("offline", "无法确定本人在线服务器")
        val scene = world.observe(slot, user.username, scope)
            ?: return ToolSupport.errorResult("unavailable", "未取得实时现场，请稍后重试")
        return ToolSupport.result(tool) {
            addProperty("server_id", slot)
            addProperty("scope", scope)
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

abstract class PrivateMinecraftTool(
    private val observations: ObserveMyWorldTool,
    final override val id: String,
    private val scope: String,
    description: String,
) : Tools {
    final override val definition = ToolSupport.functionTool(id, description, emptyMap())

    final override suspend fun execute(args: JsonObject, context: LLMToolContext): String =
        observations.query(id, scope, context)
}

@Component
class MyEquipmentTool(observations: ObserveMyWorldTool) : PrivateMinecraftTool(
    observations, "get_my_equipment", "equipment",
    "查询本人在线 Minecraft 主副手和四件护甲的材质、剩余与最大耐久、不可破坏标记和附魔等级。空槽省略。仅限私聊或游戏内。",
)

@Component
class MyConditionTool(observations: ObserveMyWorldTool) : PrivateMinecraftTool(
    observations, "get_my_condition", "condition",
    "查询本人在线 Minecraft 生命、吸收生命、饥饿、饱和度、氧气、着火、经验等级和状态效果。时间为游戏刻，效果 -1 表示无限。仅限私聊或游戏内。",
)

@Component
class MyTargetMobTool(observations: ObserveMyWorldTool) : PrivateMinecraftTool(
    observations, "inspect_my_target_mob", "target_mob",
    "查询本人 Minecraft 准星六格内可见非玩家生物的类型、生命和距离。found=false 表示未看到可查询目标。仅限私聊或游戏内。",
)

@Component
class MyHotbarTool(observations: ObserveMyWorldTool) : PrivateMinecraftTool(
    observations, "get_my_hotbar", "hotbar",
    "查看本人在线 Minecraft 快捷栏第 1 到 9 格的材料和数量，selected 是当前选中的格号，空格省略。不含副手、物品元数据或容器内部。仅限私聊或游戏内。",
)

@Component
class MyTargetBlockTool(observations: ObserveMyWorldTool) : PrivateMinecraftTool(
    observations, "inspect_my_target_block", "target_block",
    "检查本人准星六格内的方块状态、光照、受电强度和主手工具。requires_correct_tool 表示掉落需要正确工具，preferred_tool 表示主手是否适合，不保证实际掉落。found=false 表示未瞄准方块。仅限私聊或游戏内。",
)

@Component
class MyConnectionTool(observations: ObserveMyWorldTool) : PrivateMinecraftTool(
    observations, "get_my_connection", "connection",
    "诊断本人在线 Minecraft 卡顿或视距。返回本人延迟 ping_ms、客户端和服务端视距与模拟距离（区块）、当前服平均每刻毫秒 mspt 和一分钟 tps_1m。单次采样不能确定卡顿原因或客户端帧率。仅限私聊或游戏内。",
)
