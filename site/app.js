(() => {
  const MODES = {
    ocr: {
      title: "VIRTUAL DISPLAY #14 · OCR HYBRID",
      meta: "1600×900 -> 910×512 (2 tiles · -61% tok)",
      step: "0-TOK WAIT",
      cmd: 'wait_until(["再来一次","Exit"]) -> matched in 42s',
      lat: "~35ms OCR",
      html: `
        <div class="vision-box">
          <div class="vision-lines"></div>
          <div class="axis-x"><span>200</span><span>400</span><span>600</span><span>800</span></div>
          <div class="axis-y"><span>200</span><span>500</span><span>800</span></div>
          <div class="ocr-chip" style="top:18%;left:14%"><b>01</b> 挑战成功</div>
          <div class="ocr-chip" style="top:18%;right:12%"><b>02</b> 自动战斗 · 2x</div>
          <div class="ocr-chip" style="bottom:28%;left:14%"><b>03</b> 退出关卡</div>
          <div class="ocr-chip pulse" style="bottom:28%;right:12%"><b>04</b> 再来一次</div>
          <div class="vision-hud">OCR_HYBRID · 0 A11y -> 4 ML Kit targets · 0 LLM tokens during battle</div>
        </div>
      `
    },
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
    lock: {
      title: "VIRTUAL DISPLAY #14 · LOCK-SCREEN",
      meta: "Private DisplayGroup > 0 · PARTIAL_WAKE_LOCK",
      step: "LOCKED OK",
      cmd: "DisplayPowerKeeper.pulse(displayId=14) -> STATE_ON",
      lat: "12s pulse",
      html: `
        <div class="lock-card">
          <div class="lock-row">
            <div class="lock-label">
              <strong>Physical Display #0</strong>
              <span>Keyguard locked · DisplayGroup 0 · untouched</span>
            </div>
            <span class="lock-state">SCREEN OFF</span>
          </div>
          <div class="lock-row awake">
            <div class="lock-label">
              <strong>Hidden Display #14 (Private Group)</strong>
              <span>OWN_DISPLAY_GROUP | ALWAYS_UNLOCKED · luma=94</span>
            </div>
            <span class="lock-state">RENDERING</span>
          </div>
          <div class="lock-row awake">
            <div class="lock-label">
              <strong>Foreground Service + WakeLock</strong>
              <span>CPU + 5G active · 1-tap STOP in lock notification</span>
            </div>
            <span class="lock-state">ACTIVE</span>
          </div>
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
      note: "<strong>Why this matters:</strong> Omitting <code>FLAG_PUBLIC</code> while requesting <code>OWN_DISPLAY_GROUP</code> + <code>ALWAYS_UNLOCKED</code> lets Android's <code>LogicalDisplayMapper</code> assign Display #14 an independent power group, so <code>DisplayPowerKeeper</code> keeps it rendering even while Display #0 is locked and OFF.",
      code: `<span class="cm">// Satisfy Android 13–16 DisplayManager package-to-UID enforcement (uid=2000)</span>
<span class="kw">val</span> ctx = <span class="kw">if</span> (Process.myUid() == Process.SHELL_UID) {
    baseCtx.<span class="fn">createPackageContext</span>(<span class="str">"com.android.shell"</span>, Context.CONTEXT_IGNORE_SECURITY)
} <span class="kw">else</span> baseCtx

<span class="cm">// Private OWN_DISPLAY_GROUP (no FLAG_PUBLIC!) -> independent lock-screen power group</span>
<span class="kw">val</span> flags = FLAG_OWN_CONTENT_ONLY <span class="kw">or</span> FLAG_SUPPORTS_TOUCH <span class="kw">or</span>
    FLAG_DESTROY_CONTENT_ON_REMOVAL <span class="kw">or</span> FLAG_TRUSTED <span class="kw">or</span>
    FLAG_OWN_DISPLAY_GROUP <span class="kw">or</span> FLAG_ALWAYS_UNLOCKED

<span class="kw">val</span> created = dm.<span class="fn">createVirtualDisplay</span>(<span class="str">"TapUseAI-Stealth"</span>, w, h, dpi, reader.surface, flags)
<span class="fn">suppressImeOnDisplay</span>(created.display.displayId) <span class="cm">// IWindowManager.setDisplayImePolicy(id, HIDE)</span>
powerKeeper.<span class="fn">start</span>(created.display.displayId)    <span class="cm">// 12s targeted userActivity(displayId)</span>`
    },
    ocr: {
      path: "perception/OnDeviceOcrEngine.kt",
      url: "https://github.com/Sin991114/tapuseai/blob/main/app/src/main/java/com/tapuseai/perception/OnDeviceOcrEngine.kt",
      note: "<strong>Why this matters:</strong> 3D Unity games return 0 Accessibility nodes. Bundled ML Kit Chinese+Latin OCR runs locally in ~35ms (0 tokens), splits adjacent horizontal buttons like <code>退出关卡 | 再来一次</code>, and maps exact pixel boxes back to <code>1600×900</code>.",
      code: `<span class="kw">private val</span> recognizer: TextRecognizer <span class="kw">by</span> lazy {
    TextRecognition.<span class="fn">getClient</span>(ChineseTextRecognizerOptions.Builder().<span class="fn">build</span>())
}

<span class="kw">suspend fun</span> <span class="fn">recognizeElements</span>(
    bitmap: Bitmap, displayWidth: Int, displayHeight: Int, windowId: Int, pkg: String
): List&lt;UiElement&gt; {
    <span class="kw">val</span> result = <span class="fn">recognizeInternal</span>(bitmap) ?: <span class="kw">return</span> emptyList()
    <span class="kw">val</span> rawItems = <span class="fn">extractSplitRawItems</span>(result) <span class="cm">// splits wide horizontal button bars</span>
    <span class="kw">return</span> OcrElementBuilder.<span class="fn">buildElements</span>(
        rawItems, bitmap.width, bitmap.height, displayWidth, displayHeight, windowId, pkg
    )
}`
    },
    wait: {
      path: "stealth/VirtualDisplayDriver.kt",
      url: "https://github.com/Sin991114/tapuseai/blob/main/app/src/main/java/com/tapuseai/stealth/VirtualDisplayDriver.kt",
      note: "<strong>Why this matters:</strong> Instead of burning 8–10 high-res Vision API calls polling an Auto-Battle or loading screen, <code>wait_until</code> polls Display #14 locally at <strong>0 LLM tokens</strong> (up to 3 minutes) and wakes up within seconds the moment victory text appears.",
      code: `<span class="kw">private suspend fun</span> <span class="fn">executeLocalSmartWait</span>(action: AgentAction, onProgress: (String) -&gt; Unit): ActionResult {
    <span class="kw">val</span> timeoutMs = GameModeUtils.<span class="fn">clampSmartWaitMs</span>(action.ms) <span class="cm">// up to 180s</span>
    <span class="kw">val</span> targets = action.anyText.orEmpty()
    <span class="kw">while</span> (<span class="kw">true</span>) {
        currentCoroutineContext().<span class="fn">ensureActive</span>()
        <span class="kw">val</span> bmp = <span class="fn">captureLocalBitmap</span>(service)
        <span class="kw">val</span> matched = OcrElementBuilder.<span class="fn">matchesAnyTarget</span>(OnDeviceOcrEngine.<span class="fn">extractTexts</span>(bmp), targets)
        <span class="kw">if</span> (matched != <span class="kw">null</span>) <span class="kw">return</span> ActionResult(<span class="kw">true</span>, <span class="str">"Matched '$matched' (0 tokens)"</span>)
        <span class="kw">if</span> (watchChange &amp;&amp; FrameDiffUtils.<span class="fn">computeChangedCellRatio</span>(base, cur) &gt;= 0.22f)
            <span class="kw">return</span> ActionResult(<span class="kw">true</span>, <span class="str">"Screen changed (0 tokens)"</span>)
        <span class="fn">delay</span>(pollMs)
    }
}`
    },
    grok: {
      path: "llm/GrokProvider.kt",
      url: "https://github.com/Sin991114/tapuseai/blob/main/app/src/main/java/com/tapuseai/llm/GrokProvider.kt",
      note: "<strong>Why this matters:</strong> Direct <code>api.x.ai/v1/chat/completions</code> vision integration alongside Gemini, Claude, and OpenRouter. In Game Mode, TapUseAI automatically selects the lean <code>GAME_SYSTEM_PROMPT</code> and 2-tile <code>910×512</code> JPEGs (~61% lower image tokens).",
      code: `<span class="kw">internal fun</span> <span class="fn">buildRequestPayload</span>(req: LlmTurnRequest): JsonObject {
    <span class="kw">return</span> buildJsonObject {
        put(<span class="str">"model"</span>, model) <span class="cm">// grok-4-fast-non-reasoning, grok-4, grok-4.7</span>
        put(<span class="str">"temperature"</span>, 0.2)
        put(<span class="str">"messages"</span>, buildJsonArray {
            add(buildJsonObject {
                put(<span class="str">"role"</span>, <span class="str">"system"</span>)
                put(<span class="str">"content"</span>, AgentPrompts.<span class="fn">systemPromptFor</span>(req)) <span class="cm">// lean prompt in Game Mode</span>
            })
            <span class="cm">// 910x512 JPEG fits strictly inside 2x1 vision tiles (~425 tokens vs 1,105)</span>
            add(<span class="fn">multimodalUserTurn</span>(req.observation.somImageBase64, userPrompt))
        })
    }
}`
    },
    runtime: {
      path: "brain/AgentRuntime.kt",
      url: "https://github.com/Sin991114/tapuseai/blob/main/app/src/main/java/com/tapuseai/brain/AgentRuntime.kt",
      note: "<strong>Why this matters:</strong> Destroying the VirtualDisplay on every turn completion kills resident apps. Parking Display #14 for 5 minutes lets users redirect or continue half-finished tasks on the exact same live frame.",
      code: `<span class="kw">val</span> canReuseParkedDriver = isContinuing &amp;&amp;
    wantsStealth &amp;&amp;
    activeStealthDriver != <span class="kw">null</span> &amp;&amp;
    activeStealthSessionId == runId &amp;&amp;
    activeStealthDriver!!.<span class="fn">isDisplayAlive</span>()

<span class="kw">val</span> continuation = existingRun?.let { prev -&gt;
    SessionContinuation(
        originalGoal = prev.goal,
        previousTurns = prev.<span class="fn">effectiveTurns</span>(),
        initialScratchpad = prev.scratchpad,
        startingStepOffset = prev.steps.size,
        turnIndex = nextTurnIndex,
        liveScreenReused = canReuseParkedDriver
    )
}`
    }
  };

  const TERMINAL_MODES = {
    source: {
      copy: [
        "git clone https://github.com/Sin991114/tapuseai.git",
        "cd tapuseai",
        "./gradlew testDebugUnitTest assembleDebug",
        "adb install -r app/build/outputs/apk/debug/app-debug.apk"
      ].join("\n"),
      html: `<span class="t-prompt">$</span> git clone https://github.com/Sin991114/tapuseai.git
<span class="t-prompt">$</span> cd tapuseai
<span class="t-prompt">$</span> ./gradlew testDebugUnitTest assembleDebug
<span class="t-dim"># BUILD SUCCESSFUL · 27 unit tests passed across 7 suites</span>
<span class="t-prompt">$</span> adb install -r app/build/outputs/apk/debug/app-debug.apk
<span class="t-ok">Success (v0.8.0 · bundled ML Kit offline OCR included)</span>`
    },
    apk: {
      copy: "https://github.com/Sin991114/tapuseai/releases/download/v0.8.0/TapUseAI-v0.8.0.apk",
      html: `<span class="t-dim"># 1. Download &amp; install directly on your Android 11–16 phone</span>
<span class="t-ok">https://github.com/Sin991114/tapuseai/releases/latest</span>

<span class="t-dim"># 2. Android 13–16 sideload note (if Accessibility is grayed out):</span>
<span class="t-prompt">›</span> Settings → Apps → TapUseAI → ⋮ (top-right) → <span class="t-ok">Allow restricted settings</span>

<span class="t-dim"># 3. Enable Shizuku (Wireless Debugging, 1-time setup until reboot)</span>
<span class="t-prompt">›</span> Open TapUseAI → Settings → Authorize Shizuku → <span class="t-ok">Stealth Display Ready</span>`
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
  setMode("ocr");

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

  // Quick Start Terminal Tabs + Copy
  const termTabs = document.querySelectorAll(".term-tab");
  const termCode = document.getElementById("terminal-code");
  const copyBtn = document.getElementById("copy-btn");
  let activeTermKey = "source";

  function setTermMode(key) {
    const t = TERMINAL_MODES[key];
    if (!t || !termCode) return;
    activeTermKey = key;
    termCode.innerHTML = t.html;
    termTabs.forEach((b) => {
      const on = b.dataset.term === key;
      b.classList.toggle("active", on);
      b.setAttribute("aria-selected", String(on));
    });
  }

  termTabs.forEach((b) => b.addEventListener("click", () => setTermMode(b.dataset.term)));
  setTermMode("source");

  if (copyBtn) {
    copyBtn.addEventListener("click", async () => {
      const text = TERMINAL_MODES[activeTermKey]?.copy || "";
      try {
        await navigator.clipboard.writeText(text);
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
