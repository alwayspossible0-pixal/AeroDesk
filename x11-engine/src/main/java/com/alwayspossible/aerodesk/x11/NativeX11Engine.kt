// SPDX-License-Identifier: GPL-3.0-or-later OR LicenseRef-AlwaysPossible-Commercial

package com.alwayspossible.aerodesk.x11

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.system.Os
import android.view.Choreographer
import android.view.KeyEvent
import android.view.Surface
import com.termux.x11.CmdEntryPoint
import com.termux.x11.LorieView
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileWriter
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

data class NativeX11Status(
    val libraryLoaded: Boolean = false,
    val serverRunning: Boolean = false,
    val socketBound: Boolean = false,
    val clientConnected: Boolean = false,
    val socketPath: String = "",
    val surfaceWidth: Int = 0,
    val surfaceHeight: Int = 0,
    val xorgWidth: Int = 0,
    val xorgHeight: Int = 0,
    val lastError: String? = null
)

/**
 * AeroDesk Option A Native Rootless X11 engine controller backed by real ARM64 libXlorie.so.
 * Hosts the X11 server on Unix domain socket X0 (DISPLAY=:0) with zero VNC/TCP overhead.
 *
 * Critical runtime invariants required by upstream libXlorie.so:
 * 1. CmdEntryPoint.start() MUST run on a thread with an active Android Looper (AChoreographer_getInstance).
 * 2. TMPDIR must point to a writable directory so $TMPDIR/.X11-unix/X0 can bind.
 * 3. XKB_CONFIG_ROOT must point to a valid xkb directory (e.g. <pack-rootfs>/usr/share/X11/xkb).
 * 4. LorieView must expose field `public MainActivity activity`.
 */
