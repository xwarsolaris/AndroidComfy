package com.androidcomfy.server

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class HiresFixDto(
    val enabled: Boolean = false,
    val upscaler: String = "latent",
    @SerialName("target_width") val targetWidth: Int = 1440,
    @SerialName("target_height") val targetHeight: Int = 2560,
    val scale: Float = 2.0f,
    val steps: Int = 0,
    val denoise: Float = 0.45f,
) {
    fun toConfig(): HiresFixConfig = HiresFixConfig(
        enabled = enabled,
        upscaler = upscaler,
        targetWidth = targetWidth,
        targetHeight = targetHeight,
        scale = scale,
        steps = steps,
        denoise = denoise,
    )
}

@Serializable
data class Txt2ImgRequestDto(
    val prompt: String,
    @SerialName("negative_prompt") val negativePrompt: String = "",
    val width: Int = 720,
    val height: Int = 1280,
    val steps: Int = 30,
    val cfg: Float = 5.3f,
    @SerialName("flow_shift") val flowShift: Float = 1.17f,
    val seed: Long = -1L,
    val sampler: String = "euler",
    val scheduler: String = "discrete",
    @SerialName("vae_tiling") val vaeTiling: Boolean? = null,
    @SerialName("vae_tile_size") val vaeTileSize: Int = 512,
    @SerialName("flash_attn") val flashAttn: Boolean? = null,
    @SerialName("n_threads") val nThreads: Int? = null,
    @SerialName("output_format") val outputFormat: String = "png",
    @SerialName("return_base64") val returnBase64: Boolean = false,
    @SerialName("hires_fix") val hiresFix: HiresFixDto = HiresFixDto(),
)

@Serializable
data class Img2ImgRequestDto(
    val prompt: String,
    @SerialName("negative_prompt") val negativePrompt: String = "",
    val width: Int = 720,
    val height: Int = 1280,
    val steps: Int = 30,
    val cfg: Float = 5.3f,
    @SerialName("flow_shift") val flowShift: Float = 1.17f,
    val seed: Long = -1L,
    val sampler: String = "euler",
    val scheduler: String = "discrete",
    @SerialName("vae_tiling") val vaeTiling: Boolean? = null,
    @SerialName("vae_tile_size") val vaeTileSize: Int = 512,
    @SerialName("flash_attn") val flashAttn: Boolean? = null,
    @SerialName("n_threads") val nThreads: Int? = null,
    @SerialName("output_format") val outputFormat: String = "png",
    @SerialName("return_base64") val returnBase64: Boolean = false,
    val mode: String = "init_image",
    val denoise: Float? = null,
    val strength: Float? = null,
    @SerialName("image_base64") val imageBase64: String? = null,
    @SerialName("ref_images_base64") val refImagesBase64: List<String> = emptyList(),
    @SerialName("hires_fix") val hiresFix: HiresFixDto = HiresFixDto(),
)

@Serializable
data class ProgressDto(
    val stage: String,
    @SerialName("sample_pass") val samplePass: Int,
    val completed: Long,
    val total: Long,
)

@Serializable
data class JobResponseDto(
    @SerialName("job_id") val jobId: String,
    val type: String,
    val status: String,
    val prompt: String,
    val width: Int,
    val height: Int,
    @SerialName("output_file") val outputFile: String? = null,
    @SerialName("output_url") val outputUrl: String? = null,
    @SerialName("media_store_uri") val mediaStoreUri: String? = null,
    @SerialName("image_base64") val imageBase64: String? = null,
    val error: String? = null,
    val progress: ProgressDto? = null,
)

@Serializable
data class StatusResponseDto(
    @SerialName("server_running") val serverRunning: Boolean,
    val port: Int,
    @SerialName("model_loaded") val modelLoaded: Boolean,
    @SerialName("active_backend") val activeBackend: String? = null,
    @SerialName("active_job_id") val activeJobId: String? = null,
    val stage: String? = null,
    @SerialName("sample_pass") val samplePass: Int = 0,
    @SerialName("completed_steps") val completedSteps: Long = 0,
    @SerialName("total_steps") val totalSteps: Long = 0,
    @SerialName("queue_depth") val queueDepth: Int = 0,
    @SerialName("last_error") val lastError: String? = null,
    val telemetry: SystemTelemetry,
)

@Serializable
data class QueueResponseDto(
    @SerialName("active_job") val activeJob: JobResponseDto? = null,
    @SerialName("pending_count") val pendingCount: Int,
    val jobs: List<JobResponseDto>,
)

@Serializable
data class CancelRequestDto(
    @SerialName("job_id") val jobId: String? = null,
)

@Serializable
data class CancelResponseDto(
    val cancelled: Boolean,
    @SerialName("job_id") val jobId: String? = null,
    val detail: String,
)

@Serializable
data class UnloadResponseDto(
    val unloaded: Boolean,
    val detail: String,
)

@Serializable
data class ErrorResponseDto(
    val error: String,
)
