package com.androidcomfy.server

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.contentType
import io.ktor.server.request.receive
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.toByteArray
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.Json
import java.util.Base64

@OptIn(ExperimentalSerializationApi::class)
private val serverJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
}

fun Application.configureAndroidComfyRoutes(
    queue: GenerationQueue,
    imageStore: ImageStore,
    telemetryProvider: TelemetryProvider,
    engine: SdEngine,
    defaultVaeTilingProvider: () -> Boolean = { false },
) {
    install(ContentNegotiation) {
        json(serverJson)
    }

    install(StatusPages) {
        exception<IllegalArgumentException> { call, cause ->
            call.respond(HttpStatusCode.BadRequest, ErrorResponseDto(cause.message ?: "Invalid request"))
        }
        exception<IllegalStateException> { call, cause ->
            call.respond(HttpStatusCode.InternalServerError, ErrorResponseDto(cause.message ?: "Internal error"))
        }
        exception<Throwable> { call, cause ->
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorResponseDto(cause.message ?: cause::class.java.simpleName),
            )
        }
    }

    routing {
        get("/status") {
            val snap = queue.snapshot.value
            val tel = telemetryProvider.snapshot()
            call.respond(
                StatusResponseDto(
                    serverRunning = snap.serverRunning,
                    port = snap.port,
                    modelLoaded = engine.isContextLoaded(),
                    activeBackend = engine.currentBackend(),
                    activeJobId = snap.activeJobId,
                    stage = snap.stage,
                    samplePass = snap.samplePass,
                    completedSteps = snap.completedSteps,
                    totalSteps = snap.totalSteps,
                    queueDepth = queue.pendingCount(),
                    lastError = snap.lastError,
                    telemetry = tel,
                ),
            )
        }

        get("/queue") {
            val active = queue.activeJob()?.toDto()
            val all = queue.listJobs().map { it.toDto() }
            call.respond(
                QueueResponseDto(
                    activeJob = active,
                    pendingCount = queue.pendingCount(),
                    jobs = all,
                ),
            )
        }

        get("/outputs/{id}") {
            val id = call.parameters["id"]
                ?: return@get call.respond(HttpStatusCode.BadRequest, ErrorResponseDto("Missing output id"))
            if (id.contains('/') || id.contains('\\') || id.contains("..")) {
                return@get call.respond(HttpStatusCode.BadRequest, ErrorResponseDto("Invalid output id"))
            }
            val saved = imageStore.resolve(id)
                ?: return@get call.respond(HttpStatusCode.NotFound, ErrorResponseDto("Output not found: $id"))
            val bytes = saved.file.readBytes()
            val contentType = ContentType.parse(saved.mimeType)
            call.respondBytes(bytes, contentType)
        }

        post("/generate/txt2img") {
            val dto = call.receive<Txt2ImgRequestDto>()
            val isAsync = call.request.queryParameters["async"]?.toBooleanStrictOrNull() == true
            val format = OutputFormat.fromString(dto.outputFormat)
            val req = GenerationRequest(
                prompt = dto.prompt,
                negativePrompt = dto.negativePrompt,
                width = dto.width,
                height = dto.height,
                steps = dto.steps,
                cfgScale = dto.cfg,
                flowShift = dto.flowShift,
                seed = dto.seed,
                sampler = dto.sampler,
                scheduler = dto.scheduler,
                vaeTiling = resolveVaeTiling(
                    explicitVaeTiling = dto.vaeTiling,
                    defaultVaeTiling = defaultVaeTilingProvider(),
                    width = dto.width,
                    height = dto.height,
                    hiresEnabled = dto.hiresFix.enabled,
                ),
                vaeTileSize = dto.vaeTileSize,
                hiresFix = dto.hiresFix.toConfig(),
            )
            respondQueuedJob(
                call = call,
                queue = queue,
                imageStore = imageStore,
                type = "txt2img",
                request = req,
                format = format,
                isAsync = isAsync,
                returnBase64 = dto.returnBase64,
                flashAttnOverride = dto.flashAttn,
                nThreadsOverride = dto.nThreads,
            )
        }

        post("/generate/img2img") {
            val isAsync = call.request.queryParameters["async"]?.toBooleanStrictOrNull() == true
            val contentType = call.request.contentType()
            val parsed = if (contentType.match(ContentType.MultiPart.FormData)) {
                parseMultipartImg2Img(call, imageStore, defaultVaeTilingProvider())
            } else {
                val dto = call.receive<Img2ImgRequestDto>()
                parseJsonImg2Img(dto, imageStore, defaultVaeTilingProvider())
            }
            respondQueuedJob(
                call = call,
                queue = queue,
                imageStore = imageStore,
                type = "img2img",
                request = parsed.request,
                format = parsed.format,
                isAsync = isAsync,
                returnBase64 = parsed.returnBase64,
                flashAttnOverride = parsed.flashAttnOverride,
                nThreadsOverride = parsed.nThreadsOverride,
            )
        }

        post("/cancel") {
            val queryJobId = call.request.queryParameters["job_id"]
            val bodyText = runCatching { call.receiveText() }.getOrDefault("").trim()
            val bodyJobId = if (bodyText.isNotEmpty()) {
                runCatching { serverJson.decodeFromString<CancelRequestDto>(bodyText).jobId }.getOrNull()
            } else {
                null
            }
            val outcome = queue.cancel(queryJobId ?: bodyJobId)
            call.respond(
                CancelResponseDto(
                    cancelled = outcome.cancelled,
                    jobId = outcome.jobId,
                    detail = outcome.detail,
                ),
            )
        }

        post("/unload") {
            val unloaded = queue.unloadModels()
            if (unloaded) {
                call.respond(HttpStatusCode.OK, UnloadResponseDto(true, "Models unloaded"))
            } else {
                call.respond(
                    HttpStatusCode.Conflict,
                    UnloadResponseDto(false, "Cannot unload while rendering or context not loaded"),
                )
            }
        }
    }
}

