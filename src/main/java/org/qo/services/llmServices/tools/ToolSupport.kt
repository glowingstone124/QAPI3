package org.qo.services.llmServices.tools

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

internal fun JsonObject.argument(name: String): JsonElement? = get(name)?.takeUnless { it.isJsonNull }

internal fun JsonObject.stringArgument(name: String): String? = argument(name)?.asString?.trim()

internal object ToolSupport {
	val gson: Gson = GsonBuilder().disableHtmlEscaping().create()
	private val sensitiveMemoryKeys = listOf("password", "passwd", "token", "secret", "auth", "credential", "id_card", "idcard", "id_number", "idnumber", "api_key", "phone")
	private val sensitiveMemoryValues = listOf(
		Regex("(?i)(密码|口令|密钥|token|secret|password|passwd|验证码|身份证|银行卡|手机号|电话|邮箱|email|https?://)"),
		Regex("""(?i)\b(?:bearer|api[_ -]?key)\s*[:= ]\s*\S+"""),
		Regex("""(?<!\d)(?:1[3-9]\d{9}|\d{16,19}|\d{17}[Xx])(?!\d)"""),
		Regex("""[^\s@]{1,64}@[^\s@]{1,253}\.\w+"""),
	)

	fun isSensitiveMemory(key: String, vararg values: String): Boolean {
		if (sensitiveMemoryKeys.any { key.contains(it, ignoreCase = true) }) return true
		return sensitiveMemoryValues.any { pattern -> pattern.containsMatchIn(key) || values.any(pattern::containsMatchIn) }
	}

	fun result(tool: String, build: JsonObject.() -> Unit): String = gson.toJson(JsonObject().apply {
		addProperty("tool", tool)
		build()
	})

	fun functionTool(
		name: String,
		description: String,
		properties: Map<String, JsonObject>,
		required: List<String> = emptyList(),
	): JsonObject = JsonObject().apply {
		addProperty("type", "function")
		add("function", JsonObject().apply {
			addProperty("name", name)
			addProperty("description", description)
			add("parameters", JsonObject().apply {
				addProperty("type", "object")
				add("properties", JsonObject().apply {
					properties.forEach { (propertyName, schema) -> add(propertyName, schema) }
				})
				if (required.isNotEmpty()) {
					add("required", JsonArray().apply { required.forEach(::add) })
				}
			})
		})
	}

	fun property(type: String, description: String): JsonObject = JsonObject().apply {
		addProperty("type", type)
		addProperty("description", description)
	}

	fun arrayProperty(itemType: String, description: String): JsonObject = JsonObject().apply {
		addProperty("type", "array")
		addProperty("description", description)
		add("items", JsonObject().apply { addProperty("type", itemType) })
	}

	fun errorResult(code: String, message: String): String =
		gson.toJson(JsonObject().apply {
			addProperty("error", code)
			addProperty("message", message)
		})
}
