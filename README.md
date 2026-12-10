<div align="center">

# TapUseAI

**Open-source Computer Use for Android — runs invisibly on a hidden background VirtualDisplay.**

*Zero USB cable · Zero ADB tether · Zero root · Works untethered over 4G/5G without hijacking your screen.*

[![Android CI](https://github.com/Sin991114/tapuseai/actions/workflows/android.yml/badge.svg)](https://github.com/Sin991114/tapuseai/actions/workflows/android.yml)
[![Release](https://img.shields.io/github/v/release/Sin991114/tapuseai?color=10B981&label=Release)](https://github.com/Sin991114/tapuseai/releases)
[![Android 11+](https://img.shields.io/badge/Android-11%2B%20(API%2030%2B)-38BDF8.svg)](https://developer.android.com)
[![License: MIT](https://img.shields.io/badge/License-MIT-F59E0B.svg)](LICENSE)
[![Website](https://img.shields.io/badge/Website-tapuseai.com-6366F1.svg)](https://tapuseai.com)

[Website](https://tapuseai.com) · [Download APK](https://github.com/Sin991114/tapuseai/releases/latest) · [Architecture Deep Dive](docs/ARCHITECTURE.md) · [Contributing](CONTRIBUTING.md)

</div>

---

## Why TapUseAI?

Most mobile AI agent frameworks tether your phone to a laptop over USB or local Wi-Fi ADB — the moment you walk outside on 5G, they disconnect. Even on-device scripts typically hijack your physical screen so you cannot use your phone while the agent clicks around.

**TapUseAI** solves both problems natively in Kotlin:

| Capability | TapUseAI | USB / ADB Agents | Cloud Phone Farms |
| :--- | :---: | :---: | :---: |
| **Untethered 4G/5G On-Device** | Yes | No (needs PC) | Cloud latency |
| **Zero Root Required** | Yes | Yes | N/A |
| **Stealth Background VirtualDisplay** *(never hijacks main screen)* | **Yes (via Shizuku)** | No | N/A |
| **Multi-Turn Follow-up on Parked Live Screen** | **Yes** | Rarely | Rarely |
| **On-Device Offline OCR + 0-Token Battle Wait** *(3D / Unity Games)* | **Yes (ML Kit + 910×512)** | Partial | Partial |
| **BYOK (Gemini / xAI Grok / Claude / OpenRouter) + Keystore Encryption** | **Yes** | Varies | Subscription lock-in |

---

## Key Features

### 1. Stealth Background VirtualDisplay (Zero Screen Hijacking)
Powered by [Shizuku](https://shizuku.rikka.app/) (`uid=2000` UserService over AIDL — zero root, survives leaving Wi-Fi on 5G until reboot):
- Spawns an isolated hidden `VirtualDisplay` (`TRUSTED | OWN_DISPLAY_GROUP | ALWAYS_UNLOCKED | DESTROY_CONTENT_ON_REMOVAL`) so background apps never interrupt your physical screen or leak onto Display #0 when closed.
- Suppresses soft keyboard leaks onto your physical screen via `IWindowManager.setDisplayImePolicy(displayId, HIDE)`.
- Injects sub-10ms display-scoped touch, swipe, and key events via `IInputManager.injectInputEvent` (with `input -d` fallback) and reads isolated accessibility trees via `getWindowsOnAllDisplays()`.
- Uses 60fps-safe `ImageReader` frame-decode throttling (`320ms`) so heavy 3D/Unity rendering never causes GC churn.

### 2. Multi-Turn Conversational Sessions + Live Screen Keep-Alive
- **Continue inside the same session:** If an agent stops halfway or you want to add follow-up instructions, send a follow-up right inside the same thread — full conversation turns, Working Memory (`scratchpad`), and step history carry over automatically.
- **5-Minute Parked Background Screen:** When a turn completes or pauses, the hidden `VirtualDisplay` stays warm for 5 minutes (with 1-tap **Close** or auto-cleanup). Follow-ups resume on the **exact same live frame** with zero app reload.

### 3. Hybrid Perception: Set-of-Mark (SoM) + Offline On-Device OCR + 0-Token Smart Wait
- **Standard Apps:** Combines pruned Accessibility trees (with automatic self-window exclusion and `[AD]` / Sponsored card filtering) with numbered Set-of-Mark bounding boxes on compact JPEG screenshots.
- **3D / Unity / Canvas Apps (Fast Low-Token Game Mode):**
  - Automatically switches the hidden VirtualDisplay to **`1600×900 @ 320dpi`** and runs **bundled offline ML Kit Chinese + Latin OCR** locally (~35ms, 0 LLM tokens) to turn unlabeled 3D game text buttons into exact green numbered `[id]` SoM targets, combined with a subtle cyan `0..1000` grid for icon-only buttons.
  - Compresses game vision frames to **`910×512` (max 2 vision tiles)** + uses a compact game-specific system prompt to cut image & prompt token cost by ~50–60% per turn.
  - Supports **`wait_until`** (up to 3-minute 0-token local OCR/frame-diff polling during Auto-Battle and loading screens) and **`actions` batching** (up to 5 deterministic clicks/waits per LLM turn).

### 4. Multi-Provider BYOK & Rich Android UX
- **Models:** **Google Gemini** (`gemini-4-hydrogen`, `gemini-4-neon`, `gemini-4-carbon`), **xAI Grok** (`grok-4-fast-non-reasoning`, `grok-4-fast-reasoning`, `grok-4`, `grok-4.7`), **Anthropic Claude** (`claude-sonnet-4-5`, `claude-haiku-4-5`, `claude-opus-4-1`), and **OpenRouter** (any vision model).
- **Obsidian Glass Console:** Responsive foldable/tablet 2-column History Sidebar + single-column phone layout, native Markdown rendering, live hidden-screen peek, Quick Settings Tile, App Shortcut, Share Menu (`ACTION_SEND`), and bilingual (`中/En`) voice input.
- **Phase 2 Ready:** Cleanly decoupled `DeviceDriver` ↔ `AgentBrain` JSON protocol with `RemoteMacBrain` outbound WebSocket bridge ready for multi-device orchestration.

---

## Architecture

```mermaid
flowchart TB
    subgraph UI["TapUseAI Console (Jetpack Compose)"]
        Console["Obsidian Console + History Rail"]
        QuickAsk["Quick Settings Tile / Voice / Share"]
    end

    subgraph Runtime["AgentRuntime (Multi-Turn + 5-min Parked Display)"]
        Brain["AgentBrain Interface"]
        Local["Phase 1: OnDeviceBrain\n(Gemini / Claude / OpenRouter)"]
        Remote["Phase 2: RemoteMacBrain\n(Outbound WSS Multi-Device Hub)"]
        History["TaskHistoryRepository (JSON)\n+ Working Memory Scratchpad"]
    end

    subgraph Drivers["Dual Execution Drivers (DeviceDriver)"]
        Stealth["VirtualDisplayDriver (Default)\nShizuku AIDL uid=2000"]
        Std["Standard Accessibility Driver\nMain / Split-Screen"]
    end

    subgraph Perception["Hybrid Perception Pipeline"]
        A11y["ScreenObserver + UiNodeFilter\n(windowsOnAllDisplays + Ad Tagging)"]
        SoM["SomRenderer\nSet-of-Mark Boxes / 0..1000 Vision Grid"]
    end

    UI --> Runtime
    Brain --> Local
    Brain --> Remote
    Runtime --> History
    Local --> Drivers
    Stealth -->|"ImageReader + IInputManager + IME HIDE"| Perception
    Std -->|"takeScreenshot + dispatchGesture"| Perception
    Perception -->|"Normalized 0..1000 Observation"| Local
```

For a deep technical walkthrough of the Android 11–16 internals, IPC design, and coordinate system, see **[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)**.

---

## Quick Start

### Option 1: Install Prebuilt APK (Fastest)
1. Download the latest APK from **[GitHub Releases](https://github.com/Sin991114/tapuseai/releases/latest)** on your Android 11+ device.
2. Open **TapUseAI → Settings**:
   - Paste your **Gemini**, **Claude**, or **OpenRouter** API key (stored encrypted in Android Keystore) and tap **Test API Connection**.
   - *(Recommended for Stealth Background Mode)* Install and start **[Shizuku](https://shizuku.rikka.app/)** via Wireless Debugging, then tap **Grant Shizuku**.
   - Enable **TapUseAI Accessibility Driver** *(for Android 13+ sideloaded APKs: App Info → ⋮ → Allow restricted settings first)* for multilingual text input and Standard mode.
   - Set Battery to **Unrestricted** so OEM task killers don't interrupt long runs.
3. Return to the console, pick a Quick Launch preset or type/speak any task!

### Option 2: Build from Source
**Requirements:** JDK 17 · Android SDK Platform 35 · Build-Tools `35.0.0`

```bash
git clone https://github.com/Sin991114/tapuseai.git
cd tapuseai

# Run JVM unit tests & build debug APK
./gradlew testDebugUnitTest assembleDebug

# Install onto connected USB / Wireless ADB device
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Or use the portable helper script:
```bash
./scripts/build-and-deploy.sh
```

---

## Project Structure

```text
app/src/main/
├── aidl/com/tapuseai/stealth/       # AIDL IPC contract for Shizuku UserService
└── java/com/tapuseai/
    ├── brain/                       # AgentBrain, OnDeviceBrain, AgentRuntime, RemoteMacBrain
    ├── stealth/                     # VirtualDisplayUserService (uid=2000), ShizukuBridge, VirtualDisplayDriver
    ├── perception/                  # ScreenObserver, UiNodeFilter, SomRenderer, CoordinateMapper, GameModeUtils
    ├── execution/                   # ActionExecutor (gestures, SET_TEXT, display-scoped input)
    ├── llm/                         # GeminiProvider, ClaudeProvider, OpenRouterProvider, AgentPrompts
    ├── data/                        # SettingsRepository (EncryptedSharedPreferences), TaskHistoryRepository
    ├── service/                     # TapUseAccessibilityService, AgentForegroundService, QuickAskTileService
    ├── ui/                          # Obsidian Glass ConsoleScreen, SettingsScreen, RichTextBlock, Theme
    └── util/                        # TextFormatter (Markdown -> clean plain text)
```

---

## Roadmap

- [x] **Phase 1 — On-Device Autonomous Agent:** Gemini / Claude / OpenRouter BYOK, Set-of-Mark, Working Memory Scratchpad, Ad Filtering.
- [x] **Stealth VirtualDisplay Engine:** Zero-root Shizuku hidden display, IME suppression, `DESTROY_CONTENT_ON_REMOVAL`, independent `DisplayGroup`.
- [x] **Pure-Vision Landscape Engine:** `1600×900` landscape switch, `0..1000` cyan coordinate ruler grid, 60fps frame throttle, 30s long waits.
- [x] **Multi-Turn Sessions:** Conversational follow-ups, persistent task history, 5-minute parked background display keep-alive.
- [ ] **Phase 2 — Multi-Device Central Hub:** Reference Mac/Python/Node WebSocket server controlling a fleet of untethered 5G Android phones via `RemoteMacBrain`.
- [ ] **Scheduled Automations & Webhooks:** Run recurring background tasks on schedule with Telegram/Slack summaries.

---

## Security, Privacy & Responsible Use

- **Local-Only Keystore Encryption:** API keys are encrypted on-device with `EncryptedSharedPreferences` (AES-256-GCM via Android Keystore) and never logged or sent anywhere except your selected LLM provider.
- **Human-in-the-Loop Safety Gates:** Payments, irreversible deletions, gacha/store purchases, and sending messages to real contacts require explicit user confirmation (`ask_user`).
- **Sensitive Apps Excluded:** Banking apps and password managers protected by Android `FLAG_SECURE` are intentionally off-limits.
- **Third-Party ToS Disclaimer:** TapUseAI is a general-purpose Android UI automation and research framework. Users are solely responsible for complying with the Terms of Service of any third-party app or game they automate.

---

## License

MIT © 2026 TapUseAI Contributors. See [LICENSE](LICENSE).
