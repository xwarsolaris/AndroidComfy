package com.androidcomfy.server

import android.content.ComponentCallbacks2
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class SdEngine(
    private val nativeApi: SdNativeApi = SdNativeBridge,
    private val fileExists: (String) -> Boolean = { path -> File(path).isFile },
) {
    private val stateLock = Any()
    private val generating = AtomicBoolean(false)

    private var loadedConfig: SdModelConfig? = null
    private var activeBackend: String? = null

    val isGenerating: Boolean
        get() = generating.get()

    fun currentBackend(): String? = synchronized(stateLock) { activeBackend }
    fun currentConfig(): SdModelConfig? = synchronized(stateLock) { loadedConfig }
    fun isContextLoaded(): Boolean = synchronized(stateLock) { loadedConfig != null }
    fun listDevices(): List<ComputeDevice> =
        runCatching { parseComputeDevices(nativeApi.nativeListDevices()) }.getOrDefault(emptyList())

    fun ensureLoaded(config: SdModelConfig): String = synchronized(stateLock) {
        if (loadedConfig == config && activeBackend != null) {
            return activeBackend!!
        }

        require(config.diffusionModelPath.isNotBlank() && fileExists(config.diffusionModelPath)) {
            "Diffusion model file not found: ${config.diffusionModelPath}"
        }
        if (config.llmPath.isNotBlank()) {
            require(fileExists(config.llmPath)) {
                "LLM/text encoder file not found: ${config.llmPath}"
            }
        }
        if (config.vaePath.isNotBlank()) {
            require(fileExists(config.vaePath)) {
                "VAE file not found: ${config.vaePath}"
            }
        }

        val devices = nativeApi.nativeListDevices()
        val requestedBackend = resolveBackendSpec(config, devices)
        val resolvedBackend = nativeApi.nativeInitContext(
            diffusionModelPath = config.diffusionModelPath,
            llmPath = config.llmPath,
            vaePath = config.vaePath,
            backendSpec = requestedBackend,
            weightType = normalizeWeightType(config.weightType),
            allowCpuFallback = config.allowCpuFallback,
            flashAttn = config.flashAttn,
            enableMmap = config.enableMmap,
            threads = config.threads,
        )
        loadedConfig = config
        activeBackend = resolvedBackend
        resolvedBackend
    }

    fun generate(
        config: SdModelConfig,
        request: GenerationRequest,
        onProgress: ((GenerationProgress) -> Unit)? = null,
    ): GeneratedImage {
        validateGenerationRequest(request)
        ensureLoaded(config)

        check(generating.compareAndSet(false, true)) {
            "Another generation is already in progress."
        }
        try {
            val outShape = IntArray(3)
            val refArray = if (request.refImages.isNotEmpty()) {
                Array(request.refImages.size) { idx -> request.refImages[idx].rgbBytes }
            } else {
                null
            }
            val refWidths = if (request.refImages.isNotEmpty()) {
                IntArray(request.refImages.size) { idx -> request.refImages[idx].width }
            } else {
                null
            }
            val refHeights = if (request.refImages.isNotEmpty()) {
                IntArray(request.refImages.size) { idx -> request.refImages[idx].height }
            } else {
                null
            }

            val callback = onProgress?.let { listener ->
                SdNativeApi.ProgressCallback { stage, samplePass, completed, total ->
                    listener(GenerationProgress(stage, samplePass, completed, total))
                }
            }

            val extractedLoras = extractPromptLoras(request.prompt, config.loraModelDir, fileExists)
            val loraPaths = if (extractedLoras.loras.isNotEmpty()) {
                Array(extractedLoras.loras.size) { idx -> extractedLoras.loras[idx].path }
            } else {
                null
            }
            val loraMultipliers = if (extractedLoras.loras.isNotEmpty()) {
                FloatArray(extractedLoras.loras.size) { idx -> extractedLoras.loras[idx].multiplier }
            } else {
                null
            }
            val loraHighNoise = if (extractedLoras.loras.isNotEmpty()) {
                BooleanArray(extractedLoras.loras.size) { idx -> extractedLoras.loras[idx].isHighNoise }
            } else {
                null
            }

            val bytes = nativeApi.nativeGenerate(
                prompt = extractedLoras.cleanPrompt,
                negativePrompt = request.negativePrompt,
                width = request.width,
                height = request.height,
                steps = request.steps,
                cfgScale = request.cfgScale,
                flowShift = request.flowShift,
                seed = request.seed,
                sampler = request.sampler,
                scheduler = request.scheduler,
                vaeTiling = request.vaeTiling,
                vaeTileSize = request.vaeTileSize,
                loraPaths = loraPaths,
                loraMultipliers = loraMultipliers,
                loraHighNoise = loraHighNoise,
                initImageRgb = request.initImage?.rgbBytes,
                initWidth = request.initImage?.width ?: 0,
                initHeight = request.initImage?.height ?: 0,
                strength = request.strength,
                refImagesRgb = refArray,
                refWidths = refWidths,
                refHeights = refHeights,
                hiresEnabled = request.hiresFix.enabled,
                hiresUpscaler = request.hiresFix.upscaler,
                hiresTargetWidth = request.hiresFix.targetWidth,
                hiresTargetHeight = request.hiresFix.targetHeight,
                hiresScale = request.hiresFix.scale,
                hiresSteps = request.hiresFix.steps,
                hiresDenoise = request.hiresFix.denoise,
                outShape = outShape,
                progressCallback = callback,
            )

            val outW = outShape[0]
            val outH = outShape[1]
            val outCh = outShape[2]
            check(outW > 0 && outH > 0 && outCh > 0 && bytes.size == outW * outH * outCh) {
                "Invalid native output shape ${outW}x${outH}x$outCh for ${bytes.size} bytes"
            }
            return GeneratedImage(width = outW, height = outH, channels = outCh, rgbBytes = bytes)
        } finally {
            generating.set(false)
        }
    }

    fun cancel() {
        nativeApi.nativeCancel()
    }

    fun unloadModels(): Boolean {
        if (generating.get()) {
            return false
        }
        return synchronized(stateLock) {
            nativeApi.nativeUnloadModels()
        }
    }

    fun release() {
        synchronized(stateLock) {
            nativeApi.nativeReleaseContext()
            loadedConfig = null
            activeBackend = null
        }
    }

    fun onTrimMemory(level: Int): Boolean {
        val criticalMemoryPressure =
            (level in TRIM_LEVEL_RUNNING_CRITICAL until ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) ||
                level >= TRIM_LEVEL_MODERATE
        if (!criticalMemoryPressure || generating.get()) {
            return false
        }
        return unloadModels()
    }

    private companion object {
        const val TRIM_LEVEL_RUNNING_CRITICAL = 15
        const val TRIM_LEVEL_MODERATE = 60
    }
}
