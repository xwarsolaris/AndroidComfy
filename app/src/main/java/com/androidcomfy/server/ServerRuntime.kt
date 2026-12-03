package com.androidcomfy.server

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.atomic.AtomicInteger

object ServerRuntime {
    @Volatile
    private var initialized = false
    private val lock = Any()

    fun isInitialized(): Boolean = initialized

    lateinit var engine: SdEngine
        private set
    lateinit var imageStore: AndroidImageStore
        private set
    lateinit var telemetryProvider: AndroidTelemetryProvider
        private set
    lateinit var preferences: ModelPreferences
        private set
    lateinit var queue: GenerationQueue
        private set

    val modelConfig = MutableStateFlow(SdModelConfig())
    val defaultVaeTiling = MutableStateFlow(false)
    val serverPort = MutableStateFlow(RenderServerService.DEFAULT_PORT)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val activeRenderHooks = AtomicInteger(0)
    @Volatile
    var wakeLockAcquireCallback: (() -> Unit)? = null
    @Volatile
    var wakeLockReleaseCallback: (() -> Unit)? = null

    fun ensureInitialized(context: Context) {
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            val appCtx = context.applicationContext
            preferences = ModelPreferences(appCtx)
            val saved = preferences.load()
            modelConfig.value = saved.modelConfig
            defaultVaeTiling.value = saved.defaultVaeTiling
            serverPort.value = saved.port

            engine = SdEngine()
            imageStore = AndroidImageStore(appCtx)
            telemetryProvider = AndroidTelemetryProvider(appCtx)
            queue = GenerationQueue(
                engine = engine,
                imageStore = imageStore,
                configProvider = { modelConfig.value },
                scope = scope,
                onRenderStart = {
                    if (activeRenderHooks.getAndIncrement() == 0) {
                        wakeLockAcquireCallback?.invoke()
                    }
                },
                onRenderFinish = {
                    if (activeRenderHooks.decrementAndGet() <= 0) {
                        activeRenderHooks.set(0)
                        wakeLockReleaseCallback?.invoke()
                    }
                },
            )
            initialized = true
        }
    }

    fun updateSettings(settings: DashboardSettings) {
        modelConfig.value = settings.modelConfig
        defaultVaeTiling.value = settings.defaultVaeTiling
        serverPort.value = settings.port
        if (initialized) {
            preferences.save(settings)
        }
    }
}
