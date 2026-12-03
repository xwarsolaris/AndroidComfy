package com.androidcomfy.server

interface SdNativeApi {
    fun interface ProgressCallback {
        fun onProgress(stage: String, samplePass: Int, completed: Long, total: Long)
    }

    fun nativeVersion(): String
    fun nativeListDevices(): String
    fun nativeInitContext(
        diffusionModelPath: String,
        llmPath: String,
        vaePath: String,
        backendSpec: String,
        weightType: String,
        allowCpuFallback: Boolean,
        flashAttn: Boolean,
        enableMmap: Boolean,
        threads: Int,
    ): String

    fun nativeUnloadModels(): Boolean
    fun nativeReleaseContext()
    fun nativeCancel()

    fun nativeGenerate(
        prompt: String,
        negativePrompt: String,
        width: Int,
        height: Int,
        steps: Int,
        cfgScale: Float,
        flowShift: Float,
        seed: Long,
        sampler: String,
        scheduler: String,
        vaeTiling: Boolean,
        vaeTileSize: Int,
        loraPaths: Array<String>?,
        loraMultipliers: FloatArray?,
        loraHighNoise: BooleanArray?,
        initImageRgb: ByteArray?,
        initWidth: Int,
        initHeight: Int,
        strength: Float,
        refImagesRgb: Array<ByteArray>?,
        refWidths: IntArray?,
        refHeights: IntArray?,
        hiresEnabled: Boolean,
        hiresUpscaler: String,
        hiresTargetWidth: Int,
        hiresTargetHeight: Int,
        hiresScale: Float,
        hiresSteps: Int,
        hiresDenoise: Float,
        outShape: IntArray,
        progressCallback: ProgressCallback?,
    ): ByteArray
}

object SdNativeBridge : SdNativeApi {
    init {
        System.loadLibrary("sd_jni")
    }

    external override fun nativeVersion(): String
    external override fun nativeListDevices(): String
    external override fun nativeInitContext(
        diffusionModelPath: String,
        llmPath: String,
        vaePath: String,
        backendSpec: String,
        weightType: String,
        allowCpuFallback: Boolean,
        flashAttn: Boolean,
        enableMmap: Boolean,
        threads: Int,
    ): String

    external override fun nativeUnloadModels(): Boolean
    external override fun nativeReleaseContext()
    external override fun nativeCancel()

    external override fun nativeGenerate(
        prompt: String,
        negativePrompt: String,
        width: Int,
        height: Int,
        steps: Int,
        cfgScale: Float,
        flowShift: Float,
        seed: Long,
        sampler: String,
        scheduler: String,
        vaeTiling: Boolean,
        vaeTileSize: Int,
        loraPaths: Array<String>?,
        loraMultipliers: FloatArray?,
        loraHighNoise: BooleanArray?,
        initImageRgb: ByteArray?,
        initWidth: Int,
        initHeight: Int,
        strength: Float,
        refImagesRgb: Array<ByteArray>?,
        refWidths: IntArray?,
        refHeights: IntArray?,
        hiresEnabled: Boolean,
        hiresUpscaler: String,
        hiresTargetWidth: Int,
        hiresTargetHeight: Int,
        hiresScale: Float,
        hiresSteps: Int,
        hiresDenoise: Float,
        outShape: IntArray,
        progressCallback: SdNativeApi.ProgressCallback?,
    ): ByteArray
}
