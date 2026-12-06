# TapUseAI Technical Architecture

This document details the Android systems engineering, IPC boundaries, perception pipeline, and stateful multi-turn runtime powering **TapUseAI**.

---

## 1. System Design Principles

1. **Untethered Execution (Zero USB / Zero Root):** Everything runs directly on Android 11+ (API 30+) over 4G/5G without requiring an attached host PC.
2. **Non-Intrusive Background Operation:** Rather than hijacking the user's physical display (Display #0), TapUseAI defaults to a hidden `VirtualDisplay` owned by a Shizuku `uid=2000` (`com.android.shell`) UserService.
3. **Decoupled Brain vs. Driver:** All perception and actuation flows through a strict `DeviceDriver` interface and serializable `DriverProtocol` JSON schema, enabling Phase 1 on-device LLM loops and Phase 2 remote WebSocket orchestration to share the exact same Android driver.

---

## 2. Stealth VirtualDisplay Subsystem (`com.tapuseai.stealth`)

### 2.1 Privilege & IPC Boundary
Android restricts `ADD_TRUSTED_DISPLAY`, `ADD_ALWAYS_UNLOCKED_DISPLAY`, `MANAGE_DISPLAYS`, and `INJECT_EVENTS` to privileged/shell UIDs. TapUseAI uses **Shizuku** to bind `VirtualDisplayUserService` in an isolated shell (`uid=2000`) process over Binder AIDL (`IVirtualDisplayService.aidl`).

- **Android 13–16 Package Ownership Enforcement:** On modern Android, `DisplayManager.createVirtualDisplay()` validates that the caller `Context.getPackageName()` matches the calling UID. When `Process.myUid() == Process.SHELL_UID`, `VirtualDisplayUserService` wraps the context with `createPackageContext("com.android.shell", CONTEXT_IGNORE_SECURITY)`.
- **Versioned UserService Upgrades:** `ShizukuBridge` binds the UserService with `.version(BuildConfig.VERSION_CODE)` so APK upgrades cleanly restart the shell daemon process without stale Binder interfaces.

### 2.2 VirtualDisplay Flags & Lifecycle Isolation
`VirtualDisplayUserService.ensureDisplay(width, height, dpi)` attempts progressively richer flag sets, preferring:
- `VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY` — prevents mirroring the user's physical screen.
- `VIRTUAL_DISPLAY_FLAG_SUPPORTS_TOUCH` — enables virtual touch viewport routing.
- `VIRTUAL_DISPLAY_FLAG_DESTROY_CONTENT_ON_REMOVAL` — ensures releasing the virtual display cleanly tears down tasks instead of reparenting background apps onto Display #0.
- `VIRTUAL_DISPLAY_FLAG_TRUSTED` — permits `am start --display <id>` and direct input routing.
- `VIRTUAL_DISPLAY_FLAG_OWN_DISPLAY_GROUP` (on private display) — isolates power/focus into its own `DisplayGroup` / `PowerGroup` so physical screen timeouts do not immediately pause background tasks.
- `VIRTUAL_DISPLAY_FLAG_ALWAYS_UNLOCKED` — bypasses lockscreen occlusion on the hidden display.
- `VIRTUAL_DISPLAY_FLAG_TOUCH_FEEDBACK_DISABLED` — prevents haptic/visual touch ripples leaking to the user.

### 2.3 Preventing Soft Keyboard (IME) Leaks
By default, Android sets `DISPLAY_IME_POLICY_FALLBACK_DISPLAY (1)` on secondary virtual displays — meaning focusing any text input in the background pops the keyboard onto the user's physical Display #0.
Immediately after creating the display, `VirtualDisplayUserService` invokes `IWindowManager.setDisplayImePolicy(displayId, DISPLAY_IME_POLICY_HIDE /* 2 */)` via `ServiceManager`, completely silencing IME fallbacks while `TapUseAccessibilityService` injects multilingual Unicode text directly via `ACTION_SET_TEXT` / clipboard paste on the target display.

### 2.4 60fps-Safe Frame Capture (`ImageReader`)
3D/Unity apps push frames at 30–60fps. Naive per-frame `Bitmap.createBitmap()` allocation inside `OnImageAvailableListener` creates ~300+ MB/s of GC churn.
TapUseAI always calls `acquireLatestImage()` immediately (preventing SurfaceFlinger BufferQueue stalls), but throttles RGBA-to-Bitmap decoding to `320ms` intervals under a synchronized lock, recycling superseded frames safely and detaching the listener before display teardown.

