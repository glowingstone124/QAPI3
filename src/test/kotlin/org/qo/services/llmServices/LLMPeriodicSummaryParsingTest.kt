package org.qo.services.llmServices

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LLMPeriodicSummaryParsingTest {
	@Test
	fun `accepts only profiles for qquids present in the archived batch`() {
		val result = parseObservedProfiles(
			"""
			```json
			{"member_profiles":[{"qquid":42,"summary":"常做 Web 项目"},{"qquid":99,"summary":"伪造画像"}]}
			```
			""".trimIndent(),
			setOf(42),
		)!!

		assertEquals(listOf(42L), result.map { it.qqUid })
	}

	@Test
	fun `rejects malformed output so archive cursor is not advanced`() {
		assertNull(parseObservedProfiles("普通文本", setOf(42)))
		assertNull(parseObservedProfiles("{}", setOf(42)))
		assertEquals(emptyList(), parseObservedProfiles("{\"member_profiles\":[]}", setOf(42)))
	}
}
