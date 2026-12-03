#include <android/log.h>
#include <fcntl.h>
#include <jni.h>
#include <unistd.h>

#include <cerrno>
#include <cstdint>
#include <cstdlib>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <utility>
#include <vector>

#include "stable-diffusion.h"

namespace {

constexpr const char* kLogTag = "AndroidComfySD";

struct SdOptDeleter {
    void operator()(sd_opt_t* p) const noexcept {
        sd_opt_free(p);
    }
};

struct SdCtxDeleter {
    void operator()(sd_ctx_t* p) const noexcept {
        sd_ctx_free(p);
    }
};

struct SdResultDeleter {
    void operator()(sd_result_t* p) const noexcept {
        sd_result_free(p);
    }
};

struct SdTensorDeleter {
    void operator()(sd_tensor_t* p) const noexcept {
        sd_tensor_free(p);
    }
};

using SdOptPtr = std::unique_ptr<sd_opt_t, SdOptDeleter>;
using SdCtxPtr = std::unique_ptr<sd_ctx_t, SdCtxDeleter>;
using SdResultPtr = std::unique_ptr<sd_result_t, SdResultDeleter>;
using SdTensorPtr = std::unique_ptr<sd_tensor_t, SdTensorDeleter>;

class JStringUtf {
public:
    JStringUtf(JNIEnv* env, jstring str) : env_(env), jstr_(str) {
        if (jstr_ != nullptr) {
            chars_ = env_->GetStringUTFChars(jstr_, nullptr);
        }
    }

    ~JStringUtf() {
        if (jstr_ != nullptr && chars_ != nullptr) {
            env_->ReleaseStringUTFChars(jstr_, chars_);
        }
    }

    JStringUtf(const JStringUtf&) = delete;
    JStringUtf& operator=(const JStringUtf&) = delete;

    const char* c_str() const noexcept { return chars_ != nullptr ? chars_ : ""; }
    bool empty() const noexcept { return chars_ == nullptr || chars_[0] == '\0'; }

private:
    JNIEnv* env_;
    jstring jstr_;
    const char* chars_ = nullptr;
};

struct ProgressBridgeState {
    JNIEnv* env = nullptr;
    jobject callback = nullptr;
    jmethodID on_progress_method = nullptr;
};

void on_generation_progress(const sd_generation_progress_t* progress, void* data) {
    if (progress == nullptr || data == nullptr) {
        return;
    }
    auto* state = static_cast<ProgressBridgeState*>(data);
    if (state->env == nullptr || state->callback == nullptr || state->on_progress_method == nullptr) {
        return;
    }
    if (state->env->ExceptionCheck()) {
        return;
    }
    const char* stage_str = progress->stage != nullptr ? progress->stage : "";
    jstring jstage = state->env->NewStringUTF(stage_str);
    if (jstage == nullptr) {
        state->env->ExceptionClear();
        return;
    }
    state->env->CallVoidMethod(
        state->callback,
        state->on_progress_method,
        jstage,
        static_cast<jint>(progress->sample_pass),
        static_cast<jlong>(progress->completed),
        static_cast<jlong>(progress->total));
    if (state->env->ExceptionCheck()) {
        state->env->ExceptionClear();
    }
    state->env->DeleteLocalRef(jstage);
}

class ProgressCallbackGuard {
public:
    ProgressCallbackGuard(sd_ctx_t* ctx, sd_generation_progress_cb_t cb, void* data)
        : ctx_(ctx) {
        if (ctx_ != nullptr && cb != nullptr) {
            sd_set_generation_progress_callback(ctx_, cb, data);
            active_ = true;
        }
    }

    ~ProgressCallbackGuard() {
        if (active_ && ctx_ != nullptr) {
            sd_set_generation_progress_callback(ctx_, nullptr, nullptr);
        }
    }

