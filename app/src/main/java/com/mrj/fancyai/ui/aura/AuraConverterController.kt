package com.mrj.fancyai.ui.aura

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import com.mrj.fancyai.R
import com.mrj.fancyai.sd.DitDiffusion
import com.mrj.fancyai.sd.SdModel
import com.mrj.fancyai.service.IConvertCallback
import com.mrj.fancyai.ui.settings.ImportDocument
import com.mrj.fancyai.ui.settings.documentInfo
import com.mrj.fancyai.util.AppLog
import com.mrj.fancyai.util.downloadFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class ConverterTarget(val label: String) {
    GGUF("GGUF"),
    MNN("MNN"),
    QNN("QNN"),
}

enum class GgufQuant(val typeId: Int, val label: String) {
    Q8_0(8, "Q8_0"),
    Q4_0(2, "Q4_0"),
    F16(1, "F16"),
}

internal class AuraConverterController(val app: Context, private val scope: CoroutineScope) {
    private val preferences = app.getSharedPreferences(AURA_PREFERENCES, Context.MODE_PRIVATE)
    var checkpointUri by mutableStateOf<Uri?>(null)
        private set
    var checkpoint by mutableStateOf<ImportDocument?>(null)
        private set
    var target by mutableStateOf(ConverterTarget.GGUF)
        private set
    var importFamily by mutableStateOf(AuraImportFamily.SD15)
    var ggufQuant by mutableStateOf(GgufQuant.Q8_0)
    var useImatrix by mutableStateOf(false)
    var calibrationPrompt by mutableStateOf(app.getString(R.string.aura_converter_imatrix_prompt_default))
    var loras by mutableStateOf<List<AuraLora>>(emptyList())
        private set
    var operation by mutableStateOf<String?>(null)
        private set
    var progress by mutableStateOf<Float?>(null)
        internal set
    var converting by mutableStateOf(false)
        private set
    var startedAt by mutableLongStateOf(0L)
        private set
    var installedModel by mutableStateOf<File?>(null)
        private set
    var cancelled by mutableStateOf(false)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var conversionLog by mutableStateOf<List<String>>(emptyList())
        private set
    var job: Job? = null
        private set

    fun selectTarget(next: ConverterTarget) {
        target = next
        val allowed = supportedFamilies(next)
        if (importFamily !in allowed) {
            importFamily = allowed.first()
            loadLorasForFamily()
        }
    }

    fun loadLorasForFamily() {
        scope.launch { loadLoras() }
    }

    suspend fun loadLoras() {
        val family = if (importFamily == AuraImportFamily.SDXL) AuraLoraFamily.SDXL else AuraLoraFamily.SD15
        loras = withContext(Dispatchers.IO) {
            listLoras(app, family)
        }
    }

    fun chooseCheckpoint(uri: Uri?) {
        uri ?: return
        try {
            val document = documentInfo(app, uri, "model.safetensors")
            checkpoint = document
            checkpointUri = uri
            installedModel = null
            cancelled = false
            error = null
            conversionLog = emptyList()
            val lower = document.name.lowercase()
            if (lower.contains("sdxl") || lower.contains("pony") || lower.contains("photoxl") || lower.contains("xl")) {
                importFamily = AuraImportFamily.SDXL
            } else if (lower.contains("sd15") || lower.contains("sd1.5") || lower.contains("v1-5") || lower.contains("v1.5")) {
                importFamily = AuraImportFamily.SD15
            }
            scope.launch { loadLoras() }
        } catch (failure: Exception) {
            AppLog.write(Log.ERROR, "AuraConvert", "Checkpoint document lookup failed", failure)
            error = app.getString(R.string.aura_import_failed)
        }
    }