private suspend fun respondQueuedJob(
    call: ApplicationCall,
    queue: GenerationQueue,
    imageStore: ImageStore,
    type: String,
    request: GenerationRequest,
    format: OutputFormat,
    isAsync: Boolean,
    returnBase64: Boolean,
    flashAttnOverride: Boolean? = null,
    nThreadsOverride: Int? = null,
) {
    val (queuedRecord, deferred) = queue.enqueue(type, request, format, flashAttnOverride, nThreadsOverride)
    if (isAsync) {
        call.respond(HttpStatusCode.Accepted, queuedRecord.toDto())
        return
    }
    val finished = deferred.await()
    val b64 = if (returnBase64 && finished.status == JobStatus.COMPLETED && finished.outputFileName != null) {
        imageStore.resolve(finished.outputFileName)?.file?.readBytes()?.let {
            Base64.getEncoder().encodeToString(it)
        }
    } else {
        null
    }
    when (finished.status) {
        JobStatus.COMPLETED -> call.respond(HttpStatusCode.OK, finished.toDto(b64))
        JobStatus.CANCELLED -> call.respond(HttpStatusCode.Conflict, finished.toDto())
        else -> call.respond(HttpStatusCode.InternalServerError, finished.toDto())
    }
}

private data class ParsedImg2Img(
    val request: GenerationRequest,
    val format: OutputFormat,
    val returnBase64: Boolean,
    val flashAttnOverride: Boolean? = null,
    val nThreadsOverride: Int? = null,
)

