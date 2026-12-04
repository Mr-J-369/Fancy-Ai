package com.mrj.fancyai.ui.aura

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import com.mrj.fancyai.R
import com.mrj.fancyai.service.llm.MacroException
import com.mrj.fancyai.util.PrivateHttp
import com.mrj.fancyai.util.PrivateHttp.routePrivateHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal data class NanoGptImageModel(
    val id: String,
    val name: String,
    val description: String,
    val nsfw: Boolean,
    val supportsImageInput: Boolean,
    val supportedResolutions: List<String> = emptyList(),
    val defaultResolution: String = "",
    val pricingSummary: String = "",
)

/** Cloud image generation through NanoGPT's normalized Image API. */
internal object NanoGptImages {
    private const val MODELS_URL = "https://api.nano-gpt.com/api/v1/images/models"
    private const val GENERATE_URL = "https://api.nano-gpt.com/api/v1/images"
    private const val MAX_ERROR_CHARS = 600
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val json = Json { ignoreUnknownKeys = true }

    private val activeCall = AtomicReference<Call?>()
    private val client = PrivateHttp.apiClient.newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(600, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    fun cancel() {
        activeCall.getAndSet(null)?.cancel()
    }

    suspend fun fetchModels(apiKey: String): List<NanoGptImageModel> = withContext(Dispatchers.IO) {
        val body = execute(request(apiKey, "$MODELS_URL?detailed=true").get().build()) { it.string() }
        val root = runCatching { json.parseToJsonElement(body).jsonObject }
            .getOrElse { throw IOException("Invalid image model list") }
        val data = root["data"] as? JsonArray ?: return@withContext emptyList()
        data.mapNotNull { element ->
            val model = element as? JsonObject ?: return@mapNotNull null
            if ((model["available"] as? JsonPrimitive)?.booleanOrNull == false) return@mapNotNull null
            val id = model.string("id")?.takeIf(String::isNotBlank) ?: return@mapNotNull null
            val capabilities = model["capabilities"] as? JsonObject
            val parameters = model["supported_parameters"] as? JsonObject
            // NanoGPT reports allowed sizes as `resolutions`; keep reading `resolution.values` too.
            val resolutionValues = (parameters?.get("resolutions") as? JsonArray)
                ?: ((parameters?.get("resolution") as? JsonObject)?.get("values") as? JsonArray)
                ?: (parameters?.get("resolution") as? JsonArray)
            val supportedResolutions = resolutionValues
                ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty().distinct()
            val defaultResolution = ((parameters?.get("resolution") as? JsonObject)?.get("default") as? JsonPrimitive)?.contentOrNull
                ?.takeIf { it in supportedResolutions }
                ?: supportedResolutions.firstOrNull().orEmpty()
            NanoGptImageModel(
                id = id,
                name = model.string("name").orEmpty(),
                description = model.string("description").orEmpty(),
                nsfw = (capabilities?.get("nsfw") as? JsonPrimitive)?.booleanOrNull == true,
                supportsImageInput = (capabilities?.get("image_to_image") as? JsonPrimitive)?.booleanOrNull == true ||
                    (model["architecture"] as? JsonObject)
                        ?.get("input_modalities")?.takeIf { it is JsonArray }
                        ?.jsonArray?.contains(JsonPrimitive("image")) == true,
                supportedResolutions = supportedResolutions,
                defaultResolution = defaultResolution,
                pricingSummary = summarizeImagePricing(model["pricing"]),
            )
        }.distinctBy(NanoGptImageModel::id)
    }

    suspend fun generate(
        apiKey: String,
        config: AuraNanoGptGenerationConfig,
        source: File?,
        output: File,
        onProgress: (Int) -> Unit,
    ): AuraRenderedImage = withContext(Dispatchers.IO) {
        if (apiKey.isBlank()) throw MacroException(R.string.cloud_key_required, "NanoGPT API key required")
        val payload = buildJsonObject {
            put("model", config.model)
            put("prompt", config.prompt)
            put("n", 1)
            if (config.resolution.isNotBlank()) put("resolution", config.resolution)
            val sourceDataUrl = source?.let { file ->
                "data:image/jpeg;base64," + Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
            }
            if (sourceDataUrl != null) {
                putJsonArray("input_references") {
                    add(buildJsonObject {
                        put("type", "image_url")
                        putJsonObject("image_url") { put("url", sourceDataUrl) }
                    })
                }
            }
        }
        val response = execute(
            request(apiKey, GENERATE_URL).post(payload.toString().toRequestBody(JSON_MEDIA_TYPE)).build(),
        ) { it.string() }
        val root = runCatching { json.parseToJsonElement(response).jsonObject }
            .getOrElse { throw IOException("Invalid image response") }
        errorFrame(root)?.let { detail -> throw IOException(detail) }
        onProgress(60)
        val bitmap = decodeReturnedImage(root) ?: throw IOException("No image returned by NanoGPT")
        try {
            output.parentFile?.mkdirs()
            output.outputStream().use { stream ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 94, stream)
            }
            onProgress(100)
            AuraRenderedImage(output, config.metadata.copy(width = bitmap.width, height = bitmap.height))
        } finally {
            bitmap.recycle()
        }
    }