    fun convert(quant: GgufQuant = this.ggufQuant) {
        val uri = checkpointUri ?: return
        val document = checkpoint ?: return
        operation = app.getString(R.string.aura_converter_copying)
        progress = null
        converting = true
        cancelled = false
        startedAt = SystemClock.elapsedRealtime()
        installedModel = null
        error = null
        conversionLog = emptyList()
        job = scope.launch {
            try {
                val model = withContext(Dispatchers.IO) {
                    when (target) {
                        ConverterTarget.GGUF -> convertToGguf(
                            uri = uri,
                            name = document.name,
                            size = document.size,
                            quant = quant,
                            onLine = { line ->
                                scope.launch {
                                    operation = line
                                    conversionLog = conversionLog + line
                                }
                            },
                        )
                        ConverterTarget.MNN -> convertToMnn(
                            uri = uri,
                            name = document.name,
                            size = document.size,
                            onLine = { line ->
                                scope.launch {
                                    operation = line
                                    conversionLog = conversionLog + line
                                }
                            },
                        )
                        ConverterTarget.QNN -> convertToQnn(
                            uri = uri,
                            name = document.name,
                            size = document.size,
                            onLine = { line ->
                                scope.launch {
                                    if (line.startsWith("LOG|")) {
                                        val detail = line.removePrefix("LOG|")
                                        if (detail.isNotBlank()) {
                                            conversionLog = (conversionLog + detail).takeLast(250)
                                        }
                                    } else {
                                        operation = line
                                        conversionLog = (conversionLog + line).takeLast(250)
                                    }
                                }
                            },
                        )
                    }
                }
                preferences.edit {
                    putString(KEY_MODEL, model.path)
                    putString(KEY_AURA_ENGINE, AuraEngine.LOCAL.name)
                }
                installedModel = model
            } catch (failure: CancellationException) {
                cancelled = true
                throw failure
            } catch (failure: Exception) {
                AppLog.write(Log.ERROR, "AuraConvert", "Checkpoint conversion failed", failure)
                error = app.getString(R.string.aura_import_failed)
            } finally {
                converting = false
                operation = null
                progress = null
            }
        }
    }

    private suspend fun convertToMnn(
        uri: Uri,
        name: String,
        size: Long,
        onLine: (String) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        val baseName = name.removeSuffix(".safetensors").removeSuffix(".ckpt")
        val stream = app.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open $uri")
        val adapters = loras.filter { it.strength > 0f }
        onLine(app.getString(R.string.aura_converter_copying))
        val isSdxl = importFamily == AuraImportFamily.SDXL
        if (isSdxl) {
            ensureSdxlVaeComponents(isQnn = false, onLine = onLine)
        }
        val modelDir = stream.use { input ->
            SdModel.importSafetensorsAsMnn(
                ctx = app,
                input = input,
                name = baseName,
                sizeBytes = size,
                isSdxl = isSdxl,
                loras = adapters.map { lora ->
                    SdModel.Lora(lora.file.name, lora.strength, lora.file::inputStream)
                },
                onStage = { stage ->
                    context.ensureActive()
                    when (stage) {
                        SdModel.ImportStage.COPYING -> onLine(app.getString(R.string.aura_converter_copying))
                        SdModel.ImportStage.CONVERTING -> onLine(app.getString(R.string.aura_converter_converting_mnn))
                        else -> {}
                    }
                },
                onProgress = { copied, total ->
                    context.ensureActive()
                    if (total > 0L) {
                        progress = copied.toFloat() / total.toFloat()
                    }
                    if (copied % (64 * 1024 * 1024) == 0L || copied == total) {
                        onLine(app.getString(R.string.aura_converter_copied, copied / 1_000_000))
                    }
                },
            )
        }
        onLine("MNN conversion complete: ${modelDir.name}")
        modelDir
    }

