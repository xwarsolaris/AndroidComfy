# Contributing to AndroidComfy

## Before Opening a PR

1. Keep upstream C++ vendor repositories (`app/src/main/cpp/vendor/`), model weights (`.gguf`, `.safetensors`), and local paths (`local.properties`, machine-specific JDK paths) out of git.
2. Run unit tests and debug APK assembly:
   ```bash
   ./gradlew :app:testDebugUnitTest :app:assembleDebug
   ```
3. If modifying `sd_jni.cpp` or `CMakeLists.txt`, verify 16 KB ELF page alignment (`Align 0x4000`) and smoke-test on an `arm64-v8a` device.
4. Keep changes minimal, focused, and covered by unit tests where non-trivial logic is added.