private fun parseJsonImg2Img(
    dto: Img2ImgRequestDto,
    imageStore: ImageStore,
    defaultVaeTiling: Boolean,
): ParsedImg2Img {
    val mode = dto.mode.trim().lowercase()
    val initImage = if (mode == "init_image" && !dto.imageBase64.isNullOrBlank()) {
        imageStore.decodeToRgb(decodeBase64Payload(dto.imageBase64))
    } else {
        null
    }
    val refImages = when {
        dto.refImagesBase64.isNotEmpty() -> dto.refImagesBase64.map {
            imageStore.decodeToRgb(decodeBase64Payload(it))
        }
        mode == "ref_images" && !dto.imageBase64.isNullOrBlank() -> listOf(
            imageStore.decodeToRgb(decodeBase64Payload(dto.imageBase64)),
        )
        else -> emptyList()
    }
    require(initImage != null || refImages.isNotEmpty()) {
        "img2img requires 'image_base64' or 'ref_images_base64'"
    }
    val strength = dto.denoise ?: dto.strength ?: 0.75f
    val format = OutputFormat.fromString(dto.outputFormat)
    val req = GenerationRequest(
        prompt = dto.prompt,
        negativePrompt = dto.negativePrompt,
        width = dto.width,
        height = dto.height,
        steps = dto.steps,
        cfgScale = dto.cfg,
        flowShift = dto.flowShift,
        seed = dto.seed,
        sampler = dto.sampler,
        scheduler = dto.scheduler,
        vaeTiling = resolveVaeTiling(
            explicitVaeTiling = dto.vaeTiling,
            defaultVaeTiling = defaultVaeTiling,
            width = dto.width,
            height = dto.height,
            hiresEnabled = dto.hiresFix.enabled,
        ),
        vaeTileSize = dto.vaeTileSize,
        initImage = initImage,
        strength = strength,
        refImages = refImages,
        hiresFix = dto.hiresFix.toConfig(),
    )
    return ParsedImg2Img(req, format, dto.returnBase64, dto.flashAttn, dto.nThreads)
}

private suspend fun parseMultipartImg2Img(
    call: ApplicationCall,
    imageStore: ImageStore,
    defaultVaeTiling: Boolean,
): ParsedImg2Img {
    val fields = mutableMapOf<String, String>()
    var initBytes: ByteArray? = null
    val refBytesList = mutableListOf<ByteArray>()

    val multipart = call.receiveMultipart(formFieldLimit = 64L * 1024L * 1024L)
    multipart.forEachPart { part ->
        try {
            val name = part.name?.trim()?.lowercase() ?: ""
            when (part) {
                is PartData.FormItem -> fields[name] = part.value
                is PartData.FileItem -> {
                    val bytes = part.provider().toByteArray()
                    if (bytes.isNotEmpty()) {
                        when (name) {
                            "ref_images", "ref_image" -> refBytesList += bytes
                            else -> if (initBytes == null) initBytes = bytes else refBytesList += bytes
                        }
                    }
                }
                else -> Unit
            }
        } finally {
            part.dispose()
        }
    }

    val payloadJson = fields["payload"]
    val baseDto = if (!payloadJson.isNullOrBlank()) {
        serverJson.decodeFromString<Img2ImgRequestDto>(payloadJson)
    } else {
        Img2ImgRequestDto(
            prompt = fields["prompt"]
                ?: throw IllegalArgumentException("Missing 'prompt' field in multipart img2img request"),
            negativePrompt = fields["negative_prompt"] ?: "",
            width = fields["width"]?.toIntOrNull() ?: 720,
            height = fields["height"]?.toIntOrNull() ?: 1280,
            steps = fields["steps"]?.toIntOrNull() ?: 30,
            cfg = fields["cfg"]?.toFloatOrNull() ?: 5.3f,
            flowShift = fields["flow_shift"]?.toFloatOrNull() ?: 1.17f,
            seed = fields["seed"]?.toLongOrNull() ?: -1L,
            sampler = fields["sampler"] ?: "euler",
            scheduler = fields["scheduler"] ?: "discrete",
            vaeTiling = fields["vae_tiling"]?.toBooleanStrictOrNull(),
            vaeTileSize = fields["vae_tile_size"]?.toIntOrNull() ?: 512,
            flashAttn = fields["flash_attn"]?.toBooleanStrictOrNull(),
            nThreads = fields["n_threads"]?.toIntOrNull(),
            outputFormat = fields["output_format"] ?: "png",
            returnBase64 = fields["return_base64"]?.toBooleanStrictOrNull() ?: false,
            mode = fields["mode"] ?: "init_image",
            denoise = fields["denoise"]?.toFloatOrNull(),
            strength = fields["strength"]?.toFloatOrNull(),
            hiresFix = HiresFixDto(
                enabled = fields["hires_enabled"]?.toBooleanStrictOrNull() ?: false,
                upscaler = fields["hires_upscaler"] ?: "latent",
                targetWidth = fields["hires_target_width"]?.toIntOrNull() ?: 1440,
                targetHeight = fields["hires_target_height"]?.toIntOrNull() ?: 2560,
                scale = fields["hires_scale"]?.toFloatOrNull() ?: 2.0f,
                steps = fields["hires_steps"]?.toIntOrNull() ?: 0,
                denoise = fields["hires_denoise"]?.toFloatOrNull() ?: 0.45f,
            ),
        )
    }

    val mode = baseDto.mode.trim().lowercase()
    val decodedInit = if (mode == "init_image" && initBytes != null) {
        imageStore.decodeToRgb(initBytes!!)
    } else {
        null
    }
    val decodedRefs = buildList {
        if (mode == "ref_images" && initBytes != null) {
            add(imageStore.decodeToRgb(initBytes!!))
        }
        refBytesList.forEach { add(imageStore.decodeToRgb(it)) }
    }
    require(decodedInit != null || decodedRefs.isNotEmpty()) {
        "Multipart img2img requires an 'image' or 'ref_images' file part"
    }

    val strength = baseDto.denoise ?: baseDto.strength ?: 0.75f
    val format = OutputFormat.fromString(baseDto.outputFormat)
    val req = GenerationRequest(
        prompt = baseDto.prompt,
        negativePrompt = baseDto.negativePrompt,
        width = baseDto.width,
        height = baseDto.height,
        steps = baseDto.steps,
        cfgScale = baseDto.cfg,
        flowShift = baseDto.flowShift,
        seed = baseDto.seed,
        sampler = baseDto.sampler,
        scheduler = baseDto.scheduler,
        vaeTiling = resolveVaeTiling(
            explicitVaeTiling = baseDto.vaeTiling,
            defaultVaeTiling = defaultVaeTiling,
            width = baseDto.width,
            height = baseDto.height,
            hiresEnabled = baseDto.hiresFix.enabled,
        ),
        vaeTileSize = baseDto.vaeTileSize,
        initImage = decodedInit,
        strength = strength,
        refImages = decodedRefs,
        hiresFix = baseDto.hiresFix.toConfig(),
    )
    return ParsedImg2Img(req, format, baseDto.returnBase64, baseDto.flashAttn, baseDto.nThreads)
}