    private suspend fun convertToQnn(
        uri: Uri,
        name: String,
        size: Long,
        onLine: (String) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val context = currentCoroutineContext()
        val baseName = name.removeSuffix(".safetensors").removeSuffix(".ckpt")
        val stream = app.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open $uri")
        val adapters = loras.filter { it.strength != 0f }
        val isSdxl = importFamily == AuraImportFamily.SDXL
        if (isSdxl) {
            ensureSdxlVaeComponents(isQnn = true, onLine = onLine)
        }
        val headroom = if (isSdxl) SdModel.QNN_SDXL_HEADROOM_BYTES else SdModel.QNN_SD15_HEADROOM_BYTES
        SdModel.allocateConversionStorage(app, size, headroom)
        onLine(app.getString(R.string.aura_converter_copying))
        val modelDir = SdModel.prepareThenReplace(File(app.filesDir, "sd_models"), "$baseName-QNN") { staging ->
            val (checkpointFile, loraFiles) = stream.use { input ->
                SdModel.prepareSafetensorsStaging(
                    ctx = app,
                    input = input,
                    staging = staging,
                    sizeBytes = size,
                    isQnn = true,
                    isSdxl = isSdxl,
                    loras = adapters.map { lora ->
                        SdModel.Lora(lora.file.name, lora.strength, lora.file::inputStream)
                    },
                    onStage = { stage ->
                        context.ensureActive()
                        if (stage == SdModel.ImportStage.COPYING) {
                            onLine(app.getString(R.string.aura_converter_copying))
                        }
                    },
                    onProgress = { copied, total ->
                        context.ensureActive()
                        if (total > 0L) {
                            progress = (copied.toFloat() / total.toFloat()) * 0.15f
                        }
                        if (copied % (64 * 1024 * 1024) == 0L || copied == total) {
                            onLine(app.getString(R.string.aura_converter_copied, copied / 1_000_000))
                        }
                    },
                )
            }
            try {
                onLine(app.getString(R.string.aura_converter_converting_qnn))
                AuraImages.withBoundImageService(app, killOnCancel = true) { service ->
                    suspendCancellableCoroutine { continuation ->
                        val settled = AtomicBoolean()
                        val callback = object : IConvertCallback.Stub() {
                            override fun onProgress(percent: Int, message: String?) {
                                val fraction = 0.15f + (percent.coerceIn(0, 100) / 100f) * 0.85f
                                scope.launch {
                                    progress = fraction
                                }
                                if (!message.isNullOrBlank()) {
                                    onLine(message)
                                }
                            }

                            override fun onComplete(outputDir: String?) {
                                if (settled.compareAndSet(false, true)) {
                                    continuation.resume(Unit)
                                }
                            }

                            override fun onError(detail: String?) {
                                if (settled.compareAndSet(false, true)) {
                                    continuation.resumeWithException(
                                        IOException(detail.orEmpty().ifBlank { "QNN conversion failed." }),
                                    )
                                }
                            }
                        }
                        service.convertToQnn(
                            staging.path,
                            checkpointFile.name,
                            isSdxl,
                            true,
                            loraFiles.map(File::getName),
                            FloatArray(adapters.size) { adapters[it].strength },
                            callback,
                        )
                    }
                }
            } finally {
                checkpointFile.delete()
                loraFiles.forEach(File::delete)
            }
            if (isSdxl) {
                val componentsDir = File(app.filesDir, "sdxl_components")
                listOf("vae_decoder.bin", "vae_encoder.bin").forEach { vaeFile ->
                    val src = File(componentsDir, vaeFile)
                    check(src.isFile && src.length() > 0L) { "Missing downloaded $vaeFile" }
                    src.copyTo(File(staging, vaeFile), overwrite = true)
                }
            }
            SdModel.validateImported(staging)
        }
        onLine("QNN conversion complete: ${modelDir.name}")
        modelDir
    }

