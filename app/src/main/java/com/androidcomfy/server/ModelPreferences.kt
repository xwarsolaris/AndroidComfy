package com.androidcomfy.server

import android.content.Context

data class DashboardSettings(
    val modelConfig: SdModelConfig = SdModelConfig(),
    val defaultVaeTiling: Boolean = false,
    val port: Int = RenderServerService.DEFAULT_PORT,
)

class ModelPreferences(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): DashboardSettings {
        val defaults = SdModelConfig()
        val backendPrefName = prefs.getString(KEY_BACKEND_PREF, defaults.backendPreference.name)
        val backendPref = runCatching {
            BackendPreference.valueOf(backendPrefName ?: defaults.backendPreference.name)
        }.getOrDefault(defaults.backendPreference)

        val config = SdModelConfig(
            diffusionModelPath = prefs.getString(KEY_DIFFUSION_PATH, defaults.diffusionModelPath)
                ?: defaults.diffusionModelPath,
            llmPath = prefs.getString(KEY_LLM_PATH, defaults.llmPath) ?: defaults.llmPath,
            vaePath = prefs.getString(KEY_VAE_PATH, defaults.vaePath) ?: defaults.vaePath,
            loraModelDir = prefs.getString(KEY_LORA_MODEL_DIR, defaults.loraModelDir) ?: defaults.loraModelDir,
            clipOnCpu = prefs.getBoolean(KEY_CLIP_ON_CPU, defaults.clipOnCpu),
            flashAttn = prefs.getBoolean(KEY_FLASH_ATTN, defaults.flashAttn),
            enableMmap = prefs.getBoolean(KEY_ENABLE_MMAP, defaults.enableMmap),
            backendPreference = backendPref,
            preferredDevice = prefs.getString(KEY_PREFERRED_DEVICE, null)?.takeIf { it.isNotBlank() },
            vaeBackend = prefs.getString(KEY_VAE_BACKEND, null)?.takeIf { it.isNotBlank() },
            weightType = normalizeWeightType(prefs.getString(KEY_WEIGHT_TYPE, defaults.weightType)),
            allowCpuFallback = prefs.getBoolean(KEY_ALLOW_CPU_FALLBACK, defaults.allowCpuFallback),
            threads = prefs.getInt(KEY_THREADS, defaults.threads),
        )
        return DashboardSettings(
            modelConfig = config,
            defaultVaeTiling = prefs.getBoolean(KEY_VAE_TILING, false),
            port = prefs.getInt(KEY_PORT, RenderServerService.DEFAULT_PORT),
        )
    }

    fun save(settings: DashboardSettings) {
        val cfg = settings.modelConfig
        prefs.edit()
            .putString(KEY_DIFFUSION_PATH, cfg.diffusionModelPath)
            .putString(KEY_LLM_PATH, cfg.llmPath)
            .putString(KEY_VAE_PATH, cfg.vaePath)
            .putString(KEY_LORA_MODEL_DIR, cfg.loraModelDir)
            .putBoolean(KEY_CLIP_ON_CPU, cfg.clipOnCpu)
            .putBoolean(KEY_FLASH_ATTN, cfg.flashAttn)
            .putBoolean(KEY_ENABLE_MMAP, cfg.enableMmap)
            .putString(KEY_BACKEND_PREF, cfg.backendPreference.name)
            .putString(KEY_PREFERRED_DEVICE, cfg.preferredDevice ?: "")
            .putString(KEY_VAE_BACKEND, cfg.vaeBackend ?: "")
            .putString(KEY_WEIGHT_TYPE, normalizeWeightType(cfg.weightType))
            .putBoolean(KEY_ALLOW_CPU_FALLBACK, cfg.allowCpuFallback)
            .putInt(KEY_THREADS, cfg.threads)
            .putBoolean(KEY_VAE_TILING, settings.defaultVaeTiling)
            .putInt(KEY_PORT, settings.port)
            .apply()
    }

    private companion object {
        const val PREFS_NAME = "androidcomfy_prefs"
        const val KEY_DIFFUSION_PATH = "diffusion_model_path"
        const val KEY_LLM_PATH = "llm_path"
        const val KEY_VAE_PATH = "vae_path"
        const val KEY_LORA_MODEL_DIR = "lora_model_dir"
        const val KEY_CLIP_ON_CPU = "clip_on_cpu"
        const val KEY_FLASH_ATTN = "flash_attn_v2"
        const val KEY_ENABLE_MMAP = "enable_mmap"
        const val KEY_BACKEND_PREF = "backend_preference"
        const val KEY_PREFERRED_DEVICE = "preferred_device"
        const val KEY_VAE_BACKEND = "vae_backend"
        const val KEY_WEIGHT_TYPE = "weight_type"
        const val KEY_ALLOW_CPU_FALLBACK = "allow_cpu_fallback"
        const val KEY_THREADS = "threads_v2"
        const val KEY_VAE_TILING = "default_vae_tiling_v2"
        const val KEY_PORT = "server_port"
    }
}
