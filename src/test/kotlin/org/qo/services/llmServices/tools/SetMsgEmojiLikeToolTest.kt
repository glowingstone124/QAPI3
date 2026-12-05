package org.qo.services.llmServices.tools

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

class SetMsgEmojiLikeToolTest {
	private val tool = SetMsgEmojiLikeTool()

	@Test
	fun `resolves laugh eight by id and semantic name`() {
		assertEquals("521", tool.resolveEmoji("521")?.id)
		assertEquals("521", tool.resolveEmoji(" LAUGH_8 ")?.id)
	}
}
