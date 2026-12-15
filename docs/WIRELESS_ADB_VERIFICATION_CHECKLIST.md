# TapUseAI Wireless Debugging (`uid=2000`) On-Device Verification Checklist

**Target Device:** Samsung Galaxy Z Fold 7 (`SM-F966B`, Android 16 / One UI 8)  
**Architecture:** Built-in Wireless Debugging (ADB over TLS + SPAKE2 Ed25519) — zero external Shizuku app dependency  
**Security & Packaging Guarantees:** Strictly **1** launcher icon (`TapUseAI`), no Samsung side-key remapping required, `FLAG_SECURE` and `SensitiveAppPolicy` enforcement intact, seamless debug upgrade over `versionCode=11` → `12`.

---

## 1. Pre-Flight & Packaging Checks

- [ ] **Build & Install Debug APK (Existing Debug Keystore)**
  - Run:
    ```bash
    JAVA_HOME="$HOME/Library/Android/jdk-17/Contents/Home" \
    ANDROID_HOME="$HOME/Library/Android/sdk" \
    ./gradlew assembleDebug --no-daemon
    ```
  - Install over any existing v11 TapUseAI install (`adb install -r app/build/outputs/apk/debug/app-debug.apk` or direct APK install) and verify upgrade succeeds **without** uninstalling or wiping existing settings/history (`versionCode=12` signed with `~/.android/debug.keystore`).
- [ ] **Verify Strictly One Launcher Icon**
  - Open One UI 8 App Drawer / Home Screen and search `TapUse`.
  - Confirm strictly **one** launcher icon (`TapUseAI`) appears (no duplicate launcher or helper icons).
- [ ] **Confirm Zero External Shizuku Dependency**
  - Uninstall or force-stop the external Shizuku app (if previously installed) — TapUseAI must never prompt to download, open, or authorize Shizuku.
- [ ] **Confirm No Side-Key Remapping Required**
  - Verify Samsung Side Button remains on its default system behavior; TapUseAI runs via Quick Ask tile, `tapuseai://` deep links, Telegram Gateway, or the main console.
- [ ] **Developer Options & Wi-Fi Precondition**
  - Ensure **Developer Options** is enabled (*Settings → About phone → Software information → tap Build number 7 times*).
  - Connect the Galaxy Z Fold 7 to a Wi-Fi network (required by Android/One UI 8 to enable Wireless Debugging).

---

## 2. First-Time In-App Wireless Debugging Pairing

- [ ] **Check Initial Unpaired State**
  - Launch **TapUseAI** → verify the top status pill shows **amber `Pair Wireless ADB`**.
  - Open **Settings → 1. Execution Mode & Readiness**.
  - Confirm **Built-in Wireless ADB (`uid=2000`)** shows **`Wireless Debugging Not Paired`** and the **First-Time Wireless Pairing** panel is expanded.
- [ ] **Open Wireless Debugging in One UI 8 Split-Screen / Pop-up View**
  - Unfold the Galaxy Z Fold 7 (or use cover screen pop-up view) and open **TapUseAI Settings** alongside **Android Settings** in split-screen:
    - Tap **Open Wireless Debugging** in TapUseAI (opens *Developer Options*).
    - Toggle **Wireless debugging** ON (approve *"Allow wireless debugging on this network?"* if prompted).
    - Tap **Wireless debugging** → tap **Pair device with pairing code**.
  - Keep the *"Pair device with pairing code"* dialog visible so One UI 8 keeps the `_adb-tls-pairing._tcp.` mDNS service and ephemeral port alive.