class NativeX11Engine(
    context: Context,
    private val onLog: (level: String, message: String) -> Unit = { _, _ -> }
) {
    private val appContext = context.applicationContext
    private val canonicalFilesDir: File = runCatching { appContext.filesDir.canonicalFile }.getOrDefault(appContext.filesDir)

    // TMPDIR passed to libXlorie so it creates <x11TmpDir>/.X11-unix/X0
    val x11TmpDir: File = File(canonicalFilesDir, "x11-socket")
    val x11UnixDir: File = File(x11TmpDir, ".X11-unix")
    val x11SocketFile: File = File(x11UnixDir, "X0")
    val nativeLogFile: File = File(File(canonicalFilesDir, "logs"), "xlorie-native.log")

    private val _status = MutableStateFlow(NativeX11Status(socketPath = x11SocketFile.absolutePath))
    val status: StateFlow<NativeX11Status> = _status.asStateFlow()

    val isServerRunning: Boolean
        get() = globalServerStarted.get() && x11SocketFile.exists()

    @Volatile
    private var surfaceReadyFlag = false
    @Volatile
    private var surfaceReadyLatch = CountDownLatch(1)
    private var activeSurface: Surface? = null
    @Volatile
    private var preferredXkbRoot: String? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val pumpActive = AtomicBoolean(false)
    @Volatile
    private var lastPumpNs = 0L
    @Volatile
    private var activeFrameIntervalNs = 33_000_000L // 30 Hz idle, 16ms when Win32 windows active

    private val vsyncCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!pumpActive.get() || !globalServerStarted.get() || activeSurface?.isValid != true) {
                pumpActive.set(false)
                return
            }
            if (frameTimeNanos - lastPumpNs >= activeFrameIntervalNs) {
                lastPumpNs = frameTimeNanos
                runCatching { globalCmdEntryPoint?.requestRedraw() }
            }
            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    fun setHighRefreshPump(highRefresh: Boolean) {
        activeFrameIntervalNs = if (highRefresh) 16_000_000L else 33_000_000L
    }

    private fun startVsyncPump() {
        if (!pumpActive.compareAndSet(false, true)) return
        mainHandler.post {
            if (!pumpActive.get()) return@post
            lastPumpNs = 0L
            runCatching { Choreographer.getInstance().postFrameCallback(vsyncCallback) }
        }
    }

    private fun stopVsyncPump() {
        pumpActive.set(false)
        mainHandler.post {
            runCatching { Choreographer.getInstance().removeFrameCallback(vsyncCallback) }
        }
    }

    init {
        // Truncate native log once per fresh app process creation before first Xlorie start
        if (globalLogCleared.compareAndSet(false, true)) {
            runCatching {
                nativeLogFile.parentFile?.mkdirs()
                nativeLogFile.writeText("")
            }
        }
        if (globalServerStarted.get()) {
            _status.update {
                it.copy(
                    libraryLoaded = nativeLibLoaded,
                    serverRunning = x11SocketFile.exists(),
                    socketBound = x11SocketFile.exists(),
                    clientConnected = globalLorieView?.isConnected == true
                )
            }
        }
    }

    private fun log(level: String, msg: String) {
        onLog(level, msg)
    }

    private fun appendNativeLog(line: String) {
        runCatching {
            nativeLogFile.parentFile?.mkdirs()
            FileWriter(nativeLogFile, true).use { fw ->
                fw.write(line)
                fw.write("\n")
                fw.flush()
            }
        }
    }

    private fun ensureLooperHandler(): Handler {
        synchronized(globalStartLock) {
            val existing = globalLooperHandler
            val existingThread = globalLooperThread
            if (existing != null && existingThread != null && existingThread.isAlive) {
                return existing
            }
            val ht = HandlerThread("AeroDesk-X11-Looper").apply {
                isDaemon = true
                start()
            }
            val h = Handler(ht.looper)
            globalLooperThread = ht
            globalLooperHandler = h
            return h
        }
    }

    fun setXkbConfigRoot(path: String?) {
        if (!path.isNullOrBlank()) {
            preferredXkbRoot = path
        }
    }

    fun ensureLibraryLoaded(): Boolean {
        if (nativeLibLoaded) {
            _status.update { it.copy(libraryLoaded = true) }
            return true
        }
        return synchronized(loadLock) {
            if (nativeLibLoaded) {
                _status.update { it.copy(libraryLoaded = true) }
                true
            } else {
                try {
                    System.loadLibrary("Xlorie")
                    nativeLibLoaded = true
                    nativeLoadError = null
                    _status.update { it.copy(libraryLoaded = true, lastError = null) }
                    log("INFO", "Loaded native ARM64 libXlorie.so successfully.")
                    true
                } catch (err: Throwable) {
                    val nativeDirPath = appContext.applicationInfo?.nativeLibraryDir
                    val dirListing = runCatching {
                        if (nativeDirPath.isNullOrBlank()) "nativeLibraryDir=null"
                        else {
                            val d = File(nativeDirPath)
                            val files = d.listFiles()?.joinToString(", ") { "${it.name} (${it.length()}B)" }
                                ?: "unreadable/empty"
                            "nativeLibraryDir=$nativeDirPath [$files]"
                        }
                    }.getOrDefault("nativeLibraryDir=error")
                    val msg = "libXlorie.so unavailable (${err::class.java.simpleName}: ${err.message ?: "unknown"}). $dirListing"
                    nativeLoadError = msg
                    _status.update { it.copy(libraryLoaded = false, lastError = msg) }
                    log("ERROR", msg)
                    false
                }
            }
        }
    }

    private fun resolveXkbConfigRoot(explicitRoot: String?): String? {
        val candidates = buildList {
            if (!explicitRoot.isNullOrBlank()) add(explicitRoot)
            if (!preferredXkbRoot.isNullOrBlank()) add(preferredXkbRoot!!)
            // Installed runtime packs bundle full Debian XKB data
            val installedBase = File(canonicalFilesDir, "runtime-packs/installed")
            add(File(installedBase, "pack-adreno-turnip-arm64/usr/share/X11/xkb").absolutePath)
            add(File(installedBase, "pack-linux-dev-arm64/usr/share/X11/xkb").absolutePath)
            add("/usr/share/X11/xkb")
            add("/usr/share/xkeyboard-config-2")
        }
        return candidates.firstOrNull { path ->
            val dir = File(path)
            dir.isDirectory && dir.canRead()
        }
    }

    fun prepareSocketDirectory(): Boolean {
        return runCatching {
            x11TmpDir.mkdirs()
            x11UnixDir.mkdirs()
            nativeLogFile.parentFile?.mkdirs()
            runCatching { Os.chmod(x11TmpDir.absolutePath, 0x1FF /* 0777 */) }
            runCatching { Os.chmod(x11UnixDir.absolutePath, 0x1FF /* 0777 */) }
            val lockFile = File(x11TmpDir, ".X0-lock")
            if (!globalServerStarted.get()) {
                if (x11SocketFile.exists()) x11SocketFile.delete()
                if (lockFile.exists()) lockFile.delete()
            }
            true
        }.getOrElse { err ->
            val msg = "Failed to prepare X11 socket dir: ${err.message}"
            _status.update { it.copy(lastError = msg) }
            log("ERROR", msg)
            false
        }
    }

    private fun computeLogicalXorgSize(viewW: Int, viewH: Int): Pair<Int, Int> {
        val safeW = viewW.coerceAtLeast(640)
        val safeH = viewH.coerceAtLeast(480)
        // Half-scale landscape resolution aligned to CVT_H_GRANULARITY (8) for comfortable HiDPI Win32 dialogs
        val xorgW = ((safeW / 2) and 7.inv()).coerceAtLeast(640)
        val xorgH = ((safeH / 2) and 1.inv()).coerceAtLeast(480)
        return xorgW to xorgH
    }

    fun syncActualXorgSize(actualW: Int, actualH: Int) {
        if (actualW <= 0 || actualH <= 0) return
        val cur = _status.value
        if (cur.xorgWidth == actualW && cur.xorgHeight == actualH) return
        _status.update { it.copy(xorgWidth = actualW, xorgHeight = actualH) }
        log("INFO", "[c-lorie] Synced actual Xorg screen size from xdpyinfo: ${actualW}x${actualH}")
        val lv = globalLorieView
        if (lv != null && lv.nativePtr != 0L && cur.surfaceWidth > 0 && cur.surfaceHeight > 0) {
            lv.updateViewport(0, 0, cur.surfaceWidth, cur.surfaceHeight, actualW, actualH, 0)
        }
    }

    private fun pushSurfaceAndWindowChange(viewW: Int, viewH: Int, reason: String) {
        val safeW = viewW.coerceAtLeast(1)
        val safeH = viewH.coerceAtLeast(1)
        val cur = _status.value
        val isStaleDefault = safeW == 1280 && safeH == 720 &&
            cur.surfaceWidth > 0 && cur.surfaceHeight > 0 &&
            (cur.surfaceWidth != 1280 || cur.surfaceHeight != 720)
        val finalViewW = if (isStaleDefault) cur.surfaceWidth else safeW
        val finalViewH = if (isStaleDefault) cur.surfaceHeight else safeH
        val (xorgW, xorgH) = computeLogicalXorgSize(finalViewW, finalViewH)
        _status.update {
            it.copy(
                surfaceWidth = finalViewW,
                surfaceHeight = finalViewH,
                xorgWidth = xorgW,
                xorgHeight = xorgH
            )
        }
        val surface = activeSurface
        val validSurface = surface != null && surface.isValid
        if (validSurface) {
            runCatching { globalCmdEntryPoint?.windowChanged(surface) }
        }
        val lv = globalLorieView
        if (lv != null && lv.nativePtr != 0L) {
            lv.updateViewport(0, 0, finalViewW, finalViewH, xorgW, xorgH, 0)
            lv.notifyWindowChange(xorgW, xorgH, 60, "AeroDesk")
        }
        if (validSurface && globalServerStarted.get()) {
            startVsyncPump()
        }
        val msg = "surfaceChanged(valid=$validSurface, view=${finalViewW}x${finalViewH}) -> sendWindowChange(xorg=${xorgW}x${xorgH}, 60Hz) [$reason]"
        log("INFO", msg)
        appendNativeLog(msg)
    }

    fun startServer(
        widthPx: Int = 1280,
        heightPx: Int = 720,
        xkbConfigRoot: String? = null
    ): Boolean = synchronized(globalStartLock) {
        val stNow = _status.value
        val safeW = (if (stNow.surfaceWidth > 0) stNow.surfaceWidth else widthPx).coerceAtLeast(1)
        val safeH = (if (stNow.surfaceHeight > 0) stNow.surfaceHeight else heightPx).coerceAtLeast(1)

        // Strict process-lifetime singleton: dix_main() MUST execute AT MOST ONCE per Android OS process
        if (globalServerStarted.get()) {
            val boundNow = x11SocketFile.exists()
            _status.update {
                it.copy(
                    libraryLoaded = true,
                    serverRunning = boundNow,
                    socketBound = boundNow,
                    clientConnected = globalLorieView?.isConnected == true,
                    surfaceWidth = safeW,
                    surfaceHeight = safeH
                )
            }
            if (boundNow) {
                log("INFO", "[native] Xlorie already active on :0; reusing singleton instance.")
                val h = ensureLooperHandler()
                h.post {
                    tryConnectClient()
                    pushSurfaceAndWindowChange(safeW, safeH, "reuse")
                }
            }
            return boundNow
        }

        if (!ensureLibraryLoaded()) return false
        if (!prepareSocketDirectory()) return false

        val resolvedXkb = resolveXkbConfigRoot(xkbConfigRoot)
        if (resolvedXkb == null) {
            val err = "XKB_CONFIG_ROOT not found (expected pack-adreno-turnip-arm64/usr/share/X11/xkb). Install or repair the Wine pack first."
            _status.update { it.copy(serverRunning = false, socketBound = false, lastError = err) }
            log("ERROR", err)
            appendNativeLog("ERROR: $err")
            return false
        }
        preferredXkbRoot = resolvedXkb

        val handler = ensureLooperHandler()
        val latch = CountDownLatch(1)
        val startOk = AtomicBoolean(false)

        handler.post {
            try {
                if (globalServerStarted.get()) {
                    startOk.set(true)
                    latch.countDown()
                    return@post
                }

                runCatching {
                    Os.setenv("TMPDIR", x11TmpDir.absolutePath, true)
                    Os.setenv("XDG_RUNTIME_DIR", x11TmpDir.absolutePath, true)
                    Os.setenv("DISPLAY", ":0", true)
                    Os.setenv("XKB_CONFIG_ROOT", resolvedXkb, true)
                    Os.setenv("AERODESK_XLORIE_LOG", nativeLogFile.absolutePath, true)
                }

                val entry = CmdEntryPoint(object : CmdEntryPoint.Listener {
                    override fun onConnectionKnock() {
                        handler.post { tryConnectClient() }
                    }

                    override fun onFatalError(message: String) {
                        log("ERROR", "X11 server fatal: $message")
                        appendNativeLog("FATAL: $message")
                        _status.update { it.copy(serverRunning = false, lastError = message) }
                    }
                })
                globalCmdEntryPoint = entry

                if (globalLorieView == null) {
                    globalLorieView = runCatching { LorieView() }.getOrElse { err ->
                        val msg = "LorieView init failed: ${err::class.java.simpleName}: ${err.message}"
                        log("ERROR", msg)
                        appendNativeLog("ERROR: $msg")
                        null
                    }
                }
                if (globalLorieView == null) {
                    latch.countDown()
                    return@post
                }

                appendNativeLog("=== Starting Xlorie :0 TMPDIR=${x11TmpDir.absolutePath} XKB=$resolvedXkb ===")
                log("INFO", "Starting native X11 server on ${x11SocketFile.absolutePath} (XKB=$resolvedXkb)...")

                // Must run on Looper thread for AChoreographer_getInstance()!
                // Upstream lorieStartServer spawns its own pthread for dix_main() and returns promptly.
                val ok = entry.start(arrayOf(":0", "-ac", "-nolisten", "tcp"))
                if (ok) {
                    globalServerStarted.set(true)
                    startOk.set(true)
                    // Direct C-level telemetry writes straight to AERODESK_XLORIE_LOG (no broken p[1] pipe read!)
                } else {
                    val errMsg = "CmdEntryPoint.start(:0) returned false (check xlorie-native.log / XKB_CONFIG_ROOT)."
                    log("ERROR", errMsg)
                    appendNativeLog("ERROR: $errMsg")
                    _status.update { it.copy(serverRunning = false, socketBound = false, lastError = errMsg) }
                }
            } catch (err: Throwable) {
                val errMsg = "X11 start crashed: ${err::class.java.simpleName}: ${err.message}"
                log("ERROR", errMsg)
                appendNativeLog("CRASH: $errMsg")
                _status.update { it.copy(serverRunning = false, socketBound = false, lastError = errMsg) }
            } finally {
                latch.countDown()
            }
        }

        // Wait up to 4s for Looper startup call to finish
        runCatching { latch.await(4, TimeUnit.SECONDS) }
        if (!startOk.get()) return false

        // Wait up to 4s for X0 Unix domain socket to appear
        var bound = false
        for (attempt in 1..40) {
            if (x11SocketFile.exists()) {
                bound = true
                runCatching { Os.chmod(x11SocketFile.absolutePath, 0x1FF /* 0777 */) }
                break
            }
            try {
                Thread.sleep(100L)
            } catch (_: InterruptedException) {
                break
            }
        }

        _status.update {
            it.copy(
                serverRunning = bound,
                socketBound = bound,
                surfaceWidth = safeW,
                surfaceHeight = safeH,
                lastError = if (bound) null else "Timed out waiting for ${x11SocketFile.absolutePath}"
            )
        }

        if (bound) {
            log("INFO", "Native X11 socket X0 bound cleanly at ${x11SocketFile.absolutePath}")
            handler.post {
                tryConnectClient()
                val cur = _status.value
                val pushW = if (cur.surfaceWidth > 0) cur.surfaceWidth else safeW
                val pushH = if (cur.surfaceHeight > 0) cur.surfaceHeight else safeH
                pushSurfaceAndWindowChange(pushW, pushH, "post-bind")
                // Re-send once after 350ms so Xorg InitOutput cannot miss initial EVENT_SCREEN_SIZE
                handler.postDelayed({
                    tryConnectClient()
                    val latest = _status.value
                    if (latest.surfaceWidth > 0 && latest.surfaceHeight > 0) {
                        pushSurfaceAndWindowChange(latest.surfaceWidth, latest.surfaceHeight, "post-bind-ack")
                    }
                    if (activeSurface?.isValid == true) {
                        startVsyncPump()
                    }
                }, 350L)
            }
        } else {
            val msg = "Native X11 socket X0 did not appear at ${x11SocketFile.absolutePath}"
            log("ERROR", msg)
            appendNativeLog("ERROR: $msg")
        }
        return bound
    }

    private fun startNativeLogDrain(entry: CmdEntryPoint) {
        if (globalLogDrainThread?.isAlive == true) return
        val pfd: ParcelFileDescriptor = runCatching { entry.logcatOutput }.getOrNull() ?: return
        globalLogDrainThread = Thread({
            runCatching {
                ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                    BufferedReader(InputStreamReader(input, StandardCharsets.UTF_8)).use { br ->
                        var count = 0
                        while (globalServerStarted.get() && count < 500) {
                            val line = br.readLine() ?: break
                            appendNativeLog(line)
                            if (line.contains("Fatal", true) || line.contains("error", true) || line.contains("abort", true)) {
                                log("ERROR", "[Xlorie] $line")
                            }
                            count++
                        }
                    }
                }
            }
        }, "AeroDesk-X11-LogDrain").apply {
            isDaemon = true
            start()
        }
    }

    private fun tryConnectClient() {
        val entry = globalCmdEntryPoint ?: return
        val lv = globalLorieView ?: return
        if (lv.nativePtr == 0L) return
        if (lv.isConnected) {
            _status.update { it.copy(clientConnected = true) }
            return
        }
        runCatching {
            // Native lorieCreateXConnection blocks briefly on g_aero_ready_cond until lorieScreenInit completes
            val pfd: ParcelFileDescriptor? = entry.xConnection
            if (pfd != null) {
                lv.attachConnectionFd(pfd.detachFd())
                _status.update { it.copy(clientConnected = lv.isConnected) }
                log("INFO", "Connected LorieView client fd to native X11 server.")
                val cur = _status.value
                if (cur.surfaceWidth > 0 && cur.surfaceHeight > 0) {
                    pushSurfaceAndWindowChange(cur.surfaceWidth, cur.surfaceHeight, "post-connect")
                }
            }
        }.onFailure { err ->
            log("ERROR", "Failed to attach X11 client fd: ${err.message}")
        }
    }

    fun waitForSurfaceReady(timeoutMs: Long = 3_000L): Boolean {
        val st = _status.value
        if (surfaceReadyFlag && st.surfaceWidth > 0 && st.surfaceHeight > 0 && activeSurface?.isValid == true) {
            return true
        }
        val latch = surfaceReadyLatch
        val ok = runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        val after = _status.value
        if (ok && after.surfaceWidth > 0 && after.surfaceHeight > 0) {
            log("INFO", "[X11 Engine] Surface ready: ${after.surfaceWidth}x${after.surfaceHeight}")
            return true
        }
        log("WARN", "[X11 Engine] Surface wait timed out (${timeoutMs}ms), last known size=${after.surfaceWidth}x${after.surfaceHeight}")
        return false
    }

    fun attachSurface(surface: Surface, width: Int, height: Int) {
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        if (!surface.isValid) return
        activeSurface = surface
        surfaceReadyFlag = true
        surfaceReadyLatch.countDown()
        _status.update { it.copy(surfaceWidth = safeW, surfaceHeight = safeH) }
        log("INFO", "[X11 Engine] Surface ready: ${safeW}x${safeH}")
        val h = ensureLooperHandler()
        h.post {
            if (!globalServerStarted.get()) {
                // Only start server automatically if XKB assets exist; otherwise Wine launch will trigger it explicitly
                if (resolveXkbConfigRoot(null) != null) {
                    Thread({ startServer(safeW, safeH) }, "AeroDesk-X11-Attach").start()
                }
                return@post
            }
            if (surface.isValid) {
                tryConnectClient()
                pushSurfaceAndWindowChange(safeW, safeH, "attachSurface")
                startVsyncPump()
            }
        }
    }

    fun updateSurfaceSize(width: Int, height: Int) {
        val safeW = width.coerceAtLeast(1)
        val safeH = height.coerceAtLeast(1)
        val h = ensureLooperHandler()
        h.post {
            tryConnectClient()
            pushSurfaceAndWindowChange(safeW, safeH, "sizeChanged")
        }
    }

    fun detachSurface() {
        stopVsyncPump()
        activeSurface = null
        surfaceReadyFlag = false
        surfaceReadyLatch = CountDownLatch(1)
        runCatching { globalCmdEntryPoint?.windowChanged(null) }
    }

    fun sendMouseEvent(x: Float, y: Float, button: Int, down: Boolean, relative: Boolean = false) {
        val lv = globalLorieView ?: return
        if (lv.nativePtr == 0L) return
        lv.injectMouseEvent(x, y, button, down, relative)
    }

    fun sendKeyEvent(keyCode: Int, down: Boolean, scanCode: Int = 0) {
        val lv = globalLorieView ?: return
        if (lv.nativePtr == 0L) return
        lv.injectKeyEvent(scanCode, keyCode, down)
    }

    fun sendSpecialKey(keyCode: Int) {
        sendKeyEvent(keyCode, true)
        sendKeyEvent(keyCode, false)
    }

    fun sendText(text: String) {
        if (text.isEmpty()) return
        val lv = globalLorieView ?: return
        if (lv.nativePtr == 0L) return
        lv.injectTextEvent(text.toByteArray(StandardCharsets.UTF_8))
    }

    fun sendAndroidKey(event: KeyEvent): Boolean {
        val lv = globalLorieView ?: return false
        if (lv.nativePtr == 0L) return false
        val down = event.action == KeyEvent.ACTION_DOWN
        if (event.action != KeyEvent.ACTION_DOWN && event.action != KeyEvent.ACTION_UP) return false
        return lv.injectKeyEvent(event.scanCode, event.keyCode, down)
    }

    fun readNativeLogTail(maxLines: Int = 40): List<String> {
        if (!nativeLogFile.exists() || !nativeLogFile.isFile) return emptyList()
        return runCatching {
            nativeLogFile.readLines().takeLast(maxLines)
        }.getOrDefault(emptyList())
    }

    /**
     * Intentionally keeps the Xlorie process-lifetime singleton and live X0 socket intact.
     * Xorg's static serverGeneration cannot reset in-process after dix_main exits, so stopping
     * Wine only terminates chroot clients and detaches/clips the view surface.
     */
    fun stopServer() {
        detachSurface()
        val boundNow = globalServerStarted.get() && x11SocketFile.exists()
        _status.update {
            it.copy(
                serverRunning = boundNow,
                socketBound = boundNow,
                clientConnected = globalLorieView?.isConnected == true
            )
        }
        log("INFO", "[native] Keeping Xlorie singleton alive on :0 (X0 socket preserved).")
    }

    companion object {
        private val loadLock = Any()
        private val globalStartLock = Any()
        private val globalServerStarted = AtomicBoolean(false)
        private val globalLogCleared = AtomicBoolean(false)
        @Volatile
        private var globalLooperThread: HandlerThread? = null
        @Volatile
        private var globalLooperHandler: Handler? = null
        @Volatile
        private var globalLogDrainThread: Thread? = null
        @Volatile
        private var globalCmdEntryPoint: CmdEntryPoint? = null
        @Volatile
        private var globalLorieView: LorieView? = null
        @Volatile
        private var nativeLibLoaded: Boolean = false
        @Volatile
        var nativeLoadError: String? = null
            private set

        const val BUTTON_LEFT = 1
        const val BUTTON_MIDDLE = 2
        const val BUTTON_RIGHT = 3
        const val BUTTON_SCROLL = 4
    }
}