private fun decodeBase64Payload(raw: String): ByteArray {
    val clean = raw.substringAfter("base64,", raw).trim()
    return Base64.getDecoder().decode(clean)
}

private fun JobRecord.toDto(imageBase64: String? = null): JobResponseDto = JobResponseDto(
    jobId = id,
    type = type,
    status = status.name,
    prompt = prompt,
    width = width,
    height = height,
    outputFile = outputFileName,
    outputUrl = outputUrl,
    mediaStoreUri = mediaStoreUri,
    imageBase64 = imageBase64,
    error = error,
    progress = progress?.let {
        ProgressDto(
            stage = it.stage,
            samplePass = it.samplePass,
            completed = it.completed,
            total = it.total,
        )
    },
)

class LocalHttpServer(
    private val queue: GenerationQueue,
    private val imageStore: ImageStore,
    private val telemetryProvider: TelemetryProvider,
    private val engine: SdEngine,
    private val port: Int = 8188,
    private val defaultVaeTilingProvider: () -> Boolean = { false },
) {
    private var server: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null

    fun start() {
        if (server != null) return
        val sdEngine = this.engine
        val vaeTilingProvider = this.defaultVaeTilingProvider
        val instance = embeddedServer(CIO, host = "0.0.0.0", port = port) {
            configureAndroidComfyRoutes(queue, imageStore, telemetryProvider, sdEngine, vaeTilingProvider)
        }
        instance.start(wait = false)
        server = instance
    }

    fun stop() {
        server?.stop(gracePeriodMillis = 1000, timeoutMillis = 3000)
        server = null
    }
}