    private suspend fun decodeReturnedImage(root: JsonObject): Bitmap? {
        val data = root["data"] as? JsonArray
        val first = data?.firstOrNull() as? JsonObject
        val inline = (first?.get("b64_json") as? JsonPrimitive)?.contentOrNull
            ?: (root["b64_json"] as? JsonPrimitive)?.contentOrNull
        if (!inline.isNullOrBlank()) {
            val bytes = runCatching { Base64.decode(inline.substringAfter("base64,", inline), Base64.DEFAULT) }
                .getOrNull() ?: return null
            return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
        val url = (first?.get("url") as? JsonPrimitive)?.contentOrNull
            ?: (root["url"] as? JsonPrimitive)?.contentOrNull
        if (url.isNullOrBlank()) return null
        val bytes = execute(request("", url).get().build()) { it.bytes() }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }

    private fun errorFrame(root: JsonObject): String? {
        val error = root["error"] ?: return null
        return when (error) {
            is JsonPrimitive -> error.contentOrNull?.take(MAX_ERROR_CHARS)
            is JsonObject -> (error["message"] as? JsonPrimitive)?.contentOrNull
                ?.takeIf(String::isNotBlank)?.take(MAX_ERROR_CHARS)
                ?: error.toString().take(MAX_ERROR_CHARS)
            else -> null
        }
    }

    private fun request(apiKey: String, url: String): Request.Builder {
        val endpoint = routePrivateHttp(url)
        return Request.Builder().url(endpoint.url).apply {
            endpoint.hostHeader?.let { header("Host", it) }
            if (apiKey.isNotBlank()) {
                header("Authorization", "Bearer ${apiKey.trim()}")
                header("x-api-key", apiKey.trim())
            }
        }
    }

    private suspend fun <T> execute(request: Request, read: (okhttp3.ResponseBody) -> T): T {
        val call = client.newCall(request)
        check(activeCall.compareAndSet(null, call)) { "An image request is already active" }
        val cancellation = currentCoroutineContext().job.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            return call.execute().use { response ->
                val body = response.body
                if (!response.isSuccessful) {
                    val detail = body.string().take(MAX_ERROR_CHARS)
                    throw IOException(detail.ifBlank { "NanoGPT request failed with HTTP ${response.code}" })
                }
                read(body)
            }
        } catch (failure: IOException) {
            if (call.isCanceled()) {
                throw CancellationException("NanoGPT image request cancelled").also { it.initCause(failure) }
            }
            throw failure
        } finally {
            cancellation.dispose()
            activeCall.compareAndSet(call, null)
        }
    }
}

internal fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

internal fun summarizeImagePricing(pricing: kotlinx.serialization.json.JsonElement?): String {
    val obj = pricing as? JsonObject ?: return ""
    fun num(element: kotlinx.serialization.json.JsonElement?): Double? =
        (element as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() && it >= 0.0 }
    fun usd(value: Double): String {
        val formatted = String.format(java.util.Locale.US, "%.4f", value).trimEnd('0').trimEnd('.')
        return "$$formatted"
    }
    val parts = mutableListOf<String>()
    // per_image can be a flat number or a per-tier map
    num(obj["per_image"])?.let { parts += usd(it) + "/image" }
    if (obj["per_image"] is JsonObject) {
        (obj["per_image"] as JsonObject).values.mapNotNull(::num).minOrNull()?.let { parts += "from " + usd(it) + "/image" }
    }
    num(obj["per_video"])?.let { parts += usd(it) + "/video" }
    num(obj["per_second"])?.let { parts += usd(it) + "/sec" }
    num(obj["cost_usd"])?.let { parts += usd(it) }
    if (parts.isEmpty()) {
        for ((key, value) in obj) {
            if (key == "currency" || key == "unit") continue
            val number = num(value) ?: continue
            if (number <= 0.0) continue
            parts += usd(number)
            if (parts.size >= 2) break
        }
    }
    return parts.take(2).joinToString(", ")
}
