# Contributing to TapUseAI

Thank you for your interest in contributing to **TapUseAI**! Contributions of all kinds — bug fixes, new LLM providers, OEM compatibility improvements, Phase 2 WebSocket servers, and documentation — are welcome.

## Development Setup

1. Install **JDK 17** and **Android SDK Platform 35** with **Build-Tools 35.0.0**.
2. Clone the repository:
   ```bash
   git clone https://github.com/Sin991114/tapuseai.git
   cd tapuseai
   ```
3. Run the JVM unit test suite:
   ```bash
   ./gradlew testDebugUnitTest
   ```
4. Build and install on a connected Android 11+ device:
   ```bash
   ./gradlew assembleDebug
   adb install -r app/build/outputs/apk/debug/app-debug.apk
   ```

## Important Engineering Notes

- **Shizuku UserService Changes:** Whenever you modify `VirtualDisplayUserService.kt` or `IVirtualDisplayService.aidl`, increment `versionCode` in `app/build.gradle.kts` so Shizuku cleanly spawns the updated UserService process.
- **No Secrets in Git:** Never commit API keys, `.jks`/`.keystore` files, or device-specific local paths.
- **Release Signing (CI / Local):** Release builds read signing credentials from environment variables (`TAPUSE_KEYSTORE_PATH`, `TAPUSE_KEYSTORE_PASSWORD`, `TAPUSE_KEY_ALIAS`, `TAPUSE_KEY_PASSWORD`).
- **Keep Pure-Kotlin Logic Testable:** Place coordinate math, prompt parsing, text formatting, and node filtering in pure-Kotlin objects so they run fast under `./gradlew testDebugUnitTest`.

## Good First Areas to Contribute

- **Phase 2 Central Brain Server:** Reference Python/TypeScript WebSocket orchestrator implementing `DriverProtocol` for `RemoteMacBrain`.
- **Additional LLM Providers:** Local Ollama / LM Studio over Tailscale, Azure OpenAI, Bedrock, or DeepSeek Vision.
- **OEM VirtualDisplay Quirks:** Testing and tuning `VirtualDisplayUserService` across Pixel, OnePlus, Xiaomi HyperOS, and Nothing OS.
- **Scheduled Tasks:** WorkManager / AlarmManager triggers for recurring background automations.

## Pull Request Checklist

- [ ] `./gradlew testDebugUnitTest assembleDebug` passes with zero errors.
- [ ] Unit tests added for new pure-Kotlin logic.
- [ ] No private keys, personal device IDs, or hardcoded machine paths introduced.
- [ ] Clear PR description explaining the problem, root cause, and verification steps.