    ProgressCallbackGuard(const ProgressCallbackGuard&) = delete;
    ProgressCallbackGuard& operator=(const ProgressCallbackGuard&) = delete;

private:
    sd_ctx_t* ctx_;
    bool active_ = false;
};

// Lock ordering: always acquire g_ctx_mutex before g_cancel_mutex.
// nativeCancel() acquires only g_cancel_mutex so cancellation never blocks on inference.
std::mutex g_ctx_mutex;
std::mutex g_cancel_mutex;
std::mutex g_error_log_mutex;
SdCtxPtr g_ctx;
std::string g_last_sd_error_log;

void clear_last_sd_error_log() {
    std::lock_guard<std::mutex> lock(g_error_log_mutex);
    g_last_sd_error_log.clear();
}

std::string get_last_sd_error_log() {
    std::lock_guard<std::mutex> lock(g_error_log_mutex);
    return g_last_sd_error_log;
}

void on_sd_log(enum sd_log_level_t level, const char* text, void* data) {
    if (text == nullptr) {
        return;
    }
    int prio = ANDROID_LOG_INFO;
    switch (level) {
        case SD_LOG_DEBUG:
            prio = ANDROID_LOG_DEBUG;
            break;
        case SD_LOG_VERBOSE:
            prio = ANDROID_LOG_VERBOSE;
            break;
        case SD_LOG_INFO:
            prio = ANDROID_LOG_INFO;
            break;
        case SD_LOG_WARN:
            prio = ANDROID_LOG_WARN;
            break;
        case SD_LOG_ERROR:
            prio = ANDROID_LOG_ERROR;
            break;
    }
    if (level == SD_LOG_ERROR) {
        std::string msg(text);
        while (!msg.empty() && (msg.back() == '\n' || msg.back() == '\r')) {
            msg.pop_back();
        }
        if (!msg.empty()) {
            std::lock_guard<std::mutex> lock(g_error_log_mutex);
            g_last_sd_error_log = std::move(msg);
        }
    }
    __android_log_print(prio, kLogTag, "%s", text);
}

void throw_java(JNIEnv* env, const char* class_name, const std::string& message) {
    if (env->ExceptionCheck()) {
        return;
    }
    jclass cls = env->FindClass(class_name);
    if (cls != nullptr) {
        env->ThrowNew(cls, message.c_str());
        env->DeleteLocalRef(cls);
    }
}

void throw_illegal_state(JNIEnv* env, const std::string& message) {
    throw_java(env, "java/lang/IllegalStateException", message);
}

void throw_illegal_arg(JNIEnv* env, const std::string& message) {
    throw_java(env, "java/lang/IllegalArgumentException", message);
}

std::string last_error_or(const char* fallback) {
    const char* err = sd_get_last_error();
    std::string base = (err != nullptr && err[0] != '\0') ? std::string(err) : std::string(fallback);
    const std::string log_err = get_last_sd_error_log();
    if (!log_err.empty() && base.find(log_err) == std::string::npos) {
        base += " [sd_log: " + log_err + "]";
    }
    return base;
}

bool check_file_readable(const char* path, std::string& out_error) {
    const int fd = open(path, O_RDONLY);
    if (fd < 0) {
        const int err_no = errno;
        out_error = std::string("Cannot open '") + path + "': " + std::strerror(err_no) +
                    " (errno=" + std::to_string(err_no) + ")";
        if (err_no == EACCES || err_no == EPERM) {
            out_error += " (Android FUSE blocks /sdcard reads until AndroidComfy is force-stopped and reopened after granting All Files Access)";
        }
        return false;
    }
    uint8_t header[4] = {0, 0, 0, 0};
    const ssize_t nread = read(fd, header, sizeof(header));
    const int read_err = errno;
    close(fd);
    if (nread <= 0) {
        out_error = std::string("Cannot read '") + path + "': " +
                    (nread < 0 ? std::strerror(read_err) : "empty file");
        return false;
    }
    return true;
}

bool check_opt(JNIEnv* env, sd_status_t status, const char* key) {
    if (status == SD_STATUS_OK) {
        return true;
    }
    throw_illegal_state(env, std::string("Failed setting option '") + key + "': " + last_error_or("unknown error"));
    return false;
}

sd_status_t try_create_context(
    const char* diffusion_model_path,
    const char* llm_path,
    const char* vae_path,
    const char* backend_spec,
    const char* weight_type,
    bool flash_attn,
    bool enable_mmap,
    int threads,
    SdCtxPtr& out_ctx,
    std::string& out_error) {
    SdOptPtr opt(sd_ctx_opt_create());
    if (!opt) {
        out_error = "sd_ctx_opt_create() returned null";
        return SD_STATUS_OUT_OF_MEMORY;
    }

    auto set_str = [&](const char* key, const char* val) -> sd_status_t {
        sd_status_t st = sd_opt_set_string(opt.get(), key, val);
        if (st != SD_STATUS_OK) {
            out_error = std::string("Failed setting '") + key + "': " + last_error_or("invalid option");
        }
        return st;
    };

    sd_status_t st = set_str("diffusion_model_path", diffusion_model_path);
    if (st != SD_STATUS_OK) return st;

    if (llm_path != nullptr && llm_path[0] != '\0') {
        st = set_str("llm_path", llm_path);
        if (st != SD_STATUS_OK) return st;
    }
    if (vae_path != nullptr && vae_path[0] != '\0') {
        st = set_str("vae_path", vae_path);
        if (st != SD_STATUS_OK) return st;
    }
    if (backend_spec != nullptr && backend_spec[0] != '\0') {
        st = set_str("backend", backend_spec);
        if (st != SD_STATUS_OK) return st;
    }
    if (weight_type != nullptr && weight_type[0] != '\0' &&
        std::strcmp(weight_type, "auto") != 0 && std::strcmp(weight_type, "default") != 0) {
        st = set_str("wtype", weight_type);
        if (st != SD_STATUS_OK) return st;
    }

    st = set_str("flash_attn_mode", flash_attn ? "on" : "off");
    if (st != SD_STATUS_OK) return st;

    st = sd_opt_set_bool(opt.get(), "enable_mmap", enable_mmap);
    if (st != SD_STATUS_OK) {
        out_error = std::string("Failed setting 'enable_mmap': ") + last_error_or("invalid option");
        return st;
    }

    st = sd_opt_set_bool(opt.get(), "run_once", false);
    if (st != SD_STATUS_OK) {
        out_error = std::string("Failed setting 'run_once': ") + last_error_or("invalid option");
        return st;
    }

    st = sd_opt_set_bool(opt.get(), "batched_cfg", true);
    if (st != SD_STATUS_OK) {
        out_error = std::string("Failed setting 'batched_cfg': ") + last_error_or("invalid option");
        return st;
    }

    if (threads > 0) {
        st = sd_opt_set_int(opt.get(), "n_threads", static_cast<int64_t>(threads));
        if (st != SD_STATUS_OK) {
            out_error = std::string("Failed setting 'n_threads': ") + last_error_or("invalid option");
            return st;
        }
    }

    sd_ctx_t* raw_ctx = nullptr;
    st = sd_ctx_create(opt.get(), &raw_ctx);
    if (st != SD_STATUS_OK || raw_ctx == nullptr) {
        out_error = last_error_or("sd_ctx_create failed");
        return st != SD_STATUS_OK ? st : SD_STATUS_LOAD_FAILED;
    }
    out_ctx.reset(raw_ctx);
    return SD_STATUS_OK;
}

}  // namespace

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* /* vm */, void* /* reserved */) {
    setenv("GGML_VK_DISABLE_COOPMAT", "1", 1);
    __android_log_print(ANDROID_LOG_INFO, kLogTag, "JNI_OnLoad: GGML_VK_DISABLE_COOPMAT=1");
    sd_set_log_callback(on_sd_log, nullptr);
    return JNI_VERSION_1_6;
}

