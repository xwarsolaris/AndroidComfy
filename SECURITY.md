# Security Policy

## Deployment Threat Model

AndroidComfy binds an embedded HTTP server to `0.0.0.0:8188` with **no built-in authentication or TLS**.

- **Intended use:** Private home Wi-Fi LAN, USB `adb forward tcp:8188 tcp:8188`, or an authenticated overlay VPN such as **Tailscale** / **WireGuard**.
- **Do NOT** port-forward port `8188` to the public internet or run the server on untrusted public Wi-Fi networks.

## Built-In Safeguards

- **Path Traversal Prevention:** `/outputs/{id}` rejects any filename containing `/`, `\`, or `..` and resolves strictly inside the app's private `outputs/` directory.
- **Direct Storage Access (`MANAGE_EXTERNAL_STORAGE`):** Used solely to read multi-GB model weights and LoRAs in `/sdcard/AndroidComfy/` without duplicating files into app storage, and to save rendered images to `Pictures/AndroidComfy/`. The HTTP API does not expose arbitrary filesystem reads or writes.
- **No Telemetry or External Calls:** The app makes zero outbound network requests; all inference runs 100% locally on device.
- **Native Bounds Checking:** JNI entry points validate array lengths, image dimensions (divisible by 16), and file readability before invoking `stable-diffusion.cpp`.

## Supported Versions

Security fixes are applied to the latest `main` branch.

## Reporting a Vulnerability

If you discover a security vulnerability (such as path traversal, memory safety bug in `sd_jni.cpp`, or privilege escalation):

1. **Do not** open a public issue with exploit details.
2. Use GitHub's **Private Vulnerability Reporting** ("Report a vulnerability" in the repository's **Security** tab) or contact the repository maintainer directly.
3. Include reproduction steps, affected commit hash, and Android device/OS version.
