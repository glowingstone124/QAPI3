package org.qo.services.llmServices

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.qo.services.llmServices.tools.Tools
import org.qo.services.llmServices.tools.DuckDuckGoWebSearchTool
import org.qo.services.llmServices.tools.RemoteWebFetchTool
import kotlin.test.assertEquals

class LLMToolServiceTest {
	private val toolIds = listOf(
		"get_server_status",
		"get_qo_player_profile",
		"observe_my_world",
		"get_my_equipment",
		"get_my_condition",
		"inspect_my_target_mob",
		"get_my_hotbar",
		"inspect_my_target_block",
		"get_my_connection",
		"get_current_date",
		"get_player_rankings",
		"query_metro_lines",
		"search_minecraft_knowledge",
		"search_chat_history",
		"get_member_profile",
		"upsert_member_profile",
		"forget_member_profile_field",
		"add_memory",
		"search_memory",
		"forget_memory",
		"get_remain_balance",
		"get_user_quota",
		"set_msg_emoji_like",
		"generate_image",
	)

	private val search = DuckDuckGoWebSearchTool()
	private val service = LLMToolService(toolIds.map(::StubTool), search, RemoteWebFetchTool(search))

	@Test
	fun `current provider tool uses request context`() = runBlocking {
		val names = service.definitions().map { it.asJsonObject.getAsJsonObject("function").get("name").asString }
		assertEquals(true, "get_current_provider" in names)
		val result = JsonParser.parseString(service.execute("get_current_provider", "{}",
			LLMToolContext(null, "1", "user", provider = "backup", model = "backup-model"))).asJsonObject
		assertEquals("backup", result.get("provider").asString)
		assertEquals("backup-model", result.get("model").asString)
	}

	@Test
	fun `minecraft requests can execute qo scoped tools without group mapping`(): Unit = runBlocking {
		val result = service.execute(
			"query_metro_lines",
			"{}",
			LLMToolContext(groupId = null, uid = "10001", name = "player", source = "minecraft"),
		)

		assertEquals("query_metro_lines", JsonParser.parseString(result).asJsonObject.get("tool").asString)
	}

	@Test
	fun `non minecraft requests still require the qo group`() = runBlocking {
		val result = service.execute(
			"query_metro_lines",
			"{}",
			LLMToolContext(groupId = null, uid = "10001", name = "user", source = "qq"),
		)

		assertEquals("qo_group_required", JsonParser.parseString(result).asJsonObject.get("error").asString)
	}

	@Test
	fun `commandcode excludes balance tool from definitions and execution`() = runBlocking {
		val excluded = setOf("get_remain_balance")
		val names = service.definitions(excluded).map { it.asJsonObject.getAsJsonObject("function").get("name").asString }
		assertEquals(false, "get_remain_balance" in names)
		assertEquals(true, "get_user_quota" in names)
		assertEquals(true, "web_search" in names)
		assertEquals(true, "web_fetch" in names)
		assertEquals(true, service.usesRemoteSearch())
		val result = service.execute(
			"get_remain_balance", "{}",
			LLMToolContext(groupId = null, uid = "10001", name = "user", source = "web"), excluded,
		)
		assertEquals("tool_unavailable", JsonParser.parseString(result).asJsonObject.get("error").asString)
	}

	@Test
	fun `generate_image is excluded from definitions for non-qq source`() = runBlocking {
		assertEquals(false, service.definitions().any { it.asJsonObject.getAsJsonObject("function").get("name").asString == "generate_image" })
		val webNames = service.definitions(source = "web").map { it.asJsonObject.getAsJsonObject("function").get("name").asString }
		assertEquals(false, "generate_image" in webNames)
		assertEquals(true, webNames.containsAll(listOf("get_my_hotbar", "inspect_my_target_block", "get_my_connection")))

		val minecraftNames = service.definitions(source = "minecraft").map { it.asJsonObject.getAsJsonObject("function").get("name").asString }
		assertEquals(false, "generate_image" in minecraftNames)

		val qqNames = service.definitions(source = "qq").map { it.asJsonObject.getAsJsonObject("function").get("name").asString }
		assertEquals(true, "generate_image" in qqNames)
	}

	@Test
	fun `generate_image execution rejects non-qq users`() = runBlocking {
		val result = service.execute(
			"generate_image",
			"""{"prompt":"a test image"}""",
			LLMToolContext(groupId = 946085440L, uid = "10001", name = "user", source = "web"),
		)
		assertEquals("qq_only_tool", JsonParser.parseString(result).asJsonObject.get("error").asString)
	}

	private class StubTool(
		override val id: String,
	) : Tools {
		override val definition = JsonObject().apply {
			addProperty("type", "function")
			add("function", JsonObject().apply {
				addProperty("name", id)
				addProperty("description", id)
				add("parameters", JsonObject().apply { addProperty("type", "object") })
			})
		}

		override suspend fun execute(args: JsonObject, context: LLMToolContext): String =
			JsonObject().apply { addProperty("tool", id) }.toString()
	}
}