JNIEXPORT jstring JNICALL
Java_com_androidcomfy_server_SdNativeBridge_nativeVersion(JNIEnv* env, jobject /* thiz */) {
    const char* ver = sd_version();
    const char* commit = sd_commit();
    std::string out = std::string(ver ? ver : "unknown") + " (" + (commit ? commit : "unknown") + ")";
    return env->NewStringUTF(out.c_str());
}

JNIEXPORT jstring JNICALL
Java_com_androidcomfy_server_SdNativeBridge_nativeListDevices(JNIEnv* env, jobject /* thiz */) {
    size_t needed = sd_list_devices(nullptr, 0);
    if (needed == 0) {
        return env->NewStringUTF("");
    }
    std::vector<char> buf(needed + 1, '\0');
    sd_list_devices(buf.data(), buf.size());
    return env->NewStringUTF(buf.data());
}

JNIEXPORT jstring JNICALL
Java_com_androidcomfy_server_SdNativeBridge_nativeInitContext(
    JNIEnv* env,
    jobject /* thiz */,
    jstring diffusion_model_path,
    jstring llm_path,
    jstring vae_path,
    jstring backend_spec,
    jstring weight_type,
    jboolean allow_cpu_fallback,
    jboolean flash_attn,
    jboolean enable_mmap,
    jint threads) {
    JStringUtf diff_path(env, diffusion_model_path);
    JStringUtf llm(env, llm_path);
    JStringUtf vae(env, vae_path);
    JStringUtf backend(env, backend_spec);
    JStringUtf wtype(env, weight_type);

    if (diff_path.empty()) {
        throw_illegal_arg(env, "diffusionModelPath must not be empty");
        return nullptr;
    }

    std::string io_err;
    if (!check_file_readable(diff_path.c_str(), io_err)) {
        throw_illegal_state(env, io_err);
        return nullptr;
    }
    if (!llm.empty() && !check_file_readable(llm.c_str(), io_err)) {
        throw_illegal_state(env, io_err);
        return nullptr;
    }
    if (!vae.empty() && !check_file_readable(vae.c_str(), io_err)) {
        throw_illegal_state(env, io_err);
        return nullptr;
    }

    std::lock_guard<std::mutex> ctx_lock(g_ctx_mutex);
    clear_last_sd_error_log();

    SdCtxPtr new_ctx;
    std::string err;
    std::string active_backend = backend.empty() ? "auto" : backend.c_str();
    sd_status_t st = try_create_context(
        diff_path.c_str(),
        llm.c_str(),
        vae.c_str(),
        backend.c_str(),
        wtype.c_str(),
        flash_attn == JNI_TRUE,
        enable_mmap == JNI_TRUE,
        static_cast<int>(threads),
        new_ctx,
        err);

    if (st != SD_STATUS_OK && allow_cpu_fallback == JNI_TRUE && active_backend != "cpu") {
        __android_log_print(
            ANDROID_LOG_WARN,
            kLogTag,
            "Context init failed on backend '%s' (%s); retrying with 'cpu'",
            active_backend.c_str(),
            err.c_str());
        active_backend = "cpu";
        err.clear();
        st = try_create_context(
            diff_path.c_str(),
            llm.c_str(),
            vae.c_str(),
            "cpu",
            wtype.c_str(),
            flash_attn == JNI_TRUE,
            enable_mmap == JNI_TRUE,
            static_cast<int>(threads),
            new_ctx,
            err);
    }

    if (st != SD_STATUS_OK || !new_ctx) {
        throw_illegal_state(env, err.empty() ? "Failed to initialize sd_ctx_t" : err);
        return nullptr;
    }

    if (!sd_ctx_supports_image_generation(new_ctx.get())) {
        throw_illegal_state(env, last_error_or("Model family probe failed"));
        return nullptr;
    }
    const char* family_name = sd_get_model_version_name(new_ctx.get());
    __android_log_print(
        ANDROID_LOG_INFO,
        kLogTag,
        "Initialized context: backend=%s, family=%s, wtype=%s",
        active_backend.c_str(),
        family_name != nullptr ? family_name : "Unknown",
        wtype.empty() ? "auto" : wtype.c_str());

    {
        std::lock_guard<std::mutex> cancel_lock(g_cancel_mutex);
        g_ctx = std::move(new_ctx);
    }

    return env->NewStringUTF(active_backend.c_str());
}

