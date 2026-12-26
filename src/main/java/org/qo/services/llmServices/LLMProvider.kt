package org.qo.services.llmServices

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.net.URI

enum class LLMProtocol(val wireValue: String, val endpointKey: String) {
	CHAT_COMPLETIONS("chat-completions", "chatCompletionsUrl"),
	RESPONSES("responses", "responsesUrl"),
	ANTHROPIC("anthropic", "anthropicUrl"),
	GOOGLE("google", "googleUrl"),
	@Deprecated("Command Code is deprecated")
	COMMANDCODE("commandcode", "commandCodeUrl");

	companion object {
		fun parse(value: String): LLMProtocol = when (value.trim().lowercase(Locale.ROOT)) {
			"chat-completions", "chat_completions" -> CHAT_COMPLETIONS
			"responses" -> RESPONSES
			"anthropic", "antrophic" -> ANTHROPIC
			"google", "gemini" -> GOOGLE
			"commandcode", "command-code" -> COMMANDCODE
			else -> throw IllegalArgumentException("Unknown LLM protocol '$value'")
		}
	}
}

internal fun normalizeImageGenerationModel(model: String): String {
	val trimmed = model.trim()
	return when (trimmed.lowercase(Locale.ROOT)) {
		"gpt-image-2.6" -> "gpt-image-2.6-sunburst"
		else -> trimmed
	}
}

internal fun supportsImageGenerationComplexity(model: String): Boolean =
	normalizeImageGenerationModel(model).lowercase(Locale.ROOT) in setOf(
		"gpt-image-2.6-flare",
		"gpt-image-2.6-sunburst",
	)

data class LLMModelConfig(
	val model: String,
	val protocol: LLMProtocol,
	val thinkingMode: String = "enabled",
	val pricing: LLMModelPricing? = null,
	val defaultReasoningEffort: LLMReasoningEffort? = null,
	val maxReasoningEffort: LLMReasoningEffort? = null,
	val conversationStyle: String? = null,
) {
	internal fun systemPrompt(base: String): String =
		if (conversationStyle.isNullOrBlank()) base else "$conversationStyle\n\n$base"
}

data class LLMProviderModelBinding(
	val provider: String,
	val modelId: String,
)

data class LLMDecisionConfig(
	val endpointUrl: String,
	val model: String,
	val apiToken: String,
	val timeoutMillis: Long,
) {
	internal val routes = AutoRouteCache()
}

data class LLMProviderDefinition(
	val name: String,
	val chatCompletionsUrl: String,
	val responsesUrl: String,
	val anthropicUrl: String,
	val commandCodeUrl: String,
	val googleUrl: String,
	val apiToken: String,
	val models: Map<String, LLMModelConfig>,
	val contextWindow: Int,
	val compact: LLMCompactConfig,
	val balanceRelated: BalanceRelated,
) {
	fun endpoint(protocol: LLMProtocol): String = when (protocol) {
		LLMProtocol.CHAT_COMPLETIONS -> chatCompletionsUrl
		LLMProtocol.RESPONSES -> responsesUrl
		LLMProtocol.ANTHROPIC -> anthropicUrl
		LLMProtocol.GOOGLE -> googleUrl
		LLMProtocol.COMMANDCODE -> commandCodeUrl
	}.also { require(!LLMProvider.isUnavailable(it)) { "${protocol.wireValue} endpoint is unavailable for provider '$name'" } }
}

enum class BalanceStructParse(val provider: String) {
	DEEPSEEK("deepseek"),
	TEAMOROUTER("teamorouter"),
	NONE("none");

	companion object {
		fun fromProvider(provider: String?): BalanceStructParse {
			if (provider.isNullOrBlank()) {
				return NONE
			}

			return entries.firstOrNull {
				it.provider.equals(provider.trim(), ignoreCase = true)
			} ?: NONE
		}
	}
}

data class BalanceRelated(
	val balanceUrl: String?,
	val balanceStruct: BalanceStructParse,
)

data class LLMSummaryConfig(
	val providerName: String,
	val endpointUrl: String,
	val apiToken: String,
	val model: String,
	val contextWindow: Int,
	val protocol: LLMProtocol,
	val thinkingMode: String,
	val pricing: LLMModelPricing? = null,
)

