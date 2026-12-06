(() => {
  const SCENARIOS = {
    news: {
      badge: "Hidden VirtualDisplay #14 · Portrait",
      res: "1080×2160 @420dpi",
      notif: "Step 4/30 · Skipping [AD] cards & writing summary to Keep on Display #14",
      tag: "STEP 4",
      cmd: 'scroll(down) + scratchpad_append("AI chip breakthrough...") -> Google Keep',
      html: `
        <div class="som-card">
          <span class="som-badge">[1] TAP</span>
          <div class="som-title">Global AI Hardware Summit Announces Next-Gen Edge NPU</div>
          <div class="som-meta">Captured to Working Memory · Ad-free</div>
        </div>
        <div class="som-card ad">
          <span class="som-badge">[2] AD · SKIPPED</span>
          <div class="som-title">Sponsored · Limited-Time Cloud Storage Promo</div>
          <div class="som-meta">Auto-tagged [AD] by UiNodeFilter — never clicked</div>
        </div>
        <div class="som-card input">
          <span class="som-badge">[3] EDIT · SET_TEXT</span>
          <div class="som-title">Google Keep · Daily Digest (Clean Plain Text)</div>
          <div class="som-meta">Markdown stripped cleanly · Keyboard suppressed via IME HIDE</div>
        </div>
      `
    },
    vision: {
      badge: "Hidden VirtualDisplay #14 · Landscape",
      res: "1600×900 @320dpi",
      notif: "Step 12/60 · Pure-Vision 0..1000 Grid active (Auto-Battle wait 25s)",
      tag: "VISION",
      cmd: 'tap_xy(880, 860) -> Challenge · Auto-Battle ON · wait(25000ms)',
      html: `
        <div class="grid-canvas">
          <div class="grid-overlay"></div>
          <div class="grid-axis-top">
            <span>200</span><span>400</span><span>600</span><span>800</span>
          </div>
          <div class="grid-axis-left">
            <span>200</span><span>500</span><span>800</span>
          </div>
          <div class="hud-pill hud-tl">3D Canvas · 0 A11y Nodes</div>
          <div class="hud-pill hud-tr">AUTO 2x · 60fps Throttled</div>
          <div class="hud-pill hud-br">Start Challenge</div>
          <div class="tap-ring" aria-hidden="true"></div>
        </div>
      `
    },
    multiturn: {
      badge: "Hidden VirtualDisplay #14 · Parked Live",
      res: "5-min Warm Keep-Alive",
      notif: "Turn 2 resumed on exact live frame — zero app reload",
      tag: "TURN 2",
      cmd: 'continueSession(runId) -> reused live Display #14 + scratchpad(6 notes)',
      html: `
        <div class="turn-card">
          <div class="turn-head"><span>Turn 1 · Completed</span><span>14 steps</span></div>
          <div>Collected 6 clean headlines and drafted the summary in Google Keep.</div>
        </div>
        <div class="turn-card live">
          <div class="turn-head"><span>Turn 2 · Continuing on Live Display #14</span><span>Zero Reboot</span></div>
          <div>User follow-up: "Add a 1-line TL;DR at the top and translate to English."<br/><strong>Status:</strong> Reusing open Keep note directly on parked screen.</div>
        </div>
      `
    }
  };

  const ARCH_LAYERS = {
    ui: {
      title: "01. Obsidian Glass Console & Instant Entrypoints",
      summary: "Adaptive Jetpack Compose UI designed for both candybar phones and wide foldables/tablets, plus zero-friction triggers from anywhere in Android.",
      chips: ["ConsoleScreen.kt", "QuickAskActivity.kt", "QuickAskTileService.kt", "RichTextBlock.kt", "SettingsScreen.kt"],
      bullets: [
        "Responsive layout (>= 660dp): persistent left Task History Rail + live hidden-screen peek + multi-turn conversation cards.",
        "Instant invocation via Android Quick Settings Tile, App Shortcut, Share Menu (ACTION_SEND), and bilingual (中/En) voice input.",
        "Native Markdown renderer in-app + automatic plain-text Markdown cleaning when typing into Keep, Notes, or chat apps."
      ]
    },
    brain: {
      title: "02. Stateful Multi-Turn AgentRuntime & Pluggable Brain",
      summary: "Decouples decision-making from Android actuation via AgentBrain & DeviceDriver so Phase 1 on-device LLMs and Phase 2 remote WebSocket hubs share one driver.",
      chips: ["AgentRuntime.kt", "OnDeviceBrain.kt", "RemoteMacBrain.kt", "LlmProvider.kt", "TaskHistoryRepository.kt"],
      bullets: [
        "Observe → Think → Scratchpad → Act loop with Working Memory, rolling action trace, and CURRENT_LOCAL_TIME grounding.",
        "Multi-turn continuation passes previous turns, summary, and scratchpad while keeping the hidden VirtualDisplay parked for 5 minutes.",
        "BYOK support for Google Gemini, Anthropic Claude, and OpenRouter with AES-256-GCM EncryptedSharedPreferences."
      ]
    },
    perception: {
      title: "03. Hybrid Perception (SoM + Pure-Vision 0..1000 Grid)",
      summary: "Automatically adapts between structured UI trees for native apps and pure-vision coordinate grids for Unity / OpenGL / canvas apps.",
      chips: ["ScreenObserver.kt", "UiNodeFilter.kt", "SomRenderer.kt", "CoordinateMapper.kt", "GameModeUtils.kt"],
      bullets: [
        "Display-scoped accessibility collection via getWindowsOnAllDisplays().get(displayId) with TapUseAI self-window exclusion.",
        "Propagates [AD] / Sponsored / Promoted markers down subtrees so agents never click or summarize advertisements.",
        "Switches automatically to 1600×900 landscape + 1280×720 cyan 0..1000 coordinate ruler grid whenever Accessibility returns 0 elements."
      ]
    },
    stealth: {
      title: "04. Shizuku VirtualDisplay & Display-Scoped Input IPC",
      summary: "Zero-root shell-privilege (uid=2000) UserService over AIDL that isolates background execution away from your physical phone screen.",
      chips: ["VirtualDisplayUserService.kt", "IVirtualDisplayService.aidl", "ShizukuBridge.kt", "VirtualDisplayDriver.kt"],
      bullets: [
        "Wraps Context with com.android.shell to satisfy Android 13–16 VirtualDisplay UID ownership enforcement.",
        "Combines OWN_DISPLAY_GROUP + ALWAYS_UNLOCKED + DESTROY_CONTENT_ON_REMOVAL + IWindowManager.setDisplayImePolicy(HIDE).",
        "Drains 60fps ImageReader frames with 320ms decode throttling and injects sub-10ms touch/swipe events via IInputManager reflection."
      ]
    }
  };

  // Scenario tabs
  const tabs = document.querySelectorAll(".demo-tab");
  const viewport = document.getElementById("sim-viewport");
  const vdBadge = document.getElementById("sim-vd-badge");
  const vdRes = document.getElementById("sim-vd-res");
  const notifStatus = document.getElementById("sim-notif-status");
  const traceTag = document.getElementById("sim-trace-tag");
  const traceCmd = document.getElementById("sim-trace-cmd");

  function renderScenario(key) {
    const s = SCENARIOS[key];
    if (!s || !viewport) return;
    vdBadge.textContent = s.badge;
    vdRes.textContent = s.res;
    notifStatus.textContent = s.notif;
    traceTag.textContent = s.tag;
    traceCmd.textContent = s.cmd;
    viewport.innerHTML = s.html;
    tabs.forEach((btn) => {
      const active = btn.dataset.scenario === key;
      btn.classList.toggle("active", active);
      btn.setAttribute("aria-selected", String(active));
    });
  }

  tabs.forEach((btn) => btn.addEventListener("click", () => renderScenario(btn.dataset.scenario)));
  renderScenario("news");

  // Architecture inspector
  const layerBtns = document.querySelectorAll(".arch-layer");
  const inspector = document.getElementById("arch-inspector");

  function renderLayer(key) {
    const data = ARCH_LAYERS[key];
    if (!data || !inspector) return;
    inspector.innerHTML = `
      <h3>${data.title}</h3>
      <p>${data.summary}</p>
      <div class="chip-list">
        ${data.chips.map((c) => `<span class="tech-chip">${c}</span>`).join("")}
      </div>
      <ul class="detail-list">
        ${data.bullets.map((b) => `<li>${b}</li>`).join("")}
      </ul>
    `;
    layerBtns.forEach((btn) => btn.classList.toggle("active", btn.dataset.layer === key));
  }

  layerBtns.forEach((btn) => btn.addEventListener("click", () => renderLayer(btn.dataset.layer)));
  renderLayer("ui");

  // Copy Quick Start snippet
  const copyBtn = document.getElementById("copy-qs-btn");
  const qsCode = document.getElementById("qs-code");
  if (copyBtn && qsCode) {
    copyBtn.addEventListener("click", async () => {
      try {
        await navigator.clipboard.writeText(qsCode.textContent || "");
        copyBtn.textContent = "Copied!";
        setTimeout(() => { copyBtn.textContent = "Copy"; }, 1800);
      } catch (_) {
        copyBtn.textContent = "Select & Copy";
      }
    });
  }

  // Live GitHub Star Count
  fetch("https://api.github.com/repos/Sin991114/tapuseai")
    .then((r) => (r.ok ? r.json() : null))
    .then((repo) => {
      if (!repo || typeof repo.stargazers_count !== "number") return;
      const count = repo.stargazers_count;
      const navCount = document.getElementById("nav-star-count");
      const heroCount = document.getElementById("hero-star-count");
      if (navCount) navCount.textContent = String(count);
      if (heroCount) heroCount.textContent = `${count} ★`;
    })
    .catch(() => {});
})();
