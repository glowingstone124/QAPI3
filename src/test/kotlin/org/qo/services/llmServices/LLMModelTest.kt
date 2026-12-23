package org.qo.services.llmServices

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LLMModelTest {
	@Test
	fun `request model names accept only working mode aliases`() {
		assertEquals(LLMServices.MODELS.FAST, LLMServices.MODELS.fromRequest("fast"))
		assertEquals(LLMServices.MODELS.THINKING, LLMServices.MODELS.fromRequest("thinking"))
		assertNull(LLMServices.MODELS.fromRequest("deepseek-v4-flash"))
		assertNull(LLMServices.MODELS.fromRequest("deepseek-v4-pro"))
	}
}