data class LLMCompactConfig(
	val enabled: Boolean = true,
	val triggerTurns: Int = 12,
	val triggerPercent: Int = 70,
	val keepTurns: Int = 4,
	val maxSummaryChars: Int = 8_000,
)

data class LLMImageGenerationConfig(
	val endpointUrl: String = "https://api.openai.com/v1/images/generations",
	val apiToken: String = "",
	val model: String = "gpt-image-2.6-sunburst",
	val size: String = "1024x1024",
	val quality: String = "auto",
	val complexity: String? = null,
	val creditsCost: Int = 25,
	val enabled: Boolean = true,
	val qbotEndpoint: String? = null,
	val qbotToken: String? = null,
	val timeoutSeconds: Long = 15 * 60L,
)

data class LLMProvider(
	val name: String,
	val chatCompletionsUrl: String,
	val responsesUrl: String,
	val anthropicUrl: String,
	val commandCodeUrl: String,
	val apiToken: String,
	val models: Map<String, LLMModelConfig>,
	val fastModel: String,
	val thinkingModel: String,
	val contextWindow: Int,
	val summary: LLMSummaryConfig,
	val compact: LLMCompactConfig,
	val balanceRelated: BalanceRelated,
	val adminUids: Set<Long> = emptySet(),
	val fallback: LLMProvider? = null,
	val fallbackProviders: List<LLMProvider> = emptyList(),
	val imageGeneration: LLMImageGenerationConfig? = null,
	val googleUrl: String = "unavailable",
	val working: Map<String, LLMProviderModelBinding> = emptyMap(),
	val providerDefinitions: Map<String, LLMProviderDefinition> = emptyMap(),
	val selectedModelId: String? = null,
	val selectedMode: String? = null,
	val fallbackProviderNames: List<String> = emptyList(),
	val decision: LLMDecisionConfig? = null,
) {
	fun forMode(mode: String): LLMProvider {
		val normalizedMode = mode.trim().lowercase(Locale.ROOT)
		if (selectedMode == normalizedMode && selectedModelId != null) return this
		val binding = working[normalizedMode]
			?: throw IllegalArgumentException("Unknown LLM working mode '$mode'")
		val definition = providerDefinitions[binding.provider]
			?: throw IllegalArgumentException("LLM provider '${binding.provider}' is not configured")
		require(definition.models.containsKey(binding.modelId)) {
			"LLM provider '${binding.provider}' has no model_id '${binding.modelId}'"
		}
		val routedFallbacks = if (fallbackProviderNames.isEmpty()) {
			fallbackProviders.map { fallbackProvider ->
				val fallbackModelId = when {
					fallbackProvider.selectedModelId != null -> fallbackProvider.selectedModelId
					fallbackProvider.models.containsKey(binding.modelId) -> binding.modelId
					fallbackProvider.models.containsKey(normalizedMode) -> normalizedMode
					else -> throw IllegalArgumentException(
						"Fallback provider '${fallbackProvider.name}' has no model_id '${binding.modelId}' or '$normalizedMode'",
					)
				}
				if (fallbackProvider.selectedModelId != null) {
					fallbackProvider
				} else {
					fallbackProvider.copy(
						selectedModelId = fallbackModelId,
						selectedMode = normalizedMode,
						fallbackProviders = emptyList(),
					)
				}
			}
		} else {
			fallbackProviderNames.map { fallbackName ->
				val fallbackDefinition = providerDefinitions[fallbackName]
					?: throw IllegalArgumentException("Fallback provider '$fallbackName' is not configured")
				val fallbackModelId = when {
					fallbackDefinition.models.containsKey(binding.modelId) -> binding.modelId
					fallbackDefinition.models.containsKey(normalizedMode) -> normalizedMode
					else -> throw IllegalArgumentException(
						"Fallback provider '$fallbackName' has no model_id '${binding.modelId}' or '$normalizedMode'",
					)
				}
				fromDefinition(
					fallbackDefinition,
					fallbackModelId,
					normalizedMode,
					fallbackProviders = emptyList(),
				)
			}
		}
		return fromDefinition(
			definition,
			binding.modelId,
			normalizedMode,
			fallbackProviders = routedFallbacks,
		)
	}

	val mainContextWindow: Int
		get() = contextWindow

	val summaryModel: String
		get() = summary.model

	val summaryContextWindow: Int
		get() = summary.contextWindow

	fun modelName(model: LLMServices.MODELS): String? = modelName(model.alias)

	fun modelName(preset: String): String? = modelConfigOrNull(preset)?.model

	fun modelConfig(preset: String): LLMModelConfig = modelConfigOrNull(preset)
		?: throw IllegalArgumentException("LLM model_id or working mode '$preset' is not configured for provider '$name'")

	fun protocol(preset: String): LLMProtocol = modelConfig(preset).protocol

	fun endpoint(protocol: LLMProtocol): String = when (protocol) {
		LLMProtocol.CHAT_COMPLETIONS -> chatCompletionsUrl
		LLMProtocol.RESPONSES -> responsesUrl
		LLMProtocol.ANTHROPIC -> anthropicUrl
		LLMProtocol.GOOGLE -> googleUrl
		LLMProtocol.COMMANDCODE -> commandCodeUrl
	}.also { require(!isUnavailable(it)) { "${protocol.wireValue} endpoint is unavailable for provider '$name'" } }

	private fun modelConfigOrNull(modelIdOrMode: String): LLMModelConfig? {
		selectedModelId?.let { return models[it] }
		val normalized = modelIdOrMode.trim()
		val binding = working[normalized.lowercase(Locale.ROOT)]
		if (binding != null) {
			return providerDefinitions[binding.provider]?.models?.get(binding.modelId)
		}
		return models[normalized]
	}

	private fun fromDefinition(
		definition: LLMProviderDefinition,
		modelId: String,
		mode: String,
		fallbackProviders: List<LLMProvider>,
	): LLMProvider = copy(
		name = definition.name,
		chatCompletionsUrl = definition.chatCompletionsUrl,
		responsesUrl = definition.responsesUrl,
		anthropicUrl = definition.anthropicUrl,
		commandCodeUrl = definition.commandCodeUrl,
		googleUrl = definition.googleUrl,
		apiToken = definition.apiToken,
		models = definition.models,
		contextWindow = definition.contextWindow,
		compact = definition.compact,
		balanceRelated = definition.balanceRelated,
		fallback = null,
		fallbackProviders = fallbackProviders,
		selectedModelId = modelId,
		selectedMode = mode,
	)

	fun supportsResponses(model: LLMServices.MODELS): Boolean = supportsResponses(model.alias)

	fun supportsResponses(preset: String): Boolean = protocol(preset) == LLMProtocol.RESPONSES

	companion object {
		fun fromEnvironment(): LLMProvider {
			val configPath = Path.of(System.getenv("LLM_PROVIDERS_FILE") ?: "data/llm/providers.json")
			val explicitlySelected = System.getenv("LLM_PROVIDER")?.trim()?.takeIf { it.isNotBlank() }
			return fromConfig(configPath, explicitlySelected)
		}

		fun fromConfig(configPath: Path, explicitlySelected: String? = null): LLMProvider {
			val root = readConfig(configPath)
				?: throw IllegalArgumentException("LLM provider configuration is not found at $configPath")
			val providers = root.getAsJsonObject("providers")
				?: throw IllegalArgumentException("providers is not defined in $configPath")
			require(providers.size() > 0) { "providers must not be empty" }
			val definitions = providers.entrySet().associate { (name, value) ->
				require(value.isJsonObject) { "provider '$name' must be an object" }
				name to readProviderDefinition(name, value.asJsonObject)
			}
			val selectedName = explicitlySelected
				?: root.get("defaultProvider")?.asString?.takeIf { it.isNotBlank() }
				?: providers.keySet().firstOrNull()
				?: throw IllegalArgumentException("provider not found")
			val selectedDefinition = definitions[selectedName]
				?: throw IllegalArgumentException("LLM provider '$selectedName' is not defined in $configPath")
			val working = readWorking(root, selectedName, definitions)
			val fallbackNames = readFallbackProviderNames(root, selectedName, definitions.keys)
			val legacySummary = providers.getAsJsonObject(selectedName)?.getAsJsonObject("summary")
			val summaryObject = root.getAsJsonObject("summary") ?: legacySummary
			val summary = readSummaryConfig(
				summary = summaryObject,
				providerDefinitions = definitions,
				working = working,
				defaultProviderName = selectedName,
			)
			val compactObject = root.getAsJsonObject("compact")
				?: providers.getAsJsonObject(selectedName)?.getAsJsonObject("compact")
			val compact = readCompactConfig(compactObject)
			val imageGeneration = readImageGenerationConfig(
				providers.getAsJsonObject(selectedName),
				root,
			)
			val fastBinding = working.getValue("fast")
			val thinkingBinding = working.getValue("thinking")
			val fastModel = definitions.getValue(fastBinding.provider).models.getValue(fastBinding.modelId).model
			val thinkingModel = definitions.getValue(thinkingBinding.provider).models.getValue(thinkingBinding.modelId).model
			if (root?.has("enableCommandCode") == true) {
				println("[LLM] enableCommandCode is deprecated and ignored")
			}
			return LLMProvider(
				name = selectedDefinition.name,
				chatCompletionsUrl = selectedDefinition.chatCompletionsUrl,
				responsesUrl = selectedDefinition.responsesUrl,
				anthropicUrl = selectedDefinition.anthropicUrl,
				commandCodeUrl = selectedDefinition.commandCodeUrl,
				googleUrl = selectedDefinition.googleUrl,
				apiToken = selectedDefinition.apiToken,
				models = selectedDefinition.models,
				fastModel = fastModel,
				thinkingModel = thinkingModel,
				contextWindow = selectedDefinition.contextWindow,
				summary = summary,
				compact = compact,
				balanceRelated = selectedDefinition.balanceRelated,
				adminUids = readAdminUids(root),
				imageGeneration = imageGeneration,
				working = working,
				providerDefinitions = definitions,
				fallbackProviderNames = fallbackNames,
				decision = readDecisionConfig(root),
			)
		}

		private fun readCommandCodeModels(configured: JsonObject): Map<String, LLMModelConfig> {
			val models = readModels(configured, "commandcode")
			require(models.isNotEmpty()) { "providers.commandcode.models must not be empty" }
			models.forEach { (modelId, model) ->
				require(model.protocol == LLMProtocol.COMMANDCODE) {
					"commandcode model '$modelId' must use commandcode protocol"
				}
				require(model.pricing != null) { "commandcode model '$modelId' requires pricing" }
			}
			return models
		}

		private fun readProviderDefinition(name: String, configured: JsonObject): LLMProviderDefinition {
			val models = if (name == "commandcode") readCommandCodeModels(configured) else readModels(configured, name)
			val balanceUrl = configured.get("balanceUrl")?.takeIf { !it.isJsonNull }?.asString
				?.takeUnless(::isUnavailable)
			return LLMProviderDefinition(
				name = name,
				chatCompletionsUrl = readEndpoint(configured, name, LLMProtocol.CHAT_COMPLETIONS),
				responsesUrl = readEndpoint(configured, name, LLMProtocol.RESPONSES),
				anthropicUrl = readEndpoint(configured, name, LLMProtocol.ANTHROPIC),
				commandCodeUrl = readEndpoint(configured, name, LLMProtocol.COMMANDCODE),
				googleUrl = readEndpoint(configured, name, LLMProtocol.GOOGLE),
				apiToken = readToken(configured, name),
				models = models,
				contextWindow = readContextWindow(configured, "contextWindow", DEFAULT_CONTEXT_WINDOW),
				compact = readCompactConfig(configured.getAsJsonObject("compact")),
				balanceRelated = BalanceRelated(
					balanceUrl = balanceUrl,
					balanceStruct = BalanceStructParse.fromProvider(name),
				),
			)
		}

		private fun readSummaryConfig(
			summary: JsonObject?,
			providerDefinitions: Map<String, LLMProviderDefinition>,
			working: Map<String, LLMProviderModelBinding>,
			defaultProviderName: String,
		): LLMSummaryConfig {
			val defaultBinding = working.getValue("fast")
			val providerName = summary?.get("provider")?.asString?.trim()?.takeIf { it.isNotBlank() }
				?: if (summary == null) defaultBinding.provider else defaultProviderName
			val provider = providerDefinitions[providerName]
				?: throw IllegalArgumentException("summary provider '$providerName' is not defined")
			val configuredModelId = summary?.get("model_id")?.asString?.trim()?.takeIf { it.isNotBlank() }
				?: summary?.get("model")?.asString?.trim()?.takeIf { it.isNotBlank() }
			val modelId = configuredModelId
				?: defaultBinding.modelId.takeIf { defaultBinding.provider == providerName }
				?: provider.models.keys.firstOrNull { it == "fast" }
				?: throw IllegalArgumentException("summary.model_id is required for provider '$providerName'")
			val model = provider.models[modelId]
				?: throw IllegalArgumentException("summary model_id '$modelId' is not declared in provider '$providerName' models")
			return LLMSummaryConfig(
				providerName = providerName,
				endpointUrl = provider.endpoint(model.protocol),
				apiToken = provider.apiToken,
				model = model.model,
				contextWindow = readContextWindow(summary, "contextWindow", provider.contextWindow),
				protocol = model.protocol,
				thinkingMode = model.thinkingMode,
				pricing = model.pricing,
			)
		}

		private fun readModels(configured: JsonObject, providerName: String): Map<String, LLMModelConfig> {
			val endpoints = LLMProtocol.entries.associateWith { readEndpoint(configured, providerName, it) }
			require(!configured.has("responsesModels")) { "provider '$providerName': replace responsesModels with models.<preset>.protocol" }
			val models = configured.getAsJsonObject("models")
				?: throw IllegalArgumentException("models not defined in provider '$providerName'")
			require(models.size() > 0) { "provider '$providerName' models must not be empty" }
			val parsedModels = LinkedHashMap<String, LLMModelConfig>()
			models.entrySet().forEach { (rawModelId, value) ->
				val modelId = rawModelId.trim()
				require(modelId.isNotBlank()) { "Empty model_id in provider '$providerName'" }
				require(!parsedModels.containsKey(modelId)) { "Duplicate model_id '$modelId' in provider '$providerName'" }
				require(value.isJsonObject) { "provider '$providerName' model '$modelId' must declare model and protocol" }
				val obj = value.asJsonObject
				val model = obj.get("model")?.asString?.trim().orEmpty()
				require(model.isNotBlank()) { "provider '$providerName' model '$modelId' has no model name" }
				val protocol = LLMProtocol.parse(obj.get("protocol")?.asString
					?: throw IllegalArgumentException("provider '$providerName' model '$modelId' has no protocol"))
				require(!isUnavailable(endpoints.getValue(protocol))) {
					"provider '$providerName' model '$modelId' selects unavailable ${protocol.endpointKey}"
				}
				val thinkingMode = obj.get("thinkingMode")?.asString ?: "enabled"
				require(thinkingMode in setOf("enabled", "adaptive", "disabled")) { "Invalid thinkingMode for '$providerName/$modelId'" }
				val conversationStyle = obj.get("conversationStyle")?.takeUnless { it.isJsonNull }?.let { style ->
					require(style.isJsonPrimitive && style.asJsonPrimitive.isString) {
						"conversationStyle must be a string for '$providerName/$modelId'"
					}
					style.asString.trim().ifBlank { null }
				}
				val reasoning = obj.getAsJsonObject("reasoning")
				val defaultEffort = reasoning?.get("defaultEffort")?.asString?.let(::parseReasoningEffort)
				val maxEffort = reasoning?.get("maxEffort")?.asString?.let(::parseReasoningEffort)
				require(defaultEffort == null || maxEffort == null || defaultEffort.ordinal <= maxEffort.ordinal) {
					"reasoning.defaultEffort cannot exceed reasoning.maxEffort for '$providerName/$modelId'"
				}
				parsedModels[modelId] = LLMModelConfig(
					model = model,
					protocol = protocol,
					thinkingMode = thinkingMode,
					pricing = obj.getAsJsonObject("pricing")?.let(LLMModelPricing::fromJson),
					defaultReasoningEffort = defaultEffort,
					maxReasoningEffort = maxEffort,
					conversationStyle = conversationStyle,
				)
			}
			return parsedModels
		}

		private fun readWorking(
			root: JsonObject,
			defaultProviderName: String,
			providerDefinitions: Map<String, LLMProviderDefinition>,
		): Map<String, LLMProviderModelBinding> {
			val rawWorking = root.getAsJsonObject("working")
			val working = when {
				rawWorking != null -> {
					require(!root.has("routes")) { "Use working instead of routes, not both" }
					val modes = setOf("fast", "thinking")
					require(rawWorking.keySet() == modes) { "working must define exactly fast and thinking" }
					modes.associateWith { mode ->
						val rawBinding = rawWorking.get(mode)
						require(rawBinding != null && rawBinding.isJsonObject) {
							"working.$mode must define provider and model_id"
						}
						val binding = rawBinding.asJsonObject
						val provider = binding.get("provider")?.asString?.trim().orEmpty()
						val modelId = binding.get("model_id")?.asString?.trim().orEmpty()
						require(provider.isNotBlank()) { "working.$mode.provider is required" }
						require(modelId.isNotBlank()) { "working.$mode.model_id is required" }
						LLMProviderModelBinding(provider, modelId)
					}
				}
				root.getAsJsonObject("routes") != null -> {
					println("[LLM] routes is deprecated; use working.<mode>.provider and model_id")
					val routes = root.getAsJsonObject("routes")
					setOf("fast", "thinking").associateWith { mode ->
						val provider = routes?.get(mode)?.asString?.trim()?.takeIf { it.isNotBlank() }
							?: defaultProviderName
						LLMProviderModelBinding(provider, mode)
					}
				}
				else -> {
					println("[LLM] legacy model presets are active; define working.fast and working.thinking")
					mapOf(
						"fast" to LLMProviderModelBinding(defaultProviderName, "fast"),
						"thinking" to LLMProviderModelBinding(defaultProviderName, "thinking"),
					)
				}
			}
			working.forEach { (mode, binding) ->
				val definition = providerDefinitions[binding.provider]
					?: throw IllegalArgumentException("working.$mode references unknown provider '${binding.provider}'")
				require(definition.models.containsKey(binding.modelId)) {
					"working.$mode references unknown model_id '${binding.modelId}' in provider '${binding.provider}'"
				}
			}
			return working
		}

		private fun readFallbackProviderNames(
			root: JsonObject,
			selectedProviderName: String,
			providerNames: Set<String>,
		): List<String> {
			val rawFallbacks = root.get("fallbackProviders")?.takeUnless { it.isJsonNull } ?: return emptyList()
			require(rawFallbacks.isJsonArray) { "fallbackProviders must be an array of provider names" }
			val names = rawFallbacks.asJsonArray.map { item ->
				require(item.isJsonPrimitive && item.asJsonPrimitive.isString && item.asString.isNotBlank()) {
					"fallbackProviders entries must be provider names"
				}
				item.asString.trim()
			}
			require(names.distinct().size == names.size && selectedProviderName !in names) {
				"Duplicate fallback provider"
			}
			names.forEach { name ->
				require(name in providerNames) { "Fallback provider '$name' is not defined" }
			}
			return names
		}

		private fun readDecisionConfig(root: JsonObject): LLMDecisionConfig? {
			val configured = root.getAsJsonObject("decision") ?: return null
			val token = readTokenValue(configured)
			require(token.isNotBlank()) { "decision requires token or tokenFile" }
			val endpointUrl = configured.get("endpointUrl")?.asString?.trim()
				?.takeIf { it.isNotBlank() } ?: DEFAULT_DECISIONS_URL
			val uri = runCatching { URI(endpointUrl) }.getOrNull()
			require(uri != null && uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank()) {
				"decision.endpointUrl must be an HTTP URL"
			}
			val model = configured.get("model")?.asString?.trim().orEmpty()
			require(model.isNotBlank()) { "decision.model is required" }
			val timeoutSeconds = readLong(configured, "timeoutSeconds", DEFAULT_DECISIONS_TIMEOUT_SECONDS)
				.also { require(it in 1..30) { "decision.timeoutSeconds must be between 1 and 30" } }
			return LLMDecisionConfig(
				endpointUrl = endpointUrl,
				model = model,
				apiToken = token,
				timeoutMillis = timeoutSeconds * 1000L,
			)
		}

		private fun parseReasoningEffort(value: String): LLMReasoningEffort = when (value.trim().lowercase(Locale.ROOT)) {
			"none" -> LLMReasoningEffort.NONE
			"low" -> LLMReasoningEffort.LOW
			"medium" -> LLMReasoningEffort.MEDIUM
			"high", "xhigh" -> LLMReasoningEffort.HIGH
			"max" -> LLMReasoningEffort.MAX
			else -> throw IllegalArgumentException("reasoning effort must be none, low, medium, high, xhigh or max")
		}

		fun isUnavailable(value: String): Boolean = value.trim().lowercase(Locale.ROOT) in setOf("unavaliable", "unavailable")

		private fun readEndpoint(configured: JsonObject, providerName: String, protocol: LLMProtocol): String {
			val value = (configured.get(protocol.endpointKey)
				?: if (protocol == LLMProtocol.ANTHROPIC) configured.get("antrophicUrl") else null)
				?.asString?.trim()
				?: if (protocol in setOf(LLMProtocol.GOOGLE, LLMProtocol.COMMANDCODE)) "unavailable" else
					throw IllegalArgumentException("${protocol.endpointKey} not defined in provider '$providerName'")
			if (!isUnavailable(value)) {
				val uri = runCatching { URI(value) }.getOrNull()
				require(uri != null && uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank()) {
					"Invalid ${protocol.endpointKey} in provider '$providerName'; use an HTTP URL or unavaliable"
				}
			}
			return value
		}

		private fun readToken(configured: JsonObject, providerName: String): String =
			configured.get("token")?.asString?.takeIf { it.isNotBlank() }
				?: configured.get("tokenFile")?.asString?.let { tokenFile ->
					runCatching { Files.readString(Path.of(tokenFile)).trim() }.getOrDefault("")
				} ?: throw Exception("token param not found in provider $providerName")

		private fun readCompactConfig(compact: JsonObject?): LLMCompactConfig {
			return LLMCompactConfig(
				enabled = readBoolean(compact, "enabled", true),
				triggerTurns = readInt(compact, "triggerTurns", DEFAULT_COMPACT_TRIGGER_TURNS).also {
					require(it in 1..30) { "compact.triggerTurns must be between 1 and 30" }
				},
				triggerPercent = readInt(compact, "triggerPercent", DEFAULT_COMPACT_TRIGGER_PERCENT).also {
					require(it in 10..95) { "compact.triggerPercent must be between 10 and 95" }
				},
				keepTurns = readInt(compact, "keepTurns", DEFAULT_COMPACT_KEEP_TURNS).also {
					require(it in 1..30) { "compact.keepTurns must be between 1 and 30" }
				},
				maxSummaryChars = readInt(compact, "maxSummaryChars", DEFAULT_COMPACT_MAX_SUMMARY_CHARS).also {
					require(it >= 500) { "compact.maxSummaryChars must be at least 500" }
				},
			)
		}

		private fun readContextWindow(configured: JsonObject?, key: String, defaultValue: Int): Int {
			val value = readInt(configured, key, defaultValue)
			if (value <= 0) {
				throw IllegalArgumentException("$key must be greater than zero")
			}
			return value
		}

		private fun readInt(configured: JsonObject?, key: String, defaultValue: Int): Int {
			val configuredValue = configured?.get(key)?.takeIf { !it.isJsonNull } ?: return defaultValue
			return configuredValue.asString.trim().toIntOrNull()
				?: throw IllegalArgumentException("$key must be an integer")
		}

		private fun readLong(configured: JsonObject?, key: String, defaultValue: Long): Long {
			val configuredValue = configured?.get(key)?.takeIf { !it.isJsonNull } ?: return defaultValue
			return configuredValue.asString.trim().toLongOrNull()
				?: throw IllegalArgumentException("$key must be a long integer")
		}

		private fun readBoolean(configured: JsonObject?, key: String, defaultValue: Boolean): Boolean {
			val configuredValue = configured?.get(key)?.takeIf { !it.isJsonNull } ?: return defaultValue
			return configuredValue.asString.trim().lowercase(Locale.ROOT).toBooleanStrictOrNull()
				?: throw IllegalArgumentException("$key must be true or false")
		}

		private fun readAdminUids(root: JsonObject?): Set<Long> {
			val raw = root?.get("adminUids")?.takeIf { !it.isJsonNull } ?: return emptySet()
			require(raw.isJsonArray) { "adminUids must be an array of QQ UIDs" }
			return raw.asJsonArray.mapTo(LinkedHashSet()) { element ->
				val text = if (element.isJsonPrimitive) element.asString.trim() else ""
				text.toLongOrNull() ?: throw IllegalArgumentException("adminUids entries must be QQ UID numbers")
			}
		}

		private fun readImageGenerationConfig(configured: JsonObject?, root: JsonObject?): LLMImageGenerationConfig? {
			val obj = configured?.getAsJsonObject("imageGeneration")
				?: root?.getAsJsonObject("imageGeneration")
				?: return null
			val token = readTokenValue(obj, "token", "tokenFile")
			val endpointUrl = obj.get("endpointUrl")?.asString?.trim()?.takeIf { it.isNotBlank() }
				?: "https://api.openai.com/v1/images/generations"
			val model = normalizeImageGenerationModel(
				obj.get("model")?.asString?.trim()?.takeIf { it.isNotBlank() } ?: "gpt-image-2.6-sunburst"
			)
			val size = obj.get("size")?.asString?.trim()?.takeIf { it.isNotBlank() } ?: "1024x1024"
			val quality = obj.get("quality")?.asString?.trim()?.takeIf { it.isNotBlank() } ?: "auto"
			val complexity = obj.get("complexity")?.asString?.trim()?.takeIf { it.isNotBlank() }
			val creditsCost = readInt(obj, "creditsCost", 25)
			val enabled = readBoolean(obj, "enabled", true)
			val qbotEndpoint = obj.get("qbotEndpoint")?.asString?.trim()?.takeIf { it.isNotBlank() }
			val qbotToken = readTokenValue(obj, "qbotToken", "qbotTokenFile").takeIf { it.isNotBlank() }
			val timeoutSeconds = readLong(obj, "timeoutSeconds", 15 * 60L).coerceAtLeast(30L)
			return LLMImageGenerationConfig(
				endpointUrl = endpointUrl,
				apiToken = token,
				model = model,
				size = size,
				quality = quality,
				complexity = complexity,
				creditsCost = creditsCost,
				enabled = enabled,
				qbotEndpoint = qbotEndpoint,
				qbotToken = qbotToken,
				timeoutSeconds = timeoutSeconds,
			)
		}

		private fun readTokenValue(
			configured: JsonObject,
			tokenKey: String = "token",
			tokenFileKey: String = "tokenFile",
		): String {
			val direct = configured.get(tokenKey)?.asString?.takeIf { it.isNotBlank() }
			if (direct != null) return direct
			val path = configured.get(tokenFileKey)?.asString?.takeIf { it.isNotBlank() } ?: return ""
			val expanded = if (path == "~") System.getProperty("user.home")
				else if (path.startsWith("~/")) System.getProperty("user.home") + path.removePrefix("~") else path
			val raw = runCatching { Files.readString(Path.of(expanded)).trim() }.getOrNull() ?: return ""
			val token = if (raw.startsWith("{")) runCatching {
				JsonParser.parseString(raw).asJsonObject.get("apiKey")?.asString
			}.getOrNull() else raw
			return token.orEmpty()
		}

		private const val DEFAULT_CONTEXT_WINDOW = 524_288
		private const val DEFAULT_COMPACT_TRIGGER_TURNS = 12
		private const val DEFAULT_COMPACT_TRIGGER_PERCENT = 70
		private const val DEFAULT_COMPACT_KEEP_TURNS = 4
		private const val DEFAULT_COMPACT_MAX_SUMMARY_CHARS = 8_000
		private const val DEFAULT_DECISIONS_URL = "https://api.openai.com/v1/decisions"
		private const val DEFAULT_DECISIONS_TIMEOUT_SECONDS = 8L

		private fun readConfig(path: Path): JsonObject? {
			if (!Files.isRegularFile(path)) return null
			return try {
				JsonParser.parseString(Files.readString(path)).asJsonObject
			} catch (error: Exception) {
				throw IllegalStateException("Invalid LLM provider configuration: $path", error)
			}
		}

	}
}
