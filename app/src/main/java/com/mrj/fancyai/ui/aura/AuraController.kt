package com.mrj.fancyai.ui.aura

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.DeadObjectException
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import com.mrj.fancyai.R
import com.mrj.fancyai.sd.SdModel
import com.mrj.fancyai.sd.SdModelType
import com.mrj.fancyai.service.IImageService
import com.mrj.fancyai.service.llm.CloudProvider
import com.mrj.fancyai.service.llm.llmErrorResource
import com.mrj.fancyai.ui.settings.CloudSettingsStore
import com.mrj.fancyai.util.AppLog
import com.mrj.fancyai.util.decodeImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.time.Duration.Companion.milliseconds

internal enum class AuraImportFamily {
    KLEIN_4B,
    KLEIN_9B,
    KLEIN_3,
    ZIT,
    QWEN_21,
    KREA2,
    FLUX_1,
    MOSS,
    ANIMA,
    SD15,
    SDXL,
    SDXL_MNN,
    SD15_MNN,
    SDXL_QNN,
    SD15_QNN,
    UPSCALER,
    ;

    // Per-family tensor type rules for on-device GGUF conversion ("regex=type" overrides,
    // empty for families without a rule set). Same rules as the reference converter.
    val ggufTensorRules: String
        get() = when (this) {
            FLUX_1 -> "norm=f32,bias=f32,scale=f32,^(img_in|txt_in|time_in|vector_in|guidance_in|final_layer)\\.=f16"
            MOSS -> "norm=f32,bias=f32,scale=f32,^(video_embedder|text_embedder\\.proj|time_embedding|shared_block_modulation|video_head_modulation|final_linear_video)\\.=f16"
            KREA2 -> "norm=f32,bias=f32,scale=f32,mod\\.lin=f32,last\\.modulation\\.lin=f32,^(first|last|tmlp|txtmlp|tproj|txtfusion\\.projector)\\.=f16"
            KLEIN_4B, KLEIN_9B, KLEIN_3 -> "norm=f32,bias=f32,scale=f32,^(img_in|txt_in|time_in|vector_in|guidance_in|final_layer|double_stream_modulation_img|double_stream_modulation_txt|single_stream_modulation)\\.=f16"
            ZIT -> "norm=f32,bias=f32,scale=f32,pad_token=f32,^cap_embedder\\.0\\.=f32,^(x_embedder|t_embedder|cap_embedder|final_layer|context_refiner|noise_refiner)\\.=f16"
            QWEN_21 -> "norm=f32,bias=f32,scale=f32,^(img_in|txt_in|time_text_embed|modulation|proj_out|norm_out)\\.=f16"
            ANIMA -> "norm=f32,bias=f32,scale=f32,^(net\\.)?(x_embedder|t_embedder|final_layer|llm_adapter\\.embed|llm_adapter\\.out_proj)\\.=f16"
            SD15, SDXL, SDXL_MNN, SD15_MNN, SDXL_QNN, SD15_QNN, UPSCALER -> ""
        }

    val marker: String?
        get() = when (this) {
            KLEIN_4B -> "KLEIN"
            KLEIN_9B -> "KLEIN9B"
            KLEIN_3 -> "KLEIN3"
            ZIT -> "ZIT"
            QWEN_21 -> "QWEN"
            KREA2 -> "KREA2"
            FLUX_1 -> "FLUX1"
            MOSS -> "MOSS"
            ANIMA -> "ANIMA"
            SD15 -> "SD15"
            SDXL -> "SDXL"
            SDXL_MNN, SD15_MNN, SDXL_QNN, SD15_QNN, UPSCALER -> null
        }

    fun labelRes(): Int = when (this) {
        KLEIN_4B -> R.string.aura_import_family_klein4b
        KLEIN_9B -> R.string.aura_import_family_klein9b
        KLEIN_3 -> R.string.aura_import_family_klein3
        ZIT -> R.string.aura_import_family_zit
        QWEN_21 -> R.string.aura_import_family_qwen21
        KREA2 -> R.string.aura_import_family_krea2
        FLUX_1 -> R.string.aura_import_family_flux1
        MOSS -> R.string.aura_import_family_moss
        ANIMA -> R.string.aura_import_family_anima
        SD15 -> R.string.aura_import_family_sd15
        SDXL -> R.string.aura_import_family_sdxl
        SDXL_MNN -> R.string.aura_import_family_sdxl_mnn
        SD15_MNN -> R.string.aura_import_family_sd15_mnn
        SDXL_QNN -> R.string.aura_import_family_sdxl_qnn
        SD15_QNN -> R.string.aura_import_family_sd15_qnn
        UPSCALER -> R.string.aura_import_family_upscaler
    }
}