### 2.5 Low-Latency Input Injection
`VirtualDisplayUserService.InputInjector` uses `IInputManager.injectInputEvent(event, INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH)` with `InputEvent.setDisplayId(displayId)` for sub-10ms touch/swipe/key injection strictly scoped to the virtual display, with automatic fallback to `input -d <displayId>`.

---

## 3. Hybrid Perception Pipeline (`com.tapuseai.perception`)

### 3.1 Display-Scoped Accessibility Pruning (`UiNodeFilter`)
- Reads windows exclusively from `AccessibilityService.getWindowsOnAllDisplays().get(displayId)` (Stealth mode) or active non-TapUseAI windows (Standard mode).
- Excludes system chrome (`com.tapuseai`, `com.android.systemui`, IME windows, Samsung Edge panels).
- Propagates advertisement markers (`Sponsored`, `Promoted`, `Ad`, `广告`, `ad_badge` resource IDs) down subtrees so the LLM skips sponsored feed cards.
- Deduplicates overlapping clickable wrappers and normalizes all bounds into resolution-independent `0..1000` coordinates (`CoordinateMapper`).

### 3.2 Set-of-Mark (SoM) vs. Pure-Vision `0..1000` Coordinate Grid (`SomRenderer`)
- **UI-Tree Present:** Draws color-coded numbered boxes (Red = Tap, Emerald = Input, Amber = Ad) onto a compact scaled JPEG (`maxLongEdge=1080`, ~80–160 KB for fast 5G upload), accurately handling `coordWidthPx/coordHeightPx` separately from JPEG capture scale.
- **Pure-Vision Fallback (`elements.isEmpty()`):** For Unity/OpenGL/Vulkan/WebGL canvases where Android exposes zero interactive Accessibility nodes, `VirtualDisplayDriver` switches to `1600×900 @ 320dpi` landscape (for landscape game packages/goals), captures at `1280×720`, and renders a translucent cyan `0..1000` coordinate ruler grid (100-unit hairlines, 50-unit edge tick marks, compact top/left margin badges) so vision LLMs can execute precise `tap_xy(x, y)` actions.

---

## 4. Multi-Turn Runtime & Parked Display Keep-Alive (`com.tapuseai.brain`)

### 4.1 Observe → Think → Scratchpad → Act Loop
`OnDeviceBrain` maintains:
- **Working Memory (`scratchpad`):** Structured facts accumulated across scrolls and app transitions (e.g., collecting headlines across Google News before opening Google Keep).
- **Action Trace (`history`):** Concise rolling log of executed actions, outcomes, and agent thoughts to prevent loops.
- **Temporal Grounding:** Injects `CURRENT_LOCAL_TIME` each turn so the agent never wastes steps opening Calendar/Clock.

### 4.2 Session Continuation & Warm Display Parking
When a turn finishes (`COMPLETED`), errors (`ERROR`), or is paused (`STOPPED`):
1. `AgentRuntime` keeps `activeStealthDriver` parked and bound to `activeStealthSessionId` with a 5-minute idle auto-cleanup timer (plus an explicit UI **Close** control and hard cleanup via Notification **STOP**).
2. Follow-up user instructions inside the same session pass a `SessionContinuation` payload (`originalGoal`, `previousTurns`, `initialScratchpad`, `initialHistory`, `startingStepOffset`, `turnIndex`, `liveScreenReused`) into `OnDeviceBrain`, resuming directly on the live VirtualDisplay frame without restarting the target app.
3. Every turn, step, token count, and Working Memory snapshot is atomically persisted to `filesDir/task_history.json` (`TaskHistoryRepository`) using temp-file + atomic rename.

---

## 5. Phase 2 Extension Point (`RemoteMacBrain`)

`AgentBrain` is completely decoupled from `DeviceDriver`. `RemoteMacBrain` implements an outbound WebSocket client (`wss://...`) that streams `ScreenObservation` payloads from any Android device over 4G/5G/Tailscale to a central orchestrator (Mac/Linux/Cloud) and executes returned `AgentAction` frames — enabling multi-device mobile agent fleets without modifying the native Android driver.
