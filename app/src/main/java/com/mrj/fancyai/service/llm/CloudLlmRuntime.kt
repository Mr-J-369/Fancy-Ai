package com.mrj.fancyai.service.llm

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import com.mrj.fancyai.util.AppLog
import com.mrj.fancyai.util.PrivateHttp
import com.mrj.fancyai.util.PrivateHttp.requiredBaseUrl
import com.mrj.fancyai.util.PrivateHttp.routePrivateHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal data class CloudLlmDelta(
    val text: String = "",
    val reasoning: String = "",
    val toolCall: String = "",
)

internal data class CloudModelInfo(
    val id: String,
    val supportedParameters: Set<String> = emptySet(),
    val supportsVision: Boolean = false,
    /** Reported context window in tokens. Null when the provider does not report one. */
    val contextLength: Int? = null,
    /** USD per 1M input/output tokens, normalized across providers. Null when unreported. */
    val priceInput: Double? = null,
    val priceOutput: Double? = null,
)

/** One OpenAI-compatible HTTP path for DeepInfra, OpenRouter, and user-supplied endpoints. */
internal class CloudLlmRuntime {
    private val activeCall = AtomicReference<Call?>()
    private val client = PrivateHttp.apiClient.newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    fun stream(
        config: LlmSessionConfig,
        input: LlmInput,
        thinking: Boolean,
        filesDir: File? = null,
    ): Flow<CloudLlmDelta> = flow {
        val payload = requestPayload(config, input, thinking, filesDir)
        val request = requestBuilder(config, chatUrl(config))
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val call = client.newCall(request)
        check(activeCall.compareAndSet(null, call)) { "A cloud generation is already active" }
        currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        val started = SystemClock.elapsedRealtime()
        AppLog.write(android.util.Log.INFO, "CloudLLM", "Generation started provider=${config.cloudProvider} history=${config.history.size} thinking=$thinking")
        var decodedRef: StreamResponse? = null
        try {
            call.execute().use { response ->
                AppLog.write(android.util.Log.INFO, "CloudLLM", "HTTP status=${response.code}")
                if (!response.isSuccessful) {
                    val detail = response.body.string().take(MAX_ERROR_CHARS)
                    throw httpFailure(response.code, detail)
                }
                val source = response.body.source()
                val decoded = StreamResponse(started).also { decodedRef = it }
                while (!source.exhausted()) {
                    currentCoroutineContext().ensureActive()
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith(SSE_DATA_PREFIX)) continue
                    val data = line.removePrefix(SSE_DATA_PREFIX).trim()
                    if (data.isEmpty()) continue
                    if (data == SSE_DONE) break
                    decoded.accept(data)?.let { emit(it) }
                }
                emit(decoded.finish())
            }
        } catch (failure: IOException) {
            decodedRef?.finish()?.takeIf { it.text.isNotEmpty() || it.reasoning.isNotEmpty() || it.toolCall.isNotEmpty() }?.let { delta -> emit(delta) }
            if (call.isCanceled()) {
                AppLog.write(android.util.Log.INFO, "CloudLLM", "Generation cancelled")
                throw CancellationException("Cloud generation cancelled").also { it.initCause(failure) }
            }
            AppLog.write(android.util.Log.ERROR, "CloudLLM", "Network failure", failure)
            throw LlmEngineException(
                LlmError.NETWORK,
                "The cloud provider could not be reached",
                failure,
            )
        } catch (cancelled: CancellationException) {
            AppLog.write(android.util.Log.INFO, "CloudLLM", "Generation cancelled")
            throw cancelled
        } catch (failure: Exception) {
            AppLog.write(android.util.Log.ERROR, "CloudLLM", "Generation failed error=${(failure as? LlmEngineException)?.error}", failure)
            throw failure
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }.flowOn(Dispatchers.IO)

    /** Decodes one response and owns its emitted-character counts and terminal status. */
    private class StreamResponse(private val started: Long) {
        private var textCharacters = 0
        private var reasoningCharacters = 0
        private var promptTokens = 0
        private var completionTokens = 0
        private val pendingText = StringBuilder()
        private var inlineReasoning = false
        private class ToolCallAcc(
            var id: String = "",
            var name: String = "",
            val arguments: StringBuilder = StringBuilder(),
        )
        private val accumulatedToolCalls = mutableListOf<ToolCallAcc>()