internal class AuraController(
    val app: Context,
    val scope: CoroutineScope,
) {
    val preferences: SharedPreferences = app.getSharedPreferences(AURA_PREFERENCES, Context.MODE_PRIVATE)
    var service by mutableStateOf<IImageService?>(null)
    var importFamily by mutableStateOf(AuraImportFamily.KLEIN_4B)
    var importLoraFamily by mutableStateOf(AuraLoraFamily.SDXL)
    var showFilePicker by mutableStateOf(false)
    var page by mutableStateOf(AuraPage.STUDIO)
    var state by mutableStateOf(
        AuraState(
            engine = auraEngine(app),
            selectedModelPath = preferences.getString(KEY_MODEL, null),
            prompt = preferences.getString(KEY_PROMPT, "").orEmpty(),
            negativePrompt = preferences.getString(KEY_NEGATIVE_PROMPT, "").orEmpty(),
        ),
    )

    fun dockAction(): AuraDockAction? = when {
        state.generating -> AuraDockAction.STOP
        page == AuraPage.STUDIO -> AuraDockAction.CREATE
        else -> null
    }

    fun saveText(key: String, value: String) {
        if (key in setOf(KEY_PROMPT, KEY_NEGATIVE_PROMPT, "lan_address")) {
            preferences.edit { putString(key, value) }
            return
        }
        if (key == KEY_PROMPT_PREFIX) {
            preferences.edit { putString(key, value) }
        }
        if (state.engine != AuraEngine.LOCAL && key == KEY_PROMPT_PREFIX) {
            updateRemoteSettings(state.remote.copy(promptPrefix = value))
            return
        }
        state.selectedModelPath?.let { path ->
            preferences.edit { putString("model.${File(path).name}.$key", value) }
        }
    }

    fun saveModelBoolean(key: String, value: Boolean) {
        state.selectedModelPath?.let { path ->
            preferences.edit { putBoolean("model.${File(path).name}.$key", value) }
        }
    }

    fun setDitLowRam(value: Boolean) {
        saveModelBoolean(KEY_DIT_LOW_RAM, value)
        preferences.edit { putBoolean(KEY_DIT_LOW_RAM, value) }
        state = state.copy(ditLowRam = value)
        unloadModel()
    }

    fun saveFloat(key: String, value: Float) {
        if (state.engine != AuraEngine.LOCAL) {
            if (key == KEY_DENOISING) updateRemoteSettings(state.remote.copy(denoising = value))
            return
        }
        state.selectedModelPath?.let { path ->
            preferences.edit { putFloat("model.${File(path).name}.$key", value) }
        }
    }

    fun operation(status: String?, progress: Float? = null) {
        scope.launch { state = state.copy(operation = status, operationProgress = progress) }
    }

    fun refresh(preferredModel: String? = state.selectedModelPath) {
        scope.launch(Dispatchers.IO) { ensureTaeComponentsInstalled(app) }
        scope.launch {
            withContext(Dispatchers.IO) { migrateModelFilenames(app) }
            val models = withContext(Dispatchers.IO) { installedModels(app) }
            val ditBaseInstalled = withContext(Dispatchers.IO) { isDitBaseSuiteInstalled(app) }
            val qwenComponentsInstalled = withContext(Dispatchers.IO) { isQwenComponentsInstalled(app) }
            val qwen3EncoderInstalled = withContext(Dispatchers.IO) { isQwen3EncoderInstalled(app) }
            val kreaComponentsInstalled = withContext(Dispatchers.IO) { isKreaComponentsInstalled(app) }
            val chromaComponentsInstalled = withContext(Dispatchers.IO) { isChromaComponentsInstalled(app) }
            val mossComponentsInstalled = withContext(Dispatchers.IO) { isMossComponentsInstalled(app) }
            val animaComponentsInstalled = withContext(Dispatchers.IO) { isAnimaComponentsInstalled(app) }
            val upscalers = withContext(Dispatchers.IO) { installedUpscalers(app).map { it.absolutePath } }
            val selectedUpscaler = preferences.getString(KEY_UPSCALER, null)
                ?.takeIf { it in upscalers }
                ?: upscalers.firstOrNull()
            val selected = preferredModel
                ?.takeIf { path -> models.any { (file) -> file.path == path } }
                ?: models.firstOrNull()?.file?.path
            preferences.edit {
                selected?.let { putString(KEY_MODEL, it) } ?: remove(KEY_MODEL)
            }
            val refreshed = state.copy(
                models = models,
                selectedModelPath = selected,
                prompt = preferences.getString(KEY_PROMPT, "").orEmpty(),
                negativePrompt = preferences.getString(KEY_NEGATIVE_PROMPT, "").orEmpty(),
                ditBaseInstalled = ditBaseInstalled,
                qwenComponentsInstalled = qwenComponentsInstalled,
                qwen3EncoderInstalled = qwen3EncoderInstalled,
                kreaComponentsInstalled = kreaComponentsInstalled,
                chromaComponentsInstalled = chromaComponentsInstalled,
                mossComponentsInstalled = mossComponentsInstalled,
                animaComponentsInstalled = animaComponentsInstalled,
                upscalerPaths = upscalers,
                selectedUpscalerPath = selectedUpscaler,
                error = null,
            )
            state = models.firstOrNull { it.file.path == selected }
                ?.let {
                    it.loraFamily()?.let { f -> importLoraFamily = f }
                    loadAuraModelSettings(app, preferences, it, refreshed)
                }
                ?: refreshed
            if (state.engine != AuraEngine.LOCAL && state.engine != AuraEngine.NANOGPT) reloadRemoteSettings()
        }
    }

    fun navigateBack(onExit: () -> Unit) {
        if (page == AuraPage.STUDIO) onExit() else page = page.parent ?: AuraPage.STUDIO
    }

    fun selectEngine(engine: AuraEngine) {
        if (state.generating || state.operation != null) return
        preferences.edit { putString(KEY_AURA_ENGINE, engine.name) }
        state = state.copy(engine = engine, error = null, tokenCount = null)
        refresh()
    }

    fun reloadRemoteSettings() {
        if (state.engine == AuraEngine.LAN) {
            state = state.copy(lanAddress = auraLanAddress(app), tokenCount = null)
            return
        }
        val connection = remoteConnection(app, state.engine)
        val settings = remoteSettings(app, connection)
        state = state.copy(remote = settings, remoteCatalog = remoteCatalog(app, connection), promptPrefix = settings.promptPrefix, denoising = settings.denoising)
    }

    fun refreshNanoGptImageModels() {
        if (state.nanogptModelsLoading) return
        state = state.copy(
            nanogptModelsLoading = true,
            nanogptModelsError = null,
            nanogptImageModel = preferences.getString(KEY_NANOGPT_IMAGE_MODEL, "").orEmpty(),
            nanogptResolution = preferences.getString(KEY_NANOGPT_RESOLUTION, "").orEmpty(),
        )
        scope.launch {
            try {
                val apiKey = CloudSettingsStore.cloudApiKey(app, CloudProvider.NANOGPT)
                val models = NanoGptImages.fetchModels(apiKey)
                val selected = state.nanogptImageModel.takeIf { id -> models.any { it.id == id } }
                    ?: models.firstOrNull(NanoGptImageModel::nsfw)?.id
                    ?: models.firstOrNull()?.id.orEmpty()
                if (models.isNotEmpty() && selected != state.nanogptImageModel) {
                    preferences.edit { putString(KEY_NANOGPT_IMAGE_MODEL, selected) }
                }
                state = state.copy(
                    nanogptModels = models,
                    nanogptImageModel = if (models.isNotEmpty()) selected else state.nanogptImageModel,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                state = state.copy(nanogptModelsError = failure.message ?: app.getString(R.string.aura_nanogpt_models_failed))
            } finally {
                state = state.copy(nanogptModelsLoading = false)
            }
        }
    }

    fun selectNanoGptImageModel(id: String) {
        // Picking a model selects the NanoGPT backend, mirroring local model selection.
        val model = state.nanogptModels.firstOrNull { it.id == id }
        val resolution = state.nanogptResolution.takeIf { it in model?.supportedResolutions.orEmpty() }
            ?: model?.defaultResolution?.takeIf(String::isNotBlank)
            ?: model?.supportedResolutions?.firstOrNull().orEmpty()
        preferences.edit {
            putString(KEY_NANOGPT_IMAGE_MODEL, id)
            putString(KEY_NANOGPT_RESOLUTION, resolution)
        }
        state = state.copy(nanogptImageModel = id, nanogptResolution = resolution)
        selectEngine(AuraEngine.NANOGPT)
    }

    fun setNanoGptResolution(value: String) {
        preferences.edit { putString(KEY_NANOGPT_RESOLUTION, value) }
        state = state.copy(nanogptResolution = value)
    }

    fun updateRemoteSettings(settings: AuraRemoteSettings) {
        saveRemoteSettings(app, remoteConnection(app, state.engine), settings)
        state = state.copy(remote = settings, promptPrefix = settings.promptPrefix, denoising = settings.denoising)
    }

    fun selectModel(model: AuraModel) {
        if (state.generating || state.operation != null) return
        preferences.edit {
            putString(KEY_MODEL, model.file.path)
            putString(KEY_AURA_ENGINE, AuraEngine.LOCAL.name)
        }
        model.loraFamily()?.let { importLoraFamily = it }
        state = loadAuraModelSettings(app, preferences, model, state.copy(engine = AuraEngine.LOCAL))
    }

    fun refreshLoras() {
        state = state.copy(loras = listLoras(app, importLoraFamily))
    }

    fun toggleLora(lora: AuraLora, enabled: Boolean) {
        saveLoraEnabled(app, lora, enabled)
        val updated = state.loras.map { if (it.file == lora.file) it.copy(enabled = enabled) else it }
        state = state.copy(loras = updated)
    }

    fun updateLoraStrength(lora: AuraLora, strength: Float) {
        saveLoraStrength(app, lora, strength)
        val updated = state.loras.map { if (it.file == lora.file) it.copy(strength = strength) else it }
        state = state.copy(loras = updated)
    }

    fun importLoraFile(uri: Uri) {
        if (state.operation != null || state.generating) return
        val family = importLoraFamily
        scope.launch {
            try {
                operation(app.getString(R.string.aura_lora_importing))
                withContext(Dispatchers.IO) {
                    importLora(app, uri, family)
                }
                refreshLoras()
            } catch (failure: Exception) {
                AppLog.write(Log.ERROR, AURA_TAG, "LoRA import failed", failure)
                state = state.copy(error = app.getString(R.string.aura_lora_import_failed))
            } finally {
                operation(null)
            }
        }
    }

    fun deleteLoraFile(lora: AuraLora) {
        scope.launch {
            withContext(Dispatchers.IO) {
                deleteLora(app, lora)
            }
            refreshLoras()
        }
    }

    fun moveLoraFile(lora: AuraLora, targetFamily: AuraLoraFamily) {
        scope.launch {
            withContext(Dispatchers.IO) {
                moveLora(app, lora, targetFamily)
            }
            refreshLoras()
        }
    }

    fun applyDmd2Preset() {
        val model = state.selectedModel ?: return
        val prefix = "model.${model.file.name}"
        preferences.edit {
            putString("$prefix.$KEY_STEPS", "4")
            putString("$prefix.$KEY_CFG", "1")
        }
        val updatedLoras = state.loras.map { lora ->
            if (lora.isDmd2 && (lora.strength == 1.0f || lora.strength == 0.0f)) {
                saveLoraStrength(app, lora, 0.7f)
                lora.copy(strength = 0.7f)
            } else lora
        }
        state = state.copy(steps = "4", cfg = "1", loras = updatedLoras)
    }

    private var imageJob: Job? = null
    internal var importJob: Job? = null

    fun stop() {
        imageJob?.cancel()
        imageJob = null
        importJob?.cancel()
        importJob = null
        state = state.copy(
            generating = false,
            progress = 0,
            error = if (state.generating && (state.engine == AuraEngine.WEBUI || state.engine == AuraEngine.LOCAL_DREAM)) {
                app.getString(R.string.aura_remote_stopped)
            } else state.error,
        )
    }

    fun unloadModel() {
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    try {
                        service?.unloadModels()
                    } catch (_: DeadObjectException) {
                    }
                }
                state = state.copy(operation = app.getString(R.string.aura_model_unloaded))
                delay(1600.milliseconds)
                if (state.operation == app.getString(R.string.aura_model_unloaded)) operation(null)
            } finally {
                operation(null)
            }
        }
    }

    fun outputFile(name: String): File =
        File(app.cacheDir, "$IMAGE_CACHE_DIRECTORY/$name").apply { parentFile?.mkdirs() }

    private fun validationError(): String? {
        if (state.engine == AuraEngine.LOCAL && state.selectedModel?.type == SdModelType.DIT) {
            val isQwen = state.selectedModel?.file?.name?.contains("qwen", ignoreCase = true) == true
            val isKrea = state.selectedModel?.file?.name?.contains("krea", ignoreCase = true) == true
            val modelDir = state.selectedModel?.file
            val isFlux1 = (modelDir?.name?.contains("flux1", ignoreCase = true) == true) ||
                (modelDir?.let { File(it, "FLUX1").exists() } == true)
            val isMoss = (modelDir?.name?.contains("moss", ignoreCase = true) == true) ||
                (modelDir?.let { File(it, "MOSS").exists() } == true)
            val isAnima = (modelDir?.name?.contains("anima", ignoreCase = true) == true) ||
                (modelDir?.let { File(it, "ANIMA").exists() } == true)
            val isKlein3 = modelDir?.let { File(it, "KLEIN3").exists() } == true
            val isSdxl = (modelDir?.name?.contains("sdxl", ignoreCase = true) == true) ||
                (modelDir?.let { File(it, "SDXL").exists() } == true)
            val isSd15 = (modelDir?.name?.contains("sd15", ignoreCase = true) == true) ||
                (modelDir?.name?.contains("sd1.5", ignoreCase = true) == true) ||
                (modelDir?.let { File(it, "SD15").exists() } == true)
            if (isKlein3) {
                if (!state.kreaComponentsInstalled) return app.getString(R.string.aura_krea_components_note)
                if (!state.ditBaseInstalled) return app.getString(R.string.aura_dit_base_note)
            } else if (isQwen && !state.qwenComponentsInstalled) {
                return app.getString(R.string.aura_qwen_components_note)
            } else if (isKrea && !state.kreaComponentsInstalled) {
                return app.getString(R.string.aura_krea_components_note)
            } else if (isFlux1 && !state.chromaComponentsInstalled) {
                return app.getString(R.string.aura_flux1_components_note)
            } else if (isMoss && !state.mossComponentsInstalled) {
                return app.getString(R.string.aura_moss_components_note)
            } else if (isAnima && !state.animaComponentsInstalled) {
                return app.getString(R.string.aura_anima_components_note)
            } else if (!isSdxl && !isSd15 && !isQwen && !isKrea && !isFlux1 && !isMoss && !isAnima && !state.ditBaseInstalled) {
                return app.getString(R.string.aura_dit_base_note)
            }
        }
        return null
    }

    fun generate() {
        if (state.generating || state.prompt.isBlank()) return
        val error = validationError()
        if (error != null) {
            state = state.copy(error = error)
            return
        }
        val config = auraGenerationConfig(app, state.prompt, rollSeed = true)
        if (state.engine != AuraEngine.LOCAL && state.engine != AuraEngine.NANOGPT) reloadRemoteSettings()
        val source = (if (state.engine == AuraEngine.LAN) null else state.sourcePath)?.let(::File)
        val denoising = if (source != null) state.denoising else 0f
        val showLivePreview = state.engine == AuraEngine.LOCAL || state.engine == AuraEngine.LAN
        var metadata: AuraImageMetadata? = null
        state = state.copy(
            generating = true,
            progress = 0,
            livePreview = null,
            error = null,
            seed = config.seed.toString(),
        )
        imageJob = scope.launch {
            val self = coroutineContext.job
            try {
                val image = AuraImages.execute(
                    app,
                    source = source,
                    settings = config,
                    denoising = denoising,
                    sourceMetadata = metadata,
                    onMetadata = { metadata = it },
                    onPreview = if (showLivePreview) {
                        { preview ->
                            val update = scope.launch(Dispatchers.Main.immediate) {
                                if (state.generating) {
                                    state = state.copy(livePreview = preview)
                                } else {
                                    preview.recycle()
                                }
                            }
                            update.invokeOnCompletion { failure ->
                                if (failure != null) preview.recycle()
                            }
                        }
                    } else null,
                ) { percent ->
                    scope.launch {
                        if (state.generating) state = state.copy(progress = percent)
                    }
                }
                val bitmap = withContext(Dispatchers.IO) { decodeImage(app, Uri.fromFile(image)) }
                state.result?.recycle()
                state = state.copy(result = bitmap, resultPath = image.path, resultMetadata = metadata, progress = 100)
            } catch (cancelled: CancellationException) {
                if (imageJob === self || !state.generating) state = state.copy(progress = 0)
                throw cancelled
            } catch (failure: Exception) {
                AppLog.write(Log.ERROR, AURA_TAG, "Image operation failed", failure)
                state = state.copy(
                    progress = 0,
                    error = app.getString(
                        llmErrorResource(
                            failure,
                            (failure as? AuraNetworkException)?.messageResource
                                ?: R.string.aura_generation_failed,
                        ),
                    ),
                )
            } finally {
                if (imageJob === self || !state.generating) {
                    state = state.copy(generating = false, livePreview = null)
                    imageJob = null
                }
            }
        }
    }

    fun saveResult(share: Boolean) {
        val resultPath = state.resultPath ?: return
        scope.launch {
            val uri = try {
                withContext(Dispatchers.IO) { saveToPictures(app, File(resultPath)) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AppLog.write(Log.ERROR, AURA_TAG, "Image save failed", failure)
                null
            }
            if (uri == null) {
                state = state.copy(error = app.getString(R.string.aura_save_failed))
            } else if (share) {
                app.startActivity(
                    Intent(Intent.ACTION_SEND)
                        .setType("image/jpeg")
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            } else {
                state = state.copy(operation = app.getString(R.string.aura_saved), operationProgress = null)
                delay(1600.milliseconds)
                if (state.operation == app.getString(R.string.aura_saved)) operation(null)
            }
        }
    }

    fun copyResultDetails() {
        val metadata = state.resultMetadata ?: return
        app.getSystemService(ClipboardManager::class.java).setPrimaryClip(
            ClipData.newPlainText(
                app.getString(R.string.aura_image_details),
                metadata.toCopyText(app),
            ),
        )
        state = state.copy(operation = app.getString(R.string.aura_details_copied))
        scope.launch {
            delay(1600.milliseconds)
            if (state.operation == app.getString(R.string.aura_details_copied)) operation(null)
        }
    }

    fun selectUpscaler(path: String) {
        preferences.edit { putString(KEY_UPSCALER, path) }
        state = state.copy(selectedUpscalerPath = path)
    }

    fun removeUpscaler(path: String) {
        scope.launch {
            val deleted = withContext(Dispatchers.IO) { File(path).delete() }
            if (deleted) refresh()
        }
    }

    fun upscaleResult(installedModelPath: String? = null) {
        val resultPath = state.resultPath ?: return
        val resultFile = File(resultPath)
        if (!resultFile.isFile) return

        val upscalerPath = installedModelPath ?: state.selectedUpscalerPath
        if (upscalerPath == null) {
            installUpscalerModel { installed ->
                selectUpscaler(installed.absolutePath)
                upscaleResult(installed.absolutePath)
            }
            return
        }
        val upscalerFile = File(upscalerPath)
        if (!upscalerFile.isFile) return

        if (state.generating || state.operation != null) return

        imageJob = scope.launch {
            val self = coroutineContext.job
            try {
                state = state.copy(generating = true, error = null)
                operation(app.getString(R.string.aura_upscaling), 0f)
                val upscaledTemp = AuraImages.executeUpscale(
                    context = app,
                    imageFile = resultFile,
                    upscalerModel = upscalerFile,
                    onProgress = { percent ->
                        operation(app.getString(R.string.aura_upscaling), percent / 100f)
                    },
                )
                try {
                    withContext(Dispatchers.IO) {
                        upscaledTemp.copyTo(resultFile, overwrite = true)
                    }
                    val updatedBitmap = withContext(Dispatchers.IO) {
                        decodeImage(app, Uri.fromFile(resultFile), 4096)
                    }
                    val updatedMetadata = state.resultMetadata?.copy(
                        width = updatedBitmap.width,
                        height = updatedBitmap.height,
                    )
                    updatedMetadata?.let { meta ->
                        val sidecar = File(resultFile.parentFile, "${resultFile.nameWithoutExtension}.json")
                        if (sidecar.exists()) {
                            withContext(Dispatchers.IO) {
                                sidecar.writeText(meta.toJson().toString())
                            }
                        }
                    }
                    state.result?.recycle()
                    state = state.copy(
                        result = updatedBitmap,
                        resultMetadata = updatedMetadata,
                        operation = null,
                        operationProgress = null,
                    )
                } finally {
                    upscaledTemp.delete()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AppLog.write(Log.ERROR, AURA_TAG, "Image upscaling failed", failure)
                state = state.copy(error = failure.message ?: app.getString(R.string.aura_upscale_failed))
            } finally {
                if (imageJob === self || !state.generating) {
                    operation(null)
                    state = state.copy(generating = false)
                    imageJob = null
                }
            }
        }
    }

    fun linkExternalModel(path: String) {
        val source = File(path)
        if (!source.isFile || state.operation != null || state.generating) return
        scope.launch {
            val stub = try {
                withContext(Dispatchers.IO) {
                    val root = File(app.filesDir, "sd_models")
                    val base = SdModel.sanitize(source.name)
                    var dir = File(root, base)
                    var n = 2
                    while (dir.exists() && File(dir, ".link").takeIf { it.isFile }?.readText()?.trim() != source.path) {
                        dir = File(root, "$base-${n++}")
                    }
                    dir.mkdirs()
                    File(dir, ".link").writeText(source.path)
                    importFamily.marker?.let { File(dir, it).createNewFile() }
                    dir
                }
            } catch (failure: Exception) {
                AppLog.write(Log.ERROR, AURA_TAG, "Model link failed", failure)
                state = state.copy(error = app.getString(R.string.aura_import_failed))
                return@launch
            }
            refresh(stub.path)
        }
    }

    fun removeModel(model: AuraModel) {
        scope.launch {
            val selected = model.file.path == state.selectedModelPath
            val deleted = withContext(Dispatchers.IO + NonCancellable) {
                if (selected) runCatching { service?.unloadModels() }
                !model.file.exists() || (model.file.deleteRecursively() && !model.file.exists())
            }
            if (!deleted) {
                AppLog.write(Log.ERROR, AURA_TAG, "Model removal failed path=${model.file.path}")
                state = state.copy(error = app.getString(R.string.engines_remove_failed))
                return@launch
            }
            if (selected) {
                preferences.edit { remove(KEY_MODEL) }
            }
            refresh(if (selected) null else state.selectedModelPath)
        }
    }

    fun removeSource() {
        outputFile(SOURCE_FILE).delete()
        state.sourcePreview?.recycle()
        state = state.copy(sourcePath = null, sourcePreview = null)
    }

    fun chooseSource(uri: Uri?) {
        uri ?: return
        val model = state.selectedModel
        val size = if (state.engine == AuraEngine.LOCAL) {
            model?.size(state.orientation) ?: return
        } else {
            state.remote.width.toInt() to state.remote.height.toInt()
        }
        scope.launch {
            val prepared = try {
                withContext(Dispatchers.IO) {
                    prepareSource(app, uri, size.first, size.second, outputFile(SOURCE_FILE))
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                AppLog.write(Log.ERROR, AURA_TAG, "Source image preparation failed", failure)
                null
            }
            state = if (prepared == null) {
                state.copy(error = app.getString(R.string.aura_source_failed))
            } else {
                state.sourcePreview?.recycle()
                state.copy(
                    sourcePath = prepared.first.path,
                    sourcePreview = prepared.second,
                    error = null,
                )
            }
        }
    }
}

private const val AURA_TAG = "Aura"
