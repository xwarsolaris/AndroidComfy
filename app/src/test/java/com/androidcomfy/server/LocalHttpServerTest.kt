package com.androidcomfy.server

import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class LocalHttpServerTest {

    private val json = Json { ignoreUnknownKeys = true }

    private class FakeNativeBackend(
        private val delayMs: Long = 0L,
    ) : SdNativeApi {
        val activeCount = AtomicInteger(0)
        val maxConcurrent = AtomicInteger(0)
        val executedPrompts = mutableListOf<String>()
        var cancelCalls = 0
        var unloadCalls = 0

        var lastSteps = 0
        var lastThreads = 0
        var lastCfg = 0f
        var lastFlowShift = 0f
        var lastSampler = ""
        var lastScheduler = ""
        var lastInitSize = 0
        var lastRefCount = 0
        var lastHiresEnabled = false
        var lastHiresW = 0
        var lastHiresH = 0

        override fun nativeVersion(): String = "test"
        override fun nativeListDevices(): String = "Vulkan0\tImmortalis-G925\nCPU\tARM64"
        override fun nativeInitContext(
            diffusionModelPath: String,
            llmPath: String,
            vaePath: String,
            backendSpec: String,
            weightType: String,
            allowCpuFallback: Boolean,
            flashAttn: Boolean,
            enableMmap: Boolean,
            threads: Int,
        ): String {
            lastThreads = threads
            return backendSpec
        }

        override fun nativeUnloadModels(): Boolean {
            unloadCalls++
            return true
        }

        override fun nativeReleaseContext() = Unit
        override fun nativeCancel() {
            cancelCalls++
        }

        override fun nativeGenerate(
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
        ): ByteArray {
            val nowActive = activeCount.incrementAndGet()
            maxConcurrent.updateAndGet { prev -> maxOf(prev, nowActive) }
            try {
                synchronized(executedPrompts) { executedPrompts += prompt }
                lastSteps = steps
                lastCfg = cfgScale
                lastFlowShift = flowShift
                lastSampler = sampler
                lastScheduler = scheduler
                lastInitSize = initImageRgb?.size ?: 0
                lastRefCount = refImagesRgb?.size ?: 0
                lastHiresEnabled = hiresEnabled
                lastHiresW = hiresTargetWidth
                lastHiresH = hiresTargetHeight

                if (delayMs > 0) {
                    Thread.sleep(delayMs)
                }
                progressCallback?.onProgress("sampling", 1, steps.toLong(), steps.toLong())

                val outW = if (hiresEnabled && hiresTargetWidth > 0) hiresTargetWidth else width
                val outH = if (hiresEnabled && hiresTargetHeight > 0) hiresTargetHeight else height
                outShape[0] = outW
                outShape[1] = outH
                outShape[2] = 3
                return ByteArray(outW * outH * 3) { 0x33 }
            } finally {
                activeCount.decrementAndGet()
            }
        }
    }

    private class TempDirImageStore(private val dir: File) : ImageStore {
        override fun save(jobId: String, image: GeneratedImage, format: OutputFormat): SavedImage {
            dir.mkdirs()
            val name = "$jobId.${format.extension}"
            val file = File(dir, name)
            file.writeBytes(image.rgbBytes.copyOf(minOf(64, image.rgbBytes.size)))
            return SavedImage(jobId, name, file, format.mimeType, "content://media/external/images/media/1")
        }

        override fun resolve(idOrFileName: String): SavedImage? {
            if (idOrFileName.contains("..") || idOrFileName.contains('/') || idOrFileName.contains('\\')) {
                return null
            }
            val file = File(dir, idOrFileName)
            if (!file.isFile) return null
            val fmt = if (idOrFileName.endsWith(".webp")) OutputFormat.WEBP else OutputFormat.PNG
            return SavedImage(idOrFileName.substringBeforeLast('.'), file.name, file, fmt.mimeType)
        }

        override fun decodeToRgb(encodedBytes: ByteArray): RgbImage {
            require(encodedBytes.isNotEmpty()) { "Empty image bytes" }
            return RgbImage(16, 16, ByteArray(16 * 16 * 3) { 0x22 })
        }
    }

    private class FakeTelemetryProvider : TelemetryProvider {
        override fun snapshot(): SystemTelemetry = SystemTelemetry(
            ramUsedMb = 4200L,
            ramTotalMb = 12288L,
            ramAvailableMb = 8088L,
            lowMemory = false,
            thermalStatus = "NONE",
            thermalHeadroom = 0.92f,
        )
    }

    private fun withTestServer(
        delayMs: Long = 0L,
        block: suspend io.ktor.server.testing.ApplicationTestBuilder.(
            FakeNativeBackend,
            GenerationQueue,
            SdEngine,
        ) -> Unit,
    ) = testApplication {
        val tempDir = Files.createTempDirectory("androidcomfy-test").toFile()
        val native = FakeNativeBackend(delayMs = delayMs)
        val engine = SdEngine(nativeApi = native, fileExists = { true })
        val store = TempDirImageStore(tempDir)
        val telemetry = FakeTelemetryProvider()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val queue = GenerationQueue(engine, store, { SdModelConfig() }, scope)
        queue.setServerState(running = true, port = 8188)

        application {
            configureAndroidComfyRoutes(queue, store, telemetry, engine)
        }

        try {
            block(native, queue, engine)
        } finally {
            scope.cancel()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun txt2imgSyncAppliesAnimaDefaultsAndServesOutput() = withTestServer { native, _, _ ->
        val res = client.post("/generate/txt2img") {
            contentType(ContentType.Application.Json)
            setBody("""{"prompt":"anime girl under sakura","width":64,"height":64,"n_threads":4,"return_base64":true}""")
        }
        assertEquals(HttpStatusCode.OK, res.status)
        val dto = json.decodeFromString<JobResponseDto>(res.bodyAsText())
        assertEquals("COMPLETED", dto.status)
        assertNotNull(dto.outputUrl)
        assertNotNull(dto.imageBase64)

        assertEquals(4, native.lastThreads)
        assertEquals(30, native.lastSteps)
        assertEquals(5.3f, native.lastCfg, 0.001f)
        assertEquals(1.17f, native.lastFlowShift, 0.001f)
        assertEquals("euler", native.lastSampler)
        assertEquals("discrete", native.lastScheduler)

        val imgRes = client.get(dto.outputUrl!!)
        assertEquals(HttpStatusCode.OK, imgRes.status)
        val servedBytes = imgRes.bodyAsBytes()
        assertArrayEquals(Base64.getDecoder().decode(dto.imageBase64!!), servedBytes)
    }

    @Test
    fun txt2imgAsyncReturns202AndCompletesInQueue() = withTestServer(delayMs = 20) { _, _, _ ->
        val res = client.post("/generate/txt2img?async=true") {
            contentType(ContentType.Application.Json)
            setBody("""{"prompt":"async test","width":64,"height":64,"output_format":"webp"}""")
        }
        assertEquals(HttpStatusCode.Accepted, res.status)
        val accepted = json.decodeFromString<JobResponseDto>(res.bodyAsText())

        var completed = false
        repeat(30) {
            val qRes = client.get("/queue")
            val q = json.decodeFromString<QueueResponseDto>(qRes.bodyAsText())
            val found = q.jobs.firstOrNull { it.jobId == accepted.jobId }
            if (found?.status == "COMPLETED") {
                assertTrue(found.outputFile?.endsWith(".webp") == true)
                completed = true
                return@repeat
            }
            delay(20)
        }
        assertTrue("Async job did not complete in time", completed)
    }

    @Test
    fun img2imgSupportsJsonBase64RefImagesAndMultipartWithHires() = withTestServer { native, _, _ ->
        val dummyB64 = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4))

        val jsonRes = client.post("/generate/img2img") {
            contentType(ContentType.Application.Json)
            setBody(
                """
                {
                  "prompt": "edit character hair",
                  "width": 64,
                  "height": 64,
                  "mode": "ref_images",
                  "ref_images_base64": ["$dummyB64"]
                }
                """.trimIndent(),
            )
        }
        assertEquals(HttpStatusCode.OK, jsonRes.status)
        assertEquals(1, native.lastRefCount)
        assertEquals(0, native.lastInitSize)

        val mpRes = client.post("/generate/img2img") {
            setBody(
                MultiPartFormDataContent(
                    formData {
                        append("prompt", "upscale portrait")
                        append("width", "64")
                        append("height", "64")
                        append("denoise", "0.55")
                        append("hires_enabled", "true")
                        append("hires_target_width", "128")
                        append("hires_target_height", "128")
                        append("hires_denoise", "0.45")
                        append(
                            "image",
                            byteArrayOf(5, 6, 7, 8),
                            Headers.build {
                                append(HttpHeaders.ContentType, "image/png")
                                append(HttpHeaders.ContentDisposition, "filename=\"init.png\"")
                            },
                        )
                    },
                ),
            )
        }
        assertEquals(HttpStatusCode.OK, mpRes.status)
        assertEquals(16 * 16 * 3, native.lastInitSize)
        assertTrue(native.lastHiresEnabled)
        assertEquals(128, native.lastHiresW)
        assertEquals(128, native.lastHiresH)
    }

    @Test
    fun concurrentRequestsExecuteStrictlySequentially() = withTestServer(delayMs = 40) { native, _, _ ->
        val responses = coroutineScope {
            listOf("first", "second").mapIndexed { idx, tag ->
                async {
                    if (idx == 1) delay(5)
                    client.post("/generate/txt2img") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"prompt":"$tag","width":64,"height":64}""")
                    }
                }
            }.awaitAll()
        }

        assertTrue(responses.all { it.status == HttpStatusCode.OK })
        assertEquals(1, native.maxConcurrent.get())
        assertEquals(listOf("first", "second"), native.executedPrompts)
    }

    @Test
    fun statusCancelUnloadAndValidationWork() = withTestServer(delayMs = 80) { native, _, _ ->
        val first = client.post("/generate/txt2img?async=true") {
            contentType(ContentType.Application.Json)
            setBody("""{"prompt":"job1","width":64,"height":64}""")
        }
        val second = client.post("/generate/txt2img?async=true") {
            contentType(ContentType.Application.Json)
            setBody("""{"prompt":"job2","width":64,"height":64}""")
        }
        assertEquals(HttpStatusCode.Accepted, first.status)
        assertEquals(HttpStatusCode.Accepted, second.status)
        val job2 = json.decodeFromString<JobResponseDto>(second.bodyAsText())

        val cancelRes = client.post("/cancel") {
            contentType(ContentType.Application.Json)
            setBody("""{"job_id":"${job2.jobId}"}""")
        }
        assertEquals(HttpStatusCode.OK, cancelRes.status)
        val cancelDto = json.decodeFromString<CancelResponseDto>(cancelRes.bodyAsText())
        assertTrue(cancelDto.cancelled)

        // Wait for job1 to finish so engine is idle before /unload
        delay(150)

        val statusRes = client.get("/status")
        assertEquals(HttpStatusCode.OK, statusRes.status)
        val statusDto = json.decodeFromString<StatusResponseDto>(statusRes.bodyAsText())
        assertTrue(statusDto.serverRunning)
        assertTrue(statusDto.modelLoaded)
        assertEquals(12288L, statusDto.telemetry.ramTotalMb)
        assertEquals("NONE", statusDto.telemetry.thermalStatus)

        val unloadRes = client.post("/unload")
        assertEquals(HttpStatusCode.OK, unloadRes.status)
        assertEquals(1, native.unloadCalls)

        val badDim = client.post("/generate/txt2img") {
            contentType(ContentType.Application.Json)
            setBody("""{"prompt":"bad","width":721,"height":1280}""")
        }
        assertEquals(HttpStatusCode.BadRequest, badDim.status)

        val traversal = client.get("/outputs/..secret.png")
        assertEquals(HttpStatusCode.BadRequest, traversal.status)
    }
}