    fun importLora(uri: Uri?) {
        uri ?: return
        operation = app.getString(R.string.aura_copying_lora)
        error = null
        job = scope.launch {
            try {
                val family = if (importFamily == AuraImportFamily.SDXL) AuraLoraFamily.SDXL else AuraLoraFamily.SD15
                withContext(Dispatchers.IO) {
                    importLora(app, uri, family)
                }
                loadLoras()
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: Exception) {
                AppLog.write(Log.ERROR, "AuraConvert", "LoRA import failed", failure)
                error = app.getString(R.string.aura_lora_import_failed)
            } finally {
                operation = null
                progress = null
            }
        }
    }

    fun setStrength(lora: AuraLora, value: Float) {
        saveLoraStrength(app, lora, value)
        loras = loras.map { if (it.file == lora.file) it.copy(strength = value) else it }
    }

    fun removeLora(lora: AuraLora) {
        deleteLora(app, lora)
        loras = loras.filterNot { it.file == lora.file }
    }

    private suspend fun convertToGguf(
        uri: Uri,
        name: String,
        size: Long,
        quant: GgufQuant,
        onLine: (String) -> Unit,
    ): File = withContext(Dispatchers.IO) {
        val tempDir = File(app.cacheDir, "gguf_convert_${UUID.randomUUID()}").apply { mkdirs() }
        val tempInput = File(tempDir, name)
        try {
            val context = currentCoroutineContext()
            val directPath = if (uri.scheme == "file") uri.path else null
            val inputFile = directPath?.let(::File)?.takeIf { it.isFile && it.canRead() } ?: run {
                onLine(app.getString(R.string.aura_converter_copying))
                copyWithProgress(app.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open $uri"), tempInput, size) { copied, total ->
                    context.ensureActive()
                    if (copied % (64 * 1024 * 1024) == 0L || copied == total) {
                        onLine(app.getString(R.string.aura_converter_copied, copied / 1_000_000))
                    }
                }
                tempInput
            }

            val baseName = name.removeSuffix(".safetensors").removeSuffix(".ckpt")
            val folderName = "$baseName-${quant.label}"
            val modelsRoot = File(app.filesDir, "sd_models").apply { mkdirs() }

            var imatrixFile: File? = null
            var calDir: File? = null
            if (useImatrix && quant != GgufQuant.F16) {
                calDir = File(modelsRoot, "$folderName-cal").apply {
                    deleteRecursively()
                    mkdirs()
                }
                try {
                    onLine(app.getString(R.string.aura_converter_converting_gguf, quant.label))
                    convertGguf(inputFile, calDir, quant, imatrixPath = null, onLine = onLine)
                    onLine(app.getString(R.string.aura_converter_calibrating_imatrix))
                    imatrixFile = File(app.filesDir, "gguf_imatrix_${UUID.randomUUID()}")
                    val side = if (importFamily == AuraImportFamily.SD15) 512 else 1024
                    calibrateImatrix(calDir, imatrixFile, side, side, onLine)
                    context.ensureActive()
                } catch (failure: Throwable) {
                    calDir.deleteRecursively()
                    imatrixFile?.delete()
                    throw failure
                }
            }

            try {
                var destDir = File(modelsRoot, folderName)
                var n = 2
                while (destDir.exists()) {
                    destDir = File(modelsRoot, "$folderName-$n")
                    n++
                }
                destDir.mkdirs()
                onLine(app.getString(R.string.aura_converter_converting_gguf, quant.label))
                convertGguf(inputFile, destDir, quant, imatrixFile?.absolutePath, onLine)
                destDir
            } finally {
                calDir?.deleteRecursively()
                imatrixFile?.delete()
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun convertGguf(
        inputFile: File,
        destDir: File,
        quant: GgufQuant,
        imatrixPath: String?,
        onLine: (String) -> Unit,
    ) {
        val destFile = File(destDir, "model.gguf")
        val success = DitDiffusion.nativeConvert(
            inputPath = inputFile.absolutePath,
            vaePath = null,
            outputPath = destFile.absolutePath,
            outputType = quant.typeId,
            tensorTypeRules = importFamily.ggufTensorRules,
            imatrixPath = imatrixPath,
        )
        if (!success || !destFile.exists() || destFile.length() == 0L) {
            destDir.deleteRecursively()
            val err = DitDiffusion.nativeLastError().ifEmpty { "GGUF conversion failed" }
            throw IOException(err)
        }
        importFamily.marker?.let { File(destDir, it).createNewFile() }
        onLine("GGUF conversion complete: ${destFile.name} (${destFile.length() / (1024 * 1024)} MB)")
    }

    private suspend fun calibrateImatrix(
        modelDir: File,
        imatrixFile: File,
        width: Int,
        height: Int,
        onLine: (String) -> Unit,
    ) {
        val baseProgress = progress ?: 0f
        AuraImages.withBoundImageService(app, killOnCancel = true) { service ->
            suspendCancellableCoroutine { continuation ->
                val settled = AtomicBoolean()
                val callback = object : IConvertCallback.Stub() {
                    override fun onProgress(percent: Int, message: String?) {
                        scope.launch {
                            progress = baseProgress + (1f - baseProgress) * (percent.coerceIn(0, 100) / 100f) * 0.5f
                        }
                        if (!message.isNullOrBlank()) {
                            onLine(message)
                        }
                    }

                    override fun onComplete(outputDir: String?) {
                        if (settled.compareAndSet(false, true)) {
                            continuation.resume(Unit)
                        }
                    }

                    override fun onError(detail: String?) {
                        if (settled.compareAndSet(false, true)) {
                            continuation.resumeWithException(
                                IOException(detail.orEmpty().ifBlank { "Imatrix calibration failed." }),
                            )
                        }
                    }
                }
                service.calibrateImatrix(
                    modelDir.path,
                    width,
                    height,
                    IMATRIX_CALIBRATION_STEPS,
                    calibrationPrompt,
                    imatrixFile.absolutePath,
                    callback,
                )
            }
        }
    }

    private suspend fun ensureSdxlVaeComponents(isQnn: Boolean, onLine: (String) -> Unit) {
        val baseDir = File(app.filesDir, "sdxl_components").apply { mkdirs() }
        val vaeFiles = if (isQnn) {
            listOf(
                Triple(
                    "vae_decoder.bin",
                    "https://huggingface.co/Mr-J-369/Fancy-AI/resolve/main/QNN-SDXL-VAE/vae_decoder.bin",
                    124_145_576L,
                ),
                Triple(
                    "vae_encoder.bin",
                    "https://huggingface.co/Mr-J-369/Fancy-AI/resolve/main/QNN-SDXL-VAE/vae_encoder.bin",
                    72_710_128L,
                ),
            )
        } else {
            listOf(
                Triple(
                    "vae_decoder.mnn",
                    "https://huggingface.co/Mr-J-369/Fancy-AI/resolve/main/MNN-SDXL-VAE/vae_decoder.mnn",
                    2_465_064L,
                ),
                Triple(
                    "vae_encoder.mnn",
                    "https://huggingface.co/Mr-J-369/Fancy-AI/resolve/main/MNN-SDXL-VAE/vae_encoder.mnn",
                    2_463_880L,
                ),
            )
        }
        vaeFiles.forEach { (name, url, size) ->
            val target = File(baseDir, name)
            if (!target.isFile || target.length() != size) {
                onLine("Downloading $name…")
                downloadFile(app, url, target, size) { copied, total ->
                    if (total > 0L) {
                        progress = copied.toFloat() / total.toFloat()
                    }
                }
            }
        }
    }

    companion object {
        private const val IMATRIX_CALIBRATION_STEPS = 4

        fun supportedFamilies(target: ConverterTarget): List<AuraImportFamily> = when (target) {
            ConverterTarget.GGUF -> AuraImportFamily.entries.filter { it.marker != null }
            ConverterTarget.MNN, ConverterTarget.QNN -> listOf(AuraImportFamily.SD15, AuraImportFamily.SDXL)
        }
    }
}
