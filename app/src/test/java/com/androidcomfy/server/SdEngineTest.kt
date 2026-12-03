package com.androidcomfy.server

import android.content.ComponentCallbacks2
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SdEngineTest {

    private class FakeNativeApi(
        var devicesOutput: String = "Vulkan0\tImmortalis-G925\nCPU\tARM64",
        var failBackendPrefix: String? = null,
    ) : SdNativeApi {
        var initCalls = 0
        var unloadCalls = 0
        var releaseCalls = 0
        var cancelCalls = 0
        var generateCalls = 0

        var lastInitBackendSpec: String? = null
        var lastInitWeightType: String? = null
        var lastInitFlashAttn: Boolean? = null
        var lastPrompt: String? = null
        var lastFlowShift: Float? = null
        var lastVaeTiling: Boolean? = null
        var lastVaeTileSize: Int? = null
        var lastLoraPaths: List<String> = emptyList()
        var lastLoraMultipliers: List<Float> = emptyList()
        var lastInitImageSize: Int? = null
        var lastRefCount: Int = 0
        var lastHiresEnabled: Boolean = false
        var lastHiresTargetW: Int = 0
        var lastHiresTargetH: Int = 0
        var lastHiresDenoise: Float = 0f

        override fun nativeVersion(): String = "test-1.0"
        override fun nativeListDevices(): String = devicesOutput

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
            initCalls++
            lastInitBackendSpec = backendSpec
            lastInitWeightType = weightType
            lastInitFlashAttn = flashAttn
            if (failBackendPrefix != null && backendSpec.contains(failBackendPrefix!!)) {
                if (allowCpuFallback) {
                    return "cpu"
                }
                error("Simulated Vulkan init failure")
            }
            return backendSpec
        }

        override fun nativeUnloadModels(): Boolean {
            unloadCalls++
            return true
        }

        override fun nativeReleaseContext() {
            releaseCalls++
        }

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
            generateCalls++
            lastPrompt = prompt
            lastFlowShift = flowShift
            lastVaeTiling = vaeTiling
            lastVaeTileSize = vaeTileSize
            lastLoraPaths = loraPaths?.toList().orEmpty()
            lastLoraMultipliers = loraMultipliers?.toList().orEmpty()
            lastInitImageSize = initImageRgb?.size
            lastRefCount = refImagesRgb?.size ?: 0
            lastHiresEnabled = hiresEnabled
            lastHiresTargetW = hiresTargetWidth
            lastHiresTargetH = hiresTargetHeight
            lastHiresDenoise = hiresDenoise

            progressCallback?.onProgress("sampling", 1, 1, steps.toLong())
            if (hiresEnabled) {
                progressCallback?.onProgress("sampling", 2, steps.toLong(), steps.toLong())
            }

            val outW = if (hiresEnabled && hiresTargetWidth > 0) hiresTargetWidth else width
            val outH = if (hiresEnabled && hiresTargetHeight > 0) hiresTargetHeight else height
            outShape[0] = outW
            outShape[1] = outH
            outShape[2] = 3
            return ByteArray(outW * outH * 3) { 0x42 }
        }
    }

    @Test
    fun animaDefaultsMatchSpec() {
        val cfg = SdModelConfig()
        assertTrue(cfg.clipOnCpu)
        assertFalse(cfg.flashAttn)
        assertTrue(cfg.enableMmap)
        assertTrue(cfg.diffusionModelPath.endsWith("anima-aesthetic-v1.1-Q8_0.gguf"))

        val req = GenerationRequest(prompt = "masterpiece anime portrait")
        assertEquals(30, req.steps)
        assertEquals(5.3f, req.cfgScale, 0.0001f)
        assertEquals(1.17f, req.flowShift, 0.0001f)
        assertEquals("euler", req.sampler)
        assertEquals("discrete", req.scheduler)
        assertFalse(req.vaeTiling)
        assertEquals(512, req.vaeTileSize)
        assertEquals(8, cfg.threads)
        assertEquals("/sdcard/AndroidComfy/loras", cfg.loraModelDir)
        assertEquals(0.45f, req.hiresFix.denoise, 0.0001f)
    }

    @Test
    fun resolveBackendSpecHandlesClipOnCpuVaeOverrideAndMissingVulkan() {
        val vulkanDevices = "Vulkan0\tImmortalis-G925\nCPU\tARM64"
        assertEquals("all=Vulkan0,te=cpu", resolveBackendSpec(SdModelConfig(clipOnCpu = true), vulkanDevices))
        assertEquals("Vulkan0", resolveBackendSpec(SdModelConfig(clipOnCpu = false), vulkanDevices))
        assertEquals(
            "cpu",
            resolveBackendSpec(SdModelConfig(backendPreference = BackendPreference.CPU_ONLY), vulkanDevices),
        )
        assertEquals(
            "all=cpu,vae=Vulkan0",
            resolveBackendSpec(
                SdModelConfig(backendPreference = BackendPreference.CPU_ONLY, vaeBackend = "Vulkan0"),
                vulkanDevices,
            ),
        )
        assertEquals(
            "all=Vulkan0,te=cpu,vae=cpu",
            resolveBackendSpec(SdModelConfig(clipOnCpu = true, vaeBackend = "cpu"), vulkanDevices),
        )
        assertEquals("cpu", resolveBackendSpec(SdModelConfig(allowCpuFallback = true), "CPU\tARM64"))
    }

    @Test
    fun resolveVaeTilingAndLoraExtractionWork() {
        assertFalse(resolveVaeTiling(null, defaultVaeTiling = false, width = 512, height = 768, hiresEnabled = false))
        assertTrue(resolveVaeTiling(null, defaultVaeTiling = false, width = 1440, height = 2560, hiresEnabled = false))
        assertTrue(resolveVaeTiling(null, defaultVaeTiling = false, width = 512, height = 768, hiresEnabled = true))
        assertFalse(resolveVaeTiling(false, defaultVaeTiling = true, width = 1440, height = 2560, hiresEnabled = true))

        val fake = FakeNativeApi()
        val engine = SdEngine(
            nativeApi = fake,
            fileExists = { path ->
                path.endsWith(".gguf") || path.endsWith("qwen_3_06b_base.safetensors") ||
                    path.endsWith("qwen_image_vae.safetensors") ||
                    path == "/sdcard/AndroidComfy/loras/anima_turbo_4step_v4.safetensors"
            },
        )
        engine.generate(
            SdModelConfig(),
            GenerationRequest(
                prompt = "anime portrait <lora:anima_turbo_4step_v4:1.0>",
                width = 64,
                height = 64,
                steps = 4,
                cfgScale = 1.0f,
                flowShift = 3.0f,
            ),
        )
        assertEquals("anime portrait", fake.lastPrompt)
        assertEquals(listOf("/sdcard/AndroidComfy/loras/anima_turbo_4step_v4.safetensors"), fake.lastLoraPaths)
        assertEquals(listOf(1.0f), fake.lastLoraMultipliers)
        assertEquals(512, fake.lastVaeTileSize)
    }

    @Test(expected = IllegalStateException::class)
    fun resolveBackendSpecThrowsWhenVulkanMissingAndFallbackDisabled() {
        resolveBackendSpec(SdModelConfig(allowCpuFallback = false), "CPU\tARM64")
    }

    @Test
    fun warmContextIsReusedAcrossConsecutiveRequests() {
        val fake = FakeNativeApi()
        val engine = SdEngine(nativeApi = fake, fileExists = { true })
        val cfg1 = SdModelConfig()

        val events = mutableListOf<GenerationProgress>()
        val img1 = engine.generate(cfg1, GenerationRequest(prompt = "cat", width = 64, height = 64)) {
            events += it
        }
        val img2 = engine.generate(cfg1, GenerationRequest(prompt = "dog", width = 64, height = 64))

        assertEquals(1, fake.initCalls)
        assertEquals(2, fake.generateCalls)
        assertEquals("all=Vulkan0,te=cpu", fake.lastInitBackendSpec)
        assertEquals(false, fake.lastInitFlashAttn)
        assertEquals(64, img1.width)
        assertEquals(64, img2.height)
        assertEquals(1, events.size)
        assertEquals("sampling", events[0].stage)

        val cfg2 = cfg1.copy(clipOnCpu = false)
        engine.generate(cfg2, GenerationRequest(prompt = "bird", width = 64, height = 64))
        assertEquals(2, fake.initCalls)
        assertEquals("Vulkan0", fake.lastInitBackendSpec)
    }

    @Test
    fun forwardsImg2ImgRefImagesAndHiresFix() {
        val fake = FakeNativeApi()
        val engine = SdEngine(nativeApi = fake, fileExists = { true })
        val initImg = RgbImage(16, 16, ByteArray(16 * 16 * 3) { 1 })
        val refImg = RgbImage(16, 16, ByteArray(16 * 16 * 3) { 2 })

        val out = engine.generate(
            SdModelConfig(),
            GenerationRequest(
                prompt = "girl in rain",
                width = 64,
                height = 64,
                initImage = initImg,
                strength = 0.6f,
                refImages = listOf(refImg),
                hiresFix = HiresFixConfig(
                    enabled = true,
                    targetWidth = 128,
                    targetHeight = 128,
                    denoise = 0.45f,
                ),
            ),
        )

        assertEquals(16 * 16 * 3, fake.lastInitImageSize)
        assertEquals(1, fake.lastRefCount)
        assertTrue(fake.lastHiresEnabled)
        assertEquals(128, fake.lastHiresTargetW)
        assertEquals(128, fake.lastHiresTargetH)
        assertEquals(0.45f, fake.lastHiresDenoise, 0.0001f)
        assertEquals(128, out.width)
        assertEquals(128, out.height)
    }

    @Test(expected = IllegalArgumentException::class)
    fun ensureLoadedRejectsMissingModelFileBeforeJni() {
        val fake = FakeNativeApi()
        val engine = SdEngine(nativeApi = fake, fileExists = { false })
        engine.ensureLoaded(SdModelConfig())
    }

    @Test(expected = IllegalArgumentException::class)
    fun validateRejectsUnalignedDimensions() {
        validateGenerationRequest(GenerationRequest(prompt = "test", width = 721, height = 1280))
    }

    @Test
    fun trimMemoryAndReleaseLifecycleWorkWhenIdle() {
        val fake = FakeNativeApi()
        val engine = SdEngine(nativeApi = fake, fileExists = { true })
        engine.ensureLoaded(SdModelConfig())
        assertTrue(engine.isContextLoaded())

        assertFalse(engine.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN))
        assertEquals(0, fake.unloadCalls)

        assertTrue(engine.onTrimMemory(15))
        assertEquals(1, fake.unloadCalls)

        engine.release()
        assertEquals(1, fake.releaseCalls)
        assertFalse(engine.isContextLoaded())
        assertNull(engine.currentBackend())
    }

    @Test
    fun argbRgbRoundTripPreservesPixels() {
        val argb = intArrayOf(
            0xFF112233.toInt(),
            0x80AABBCC.toInt(),
        )
        val rgb = argbPixelsToRgb(argb)
        assertArrayEquals(
            byteArrayOf(0x11, 0x22, 0x33, 0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte()),
            rgb,
        )
        val restored = rgbToArgbPixels(rgb, 2, 1)
        assertEquals(0xFF112233.toInt(), restored[0])
        assertEquals(0xFFAABBCC.toInt(), restored[1])
    }

    @Test
    fun weightTypeNormalizationAndForwardingWork() {
        assertEquals("auto", normalizeWeightType(null))
        assertEquals("auto", normalizeWeightType("default"))
        assertEquals("q8_0", normalizeWeightType(" Q8_0 "))

        val fake = FakeNativeApi()
        val engine = SdEngine(nativeApi = fake, fileExists = { true })
        engine.ensureLoaded(SdModelConfig(weightType = "Q8_0"))
        assertEquals("q8_0", fake.lastInitWeightType)
    }
}
