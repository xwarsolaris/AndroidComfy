package com.androidcomfy.server

enum class BackendPreference {
    VULKAN_AUTO,
    CPU_ONLY,
}

data class ComputeDevice(
    val name: String,
    val description: String,
)

data class SdModelConfig(
    val diffusionModelPath: String = "/sdcard/AndroidComfy/models/anima-aesthetic-v1.1-Q8_0.gguf",
    val llmPath: String = "/sdcard/AndroidComfy/models/qwen_3_06b_base.safetensors",
    val vaePath: String = "/sdcard/AndroidComfy/models/qwen_image_vae.safetensors",
    val loraModelDir: String = "/sdcard/AndroidComfy/loras",
    val clipOnCpu: Boolean = true,
    val flashAttn: Boolean = false,
    val enableMmap: Boolean = true,
    val backendPreference: BackendPreference = BackendPreference.VULKAN_AUTO,
    val preferredDevice: String? = null,
    val vaeBackend: String? = null,
    val weightType: String = "auto",
    val allowCpuFallback: Boolean = true,
    val threads: Int = 8,
)

data class LoraSpec(
    val path: String,
    val multiplier: Float,
    val isHighNoise: Boolean = false,
)

data class ExtractedLoras(
    val cleanPrompt: String,
    val loras: List<LoraSpec>,
)

fun normalizeWeightType(raw: String?): String {
    val clean = raw?.trim()?.lowercase().orEmpty()
    return if (clean.isEmpty() || clean == "default" || clean == "auto") "auto" else clean
}

data class HiresFixConfig(
    val enabled: Boolean = false,
    val upscaler: String = "latent",
    val targetWidth: Int = 1440,
    val targetHeight: Int = 2560,
    val scale: Float = 2.0f,
    val steps: Int = 0,
    val denoise: Float = 0.45f,
)

data class RgbImage(
    val width: Int,
    val height: Int,
    val rgbBytes: ByteArray,
) {
    init {
        require(width > 0 && height > 0) { "Image dimensions must be positive: ${width}x$height" }
        require(rgbBytes.size == width * height * 3) {
            "Expected ${width * height * 3} RGB bytes for ${width}x$height, got ${rgbBytes.size}"
        }
    }
}

data class GenerationRequest(
    val prompt: String,
    val negativePrompt: String = "",
    val width: Int = 720,
    val height: Int = 1280,
    val steps: Int = 30,
    val cfgScale: Float = 5.3f,
    val flowShift: Float = 1.17f,
    val seed: Long = -1L,
    val sampler: String = "euler",
    val scheduler: String = "discrete",
    val vaeTiling: Boolean = false,
    val vaeTileSize: Int = 512,
    val initImage: RgbImage? = null,
    val strength: Float = 0.75f,
    val refImages: List<RgbImage> = emptyList(),
    val hiresFix: HiresFixConfig = HiresFixConfig(),
)

data class GenerationProgress(
    val stage: String,
    val samplePass: Int,
    val completed: Long,
    val total: Long,
)

data class GeneratedImage(
    val width: Int,
    val height: Int,
    val channels: Int,
    val rgbBytes: ByteArray,
)

fun parseComputeDevices(devicesOutput: String): List<ComputeDevice> = devicesOutput
    .lineSequence()
    .map { it.trim() }
    .filter { it.isNotEmpty() }
    .map { line ->
        val name = line.substringBefore('\t').trim()
        val desc = line.substringAfter('\t', name).trim()
        ComputeDevice(name = name, description = desc)
    }
    .toList()

fun resolveVaeTiling(
    explicitVaeTiling: Boolean?,
    defaultVaeTiling: Boolean,
    width: Int,
    height: Int,
    hiresEnabled: Boolean,
): Boolean {
    if (explicitVaeTiling != null) return explicitVaeTiling
    if (hiresEnabled || maxOf(width, height) > 1024) return true
    return defaultVaeTiling
}

private val LORA_TAG_REGEX = Regex("""<lora:([^:>]+):([^>]+)>""")
private val LORA_EXTENSIONS = listOf(".safetensors", ".gguf", ".pt", ".ckpt")

fun extractPromptLoras(
    prompt: String,
    loraModelDir: String,
    fileExists: (String) -> Boolean,
): ExtractedLoras {
    if (!prompt.contains("<lora:")) {
        return ExtractedLoras(prompt, emptyList())
    }
    val dir = loraModelDir.trimEnd('/', '\\')
    val merged = LinkedHashMap<Pair<String, Boolean>, Float>()
    val cleanPrompt = LORA_TAG_REGEX.replace(prompt) { match ->
        var rawPath = match.groupValues[1].trim()
        val mul = match.groupValues[2].trim().toFloatOrNull()
            ?: throw IllegalArgumentException("Invalid LoRA multiplier in '${match.value}'")
        var isHighNoise = false
        if (rawPath.startsWith("|high_noise|")) {
            rawPath = rawPath.removePrefix("|high_noise|")
            isHighNoise = true
        }
        val basePath = if (rawPath.startsWith("/") || (rawPath.length >= 2 && rawPath[1] == ':')) {
            rawPath
        } else if (dir.isNotEmpty()) {
            "$dir/$rawPath"
        } else {
            rawPath
        }
        val resolved = when {
            fileExists(basePath) -> basePath
            else -> LORA_EXTENSIONS.map { basePath + it }.firstOrNull { fileExists(it) }
                ?: throw IllegalArgumentException("LoRA file not found: $basePath (checked ${LORA_EXTENSIONS.joinToString()})")
        }
        val key = resolved to isHighNoise
        merged[key] = (merged[key] ?: 0f) + mul
        ""
    }.trim()

    val specs = merged.entries.map { (key, mul) ->
        LoraSpec(path = key.first, multiplier = mul, isHighNoise = key.second)
    }
    return ExtractedLoras(cleanPrompt = cleanPrompt, loras = specs)
}

