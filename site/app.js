(() => {
  const MODES = {
    som: {
      title: "VIRTUAL DISPLAY #14 · PORTRAIT",
      meta: "1080×2160 · imePolicy=2 (HIDE)",
      step: "STEP 04",
      cmd: 'type_text([03], cleanPlainText) -> Google Keep',
      lat: "6ms",
      html: `
        <div class="som-list">
          <div class="som-item target">
            <div>
              <div class="som-txt"><span class="som-id">[01]</span>Next-gen mobile NPU benchmarked at 45 TOPS</div>
              <div class="som-sub">Saved to Working Memory · clean headline</div>
            </div>
            <span class="som-tag">TAP</span>
          </div>
          <div class="som-item ad">
            <div>
              <div class="som-txt"><span class="som-id">[02]</span>Sponsored · Cloud backup promo</div>
              <div class="som-sub">Auto-filtered by UiNodeFilter</div>
            </div>
            <span class="som-tag">AD · SKIP</span>
          </div>
          <div class="som-item write">
            <div>
              <div class="som-txt"><span class="som-id">[03]</span>Google Keep · Daily Briefing</div>
              <div class="som-sub">Injected via display-scoped SET_TEXT · zero keyboard popup</div>
            </div>
            <span class="som-tag">EDIT</span>
          </div>
        </div>
      `
    },
    grid: {
      title: "VIRTUAL DISPLAY #14 · LANDSCAPE",
      meta: "1600×900 · 60fps throttled (320ms)",
      step: "VISION",
      cmd: "tap_xy(880, 840) -> Start · wait(25000ms)",
      lat: "8ms",
      html: `
        <div class="vision-box">
          <div class="vision-lines"></div>
          <div class="axis-x"><span>200</span><span>400</span><span>600</span><span>800</span></div>
          <div class="axis-y"><span>200</span><span>500</span><span>800</span></div>
          <div class="reticle" aria-hidden="true"></div>
          <div class="vision-hud">PURE_VISION_GAME_MODE · 0 A11y nodes · tap_xy(880, 840)</div>
        </div>
      `
    },
    resume: {
      title: "VIRTUAL DISPLAY #14 · PARKED LIVE",
      meta: "Warm keep-alive · 4m 52s remaining",
      step: "TURN 02",
      cmd: "continueSession(runId) -> reused live Display #14",
      lat: "0ms boot",
      html: `
        <div class="resume-stack">
          <div class="resume-row">
            <div class="resume-meta"><span>TURN 1 · COMPLETED</span><span>14 steps · 6 notes</span></div>
            Compiled news digest and drafted note inside Google Keep.
          </div>
          <div class="resume-row active">
            <div class="resume-meta"><span>TURN 2 · LIVE FOLLOW-UP</span><span>REUSED DISPLAY #14</span></div>
            "Add a 2-line executive TL;DR at the top and save." — resumed directly on the open note without restarting the app.
          </div>
        </div>
      `
    }
  };

  const CODE_SNIPPETS = {
    vd: {
      path: "stealth/VirtualDisplayUserService.kt",
      url: "https://github.com/Sin991114/tapuseai/blob/main/app/src/main/java/com/tapuseai/stealth/VirtualDisplayUserService.kt",
      note: "<strong>Why this matters:</strong> Android 13–16 enforces UID/package matching on <code>createVirtualDisplay</code> and routes virtual display IMEs onto Display #0 by default. Wrapping <code>com.android.shell</code> + calling <code>setDisplayImePolicy(id, 2)</code> solves both cleanly without root.",
      code: `<span class="cm">// Satisfy Android 13–16 DisplayManager package-to-UID enforcement (uid=2000)</span>
<span class="kw">val</span> ctx = <span class="kw">if</span> (Process.myUid() == Process.SHELL_UID) {
    baseCtx.<span class="fn">createPackageContext</span>(<span class="str">"com.android.shell"</span>, Context.CONTEXT_IGNORE_SECURITY)
} <span class="kw">else</span> baseCtx

<span class="cm">// Independent power group + tear down tasks on removal (never spill to Display #0)</span>
<span class="kw">val</span> flags = FLAG_OWN_CONTENT_ONLY <span class="kw">or</span> FLAG_SUPPORTS_TOUCH <span class="kw">or</span>
    FLAG_DESTROY_CONTENT_ON_REMOVAL <span class="kw">or</span> FLAG_TRUSTED <span class="kw">or</span>
    FLAG_OWN_DISPLAY_GROUP <span class="kw">or</span> FLAG_ALWAYS_UNLOCKED

<span class="kw">val</span> created = dm.<span class="fn">createVirtualDisplay</span>(<span class="str">"TapUseAI-Stealth"</span>, w, h, dpi, reader.surface, flags)
<span class="fn">suppressImeOnDisplay</span>(created.display.displayId) <span class="cm">// IWindowManager.setDisplayImePolicy(id, HIDE)</span>`
    },
    som: {
      path: "perception/SomRenderer.kt",
      url: "https://github.com/Sin991114/tapuseai/blob/main/app/src/main/java/com/tapuseai/perception/SomRenderer.kt",
      note: "<strong>Why this matters:</strong> 3D Unity &amp; OpenGL apps expose zero Accessibility nodes. Automatically falling back to a <code>0..1000</code> cyan coordinate ruler grid (with 50-unit edge ticks) lets vision LLMs click small HUD buttons accurately.",
      code: `<span class="kw">fun</span> <span class="fn">renderWithCoordinateGrid</span>(sourceBitmap: Bitmap, maxLongEdge: Int = 1280): String {
    <span class="kw">val</span> working = <span class="fn">scaleToMutableArgb8888</span>(sourceBitmap, maxLongEdge)
    <span class="kw">val</span> canvas = Canvas(working)

    <span class="kw">for</span> (n <span class="kw">in</span> 100..900 <span class="kw">step</span> 100) {
        <span class="kw">val</span> x = working.width * (n / 1000f)
        <span class="kw">val</span> y = working.height * (n / 1000f)
        canvas.<span class="fn">drawLine</span>(x, 0f, x, working.height.toFloat(), <span class="kw">if</span> (n == 500) centerPaint <span class="kw">else</span> linePaint)
        canvas.<span class="fn">drawLine</span>(0f, y, working.width.toFloat(), y, <span class="kw">if</span> (n == 500) centerPaint <span class="kw">else</span> linePaint)
        <span class="fn">drawMarginCoordinateBadge</span>(canvas, n.toString(), x, y)
    }
    <span class="kw">return</span> <span class="fn">compressToBase64Jpeg</span>(working, quality = 82)
}`
    },
    runtime: {
      path: "brain/AgentRuntime.kt",
      url: "https://github.com/Sin991114/tapuseai/blob/main/app/src/main/java/com/tapuseai/brain/AgentRuntime.kt",
      note: "<strong>Why this matters:</strong> Destroying the VirtualDisplay on every turn completion kills resident apps. Parking the live display for 5 minutes lets users redirect or continue half-finished tasks on the exact same frame.",
      code: `<span class="kw">val</span> canReuseParkedDriver = isContinuing &amp;&amp;
    wantsStealth &amp;&amp;
    activeStealthDriver != <span class="kw">null</span> &amp;&amp;
    activeStealthSessionId == runId &amp;&amp;
    activeStealthDriver!!.<span class="fn">isDisplayAlive</span>()

<span class="kw">val</span> continuation = existingRun?.let { prev ->
    SessionContinuation(
        originalGoal = prev.goal,
        previousTurns = prev.<span class="fn">effectiveTurns</span>(),
        initialScratchpad = prev.scratchpad,
        startingStepOffset = prev.steps.size,
        turnIndex = nextTurnIndex,
        liveScreenReused = canReuseParkedDriver
    )
}`
    },
    protocol: {
      path: "brain/AgentBrain.kt",
      url: "https://github.com/Sin991114/tapuseai/blob/main/app/src/main/java/com/tapuseai/brain/AgentBrain.kt",
      note: "<strong>Why this matters:</strong> Decoupling perception/actuation (<code>DeviceDriver</code>) from reasoning (<code>AgentBrain</code>) lets the same Android binary run standalone over 5G today and connect to a multi-device Mac/Cloud WebSocket hub in Phase 2.",
      code: `<span class="kw">interface</span> <span class="fn">DeviceDriver</span> {
    <span class="kw">suspend fun</span> <span class="fn">observe</span>(includeScreenshot: Boolean): ScreenObservation
    <span class="kw">suspend fun</span> <span class="fn">execute</span>(
        action: AgentAction,
        observation: ScreenObservation,
        preferAdjacentSplit: Boolean
    ): ActionResult
}

<span class="kw">interface</span> <span class="fn">AgentBrain</span> {
    <span class="kw">val</span> label: String
    <span class="kw">suspend fun</span> <span class="fn">run</span>(goal: String)
}`
    }
  };

  // Hero stage mode switching
  const segBtns = document.querySelectorAll(".seg-btn");
  const vdTitle = document.getElementById("vd-title");
  const vdMeta = document.getElementById("vd-meta");
  const viewport = document.getElementById("stealth-viewport");
  const telStep = document.getElementById("tel-step");
  const telCmd = document.getElementById("tel-cmd");
  const telLat = document.getElementById("tel-lat");

  function setMode(key) {
    const m = MODES[key];
    if (!m || !viewport) return;
    vdTitle.textContent = m.title;
    vdMeta.textContent = m.meta;
    telStep.textContent = m.step;
    telCmd.textContent = m.cmd;
    telLat.textContent = m.lat;
    viewport.innerHTML = m.html;
    segBtns.forEach((b) => {
      const on = b.dataset.mode === key;
      b.classList.toggle("active", on);
      b.setAttribute("aria-selected", String(on));
    });
  }

  segBtns.forEach((b) => b.addEventListener("click", () => setMode(b.dataset.mode)));
  setMode("som");

  // X-Ray layer toggle (Physical Display #0 vs Hidden VirtualDisplay #14)
  const deck = document.getElementById("hardware-deck");
  const xrayBtn = document.getElementById("xray-toggle");
  const xrayLabel = document.getElementById("xray-label");
  if (deck && xrayBtn && xrayLabel) {
    xrayBtn.addEventListener("click", () => {
      const next = deck.dataset.xray !== "true";
      deck.dataset.xray = String(next);
      xrayBtn.setAttribute("aria-pressed", String(next));
      xrayLabel.textContent = next ? "X-Ray: Hidden #14" : "Viewing: Physical #0";
    });
  }

  // IDE Code Inspector
  const fileBtns = document.querySelectorAll(".ide-file");
  const idePath = document.getElementById("ide-path");
  const ideLink = document.getElementById("ide-gh-link");
  const ideCode = document.getElementById("ide-code");
  const ideNote = document.getElementById("ide-note");

  function setFile(key) {
    const f = CODE_SNIPPETS[key];
    if (!f || !ideCode) return;
    idePath.textContent = f.path;
    ideLink.href = f.url;
    ideCode.innerHTML = f.code;
    ideNote.innerHTML = f.note;
    fileBtns.forEach((b) => {
      const on = b.dataset.file === key;
      b.classList.toggle("active", on);
      b.setAttribute("aria-selected", String(on));
    });
  }

  fileBtns.forEach((b) => b.addEventListener("click", () => setFile(b.dataset.file)));
  setFile("vd");

  // Copy Quick Start
  const copyBtn = document.getElementById("copy-btn");
  if (copyBtn) {
    copyBtn.addEventListener("click", async () => {
      const cmd = [
        "git clone https://github.com/Sin991114/tapuseai.git",
        "cd tapuseai",
        "./gradlew testDebugUnitTest assembleDebug",
        "adb install -r app/build/outputs/apk/debug/app-debug.apk"
      ].join("\n");
      try {
        await navigator.clipboard.writeText(cmd);
        copyBtn.textContent = "Copied";
        setTimeout(() => { copyBtn.textContent = "Copy"; }, 1800);
      } catch (_) {}
    });
  }

  // Live GitHub Star Count
  fetch("https://api.github.com/repos/Sin991114/tapuseai")
    .then((r) => (r.ok ? r.json() : null))
    .then((repo) => {
      if (!repo || typeof repo.stargazers_count !== "number") return;
      if (repo.stargazers_count > 0) {
        const count = String(repo.stargazers_count);
        const navStars = document.getElementById("nav-stars");
        const heroStars = document.getElementById("hero-stars");
        if (navStars) navStars.textContent = `★ ${count}`;
        if (heroStars) heroStars.textContent = `★ ${count}`;
      }
    })
    .catch(() => {});
})();
