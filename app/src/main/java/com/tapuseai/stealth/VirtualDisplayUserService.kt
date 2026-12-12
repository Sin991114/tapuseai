package com.tapuseai.stealth

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import androidx.annotation.Keep
import com.tapuseai.security.DisplayWindowSecurityParser
import com.tapuseai.security.SensitiveAppPolicy
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import kotlin.math.min
import kotlin.system.exitProcess

/**
 * Shizuku UserService running with shell (uid=2000) privileges.
 * Creates an isolated hidden VirtualDisplay so TapUseAI can operate apps
 * in the background without ever hijacking the user's physical display.
 */
@Keep
class VirtualDisplayUserService : IVirtualDisplayService.Stub {

    private val appContext: Context?

    @Keep
    constructor(context: Context) : super() {
        this.appContext = context
    }

    @Keep
    constructor() : super() {
        this.appContext = null
    }

    private val lock = Any()
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var readerThread: HandlerThread? = null
    private var readerHandler: Handler? = null
    private var displayWidth: Int = 1080
    private var displayHeight: Int = 2160
    private var activeFlags: Int = 0
    private var displayGroupId: Int = -1
    private var imePolicyStatus: String = "unset"
    private var wakeStatus: String = "idle"

    @Volatile
    private var keepAwakeEnabled: Boolean = true

    @Volatile
    private var latestFrame: Bitmap? = null

    @Volatile
    private var lastFrameDecodeAtMs: Long = 0L

    @Volatile
    private var cachedSecuritySnapshot: DisplayWindowSecurityParser.DisplaySecuritySnapshot? = null

    @Volatile
    private var lastSecurityCheckAtMs: Long = 0L

    private val inputManagerReflection by lazy { InputInjector() }
    private val powerKeeper by lazy { DisplayPowerKeeper() }

    private val keepAwakeHeartbeat = object : Runnable {
        override fun run() {
            if (!keepAwakeEnabled) return
            val hasActive = synchronized(lock) { virtualDisplay != null }
            if (!hasActive) return
            keepDisplayAwake()
            synchronized(lock) {
                readerHandler?.postDelayed(this, KEEP_AWAKE_HEARTBEAT_MS)
            }
        }
    }

    override fun destroy() {
        releaseDisplay()
        exitProcess(0)
    }

