package org.qo.services.llmServices.tools

import com.google.gson.JsonObject
import org.qo.services.llmServices.LLMToolContext
import org.qo.services.rankingServices.RankingScope
import org.qo.services.rankingServices.RankingService
import org.springframework.stereotype.Component

@Component
class GetPlayerRankingsTool(
	private val rankingService: RankingService,
) : Tools {
	override val id = "get_player_rankings"
	override val definition = ToolSupport.functionTool(
		name = id,
		description = "查询 QO 玩家挖掘方块、放置方块和累计在线时长榜单（支持 main 现有双服与 thulium 新服）。用户询问榜单、排行、谁挖得最多、谁在线最久时使用。",
		properties = linkedMapOf(
			"limit" to ToolSupport.property(
				type = "integer",
				description = "每个榜单返回的人数，默认 10，最大 20。"
			),
			"server" to ToolSupport.property(
				type = "string",
				description = "服务器榜单范围：main（现有双服，默认）或 thulium（Thulium 服）。"
			),
		)
	)

	override suspend fun execute(args: JsonObject, context: LLMToolContext): String {
		val limit = args.argument("limit")?.asInt ?: 10
		val scope = RankingScope.fromParam(args.argument("server")?.asString)
		return rankingService.leaderboards(limit.coerceIn(1, 20), scope).toString()
	}
}
