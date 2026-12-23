package org.qo.services.llmServices

import com.google.gson.JsonObject

enum class LLMReasoningEffort(val wireValue: String) {
    NONE("none"),
    LOW("low"),
    MEDIUM("medium"),
    HIGH("high"),
    MAX("max"),
}

internal fun defaultReasoningEffort(source: LLMSource?): LLMReasoningEffort = when (source) {
    LLMSource.WEB -> LLMReasoningEffort.MEDIUM
    else -> LLMReasoningEffort.NONE
}

internal fun reasoningEffortForMode(
	source: LLMSource?,
	mode: String,
	requested: LLMReasoningEffort,
	model: LLMModelConfig,
): LLMReasoningEffort {
	if (source != LLMSource.WEB) return LLMReasoningEffort.NONE
	val defaultMaximum = if (mode == "fast") LLMReasoningEffort.NONE else LLMReasoningEffort.HIGH
	val maximum = model.maxReasoningEffort ?: defaultMaximum
	if (maximum == LLMReasoningEffort.NONE) return LLMReasoningEffort.NONE
	val normalizedRequest = if (requested == LLMReasoningEffort.MAX) LLMReasoningEffort.HIGH else requested
	return if (normalizedRequest.ordinal > maximum.ordinal) maximum else normalizedRequest
}

internal fun extractEnableMarkdownFlag(request: JsonObject): Boolean {
    val value = request.remove("enable-markdown") ?: return false
    if (!value.isJsonPrimitive || !value.asJsonPrimitive.isBoolean) {
        throw IllegalArgumentException("enable-markdown must be a boolean")
    }
    return value.asBoolean
}

internal fun extractReasoningEffort(
    request: JsonObject,
    default: LLMReasoningEffort,
): LLMReasoningEffort {
    val chatCompletionsValue = request.remove("reasoning_effort")
    val responsesObject = request.remove("reasoning")
    val responsesValue = responsesObject?.let {
        if (!it.isJsonObject) {
            throw IllegalArgumentException("reasoning must be an object")
        }
        it.asJsonObject.get("effort")
            ?: throw IllegalArgumentException("reasoning.effort is required")
    }

    if (chatCompletionsValue != null && responsesValue != null) {
        throw IllegalArgumentException("reasoning_effort and reasoning.effort cannot both be set")
    }

    val value = chatCompletionsValue ?: responsesValue ?: return default
    if (!value.isJsonPrimitive || !value.asJsonPrimitive.isString) {
        throw IllegalArgumentException("reasoning effort must be a string")
    }
    return when (value.asString.lowercase()) {
        "none" -> LLMReasoningEffort.NONE
        "low" -> LLMReasoningEffort.LOW
        "medium" -> LLMReasoningEffort.MEDIUM
        "high", "xhigh" -> LLMReasoningEffort.HIGH
        "max" -> LLMReasoningEffort.MAX
        else -> throw IllegalArgumentException("reasoning effort must be one of none, low, medium, high, xhigh, max")
    }
}