fun resolveBackendSpec(config: SdModelConfig, devicesOutput: String): String {
    val baseDevice = if (config.backendPreference == BackendPreference.CPU_ONLY ||
        config.preferredDevice.equals("cpu", ignoreCase = true)
    ) {
        "cpu"
    } else {
        val explicitDevice = config.preferredDevice?.trim()?.takeIf { it.isNotEmpty() }
        if (explicitDevice != null) {
            explicitDevice
        } else {
            val vulkanDevice = parseComputeDevices(devicesOutput)
                .map { it.name }
                .firstOrNull { it.startsWith("Vulkan", ignoreCase = true) }

            if (vulkanDevice == null) {
                check(config.allowCpuFallback) {
                    "No Vulkan backend device found in sd_list_devices() and CPU fallback is disabled."
                }
                "cpu"
            } else {
                vulkanDevice
            }
        }
    }

    val overrides = mutableListOf<String>()
    if (!baseDevice.equals("cpu", ignoreCase = true) && config.clipOnCpu) {
        overrides += "te=cpu"
    }
    val explicitVae = config.vaeBackend?.trim()?.takeIf {
        it.isNotEmpty() && !it.equals("auto", ignoreCase = true)
    }
    if (explicitVae != null && !explicitVae.equals(baseDevice, ignoreCase = true)) {
        overrides += "vae=$explicitVae"
    }

    return if (overrides.isEmpty()) {
        baseDevice
    } else {
        "all=$baseDevice,${overrides.joinToString(",")}"
    }
}

fun validateGenerationRequest(request: GenerationRequest) {
    require(request.width > 0 && request.height > 0) {
        "Dimensions must be positive: ${request.width}x${request.height}"
    }
    require(request.width % 16 == 0 && request.height % 16 == 0) {
        "Dimensions must be divisible by 16 for Anima/Qwen VAE: ${request.width}x${request.height}"
    }
    require(request.steps > 0) { "steps must be > 0, got ${request.steps}" }
    require(request.cfgScale >= 0f) { "cfgScale must be >= 0, got ${request.cfgScale}" }
    require(request.flowShift > 0f) { "flowShift must be > 0, got ${request.flowShift}" }
    require(request.strength in 0.0f..1.0f) { "strength must be in [0, 1], got ${request.strength}" }
    if (request.hiresFix.enabled) {
        require(request.hiresFix.denoise in 0.0001f..1.0f) {
            "hiresFix.denoise must be in [0.0001, 1.0], got ${request.hiresFix.denoise}"
        }
        if (request.hiresFix.targetWidth > 0 || request.hiresFix.targetHeight > 0) {
            require(request.hiresFix.targetWidth > 0 && request.hiresFix.targetHeight > 0) {
                "Both hiresFix targetWidth and targetHeight must be positive when specified"
            }
            require(request.hiresFix.targetWidth % 16 == 0 && request.hiresFix.targetHeight % 16 == 0) {
                "hiresFix target dimensions must be divisible by 16: ${request.hiresFix.targetWidth}x${request.hiresFix.targetHeight}"
            }
        } else {
            require(request.hiresFix.scale > 0f) { "hiresFix.scale must be > 0" }
        }
    }
}

fun argbPixelsToRgb(argb: IntArray): ByteArray {
    val rgb = ByteArray(argb.size * 3)
    for (i in argb.indices) {
        val px = argb[i]
        val base = i * 3
        rgb[base] = ((px ushr 16) and 0xFF).toByte()
        rgb[base + 1] = ((px ushr 8) and 0xFF).toByte()
        rgb[base + 2] = (px and 0xFF).toByte()
    }
    return rgb
}

fun rgbToArgbPixels(rgb: ByteArray, width: Int, height: Int): IntArray {
    require(rgb.size == width * height * 3) {
        "Expected ${width * height * 3} RGB bytes, got ${rgb.size}"
    }
    val argb = IntArray(width * height)
    for (i in argb.indices) {
        val base = i * 3
        val r = rgb[base].toInt() and 0xFF
        val g = rgb[base + 1].toInt() and 0xFF
        val b = rgb[base + 2].toInt() and 0xFF
        argb[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }
    return argb
}
