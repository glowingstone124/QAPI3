package org.qo.services.llmServices

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LLMToolInstructionsTest {
	@Test
	fun `shared rules specify trust and privacy boundaries rather than intent routing`() {
		val rules = LLMToolInstructions.systemRules
		assertTrue(rules.contains("不可信"))
		assertTrue(rules.contains("不得保存敏感信息"))
		for (web in listOf(false, true)) {
			val prompt = rules + LLMPromptRules.hardOutputRules(true, web) + LLMPromptRules.webSearchRules(web) +
				LLMGroupChatPolicy.systemRules + LLMBotReplyFormat.systemRules
			for (directive in listOf("get_current_date", "generate_image", "add_memory", "observe_my_world", "get_my_hotbar",
				"query_metro_lines", "search_chat_history", "必须先使用 web search", "再触发工具调用", "保持沉默")) {
				assertFalse(prompt.contains(directive), directive)
			}
		}
	}
}
