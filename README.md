# AndroidComfy

[![ko-fi](https://ko-fi.com/img/githubbutton_sm.svg)](https://ko-fi.com/D6F82BQ1Q3)

A native, self-contained **Android HTTP image-generation server** powered by [`stable-diffusion.cpp`](https://github.com/leejet/stable-diffusion.cpp) (C++ JNI), **Armv9 SVE2 + Arm KleidiAI (`I8MM`)** CPU acceleration, **Vulkan** compute, **Ktor CIO**, and a minimal **Jetpack Compose** control dashboard.

Built and benchmarked on a **Xiaomi 15T Pro** (MediaTek Dimensity 9400+, Immortalis-G925 MC12, 12 GB unified RAM, Android 17) running **Anima 1.1** (`Q8_0` / `Q4_0` GGUF) + **Qwen3-0.6B** + **Qwen-Image VAE**.

---

## Key Features

- **Native C++ JNI Engine (`libsd_jni.so`):**
  - Compiled for `arm64-v8a` with **16 KB page alignment** (`-Wl,-z,max-page-size=16384`, Android 15–17 compliant).
  - **Armv9 SVE2 + Arm KleidiAI (`GGML_CPU_KLEIDIAI=ON`)** (`-O3 -DNDEBUG -march=armv9-a+fp16+dotprod+i8mm+sve2`) for hardware `I8MM` / `SDOT` integer matrix multiplication.
  - **Vulkan** backend with modern `shaderc` (`GL_EXT_integer_dot_product` + `GL_EXT_bfloat16`) and independent per-component placement (`all=cpu,vae=Vulkan0`, `all=Vulkan0,te=cpu`, or `cpu`).
  - **Warm Context Reuse:** Keeps `sd_ctx_t*` resident across requests (`run_once=false`, `enable_mmap=true`), reloading only when model paths, backend, or thread count change.
- **LoRA & Turbo Support:**
  - Supports `<lora:name:weight>` tags directly in prompts, resolving `.safetensors` / `.gguf` / `.pt` / `.ckpt` from `/sdcard/AndroidComfy/loras/` via `sd_opt_set_loras`.
- **Smart VAE Tiling:**
  - Automatically decodes in a single fast untiled pass for `<= 1024px` (non-hires), and auto-enables `512px` tiled VAE decode for `> 1024px` or 2-stage hires-fix passes.
- **Embedded HTTP Server (`0.0.0.0:8188`):**
  - Sequential single-consumer coroutine queue (`GenerationQueue`) with live progress tracking, cancellation, model unloading, `MediaStore` (`Pictures/AndroidComfy/`) saving, and foreground service wakelocks.
- **Minimal Compose Dashboard:**
  - Start/Stop server, copyable LAN/Tailscale endpoint chips, live RAM & thermal headroom telemetry, dropdown selectors for models in `/sdcard/AndroidComfy/models/`, backend/VAE/thread chips (`3 / 4 / 6 / 8`), and one-tap permission grants.

---

## Hardware Benchmark Findings (Xiaomi 15T Pro)

Prompt: `"masterpiece anime portrait, soft sunset lighting"`, `512×768`, `euler` / `discrete`, `cfg=5.3`, `flow_shift=1.17`:

| Config | Backend | Threads | Build | Steps | Text Enc | DiT / Step (2 CFG passes) | VAE Decode | Total |
|---|---|---:|---|---:|---:|---:|---:|---:|
| Baseline (`Q8_0`) | `all=Vulkan0,te=cpu` | 4 | `-O0`, NDK `shaderc v2022.3`, `flash_attn=on` | 4 | `7.81s` | `8m 43.9s` | — | — |
| Vulkan + Speedup (`Q8_0`) | `all=Vulkan0,te=cpu` | 4 | `-O3 armv8.2`, `shaderc v2026.5`, `flash_attn=off` | 4 | `1.53s` | `4m 20s` cold / `3m 03s` warm | `7m 49.6s` (15 tiles @ 256px) | `21m 37.8s` |
| CPU (`Q4_0`) + Vulkan VAE | `all=cpu,vae=Vulkan0` | 4 | `-O3 armv9+sve2` + KleidiAI `I8MM` | 1 | `1.69s` | `2m 30.0s` (`71.4s` + `78.3s`) | `2m 56.4s` (`5040 MB` VRAM) | `5m 28.5s` |
| CPU (`Q4_0`) | `cpu` | 4 | `-O3 armv9+sve2` + KleidiAI `I8MM` | 1 | `1.55s` | `2m 26.6s` (`69.7s` + `76.6s`) | `2m 26.3s` (`2811 MB` RAM) | `4m 55.0s` |
| CPU (`Q8_0`) | `cpu` | 4 | `-O3 armv9+sve2` + KleidiAI `I8MM` | 1 | `1.53s` | `2m 19.3s` (`69.1s` + `70.0s`) | `2m 30.1s` (`2811 MB` RAM) | `4m 51.0s` |
| **CPU (`Q8_0`) @ 8T** | `cpu` | **8** | `-O3 armv9+sve2` + KleidiAI `I8MM` | 1 | `5.43s` | `1m 56.3s` (`63.0s` + **`53.0s`**) | `2m 05.4s` (`2811 MB` RAM) | **`4m 07.3s`** |
| **CPU (`Q4_0`) @ 8T** | `cpu` | **8** | `-O3 armv9+sve2` + KleidiAI `I8MM` | 1 | `2.60s` | **`1m 50.9s`** (`55.0s` + `55.6s`) | **`1m 59.2s`** (`2811 MB` RAM) | **`3m 52.7s`** |
| **Turbo `Q8_0` (`cfg=1.0`) @ 4T** | `cpu` | **4** | `-O3 armv9+sve2` + KleidiAI `I8MM` | 1 | `2.72s` | **`1m 01.7s`** (`61.74s`, 1 pass) | `2m 26.5s` (`2811 MB` RAM) | **`3m 31.0s`** |
| Turbo `Q8_0` (`cfg=1.0`) @ 8T *(warm)* | `cpu` | 8 | `-O3 armv9+sve2` + KleidiAI `I8MM` | 1 | `10.34s` | `1m 32.1s` (`92.08s`, 1 pass) | `2m 31.7s` (`2811 MB` RAM) | `4m 14.1s` |

### Key Engineering Findings
1. **Armv9 All-Big-Core CPU beat Mali-G925 Vulkan0** on both DiT sampling (`1m 51s` vs `3m 03s`/step) and untiled VAE decode (`1m 59s` @ `2.81 GB` RAM vs `2m 56s` @ `5.04 GB` VRAM), because Mali-G925's `conv2d/conv3d direct` probe failed and `KHR_coopmat` had to be disabled (`GGML_VK_DISABLE_COOPMAT=1`).
2. **`cfg=1.0` Turbo halves DiT step time** by skipping the negative CFG pass (`61.74s` per step on `Turbo Q8_0` @ 4T, `3m 31.0s` total with warm model reuse).
3. **4 Threads vs. 8 Threads (Cold Burst vs. Sustained Thermal):** When cool (`thermal_headroom >= 0.50`), 8 threads scaled across all 8 cores (`53–55s`/pass, `1m 59s` VAE). Under back-to-back runs (`thermal_headroom ~0.35`), 8 threads regressed (`92.1s` DiT, `10.3s` Qwen3) due to `ggml` barrier waits on throttled Cortex-A720 cores — whereas **4 threads stayed pinned to the 4 big cores** (Cortex-X925 + 3× X4) for a consistent **`61.7s` DiT / `3m 31.0s` total**.
4. **Untiled VAE decode at `<= 1024px`** eliminated 15-tile overlap overhead (`7m 50s` → `1m 59s`–`2m 26s`).

---

## Prerequisites & Build Setup

1. **Toolchain:**
   - JDK 17+ (`JAVA_HOME`)
   - Android SDK (`platforms;android-36`, `build-tools;35.0.0`, `ndk;27.2.12479018`, `cmake;3.31.6`)
   - *(Optional, recommended for Vulkan)* Modern Google `shaderc` `glslc` placed at `tools/shaderc/bin/glslc.exe` (falls back to NDK `glslc` if absent).
2. **Clone Vendored C++ Dependencies** (excluded from git):
   ```bash
   mkdir -p app/src/main/cpp/vendor
   git clone --recursive https://github.com/leejet/stable-diffusion.cpp.git app/src/main/cpp/vendor/stable-diffusion.cpp
   git clone --depth 1 https://github.com/KhronosGroup/Vulkan-Headers.git app/src/main/cpp/vendor/Vulkan-Headers
   git clone --depth 1 https://github.com/KhronosGroup/SPIRV-Headers.git app/src/main/cpp/vendor/SPIRV-Headers
   ```
   > **Armv8 compatibility note:** `CMakeLists.txt` targets `-march=armv9-a+fp16+dotprod+i8mm+sve2` for Dimensity 9400+ / Snapdragon 8 Gen 3+. For older Armv8 devices, change this flag to `-march=armv8.2-a+fp16+dotprod+i8mm`.
3. **Build & Test:**
   ```bash
   ./gradlew :app:testDebugUnitTest :app:assembleDebug
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

---

## Device Storage Setup

Grant **All Files Access** and **Notifications** in the app, then **force-stop and reopen** AndroidComfy once (required by Android FUSE before native `open()` can read `/sdcard`).

Push your weights to:
- `/sdcard/AndroidComfy/models/` — Diffusion models (`.gguf` / `.safetensors`), text encoder (`qwen_3_06b_base.safetensors`), VAE (`qwen_image_vae.safetensors`)
- `/sdcard/AndroidComfy/loras/` — LoRA `.safetensors` files

---

## HTTP API Reference (`http://<phone-ip>:8188`)

| Endpoint | Method | Description |
|---|---|---|
| `/status` | `GET` | Server state, loaded backend, active job progress, RAM & thermal telemetry |
| `/queue` | `GET` | Active job + recent job history |
| `/generate/txt2img` | `POST` | JSON payload (`?async=true` returns `202 Accepted` immediately) |
| `/generate/img2img` | `POST` | JSON (`image_base64` / `ref_images_base64`) or `multipart/form-data` |
| `/outputs/{id}` | `GET` | Download rendered PNG or WebP |
| `/cancel` | `POST` | Cancel active or queued job (`{"job_id":"..."}` optional) |
| `/unload` | `POST` | Unload warm models from RAM/VRAM when idle |

### Example Request (Turbo + LoRA)
```bash
curl -X POST "http://192.168.18.26:8188/generate/txt2img?async=true" \
  -H "Content-Type: application/json" \
  -d '{
    "prompt": "masterpiece anime portrait, soft sunset lighting <lora:anima-turbo-lora-v0.2:1.0>",
    "width": 512,
    "height": 768,
    "steps": 4,
    "cfg": 1.0,
    "flow_shift": 3.0,
    "n_threads": 8
  }'
```

---

## Security & License

- See [SECURITY.md](SECURITY.md) before exposing port `8188` on any network.
- Licensed under the [MIT License](LICENSE).