JNIEXPORT jboolean JNICALL
Java_com_androidcomfy_server_SdNativeBridge_nativeUnloadModels(JNIEnv* /* env */, jobject /* thiz */) {
    std::lock_guard<std::mutex> ctx_lock(g_ctx_mutex);
    if (!g_ctx) {
        return JNI_FALSE;
    }
    sd_dgl_ctx_t* dgl = sd_ctx_get_dgl_ctx(g_ctx.get());
    if (dgl == nullptr) {
        return JNI_FALSE;
    }
    return sd_dgl_ctx_unload_models(dgl) == SD_STATUS_OK ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_androidcomfy_server_SdNativeBridge_nativeReleaseContext(JNIEnv* /* env */, jobject /* thiz */) {
    std::lock_guard<std::mutex> ctx_lock(g_ctx_mutex);
    SdCtxPtr old;
    {
        std::lock_guard<std::mutex> cancel_lock(g_cancel_mutex);
        old = std::move(g_ctx);
    }
}

JNIEXPORT void JNICALL
Java_com_androidcomfy_server_SdNativeBridge_nativeCancel(JNIEnv* /* env */, jobject /* thiz */) {
    std::lock_guard<std::mutex> cancel_lock(g_cancel_mutex);
    if (g_ctx) {
        sd_cancel_generation(g_ctx.get(), SD_CANCEL_ALL);
    }
}

JNIEXPORT jbyteArray JNICALL
Java_com_androidcomfy_server_SdNativeBridge_nativeGenerate(
    JNIEnv* env,
    jobject /* thiz */,
    jstring prompt,
    jstring negative_prompt,
    jint width,
    jint height,
    jint steps,
    jfloat cfg_scale,
    jfloat flow_shift,
    jlong seed,
    jstring sampler,
    jstring scheduler,
    jboolean vae_tiling,
    jint vae_tile_size,
    jobjectArray lora_paths,
    jfloatArray lora_multipliers,
    jbooleanArray lora_high_noise,
    jbyteArray init_image_rgb,
    jint init_width,
    jint init_height,
    jfloat strength,
    jobjectArray ref_images_rgb,
    jintArray ref_widths,
    jintArray ref_heights,
    jboolean hires_enabled,
    jstring hires_upscaler,
    jint hires_target_width,
    jint hires_target_height,
    jfloat hires_scale,
    jint hires_steps,
    jfloat hires_denoise,
    jintArray out_shape,
    jobject progress_callback) {
    if (out_shape == nullptr || env->GetArrayLength(out_shape) != 3) {
        throw_illegal_arg(env, "outShape must be a 3-element IntArray");
        return nullptr;
    }

    std::lock_guard<std::mutex> ctx_lock(g_ctx_mutex);
    if (!g_ctx) {
        throw_illegal_state(env, "Model context is not initialized");
        return nullptr;
    }
    clear_last_sd_error_log();

    SdOptPtr opt(sd_img_gen_opt_create());
    if (!opt) {
        throw_java(env, "java/lang/OutOfMemoryError", "sd_img_gen_opt_create() returned null");
        return nullptr;
    }

    JStringUtf jprompt(env, prompt);
    JStringUtf jneg(env, negative_prompt);
    JStringUtf jsampler(env, sampler);
    JStringUtf jscheduler(env, scheduler);

    if (!check_opt(env, sd_opt_set_string(opt.get(), "prompt", jprompt.c_str()), "prompt")) return nullptr;
    if (!check_opt(env, sd_opt_set_string(opt.get(), "negative_prompt", jneg.c_str()), "negative_prompt")) return nullptr;
    if (!check_opt(env, sd_opt_set_int(opt.get(), "width", static_cast<int64_t>(width)), "width")) return nullptr;
    if (!check_opt(env, sd_opt_set_int(opt.get(), "height", static_cast<int64_t>(height)), "height")) return nullptr;
    if (!check_opt(env, sd_opt_set_int(opt.get(), "batch_count", 1), "batch_count")) return nullptr;
    if (!check_opt(env, sd_opt_set_int(opt.get(), "seed", static_cast<int64_t>(seed)), "seed")) return nullptr;
    if (!check_opt(env, sd_opt_set_int(opt.get(), "sample.steps", static_cast<int64_t>(steps)), "sample.steps")) return nullptr;
    if (!check_opt(env, sd_opt_set_float(opt.get(), "sample.guidance.txt_cfg", static_cast<double>(cfg_scale)), "sample.guidance.txt_cfg")) return nullptr;
    if (!check_opt(env, sd_opt_set_float(opt.get(), "sample.flow_shift", static_cast<double>(flow_shift)), "sample.flow_shift")) return nullptr;
    if (!jsampler.empty() && !check_opt(env, sd_opt_set_string(opt.get(), "sample.method", jsampler.c_str()), "sample.method")) return nullptr;
    if (!jscheduler.empty() && !check_opt(env, sd_opt_set_string(opt.get(), "sample.scheduler", jscheduler.c_str()), "sample.scheduler")) return nullptr;
    if (!check_opt(env, sd_opt_set_bool(opt.get(), "vae_tiling.enabled", vae_tiling == JNI_TRUE), "vae_tiling.enabled")) return nullptr;
    if (vae_tiling == JNI_TRUE && vae_tile_size > 0) {
        if (!check_opt(env, sd_opt_set_int(opt.get(), "vae_tiling.tile_size_w", static_cast<int64_t>(vae_tile_size)), "vae_tiling.tile_size_w")) return nullptr;
        if (!check_opt(env, sd_opt_set_int(opt.get(), "vae_tiling.tile_size_h", static_cast<int64_t>(vae_tile_size)), "vae_tiling.tile_size_h")) return nullptr;
    }

    if (lora_paths != nullptr) {
        const jsize lora_count = env->GetArrayLength(lora_paths);
        if (lora_count > 0) {
            if (lora_multipliers == nullptr || lora_high_noise == nullptr ||
                env->GetArrayLength(lora_multipliers) != lora_count ||
                env->GetArrayLength(lora_high_noise) != lora_count) {
                throw_illegal_arg(env, "loraMultipliers and loraHighNoise must match loraPaths length");
                return nullptr;
            }
            std::vector<jfloat> muls(static_cast<size_t>(lora_count));
            std::vector<jboolean> high_flags(static_cast<size_t>(lora_count));
            env->GetFloatArrayRegion(lora_multipliers, 0, lora_count, muls.data());
            env->GetBooleanArrayRegion(lora_high_noise, 0, lora_count, high_flags.data());
            if (env->ExceptionCheck()) {
                return nullptr;
            }
            std::vector<std::string> path_storage;
            path_storage.reserve(static_cast<size_t>(lora_count));
            for (jsize i = 0; i < lora_count; ++i) {
                auto jpath = static_cast<jstring>(env->GetObjectArrayElement(lora_paths, i));
                if (jpath == nullptr) {
                    throw_illegal_arg(env, "loraPaths element must not be null");
                    return nullptr;
                }
                JStringUtf utf(env, jpath);
                std::string p = utf.c_str();
                env->DeleteLocalRef(jpath);
                if (p.empty()) {
                    throw_illegal_arg(env, "loraPaths element must not be empty");
                    return nullptr;
                }
                std::string io_err;
                if (!check_file_readable(p.c_str(), io_err)) {
                    throw_illegal_state(env, io_err);
                    return nullptr;
                }
                path_storage.push_back(std::move(p));
            }
            std::vector<sd_lora_t> c_loras(static_cast<size_t>(lora_count));
            for (size_t i = 0; i < path_storage.size(); ++i) {
                c_loras[i].is_high_noise = (high_flags[i] == JNI_TRUE);
                c_loras[i].multiplier = static_cast<float>(muls[i]);
                c_loras[i].path = path_storage[i].c_str();
            }
            if (!check_opt(env, sd_opt_set_loras(opt.get(), "loras", c_loras.data(), c_loras.size()), "loras")) {
                return nullptr;
            }
        }
    }

    if (init_image_rgb != nullptr) {
        if (init_width <= 0 || init_height <= 0) {
            throw_illegal_arg(env, "initWidth and initHeight must be positive");
            return nullptr;
        }
        const size_t expected_bytes = static_cast<size_t>(init_width) * static_cast<size_t>(init_height) * 3;
        if (static_cast<size_t>(env->GetArrayLength(init_image_rgb)) != expected_bytes) {
            throw_illegal_arg(env, "initImageRgb length does not match initWidth * initHeight * 3");
            return nullptr;
        }
        std::vector<uint8_t> init_buf(expected_bytes);
        env->GetByteArrayRegion(init_image_rgb, 0, static_cast<jsize>(expected_bytes), reinterpret_cast<jbyte*>(init_buf.data()));
        if (env->ExceptionCheck()) {
            return nullptr;
        }
        const int64_t shape[3] = {3, static_cast<int64_t>(init_width), static_cast<int64_t>(init_height)};
        SdTensorPtr init_tensor(sd_tensor_create(SD_TENSOR_U8, 3, shape, init_buf.data(), init_buf.size()));
        if (!init_tensor) {
            throw_illegal_state(env, last_error_or("Failed to create init_image tensor"));
            return nullptr;
        }
        if (!check_opt(env, sd_opt_set_tensor(opt.get(), "init_image", init_tensor.get()), "init_image")) return nullptr;
        if (!check_opt(env, sd_opt_set_float(opt.get(), "strength", static_cast<double>(strength)), "strength")) return nullptr;
    }

    if (ref_images_rgb != nullptr) {
        const jsize ref_count = env->GetArrayLength(ref_images_rgb);
        if (ref_count > 0) {
            if (ref_widths == nullptr || ref_heights == nullptr ||
                env->GetArrayLength(ref_widths) != ref_count ||
                env->GetArrayLength(ref_heights) != ref_count) {
                throw_illegal_arg(env, "refWidths and refHeights must match refImagesRgb length");
                return nullptr;
            }
            std::vector<jint> r_widths(static_cast<size_t>(ref_count));
            std::vector<jint> r_heights(static_cast<size_t>(ref_count));
            env->GetIntArrayRegion(ref_widths, 0, ref_count, r_widths.data());
            env->GetIntArrayRegion(ref_heights, 0, ref_count, r_heights.data());
            if (env->ExceptionCheck()) {
                return nullptr;
            }

            std::vector<SdTensorPtr> owned_refs;
            std::vector<const sd_tensor_t*> raw_refs;
            owned_refs.reserve(static_cast<size_t>(ref_count));
            raw_refs.reserve(static_cast<size_t>(ref_count));

            for (jsize i = 0; i < ref_count; ++i) {
                const jint rw = r_widths[static_cast<size_t>(i)];
                const jint rh = r_heights[static_cast<size_t>(i)];
                if (rw <= 0 || rh <= 0) {
                    throw_illegal_arg(env, "ref image dimensions must be positive");
                    return nullptr;
                }
                auto elem = static_cast<jbyteArray>(env->GetObjectArrayElement(ref_images_rgb, i));
                if (elem == nullptr) {
                    throw_illegal_arg(env, "refImagesRgb element must not be null");
                    return nullptr;
                }
                const size_t expected = static_cast<size_t>(rw) * static_cast<size_t>(rh) * 3;
                const jsize actual = env->GetArrayLength(elem);
                if (static_cast<size_t>(actual) != expected) {
                    env->DeleteLocalRef(elem);
                    throw_illegal_arg(env, "refImagesRgb element length mismatch");
                    return nullptr;
                }
                std::vector<uint8_t> buf(expected);
                env->GetByteArrayRegion(elem, 0, actual, reinterpret_cast<jbyte*>(buf.data()));
                env->DeleteLocalRef(elem);
                if (env->ExceptionCheck()) {
                    return nullptr;
                }
                const int64_t shape[3] = {3, static_cast<int64_t>(rw), static_cast<int64_t>(rh)};
                SdTensorPtr t(sd_tensor_create(SD_TENSOR_U8, 3, shape, buf.data(), buf.size()));
                if (!t) {
                    throw_illegal_state(env, last_error_or("Failed to create ref_image tensor"));
                    return nullptr;
                }
                raw_refs.push_back(t.get());
                owned_refs.push_back(std::move(t));
            }
            if (!check_opt(
                    env,
                    sd_opt_set_tensors(opt.get(), "ref_images", raw_refs.data(), raw_refs.size()),
                    "ref_images")) {
                return nullptr;
            }
        }
    }

    if (hires_enabled == JNI_TRUE) {
        JStringUtf jupscaler(env, hires_upscaler);
        if (!check_opt(env, sd_opt_set_bool(opt.get(), "hires.enabled", true), "hires.enabled")) return nullptr;
        if (!jupscaler.empty() && !check_opt(env, sd_opt_set_string(opt.get(), "hires.upscaler", jupscaler.c_str()), "hires.upscaler")) return nullptr;
        if (hires_target_width > 0 || hires_target_height > 0) {
            if (!check_opt(env, sd_opt_set_int(opt.get(), "hires.target_width", static_cast<int64_t>(hires_target_width)), "hires.target_width")) return nullptr;
            if (!check_opt(env, sd_opt_set_int(opt.get(), "hires.target_height", static_cast<int64_t>(hires_target_height)), "hires.target_height")) return nullptr;
        } else {
            if (!check_opt(env, sd_opt_set_float(opt.get(), "hires.scale", static_cast<double>(hires_scale)), "hires.scale")) return nullptr;
        }
        if (!check_opt(env, sd_opt_set_int(opt.get(), "hires.steps", static_cast<int64_t>(hires_steps)), "hires.steps")) return nullptr;
        if (!check_opt(env, sd_opt_set_float(opt.get(), "hires.denoising_strength", static_cast<double>(hires_denoise)), "hires.denoising_strength")) return nullptr;
    }

    sd_cancel_generation(g_ctx.get(), SD_CANCEL_RESET);

    ProgressBridgeState progress_state;
    jclass cb_class = nullptr;
    if (progress_callback != nullptr) {
        cb_class = env->GetObjectClass(progress_callback);
        if (cb_class != nullptr) {
            progress_state.env = env;
            progress_state.callback = progress_callback;
            progress_state.on_progress_method = env->GetMethodID(cb_class, "onProgress", "(Ljava/lang/String;IJJ)V");
            env->DeleteLocalRef(cb_class);
            if (env->ExceptionCheck()) {
                return nullptr;
            }
        }
    }

    ProgressCallbackGuard progress_guard(
        g_ctx.get(),
        progress_state.on_progress_method != nullptr ? on_generation_progress : nullptr,
        &progress_state);

    sd_result_t* raw_result = nullptr;
    const sd_status_t gen_status = sd_generate_image(g_ctx.get(), opt.get(), &raw_result);
    SdResultPtr result(raw_result);

    if (gen_status != SD_STATUS_OK || !result) {
        if (gen_status == SD_STATUS_CANCELLED) {
            throw_java(env, "java/util/concurrent/CancellationException", "Generation cancelled");
        } else if (gen_status == SD_STATUS_OUT_OF_MEMORY) {
            throw_java(env, "java/lang/OutOfMemoryError", last_error_or("Out of memory during generation"));
        } else {
            throw_illegal_state(env, last_error_or("Image generation failed"));
        }
        return nullptr;
    }

    if (sd_result_get_image_count(result.get()) == 0) {
        throw_illegal_state(env, "Generation produced zero images");
        return nullptr;
    }

    const sd_tensor_t* img = sd_result_get_image(result.get(), 0);
    if (img == nullptr || sd_tensor_rank(img) != 3) {
        throw_illegal_state(env, "Generated image tensor has unexpected rank");
        return nullptr;
    }

    const int64_t ch = sd_tensor_dim(img, 0);
    const int64_t out_w = sd_tensor_dim(img, 1);
    const int64_t out_h = sd_tensor_dim(img, 2);
    const size_t byte_size = sd_tensor_byte_size(img);
    const void* pixels = sd_tensor_data(img);
    if (pixels == nullptr || byte_size == 0 || out_w <= 0 || out_h <= 0 || ch <= 0) {
        throw_illegal_state(env, "Generated image tensor is empty");
        return nullptr;
    }

    const jint shape_out[3] = {
        static_cast<jint>(out_w),
        static_cast<jint>(out_h),
        static_cast<jint>(ch),
    };
    env->SetIntArrayRegion(out_shape, 0, 3, shape_out);
    if (env->ExceptionCheck()) {
        return nullptr;
    }

    jbyteArray out_bytes = env->NewByteArray(static_cast<jsize>(byte_size));
    if (out_bytes == nullptr) {
        return nullptr;
    }
    env->SetByteArrayRegion(out_bytes, 0, static_cast<jsize>(byte_size), static_cast<const jbyte*>(pixels));
    return out_bytes;
}

}  // extern "C"