    override fun ensureDisplay(width: Int, height: Int, densityDpi: Int): Int {
        synchronized(lock) {
            virtualDisplay?.let { existing ->
                val id = existing.display?.displayId ?: -1
                if (id > 0 && width == displayWidth && height == displayHeight) {
                    return id
                }
                releaseDisplayLocked()
            }

            val baseCtx = appContext ?: resolveSystemContext()
                ?: throw IllegalStateException("Unable to obtain Context in UserService")
            // CRITICAL on Android 13-16: Shizuku UserService runs as uid=2000 (com.android.shell),
            // so DisplayManager requires the Context's packageName to match the caller UID ("com.android.shell").
            val ctx = if (Process.myUid() == Process.SHELL_UID) {
                runCatching {
                    baseCtx.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY)
                }.getOrElse {
                    Log.w(TAG, "createPackageContext(com.android.shell) failed: ${it.message}")
                    baseCtx
                }
            } else {
                baseCtx
            }
            val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager

            val thread = HandlerThread("TapUse-VirtualDisplay").apply { start() }
            val handler = Handler(thread.looper)
            val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            reader.setOnImageAvailableListener({ r ->
                try {
                    val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                    try {
                        // Throttle bitmap decoding to ~3 fps so 60fps 3D Unity games never cause GC churn,
                        // while still draining ImageReader immediately so SurfaceFlinger never stalls.
                        val nowMs = SystemClock.uptimeMillis()
                        if (latestFrame != null && nowMs - lastFrameDecodeAtMs < FRAME_DECODE_INTERVAL_MS) {
                            return@setOnImageAvailableListener
                        }
                        val plane = img.planes[0]
                        val buffer = plane.buffer
                        val pixelStride = plane.pixelStride
                        val rowStride = plane.rowStride
                        val rowPadding = rowStride - pixelStride * width
                        val paddedBmp = Bitmap.createBitmap(
                            width + rowPadding / pixelStride,
                            height,
                            Bitmap.Config.ARGB_8888
                        )
                        paddedBmp.copyPixelsFromBuffer(buffer)
                        val cropped = if (rowPadding == 0) {
                            paddedBmp
                        } else {
                            Bitmap.createBitmap(paddedBmp, 0, 0, width, height).also {
                                paddedBmp.recycle()
                            }
                        }
                        synchronized(lock) {
                            if (imageReader === r) {
                                val prev = latestFrame
                                latestFrame = cropped
                                lastFrameDecodeAtMs = nowMs
                                prev?.recycle()
                            } else {
                                cropped.recycle()
                            }
                        }
                    } finally {
                        img.close()
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Frame capture warning: ${t.message}")
                }
            }, handler)

            // Try private + OWN_DISPLAY_GROUP first so Android assigns an independent DisplayGroup
            // (its own PowerGroup that stays state=ON even if the physical phone screen turns off/locks!),
            // while FLAG_TRUSTED + shell uid=2000 still allows launching any app onto it cleanly.
            // Fall back to PUBLIC combinations if an OEM restricts private displays.
            val flagCandidates = listOf(
                FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH or
                    FLAG_DESTROY_CONTENT_ON_REMOVAL or FLAG_TRUSTED or FLAG_OWN_DISPLAY_GROUP or
                    FLAG_ALWAYS_UNLOCKED or FLAG_TOUCH_FEEDBACK_DISABLED,
                FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH or
                    FLAG_DESTROY_CONTENT_ON_REMOVAL or FLAG_TRUSTED or FLAG_OWN_DISPLAY_GROUP or
                    FLAG_ALWAYS_UNLOCKED or FLAG_TOUCH_FEEDBACK_DISABLED,
                FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH or
                    FLAG_DESTROY_CONTENT_ON_REMOVAL or FLAG_TRUSTED or FLAG_ALWAYS_UNLOCKED,
                FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH or
                    FLAG_DESTROY_CONTENT_ON_REMOVAL or FLAG_TRUSTED,
                FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH or FLAG_TRUSTED,
                FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY or FLAG_SUPPORTS_TOUCH,
                FLAG_PUBLIC or FLAG_OWN_CONTENT_ONLY
            )

            var created: VirtualDisplay? = null
            var chosenFlags = 0
            var lastError: Throwable? = null

            for (flags in flagCandidates) {
                try {
                    created = dm.createVirtualDisplay(
                        "TapUseAI-Stealth",
                        width,
                        height,
                        densityDpi,
                        reader.surface,
                        flags
                    )
                    if (created != null) {
                        chosenFlags = flags
                        break
                    }
                } catch (t: Throwable) {
                    lastError = t
                    Log.w(TAG, "createVirtualDisplay flags=$flags rejected: ${t.message}")
                }
            }

            if (created == null) {
                reader.close()
                thread.quitSafely()
                throw IllegalStateException("Failed to create VirtualDisplay: ${lastError?.message}")
            }

            virtualDisplay = created
            imageReader = reader
            readerThread = thread
            readerHandler = handler
            displayWidth = width
            displayHeight = height
            activeFlags = chosenFlags

            val disp = created.display
            val id = disp.displayId
            imePolicyStatus = suppressImeOnDisplay(id)
            // Let LogicalDisplayMapper / DisplayPowerController settle before reading groupId & waking
            runCatching { Thread.sleep(120) }
            displayGroupId = readDisplayGroupId(disp)

            // If this display is isolated into its own DisplayGroup (> 0), wake & keep ONLY
            // this virtual display alive so background tasks survive physical screen lock!
            if (keepAwakeEnabled) {
                wakeStatus = powerKeeper.keepAwake(
                    displayId = id,
                    displayGroupId = displayGroupId,
                    currentState = disp.state,
                    inputInjector = inputManagerReflection
                )
                handler.postDelayed(keepAwakeHeartbeat, KEEP_AWAKE_HEARTBEAT_MS)
            } else {
                wakeStatus = "disabled"
            }

            val finalState = disp.state
            Log.i(
                TAG,
                "Created hidden VirtualDisplay id=$id groupId=$displayGroupId (${width}x${height} @${densityDpi}dpi, state=${stateName(finalState)}, flags=$chosenFlags, $imePolicyStatus, wake=$wakeStatus)"
            )
            return id
        }
    }