        fun accept(data: String): CloudLlmDelta? {
            val frame = runCatching { Json.parseToJsonElement(data).jsonObject }
                .getOrElse {
                    throw LlmEngineException(
                        LlmError.NETWORK,
                        "The provider returned an invalid streaming frame",
                        it,
                    )
                }
            providerError(frame)?.let { detail ->
                throw LlmEngineException(
                    error = classifyProviderFailure(0, detail),
                    message = detail.ifBlank { "The provider rejected the request" },
                )
            }
            (frame["usage"] as? JsonObject)?.let { usage ->
                promptTokens = usage.intFieldOrNull("prompt_tokens") ?: promptTokens
                completionTokens = usage.intFieldOrNull("completion_tokens") ?: completionTokens
            }
            val choice = ((frame["choices"] as? JsonArray)?.firstOrNull() as? JsonObject) ?: return null
            val delta = (choice["delta"] as? JsonObject) ?: (choice["message"] as? JsonObject) ?: return null
            val toolCalls = (delta["tool_calls"] as? JsonArray)
                ?: ((choice["message"] as? JsonObject)?.get("tool_calls") as? JsonArray)
            toolCalls?.forEach { item ->
                val callObj = item as? JsonObject ?: return@forEach
                val explicitIdx = (callObj["index"] as? JsonPrimitive)?.intOrNull
                val explicitId = (callObj["id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }
                val function = callObj["function"] as? JsonObject
                val incomingName = (function?.get("name") as? JsonPrimitive)?.contentOrNull
                    ?: (callObj["name"] as? JsonPrimitive)?.contentOrNull

                val call: ToolCallAcc = when {
                    explicitIdx != null -> {
                        while (accumulatedToolCalls.size <= explicitIdx) {
                            accumulatedToolCalls.add(ToolCallAcc())
                        }
                        accumulatedToolCalls[explicitIdx]
                    }
                    explicitId != null && accumulatedToolCalls.any { it.id == explicitId } -> {
                        accumulatedToolCalls.first { it.id == explicitId }
                    }
                    accumulatedToolCalls.isEmpty() -> {
                        ToolCallAcc().also { accumulatedToolCalls.add(it) }
                    }
                    !incomingName.isNullOrEmpty() && accumulatedToolCalls.last().name.isNotEmpty() &&
                        accumulatedToolCalls.last().name != incomingName && accumulatedToolCalls.last().arguments.isNotEmpty() -> {
                        ToolCallAcc().also { accumulatedToolCalls.add(it) }
                    }
                    else -> {
                        accumulatedToolCalls.last()
                    }
                }

                if (explicitId != null && call.id.isEmpty()) {
                    call.id = explicitId
                }
                if (!incomingName.isNullOrEmpty()) {
                    if (call.name.isEmpty()) {
                        call.name = incomingName
                    } else if (call.name != incomingName && !call.name.contains(incomingName)) {
                        call.name += incomingName
                    }
                }
                val rawArgs = function?.get("arguments")
                    ?: callObj["arguments"]
                    ?: callObj["args"]
                    ?: function?.get("input")
                when (rawArgs) {
                    is JsonPrimitive -> rawArgs.contentOrNull?.let { call.arguments.append(it) }
                    is JsonObject -> {
                        if (call.arguments.isEmpty()) call.arguments.append(rawArgs.toString())
                        else call.arguments.clear().append(rawArgs.toString())
                    }
                    else -> Unit
                }
            }

            val funcCallObj = (delta["function_call"] as? JsonObject)
                ?: ((choice["message"] as? JsonObject)?.get("function_call") as? JsonObject)
            if (funcCallObj != null) {
                if (accumulatedToolCalls.isEmpty()) accumulatedToolCalls.add(ToolCallAcc())
                val call = accumulatedToolCalls.last()
                (funcCallObj["name"] as? JsonPrimitive)?.contentOrNull?.let { incomingName ->
                    if (call.name.isEmpty()) call.name = incomingName
                    else if (call.name != incomingName && !call.name.contains(incomingName)) call.name += incomingName
                }
                when (val rawArgs = funcCallObj["arguments"]) {
                    is JsonPrimitive -> rawArgs.contentOrNull?.let { call.arguments.append(it) }
                    is JsonObject -> {
                        if (call.arguments.isEmpty()) call.arguments.append(rawArgs.toString())
                        else call.arguments.clear().append(rawArgs.toString())
                    }
                    else -> Unit
                }
            }

            pendingText.append(contentText(delta["content"]) + contentText(delta["refusal"]))
            val text = StringBuilder()
            val reasoning = StringBuilder(reasoningText(delta))
            while (pendingText.isNotEmpty()) {
                val marker = if (inlineReasoning) "</think>" else "<think>"
                if (pendingText.startsWith(marker, ignoreCase = true)) {
                    pendingText.delete(0, marker.length)
                    inlineReasoning = !inlineReasoning
                } else if (marker.startsWith(pendingText.toString(), ignoreCase = true)) {
                    break
                } else {
                    (if (inlineReasoning) reasoning else text).append(pendingText[0])
                    pendingText.deleteCharAt(0)
                }
            }
            textCharacters += text.length
            reasoningCharacters += reasoning.length
            return if (text.isEmpty() && reasoning.isEmpty()) null else CloudLlmDelta(text = text.toString(), reasoning = reasoning.toString())
        }

        fun finish(): CloudLlmDelta {
            AppLog.write(android.util.Log.INFO, "CloudLLM", "Stream ended textChars=$textCharacters reasoningChars=$reasoningCharacters usagePrompt=$promptTokens usageCompletion=$completionTokens elapsedMs=${SystemClock.elapsedRealtime() - started}")
            val toolCallJson = if (accumulatedToolCalls.isNotEmpty()) {
                val validCalls = accumulatedToolCalls.filter { it.name.isNotBlank() }
                if (validCalls.isNotEmpty()) {
                    buildJsonArray {
                        validCalls.forEach { call ->
                            val args = call.arguments.toString().trim().ifEmpty { "{}" }
                            add(
                                buildJsonObject {
                                    put("id", call.id.ifEmpty { "call_${SystemClock.elapsedRealtime()}" })
                                    put("name", call.name)
                                    put("arguments", args)
                                },
                            )
                        }
                    }.toString()
                } else ""
            } else ""
            return if (inlineReasoning) CloudLlmDelta(reasoning = pendingText.toString(), toolCall = toolCallJson)
            else CloudLlmDelta(text = pendingText.toString(), toolCall = toolCallJson)
        }
    }

    suspend fun fetchModels(
        provider: CloudProvider,
        apiKey: String,
        baseUrl: String,
    ): List<CloudModelInfo> = withContext(Dispatchers.IO) {
        val config = LlmSessionConfig(
            modelPath = "",
            cpuThreads = 0,
            contextTokens = 0,
            speculativeDecoding = false,
            systemInstruction = "",
            openingMessage = "",
            history = emptyList(),
            historyLimit = 0,
            temperature = 1f,
            topK = 64,
            topP = 0.95f,
            maxOutputTokens = 0,
            repetitionPenalty = 1f,
            presencePenalty = 0f,
            frequencyPenalty = 0f,
            penaltyWindow = 0,
            noRepeatNgramSize = 0,
            noRepeatNgramWindow = 0,
            runtime = LlmRuntime.CLOUD,
            cloudProvider = provider,
            cloudApiKey = apiKey,
            cloudBaseUrl = baseUrl,
        )
        val request = requestBuilder(config, modelsUrl(config)).get().build()
        val call = client.newCall(request)
        currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            call.execute().use { response ->
                val body = response.body.string()
                if (!response.isSuccessful) throw httpFailure(response.code, body.take(MAX_ERROR_CHARS))
                modelInfos(body, provider)
            }
        } catch (failure: IOException) {
            if (call.isCanceled()) {
                throw CancellationException("Model request cancelled").also { it.initCause(failure) }
            }
            throw LlmEngineException(
                LlmError.NETWORK,
                "The provider model list could not be reached",
                failure,
            )
        }
    }