- [ ] **mDNS Auto-Detection & Manual Fallback**
  - Verify TapUseAI updates automatically to **`Step 2: Detected pairing port: <port> (_adb-tls-pairing._tcp.)`** and auto-fills **Pairing Port** (if mDNS is delayed on your router, enter the port shown in Android's dialog manually).
  - Enter the **6-digit Wi-Fi pairing code** shown in the dialog.
- [ ] **Pair & Activate `uid=2000`**
  - Tap **Step 3: Pair & Activate**.
  - Confirm status transitions smoothly through `Connecting Wireless Debugging...` → **emerald `Stealth uid=2000 Active`** (`versionCode=12`), with the pairing panel collapsing and the **Reactivate (`重新激活`)** controls appearing.
- [ ] **Negative / Error Recovery Spot-Check (Optional)**
  - Entering an incorrect 6-digit code must surface `"Pairing code rejected — check the 6-digit code shown in Wireless Debugging"` without crashing.
  - Closing the pairing dialog before tapping Pair must surface `"Pairing dialog closed or port expired — reopen 'Pair device with pairing code'"`.

---

## 3. Stealth Virtual Display, Lock-Screen Background & Security Verification

- [ ] **Stealth Virtual Display Smoke Test**
  - In **Settings → 1. Execution Mode & Readiness**, tap **Test Stealth Virtual Display**.
  - Confirm output starts with **`OK! Display #<id> (...)`** and that nothing flashes or opens on the physical main screen (Display `#0`).
- [ ] **10-Second Lock-Screen Background Render Test**
  - Ensure **Keep Running While Screen Locked** is ON and **Battery Unrestricted** is granted.
  - Tap **Test 10s Lock-Screen Background Render**, then immediately press the power key to **lock the physical screen**.
  - Wait ~10–12 seconds, unlock the phone, and verify result shows **`PASS! physInteractive=false physLocked=true | frame=...KB avgLuma=... | ... state=ON`**.
- [ ] **IME Non-Leakage & Hidden Execution Check**
  - Return to **Console**, verify top status pill shows **emerald `Stealth uid=2000`**.
  - Run a sample task (e.g., *Daily News Digest* or *Open Chrome / Google Keep*) while keeping another app in the foreground on Display `#0`.
  - Confirm the agent executes on the hidden virtual display without hijacking Display `#0` and without leaking the soft keyboard (IME) onto the physical screen.
- [ ] **`FLAG_SECURE` & Sensitive App Policy Integrity**
  - Verify TapUseAI never bypasses `FLAG_SECURE` or Android access controls: launching or capturing a `FLAG_SECURE` / sensitive-policy screen must remain blocked/redacted cleanly by `VirtualDisplayUserService` (`DisplayWindowSecurityParser` + `SensitiveAppPolicy`).

---

## 4. Post-Reboot One-Tap `"Reactivate (重新激活)"` & 5G Survival Verification

- [ ] **Reboot Device**
  - Reboot the Galaxy Z Fold 7 completely.
- [ ] **Verify Post-Reboot Cold State**
  - Unlock the phone and open **TapUseAI**.
  - Confirm the status pill shows **amber `Tap Reactivate (重新激活)`** and Settings shows **`Paired · Tap "Reactivate (重新激活)" after reboot`** (no prompt to re-pair!).
- [ ] **One-Tap Reactivation over Wi-Fi**
  - Tap **Wireless Debug** (or open *Settings → Developer options*) and toggle **Wireless debugging** ON (Android disables Wireless Debugging automatically across reboots and rotates the `_adb-tls-connect._tcp.` port).
  - Return to **TapUseAI** and tap **Reactivate (重新激活)** (from the Home banner or Settings) **without entering any pairing code**.
  - Confirm TapUseAI discovers `_adb-tls-connect._tcp.`, authenticates using the persisted RSA-2048 identity, launches `ShellServiceMain` (`uid=2000`), and restores **emerald `Stealth uid=2000 Active`**.
  - *(Fallback check)*: If your Wi-Fi AP blocks mDNS, expand **Advanced: Manual Host / Connect Port**, type the port shown under *Wireless debugging* (`IP address & Port`), and tap **Reactivate (重新激活)**.
- [ ] **Post-Reactivation Display & 5G / App-Kill `REBIND` Survival**
  - Run **Test Stealth Virtual Display** after reactivation and confirm `OK! Display #<id>`.
  - Toggle Wi-Fi OFF (switch to 5G cellular) and swipe TapUseAI from Recents, then relaunch TapUseAI (or trigger a Quick Ask / Telegram task).
  - Confirm `ShellServiceBridge.init()` runs `REBIND` to the live `uid=2000` `tapuseai_shell_service` over loopback and restores **`Stealth uid=2000 Active`** without needing Wi-Fi or Wireless Debugging active until the next device reboot.