    override fun getDisplayId(): Int {
        synchronized(lock) {
            return virtualDisplay?.display?.displayId ?: -1
        }
    }

    override fun releaseDisplay() {
        synchronized(lock) {
            releaseDisplayLocked()
        }
    }

    override fun getDisplayGroupId(): Int {
        synchronized(lock) {
            return displayGroupId
        }
    }

    override fun setKeepAwake(enabled: Boolean) {
        keepAwakeEnabled = enabled
        synchronized(lock) {
            val h = readerHandler
            h?.removeCallbacks(keepAwakeHeartbeat)
            if (enabled && virtualDisplay != null && h != null) {
                h.post(keepAwakeHeartbeat)
            } else if (!enabled) {
                wakeStatus = "disabled"
            }
        }
    }

    override fun keepDisplayAwake(): Boolean {
        val (id, groupId, state) = synchronized(lock) {
            val disp = virtualDisplay?.display ?: return false
            val curId = disp.displayId
            if (displayGroupId < 0) {
                displayGroupId = readDisplayGroupId(disp)
            }
            Triple(curId, displayGroupId, disp.state)
        }
        if (!keepAwakeEnabled || id <= 0) return false
        val status = powerKeeper.keepAwake(
            displayId = id,
            displayGroupId = groupId,
            currentState = state,
            inputInjector = inputManagerReflection
        )
        wakeStatus = status
        return groupId > 0 && !status.startsWith("err")
    }

    private fun releaseDisplayLocked() {
        try { readerHandler?.removeCallbacks(keepAwakeHeartbeat) } catch (_: Throwable) {}
        readerHandler = null
        try { imageReader?.setOnImageAvailableListener(null, null) } catch (_: Throwable) {}
        try { virtualDisplay?.release() } catch (_: Throwable) {}
        virtualDisplay = null
        try { imageReader?.close() } catch (_: Throwable) {}
        imageReader = null
        try { readerThread?.quitSafely() } catch (_: Throwable) {}
        readerThread = null
        latestFrame?.recycle()
        latestFrame = null
        lastFrameDecodeAtMs = 0L
        cachedSecuritySnapshot = null
        lastSecurityCheckAtMs = 0L
        displayGroupId = -1
        wakeStatus = "idle"
    }

    override fun inspectDisplaySecurity(): String {
        val snapshot = queryDisplaySecurity(forceRefresh = true)
        return snapshot.encode()
    }

    private fun queryDisplaySecurity(forceRefresh: Boolean): DisplayWindowSecurityParser.DisplaySecuritySnapshot {
        val id = getDisplayId()
        if (id <= 0) {
            return DisplayWindowSecurityParser.DisplaySecuritySnapshot(displayId = id)
        }
        val now = SystemClock.uptimeMillis()
        val cached = cachedSecuritySnapshot
        if (!forceRefresh && cached != null && cached.displayId == id && (now - lastSecurityCheckAtMs) < SECURITY_CACHE_TTL_MS) {
            return cached
        }
        val dump = execCommand(arrayOf("dumpsys", "window", "windows"))
        val snapshot = if (dump.startsWith("ERROR")) {
            Log.w(TAG, "dumpsys window windows unavailable: ${dump.take(120)}")
            DisplayWindowSecurityParser.DisplaySecuritySnapshot(displayId = id)
        } else {
            DisplayWindowSecurityParser.parseDumpsysWindows(dump, id)
        }
        cachedSecuritySnapshot = snapshot
        lastSecurityCheckAtMs = now
        return snapshot
    }