    fun cancel() {
        activeCall.get()?.cancel()
    }

    companion object {
        private const val DEEPINFRA_CHAT = "https://api.deepinfra.com/v1/openai/chat/completions"
        private const val DEEPINFRA_MODELS = "https://api.deepinfra.com/v1/models"
        private const val OPENROUTER_CHAT = "https://openrouter.ai/api/v1/chat/completions"
        private const val OPENROUTER_MODELS = "https://openrouter.ai/api/v1/models"
        private const val OPENROUTER_REFERER = "https://fancyai-os.com"
        private const val OPENROUTER_TITLE = "Fancy AI"
        private const val NANOGPT_CHAT = "https://api.nano-gpt.com/api/v1/chat/completions"
        private const val NANOGPT_MODELS = "https://api.nano-gpt.com/api/v1/models?detailed=true"
        private const val KILO_CHAT = "https://api.kilo.ai/api/gateway/chat/completions"
        private const val KILO_MODELS = "https://api.kilo.ai/api/gateway/models"
        private const val POLLINATIONS_CHAT = "https://text.pollinations.ai/openai/chat/completions"
        private const val SSE_DATA_PREFIX = "data:"
        private const val SSE_DONE = "[DONE]"
        private const val MAX_ERROR_CHARS = 600
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val PORTABLE_GENERATION_FIELDS = setOf(
            "temperature",
            "top_p",
            "max_tokens",
            "presence_penalty",
            "frequency_penalty",
        )
        private val DEEPINFRA_GENERATION_FIELDS = PORTABLE_GENERATION_FIELDS + setOf(
            "top_k",
            "min_p",
            "repetition_penalty",
        )
        private val GENERATION_FIELDS = DEEPINFRA_GENERATION_FIELDS + "max_completion_tokens"
        internal fun generationParameters(
            provider: CloudProvider,
            reported: Set<String>? = null,
        ): Set<String> = when (provider) {
            CloudProvider.DEEPINFRA, CloudProvider.NANOGPT -> DEEPINFRA_GENERATION_FIELDS
            CloudProvider.OPENROUTER -> reported.orEmpty().intersect(GENERATION_FIELDS)
            CloudProvider.CUSTOM, CloudProvider.HARNESS -> PORTABLE_GENERATION_FIELDS + "tools"
        }

        internal fun modelInfos(body: String, provider: CloudProvider): List<CloudModelInfo> {
            val root = runCatching { Json.parseToJsonElement(body) }
                .getOrElse { throw LlmEngineException(LlmError.NETWORK, "Invalid model list", it) }
            val models = when (root) {
                is JsonArray -> root.jsonArray
                is JsonObject -> (root.jsonObject["data"] ?: root.jsonObject["models"])
                    ?.takeIf { it is JsonArray }?.jsonArray
                else -> null
            } ?: throw LlmEngineException(LlmError.NETWORK, "Invalid model list")
            val list = models.asSequence()
                .mapNotNull { item ->
                    (item as? JsonObject)?.let { model ->
                        if (!isChatModel(model, provider)) return@mapNotNull null
                        val id = model.string("id") ?: model.string("model_id") ?: model.string("model_name")
                        id?.trim()?.removePrefix("models/")?.takeIf(String::isNotEmpty)?.let { cleanId ->
                            val metadata = model["metadata"]?.takeIf { it is JsonObject }?.jsonObject
                            val (inputPrice, outputPrice) = parsePricing(model, metadata, provider)
                            CloudModelInfo(
                                id = cleanId,
                                supportsVision = parseVisionSupport(model, metadata, provider),
                                supportedParameters = (model["supported_parameters"] as? JsonArray)
                                    ?.asSequence()
                                    ?.mapNotNull { parameter ->
                                        (parameter as? JsonPrimitive)?.contentOrNull
                                    }
                                    ?.toSet()
                                    .orEmpty(),
                                contextLength = when (provider) {
                                    CloudProvider.OPENROUTER, CloudProvider.NANOGPT -> model.intFieldOrNull("context_length")
                                    CloudProvider.DEEPINFRA -> metadata?.intFieldOrNull("context_length")
                                    CloudProvider.HARNESS -> model.intFieldOrNull("context_length") ?: 128000
                                    CloudProvider.CUSTOM -> null
                                },
                                priceInput = inputPrice,
                                priceOutput = outputPrice,
                            )
                        }
                    }
                }
                .distinctBy(CloudModelInfo::id)
                .sortedBy(CloudModelInfo::id)
                .toMutableList()

            if (provider == CloudProvider.HARNESS) {
                if (list.none { it.id == "kilo-auto/free" }) {
                    list.add(0, CloudModelInfo("kilo-auto/free", supportedParameters = setOf("max_tokens", "temperature", "tools"), contextLength = 256000, priceInput = 0.0, priceOutput = 0.0))
                }
                if (list.none { it.id == "openai-fast" }) {
                    list.add(CloudModelInfo("openai-fast", supportedParameters = setOf("max_tokens", "temperature", "tools"), contextLength = 32000, priceInput = 0.0, priceOutput = 0.0))
                }
            }
            return list.distinctBy(CloudModelInfo::id)
        }

        private fun parseVisionSupport(model: JsonObject, metadata: JsonObject?, provider: CloudProvider): Boolean =
            when (provider) {
                CloudProvider.OPENROUTER -> model["architecture"]?.takeIf { it is JsonObject }
                    ?.jsonObject?.get("input_modalities")?.takeIf { it is JsonArray }
                    ?.jsonArray?.contains(JsonPrimitive("image")) == true
                CloudProvider.NANOGPT -> ((model["capabilities"] as? JsonObject)?.get("vision") as? JsonPrimitive)?.booleanOrNull == true ||
                    (model["architecture"] as? JsonObject)?.get("input_modalities")?.takeIf { it is JsonArray }
                        ?.jsonArray?.contains(JsonPrimitive("image")) == true
                CloudProvider.DEEPINFRA -> metadata
                    ?.get("tags")?.takeIf { it is JsonArray }
                    ?.jsonArray?.any { it == JsonPrimitive("vision") || it == JsonPrimitive("vlm") } == true
                CloudProvider.HARNESS -> (model["architecture"] as? JsonObject)?.get("input_modalities")?.let { it as? JsonArray }?.any { (it as? JsonPrimitive)?.contentOrNull == "image" } == true
                CloudProvider.CUSTOM -> false
            }

        private fun parsePricing(model: JsonObject, metadata: JsonObject?, provider: CloudProvider): Pair<Double?, Double?> =
            when (provider) {
                CloudProvider.OPENROUTER -> {
                    val pricing = model["pricing"]?.takeIf { it is JsonObject }?.jsonObject
                    (pricing?.doubleFieldOrNull("prompt")?.let { it * 1_000_000 }) to
                        (pricing?.doubleFieldOrNull("completion")?.let { it * 1_000_000 })
                }
                CloudProvider.NANOGPT -> {
                    // NanoGPT reports per-million prices already.
                    val pricing = model["pricing"]?.takeIf { it is JsonObject }?.jsonObject
                    pricing?.doubleFieldOrNull("prompt") to pricing?.doubleFieldOrNull("completion")
                }
                CloudProvider.DEEPINFRA -> {
                    val pricing = metadata?.get("pricing")?.takeIf { it is JsonObject }?.jsonObject
                    pricing?.doubleFieldOrNull("input_tokens") to pricing?.doubleFieldOrNull("output_tokens")
                }
                CloudProvider.HARNESS -> 0.0 to 0.0
                CloudProvider.CUSTOM -> null to null
            }

        private fun isChatModel(model: JsonObject, provider: CloudProvider): Boolean = when (provider) {
            CloudProvider.OPENROUTER -> {
                val outputs = model["architecture"]?.takeIf { it is JsonObject }
                    ?.jsonObject?.get("output_modalities")?.takeIf { it is JsonArray }?.jsonArray
                outputs?.size == 1 && outputs[0] == JsonPrimitive("text")
            }
            CloudProvider.NANOGPT -> (model["available"] as? JsonPrimitive)?.booleanOrNull != false
            CloudProvider.DEEPINFRA -> model["metadata"]?.takeIf { it is JsonObject }
                ?.jsonObject?.get("tags")?.takeIf { it is JsonArray }
                ?.jsonArray?.contains(JsonPrimitive("chat")) == true
            CloudProvider.HARNESS -> {
                val isFree = (model["isFree"] as? JsonPrimitive)?.booleanOrNull == true || model.string("id") == "kilo-auto/free"
                val hasTools = (model["supported_parameters"] as? JsonArray)?.any { (it as? JsonPrimitive)?.contentOrNull == "tools" } == true
                isFree && hasTools
            }
            CloudProvider.CUSTOM -> true
        }

        internal fun customChatUrl(baseUrl: String): String {
            val base = requiredBaseUrl(baseUrl).trimEnd('/')
            return when {
                base.endsWith("/chat/completions") || base.endsWith("/generate") -> base
                base.endsWith("/v1") -> "$base/chat/completions"
                else -> "$base/v1/chat/completions"
            }
        }

        internal fun customModelsUrl(baseUrl: String): String {
            val base = requiredBaseUrl(baseUrl)
                .removeSuffix("/chat/completions")
                .removeSuffix("/generate")
                .trimEnd('/')
            return if (base.endsWith("/v1")) "$base/models" else "$base/v1/models"
        }

        internal fun requestPayload(
            config: LlmSessionConfig,
            input: LlmInput,
            thinking: Boolean,
            filesDir: File? = null,
        ): JsonObject {
            val messages = CloudTranscript.messagePayloads(config, input) { path -> encodeImage(path, filesDir) }
            val payload = buildJsonObject {
                put("model", config.cloudModel.trim().removePrefix("models/"))
                put("messages", messages)
                put("stream", value = true)
                putJsonObject("stream_options") { put("include_usage", true) }
                if (input.toolsJson.isNotBlank()) {
                    runCatching {
                        put("tools", Json.parseToJsonElement(input.toolsJson))
                    }
                }
                if (config.cloudStructuredOutput && input.responseSchema.isNotBlank()) {
                    put("response_format", buildJsonObject {
                        put("type", "json_schema")
                        put("json_schema", buildJsonObject {
                            put("name", "character_output")
                            put("strict", true)
                            put("schema", Json.parseToJsonElement(input.responseSchema))
                        })
                    })
                }
                config.cloudGenerationParameters.forEach { (name, value) ->
                    if ((name == "top_k") || (name == "max_tokens") || (name == "max_completion_tokens")) {
                        if (value.toInt() > 0) put(name, value.toInt())
                    } else {
                        put(name, value.toFloat())
                    }
                }
                when (config.cloudProvider) {
                    CloudProvider.DEEPINFRA ->
                        put("reasoning_effort", if (thinking) "medium" else "none")
                    CloudProvider.OPENROUTER -> {
                        if (config.cloudStructuredOutput && input.responseSchema.isNotBlank()) {
                            put(
                                "provider",
                                buildJsonObject { put("require_parameters", true) },
                            )
                        }
                        put(
                            "reasoning",
                            buildJsonObject { put("effort", if (thinking) "medium" else "none") },
                        )
                    }
                    CloudProvider.NANOGPT ->
                        // Reasoning effort is model-validated on NanoGPT; only send it when thinking is requested.
                        if (thinking) put("reasoning_effort", "medium")
                    CloudProvider.CUSTOM, CloudProvider.HARNESS -> {
                        // Strict OpenAI-compatible providers reject "none" on models without that effort level,
                        // so reasoning_effort is only sent when thinking is requested; disable stays via chat_template_kwargs.
                        if (thinking) put("reasoning_effort", "medium")
                        put("chat_template_kwargs", buildJsonObject { put("enable_thinking", thinking) })
                    }
                }
            }
            return payload
        }

        private fun encodeImage(path: String, baseDir: File?): String {
            val file = File(path).let { if (it.isAbsolute || (baseDir == null)) it else File(baseDir, path) }
            val bytes = file.readBytes()
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            val mimeType = options.outMimeType
                ?: if (bytes.size >= 12 && bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() && bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() && bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()) "image/webp"
                else throw IOException("Unrecognized image format")
            val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            return "data:$mimeType;base64,$base64"
        }

        internal fun requestBuilder(config: LlmSessionConfig, url: String): Request.Builder {
            val endpoint = routePrivateHttp(url)
            return Request.Builder().url(endpoint.url).apply {
                endpoint.hostHeader?.let { header("Host", it) }
                if (config.cloudApiKey.isNotBlank() && config.cloudProvider != CloudProvider.HARNESS) {
                    header("Authorization", "Bearer ${config.cloudApiKey.trim()}")
                }
                if (config.cloudProvider == CloudProvider.OPENROUTER) {
                    header("HTTP-Referer", OPENROUTER_REFERER)
                    header("X-OpenRouter-Title", OPENROUTER_TITLE)
                }
                if (config.cloudProvider == CloudProvider.HARNESS) {
                    header("HTTP-Referer", "https://github.com/Sanuu7/AndroidHarness")
                    header("X-Title", "FancyAI")
                    header("User-Agent", "FancyAI")
                }
            }
        }

        internal fun chatUrl(config: LlmSessionConfig): String = when (config.cloudProvider) {
            CloudProvider.DEEPINFRA -> DEEPINFRA_CHAT
            CloudProvider.OPENROUTER -> OPENROUTER_CHAT
            CloudProvider.NANOGPT -> NANOGPT_CHAT
            CloudProvider.CUSTOM -> customChatUrl(config.cloudBaseUrl)
            CloudProvider.HARNESS -> if (config.cloudModel == "openai-fast") POLLINATIONS_CHAT else KILO_CHAT
        }

        internal fun modelsUrl(config: LlmSessionConfig): String = when (config.cloudProvider) {
            CloudProvider.DEEPINFRA -> DEEPINFRA_MODELS
            CloudProvider.OPENROUTER -> OPENROUTER_MODELS
            CloudProvider.NANOGPT -> NANOGPT_MODELS
            CloudProvider.CUSTOM -> customModelsUrl(config.cloudBaseUrl)
            CloudProvider.HARNESS -> KILO_MODELS
        }

        internal fun contentText(content: JsonElement?, fallbackKey: String = "content"): String = when (content) {
            null, JsonNull -> ""
            is JsonPrimitive -> content.content
            is JsonArray -> content.asSequence().mapNotNull { part ->
                (part as? JsonObject)?.let { item ->
                    item.string("text") ?: item.string(fallbackKey)
                }
            }.joinToString(separator = "")
            else -> ""
        }

        internal fun reasoningText(delta: JsonObject): String =
            (delta.string("reasoning_content") ?: delta.string("reasoning"))
                ?.takeIf(String::isNotEmpty)
                ?: contentText(delta["reasoning_details"] as? JsonArray, "summary")

        internal fun providerError(frame: JsonObject): String? {
            val error = frame["error"]?.takeUnless { it == JsonNull } ?: return null
            return when (error) {
                is JsonPrimitive -> error.content
                is JsonObject -> error.string("message") ?: error.toString()
                else -> error.toString()
            }.take(MAX_ERROR_CHARS)
        }

        internal fun httpFailure(code: Int, detail: String): LlmEngineException {
            val message = providerError(
                runCatching { Json.parseToJsonElement(detail).jsonObject }.getOrDefault(JsonObject(emptyMap())),
            ) ?: detail.takeIf(String::isNotBlank) ?: "Cloud request failed with HTTP $code"
            return LlmEngineException(classifyProviderFailure(code, message), message)
        }

        internal fun classifyProviderFailure(code: Int, detail: String): LlmError {
            val lower = detail.lowercase()
            return when (code) {
                401, 403 -> LlmError.AUTHENTICATION
                429 -> LlmError.RATE_LIMIT
                else -> if (
                    ("context length" in lower) || ("context_length" in lower) ||
                    ("maximum context" in lower) || ("too many tokens" in lower)
                ) {
                    LlmError.CONTEXT_EXHAUSTED
                } else if (
                    ("rate limit" in lower) || ("rate_limit" in lower) ||
                    ("too many requests" in lower) || ("rate_limit_error" in lower)
                ) {
                    LlmError.RATE_LIMIT
                } else {
                    LlmError.NETWORK
                }
            }
        }

        internal fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

        internal fun JsonObject.intFieldOrNull(name: String): Int? = (this[name] as? JsonPrimitive)?.let {
            if (it is JsonNull) null
            else it.contentOrNull?.toDoubleOrNull()?.toInt()
        }

        internal fun JsonObject.doubleFieldOrNull(name: String): Double? = (this[name] as? JsonPrimitive)?.let {
            if (it is JsonNull) null
            else it.contentOrNull?.toDoubleOrNull()
        }
    }
}