    override fun captureJpeg(maxLongEdge: Int, quality: Int): ByteArray? {
        // Code-layer hard security gate: NEVER capture or return pixels if FLAG_SECURE
        // or a sensitive banking/government/vault package is visible on this virtual display.
        val security = queryDisplaySecurity(forceRefresh = false)
        if (security.isBlocked) {
            Log.w(TAG, "captureJpeg blocked by security gate: ${security.blockedReason()}")
            return null
        }

        val frameCopy: Bitmap = synchronized(lock) {
            val src = latestFrame ?: return null
            if (src.isRecycled) return null
            src.copy(Bitmap.Config.ARGB_8888, false)
        }

        return try {
            val w = frameCopy.width.coerceAtLeast(1)
            val h = frameCopy.height.coerceAtLeast(1)
            val scale = min(1f, maxLongEdge.toFloat() / maxOf(w, h).toFloat())
            val outW = (w * scale).toInt().coerceAtLeast(1)
            val outH = (h * scale).toInt().coerceAtLeast(1)
            val scaled = if (scale < 0.99f) {
                Bitmap.createScaledBitmap(frameCopy, outW, outH, true).also { frameCopy.recycle() }
            } else {
                frameCopy
            }
            val baos = ByteArrayOutputStream()
            scaled.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(40, 95), baos)
            scaled.recycle()
            baos.toByteArray()
        } catch (t: Throwable) {
            Log.w(TAG, "captureJpeg error: ${t.message}")
            null
        }
    }

    override fun launchComponent(componentName: String): String {
        val id = getDisplayId()
        if (id <= 0) return "ERROR: VirtualDisplay not active"
        val safeComp = componentName.trim()
        if (safeComp.isEmpty()) return "ERROR: Empty component"
        if (SensitiveAppPolicy.isSensitiveComponent(safeComp)) {
            Log.w(TAG, "launchComponent blocked sensitive package: $safeComp")
            return "ERROR: ${SensitiveAppPolicy.blockedReasonForQuery(safeComp)}"
        }
        cachedSecuritySnapshot = null
        if (keepAwakeEnabled) keepDisplayAwake()

        // Launch strictly inside our hidden virtual display (never touches physical main screen)
        val cmd = if (safeComp.contains('/')) {
            arrayOf(
                "am", "start",
                "--display", id.toString(),
                "--windowingMode", "1",
                "-a", "android.intent.action.MAIN",
                "-c", "android.intent.category.LAUNCHER",
                "-n", safeComp
            )
        } else {
            arrayOf("am", "start", "--display", id.toString(), safeComp)
        }
        return execCommand(cmd)
    }

    override fun tap(x: Float, y: Float): Boolean {
        val id = getDisplayId()
        if (id <= 0) return false
        cachedSecuritySnapshot = null
        if (keepAwakeEnabled) keepDisplayAwake()
        if (inputManagerReflection.tap(id, x, y)) return true
        val out = execCommand(arrayOf("input", "-d", id.toString(), "tap", x.toInt().toString(), y.toInt().toString()))
        return !out.startsWith("ERROR")
    }

    override fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int): Boolean {
        val id = getDisplayId()
        if (id <= 0) return false
        cachedSecuritySnapshot = null
        if (keepAwakeEnabled) keepDisplayAwake()
        if (inputManagerReflection.swipe(id, x1, y1, x2, y2, durationMs)) return true
        val out = execCommand(
            arrayOf(
                "input", "-d", id.toString(), "swipe",
                x1.toInt().toString(), y1.toInt().toString(),
                x2.toInt().toString(), y2.toInt().toString(),
                durationMs.coerceIn(100, 2000).toString()
            )
        )
        return !out.startsWith("ERROR")
    }

    override fun sendKeyEvent(keyCode: Int): Boolean {
        val id = getDisplayId()
        if (id <= 0) return false
        cachedSecuritySnapshot = null
        if (keepAwakeEnabled) keepDisplayAwake()
        if (inputManagerReflection.keyEvent(id, keyCode)) return true
        val out = execCommand(arrayOf("input", "-d", id.toString(), "keyevent", keyCode.toString()))
        return !out.startsWith("ERROR")
    }

    override fun getDiagnostics(): String {
        val disp = synchronized(lock) { virtualDisplay?.display }
        val id = disp?.displayId ?: -1
        val state = disp?.state ?: -1
        val group = if (disp != null) readDisplayGroupId(disp).also { displayGroupId = it } else displayGroupId
        val hasFrame = latestFrame != null
        return "uid=${Process.myUid()} sdk=${Build.VERSION.SDK_INT} displayId=$id groupId=$group state=${stateName(state)} size=${displayWidth}x${displayHeight} flags=$activeFlags $imePolicyStatus wake=$wakeStatus hasFrame=$hasFrame"
    }

    private fun readDisplayGroupId(display: Display): Int {
        return try {
            val infoClass = Class.forName("android.view.DisplayInfo")
            val info = infoClass.getDeclaredConstructor().newInstance()
            val getInfo = Display::class.java.getMethod("getDisplayInfo", infoClass)
            getInfo.invoke(display, info)
            val field = infoClass.getField("displayGroupId")
            field.getInt(info)
        } catch (t: Throwable) {
            Log.w(TAG, "readDisplayGroupId failed: ${t.message}")
            -1
        }
    }

    private fun stateName(state: Int): String = when (state) {
        Display.STATE_ON -> "ON"
        Display.STATE_OFF -> "OFF"
        Display.STATE_DOZE -> "DOZE"
        Display.STATE_DOZE_SUSPEND -> "DOZE_SUSPEND"
        Display.STATE_ON_SUSPEND -> "ON_SUSPEND"
        Display.STATE_VR -> "VR"
        else -> "UNKNOWN($state)"
    }

    /**
     * Prevents Android's InputMethodManagerService from routing the hidden display's soft keyboard
     * onto the user's physical Display #0 (default fallback behavior on secondary displays).
     */
    private fun suppressImeOnDisplay(displayId: Int): String {
        return try {
            val smClass = Class.forName("android.os.ServiceManager")
            val binder = smClass.getMethod("getService", String::class.java).invoke(null, "window") as IBinder
            val stubClass = Class.forName("android.view.IWindowManager\$Stub")
            val wm = stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
            wm.javaClass.getMethod(
                "setDisplayImePolicy",
                Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType
            ).invoke(wm, displayId, DISPLAY_IME_POLICY_HIDE)
            val readback = runCatching {
                wm.javaClass.getMethod("getDisplayImePolicy", Int::class.javaPrimitiveType)
                    .invoke(wm, displayId)
            }.getOrNull()
            Log.i(TAG, "Set display #$displayId IME policy -> HIDE (readback=$readback)")
            "imePolicy=$readback"
        } catch (t: Throwable) {
            Log.w(TAG, "setDisplayImePolicy failed: ${t.message}")
            "imePolicy=err(${t.message})"
        }
    }

    private fun execCommand(args: Array<String>): String {
        return try {
            val proc = ProcessBuilder(*args).redirectErrorStream(true).start()
            val output = InputStreamReader(proc.inputStream).use { it.readText() }.trim()
            val code = proc.waitFor()
            if (code == 0) output.ifEmpty { "OK" } else "ERROR($code): $output"
        } catch (t: Throwable) {
            "ERROR: ${t.message}"
        }
    }

    private fun resolveSystemContext(): Context? {
        return try {
            val atClass = Class.forName("android.app.ActivityThread")
            val currentAt = atClass.getMethod("currentActivityThread").invoke(null)
                ?: atClass.getMethod("systemMain").invoke(null)
            atClass.getMethod("getSystemContext").invoke(currentAt) as? Context
        } catch (t: Throwable) {
            Log.e(TAG, "resolveSystemContext failed: ${t.message}")
            null
        }
    }

    /**
     * Direct IInputManager reflection injector targeting a specific displayId (sub-10ms latency).
     */
    private class InputInjector {
        private val iInputManager: Any?
        private val injectMethod: java.lang.reflect.Method?
        private val setDisplayIdMethod: java.lang.reflect.Method?

        init {
            var mgr: Any? = null
            var inj: java.lang.reflect.Method? = null
            var setDisp: java.lang.reflect.Method? = null
            try {
                val smClass = Class.forName("android.os.ServiceManager")
                val binder = smClass.getMethod("getService", String::class.java).invoke(null, "input") as IBinder
                val stubClass = Class.forName("android.hardware.input.IInputManager\$Stub")
                mgr = stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                inj = mgr?.javaClass?.getMethod(
                    "injectInputEvent",
                    InputEvent::class.java,
                    Int::class.javaPrimitiveType
                )
                setDisp = InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
            } catch (t: Throwable) {
                Log.w(TAG, "Direct IInputManager unavailable, will fall back to input -d: ${t.message}")
            }
            iInputManager = mgr
            injectMethod = inj
            setDisplayIdMethod = setDisp
        }

        fun tap(displayId: Int, x: Float, y: Float): Boolean {
            if (iInputManager == null || injectMethod == null || setDisplayIdMethod == null) return false
            return try {
                val now = SystemClock.uptimeMillis()
                injectMotion(displayId, now, now, MotionEvent.ACTION_DOWN, x, y)
                Thread.sleep(55)
                injectMotion(displayId, now, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "Direct tap failed: ${t.message}")
                false
            }
        }

        fun swipe(displayId: Int, x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Int): Boolean {
            if (iInputManager == null || injectMethod == null || setDisplayIdMethod == null) return false
            return try {
                val steps = (durationMs / 16).coerceIn(8, 35)
                val stepDelay = (durationMs / steps).coerceAtLeast(8).toLong()
                val downTime = SystemClock.uptimeMillis()
                injectMotion(displayId, downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1)
                for (i in 1..steps) {
                    Thread.sleep(stepDelay)
                    val frac = i.toFloat() / steps.toFloat()
                    val cx = x1 + (x2 - x1) * frac
                    val cy = y1 + (y2 - y1) * frac
                    injectMotion(displayId, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, cx, cy)
                }
                injectMotion(displayId, downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x2, y2)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "Direct swipe failed: ${t.message}")
                false
            }
        }

        fun keyEvent(displayId: Int, keyCode: Int): Boolean {
            if (iInputManager == null || injectMethod == null || setDisplayIdMethod == null) return false
            return try {
                val now = SystemClock.uptimeMillis()
                val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD)
                val up = KeyEvent(now, now + 35, KeyEvent.ACTION_UP, keyCode, 0, 0, -1, 0, 0, InputDevice.SOURCE_KEYBOARD)
                setDisplayIdMethod.invoke(down, displayId)
                setDisplayIdMethod.invoke(up, displayId)
                injectMethod.invoke(iInputManager, down, 2)
                injectMethod.invoke(iInputManager, up, 2)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "Direct keyEvent failed: ${t.message}")
                false
            }
        }

        private fun injectMotion(displayId: Int, downTime: Long, eventTime: Long, action: Int, x: Float, y: Float) {
            val ev = MotionEvent.obtain(downTime, eventTime, action, x, y, 0)
            try {
                ev.source = InputDevice.SOURCE_TOUCHSCREEN
                setDisplayIdMethod!!.invoke(ev, displayId)
                injectMethod!!.invoke(iInputManager, ev, 2) // INJECT_INPUT_EVENT_MODE_WAIT_FOR_FINISH
            } finally {
                ev.recycle()
            }
        }
    }

    /**
     * Keeps ONLY the hidden VirtualDisplay's independent DisplayGroup awake and interactive
     * while the user's physical Display #0 stays 100% dark and locked.
     * NEVER invokes global wakeUp() on DisplayGroup 0.
     */
    private class DisplayPowerKeeper {
        private val iPowerManager: Any?
        private val userActivityWithDisplay: java.lang.reflect.Method?
        private val wakeUpWithDisplayId: java.lang.reflect.Method?

        init {
            var mgr: Any? = null
            var uaMethod: java.lang.reflect.Method? = null
            var wakeDispMethod: java.lang.reflect.Method? = null
            try {
                val smClass = Class.forName("android.os.ServiceManager")
                val binder = smClass.getMethod("getService", String::class.java).invoke(null, "power") as IBinder
                val stubClass = Class.forName("android.os.IPowerManager\$Stub")
                mgr = stubClass.getMethod("asInterface", IBinder::class.java).invoke(null, binder)
                val methods = mgr?.javaClass?.methods.orEmpty()
                // AOSP 13-16: void userActivity(int displayId, long time, int event, int flags)
                uaMethod = methods.firstOrNull { m ->
                    m.name == "userActivity" &&
                        m.parameterTypes.size == 4 &&
                        m.parameterTypes[0] == Int::class.javaPrimitiveType &&
                        m.parameterTypes[1] == Long::class.javaPrimitiveType &&
                        m.parameterTypes[2] == Int::class.javaPrimitiveType &&
                        m.parameterTypes[3] == Int::class.javaPrimitiveType
                }
                // Optional OEM/AOSP targeted display wakeup (strictly 5-arg ending with int displayId)
                wakeDispMethod = methods.firstOrNull { m ->
                    (m.name == "wakeUpWithDisplayId" || m.name == "wakeUp") &&
                        m.parameterTypes.size == 5 &&
                        m.parameterTypes[0] == Long::class.javaPrimitiveType &&
                        m.parameterTypes[1] == Int::class.javaPrimitiveType &&
                        m.parameterTypes[2] == String::class.java &&
                        m.parameterTypes[3] == String::class.java &&
                        m.parameterTypes[4] == Int::class.javaPrimitiveType
                }
                Log.i(
                    TAG,
                    "DisplayPowerKeeper ready: userActivity=${uaMethod != null}, wakeUpWithDisplayId=${wakeDispMethod?.name}"
                )
            } catch (t: Throwable) {
                Log.w(TAG, "DisplayPowerKeeper init warning: ${t.message}")
            }
            iPowerManager = mgr
            userActivityWithDisplay = uaMethod
            wakeUpWithDisplayId = wakeDispMethod
        }

        fun keepAwake(
            displayId: Int,
            displayGroupId: Int,
            currentState: Int,
            inputInjector: InputInjector
        ): String {
            // Strict safety guard: never wake or send WAKEUP if display shares Group 0 with physical screen!
            if (displayId <= 0) return "noDisplay"
            if (displayGroupId == 0) return "sharedGroup0"

            val now = SystemClock.uptimeMillis()
            val actions = mutableListOf<String>()

            val mgr = iPowerManager
            val wakeMethod = wakeUpWithDisplayId
            val uaMethod = userActivityWithDisplay

            if (currentState != Display.STATE_ON && displayGroupId > 0) {
                var wokeByPower = false
                if (mgr != null && wakeMethod != null) {
                    runCatching {
                        wakeMethod.invoke(
                            mgr,
                            now,
                            WAKE_REASON_APPLICATION,
                            "TapUseAI:VirtualDisplay",
                            "com.android.shell",
                            displayId
                        )
                        wokeByPower = true
                        actions.add("wakeDisp")
                    }.onFailure {
                        Log.w(TAG, "wakeUpWithDisplayId($displayId) failed: ${it.message}")
                    }
                }
                if (!wokeByPower) {
                    if (inputInjector.keyEvent(displayId, KeyEvent.KEYCODE_WAKEUP)) {
                        actions.add("keyWake")
                    }
                }
            }

            if (mgr != null && uaMethod != null) {
                runCatching {
                    uaMethod.invoke(
                        mgr,
                        displayId,
                        SystemClock.uptimeMillis(),
                        USER_ACTIVITY_EVENT_TOUCH,
                        0
                    )
                    actions.add("ua")
                }.onFailure {
                    Log.w(TAG, "userActivity($displayId) failed: ${it.message}")
                    actions.add("err(ua)")
                }
            }

            return if (actions.isEmpty()) "noop(g=$displayGroupId)" else actions.joinToString("+")
        }

        companion object {
            private const val WAKE_REASON_APPLICATION = 2
            private const val USER_ACTIVITY_EVENT_TOUCH = 2
        }
    }

    companion object {
        private const val TAG = "TapUseAI-Stealth"
        private const val FLAG_PUBLIC = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC
        private const val FLAG_OWN_CONTENT_ONLY = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        private const val FLAG_SUPPORTS_TOUCH = 1 shl 6
        private const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
        private const val FLAG_TRUSTED = 1 shl 10
        private const val FLAG_OWN_DISPLAY_GROUP = 1 shl 11
        private const val FLAG_ALWAYS_UNLOCKED = 1 shl 12
        private const val FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
        private const val DISPLAY_IME_POLICY_HIDE = 2
        private const val FRAME_DECODE_INTERVAL_MS = 320L
        private const val KEEP_AWAKE_HEARTBEAT_MS = 12_000L
        private const val SECURITY_CACHE_TTL_MS = 150L
    }
}
