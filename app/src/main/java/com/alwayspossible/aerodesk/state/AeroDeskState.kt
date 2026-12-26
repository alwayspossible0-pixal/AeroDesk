// SPDX-License-Identifier: GPL-3.0-or-later OR LicenseRef-AlwaysPossible-Commercial

package com.alwayspossible.aerodesk.state

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.ui.graphics.ImageBitmap
import com.alwayspossible.aerodesk.BuildConfig
import com.alwayspossible.aerodesk.apps.AndroidAppRepository
import com.alwayspossible.aerodesk.apps.InstalledAndroidApp
import com.alwayspossible.aerodesk.backend.AvfVmBackend
import com.alwayspossible.aerodesk.backend.NativeX11SocketTransport
import com.alwayspossible.aerodesk.browser.BrowserController
import com.alwayspossible.aerodesk.backend.BackendPrepareResult
import com.alwayspossible.aerodesk.backend.LinuxDevBackend
import com.alwayspossible.aerodesk.backend.RuntimeBackend
import com.alwayspossible.aerodesk.backend.WineBackend
import com.alwayspossible.aerodesk.backend.WineDisplayEndpoint
import com.alwayspossible.aerodesk.diagnostics.AeroDiagnostics
import com.alwayspossible.aerodesk.diagnostics.HealthCheckItem
import com.alwayspossible.aerodesk.diagnostics.HealthStatus
import com.alwayspossible.aerodesk.diagnostics.LogCategory
import com.alwayspossible.aerodesk.diagnostics.LogLevel
import com.alwayspossible.aerodesk.update.AeroDeskUpdateUiState
import com.alwayspossible.aerodesk.update.AeroDeskUpdater
import com.alwayspossible.aerodesk.update.AppUpdateInfo
import com.alwayspossible.aerodesk.x11.NativeX11Engine
import com.alwayspossible.aerodesk.x11.NativeX11Status
import com.alwayspossible.aerodesk.x11.X11WindowInfo
import com.alwayspossible.aerodesk.x11.X11WindowListParser
import com.alwayspossible.aerodesk.core.profiler.CapabilityProfiler
import com.alwayspossible.aerodesk.core.profiler.DeviceProfile
import com.alwayspossible.aerodesk.hostbridge.HostBridgeClient
import com.alwayspossible.aerodesk.hostbridge.HostBridgeDaemon
import com.alwayspossible.aerodesk.hostbridge.TelemetryCollector
import com.alwayspossible.aerodesk.hostbridge.TelemetrySnapshot
import com.alwayspossible.aerodesk.hostbridge.vd.VdSessionState
import com.alwayspossible.aerodesk.hostbridge.vd.VirtualDisplaySession
import com.alwayspossible.aerodesk.manifests.PackInstallState
import com.alwayspossible.aerodesk.manifests.PackManager
import com.alwayspossible.aerodesk.manifests.PackManifest
import com.alwayspossible.aerodesk.manifests.PackProgress
import com.alwayspossible.aerodesk.manifests.RuntimePack
import com.alwayspossible.aerodesk.privilege.FreeformPolicyHelper
import com.alwayspossible.aerodesk.privilege.FreeformReadiness
import com.alwayspossible.aerodesk.privilege.PrivilegeKind
import com.alwayspossible.aerodesk.privilege.PrivilegeManager
import com.alwayspossible.aerodesk.privilege.PrivilegeSnapshot
import com.alwayspossible.aerodesk.privilege.StandardProvider
import com.alwayspossible.aerodesk.ui.components.DesktopGlyph
import com.alwayspossible.aerodesk.workspace.PhoneStorageManager
import com.alwayspossible.aerodesk.workspace.SafEntry
import com.alwayspossible.aerodesk.workspace.StorageFormatter
import com.alwayspossible.aerodesk.workspace.WorkspaceEntry
import com.alwayspossible.aerodesk.workspace.WorkspaceFs
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

enum class WindowKind(val defaultTitle: String, val glyph: DesktopGlyph) {
    EXPLORER("File Explorer", DesktopGlyph.FILE_EXPLORER),
    BROWSER("AeroBrowser", DesktopGlyph.BROWSER),
    VS_CODE("Visual Studio Code", DesktopGlyph.VS_CODE),
    WINE_APP("Windows App", DesktopGlyph.WINE_APP),
    NOTEPAD("AeroNotepad", DesktopGlyph.NOTEPAD),
    MUSIC("AeroMusic", DesktopGlyph.MUSIC),
    TERMINAL("AeroDesk Terminal", DesktopGlyph.TERMINAL),
    TASK_MANAGER("Task Manager", DesktopGlyph.TASK_MANAGER),
    SETTINGS("Settings", DesktopGlyph.SETTINGS),
    APPS_RUNTIMES("Apps & Runtimes", DesktopGlyph.APPS_RUNTIMES),
    ABOUT("About AeroDesk", DesktopGlyph.ABOUT),
    ANDROID_EMBEDDED("Android App", DesktopGlyph.APPS_RUNTIMES)
}

enum class StartMenuTab(val label: String) {
    WINDOWS_SHELL("Windows Shell"),
    ANDROID_APPS("Android Apps")
}

enum class StartMenuFilter(val label: String) {
    ALL("All"),
    DESKTOP("Desktop"),
    ANDROID_APPS("Android Apps"),
    WORK_PINNED("Work/Pinned")
}

data class ExplorerTab(
    val id: String,
    val label: String,
    val location: ExplorerLocation,
    val relPath: String,
    val phoneRelPath: String = ""
)

enum class SnapLayout {
    NONE,
    FULL,
    LEFT_HALF,
    RIGHT_HALF,
    LEFT_60,
    RIGHT_40,
    TOP_LEFT,
    TOP_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_RIGHT
}

data class DesktopWindow(
    val id: String,
    val kind: WindowKind,
    val title: String,
    val xDp: Float,
    val yDp: Float,
    val widthDp: Float,
    val heightDp: Float,
    val minimized: Boolean = false,
    val maximized: Boolean = false,
    val snapLayout: SnapLayout = SnapLayout.NONE,
    val zIndex: Int = 1,
    val embeddedSessionId: String? = null,
    val standaloneWebApp: WebAppShortcut? = null,
    val wineExePath: String? = null
)

enum class ExplorerLocation(val label: String, val relPath: String?) {
    HOME("Home", null),
    DESKTOP("Desktop", "Desktop"),
    DOWNLOADS("Downloads", "Downloads"),
    DOCUMENTS("Documents", "Documents"),
    PICTURES("Pictures", "Pictures"),
    THIS_PC("This PC", null),
    PHONE_STORAGE("Phone Storage (D:)", ""),
    RECYCLE_BIN("Recycle Bin", "RecycleBin"),
    Z_DRIVE("Z:\\ (Runtime Preview)", null),
    SAF_TREE("Phone Folder", null)
}

enum class ExplorerViewMode {
    GRID,
    LIST
}

enum class DesktopSortMode {
    NAME,
    TYPE
}

enum class SettingsCategory(val label: String) {
    SYSTEM("System"),
    BLUETOOTH_DEVICES("Bluetooth & devices"),
    NETWORK_INTERNET("Network & internet"),
    PERSONALIZATION("Personalization"),
    APPS("Apps"),
    ACCOUNTS("Accounts"),
    TIME_LANGUAGE("Time & language"),
    PRIVACY_SECURITY("Privacy & security"),
    UPDATE("AeroDesk Update"),
    DEVELOPER("Developer"),
    DIAGNOSTICS("Diagnostics & Logs")
}

enum class TaskManagerTab(val label: String) {
    PROCESSES("Processes"),
    PERFORMANCE("Performance"),
    SERVICES("Services")
}

enum class NotificationSeverity {
    INFO,
    WARNING
}

data class AeroNotification(
    val id: String,
    val title: String,
    val detail: String,
    val severity: NotificationSeverity
)

data class ClipboardItem(
    val relativePath: String,
    val name: String,
    val isCut: Boolean,
    val isPhoneStorage: Boolean
)

data class BackendCardState(
    val backend: RuntimeBackend,
    val supported: Boolean,
    val running: Boolean = false,
    val prepareResult: BackendPrepareResult? = null,
    val lastLaunchMessage: String? = null
)

data class RecommendedItem(
    val title: String,
    val subtitle: String,
    val windowKind: WindowKind,
    val explorerLocation: ExplorerLocation? = null
)

data class AeroDeskUiState(
    val isBootSplashVisible: Boolean = true,
    val bootProgress: Float = 0.15f,
    val personalization: PersonalizationState = PersonalizationState(),
    val isLocked: Boolean = false,
    val isProfiling: Boolean = true,
    val profile: DeviceProfile? = null,
    val privilegeSnapshot: PrivilegeSnapshot? = null,
    val freeformReadiness: FreeformReadiness? = null,
    val androidLaunchNotice: String? = null,
    val forceUnrootedTestMode: Boolean = false,
    val telemetry: TelemetrySnapshot? = null,
    val networkStatus: NetworkStatus = NetworkStatus(),
    val isLowMemoryWarning: Boolean = false,
    val ramHistory: List<Float> = emptyList(),
    val notifications: List<AeroNotification> = emptyList(),
    val embeddedSessions: Map<String, VdSessionState> = emptyMap(),
    val hostBridgeRunning: Boolean = false,
    val hostBridgeSocketPath: String = "",
    val hostBridgeTokenPreview: String = "",
    val hostBridgeShellExecEnabled: Boolean = false,
    val hostBridgeLog: List<String> = emptyList(),
    val phantomProcessGuide: String = "",
    val backendCards: List<BackendCardState> = emptyList(),
    val backendLogs: List<String> = emptyList(),
    val packManifest: PackManifest? = null,
    val manifestError: String? = null,
    val packStates: Map<String, PackInstallState> = emptyMap(),
    val packProgress: Map<String, PackProgress> = emptyMap(),
    val packStatusMessages: Map<String, String> = emptyMap(),
    val packInstalledVersions: Map<String, String> = emptyMap(),
    val queuedPackIds: List<String> = emptyList(),
    val activePackDownloadId: String? = null,
    val updateState: AeroDeskUpdateUiState = AeroDeskUpdateUiState(),
    // Option A Native Rootless X11 Overlay State
    val x11Status: NativeX11Status = NativeX11Status(),
    val x11Windows: List<X11WindowInfo> = emptyList(),
    val focusedX11WindowId: String? = null,
    val x11ForceShowSurface: Boolean = false,
    val win32Focused: Boolean = false,
    val activeWineLabel: String? = null,
    val wineStatusToast: String? = null,
    // Android Apps Launcher
    val androidApps: List<InstalledAndroidApp> = emptyList(),
    val androidAppsLoading: Boolean = true,
    val startMenuTab: StartMenuTab = StartMenuTab.WINDOWS_SHELL,
    val startMenuFilter: StartMenuFilter = StartMenuFilter.ALL,
    val webAppInstallerOpen: Boolean = false,
    val pendingNotepadFilePath: String? = null,
    val pendingBrowserUrl: String? = null,
    // Desktop & Overlays
    val desktopFolders: List<WorkspaceEntry> = emptyList(),
    val desktopSortMode: DesktopSortMode = DesktopSortMode.NAME,
    val selectedDesktopId: String? = null,
    val startMenuOpen: Boolean = false,
    val startSearchFocused: Boolean = false,
    val startSearchQuery: String = "",
    val startShowAllApps: Boolean = false,
    val startPowerMenuOpen: Boolean = false,
    val taskViewOpen: Boolean = false,
    val quickSettingsOpen: Boolean = false,
    val calendarFlyoutOpen: Boolean = false,
    val hiddenTrayOpen: Boolean = false,
    val allMinimizedBeforeShowDesktop: Boolean = false,
    val recommendedItems: List<RecommendedItem> = listOf(
        RecommendedItem("Documents", "Workspace Folder", WindowKind.EXPLORER, ExplorerLocation.DOCUMENTS),
        RecommendedItem("This PC", "Drives & Hardware", WindowKind.EXPLORER, ExplorerLocation.THIS_PC),
        RecommendedItem("Settings", "Personalization & Security", WindowKind.SETTINGS)
    ),
    // Windows
    val windows: List<DesktopWindow> = emptyList(),
    // File Explorer & Phone Storage
    val hasPhoneStoragePermission: Boolean = false,
    val phoneStorageRelPath: String = "",
    val phoneRestrictedNotice: String? = null,
    val explorerLocation: ExplorerLocation = ExplorerLocation.THIS_PC,
    val explorerRelPath: String = "Desktop",
    val explorerTabs: List<ExplorerTab> = listOf(
        ExplorerTab(
            id = "tab-main",
            label = ExplorerLocation.THIS_PC.label,
            location = ExplorerLocation.THIS_PC,
            relPath = "Desktop"
        )
    ),
    val activeExplorerTabIndex: Int = 0,
    val explorerEntries: List<WorkspaceEntry> = emptyList(),
    val explorerBackStack: List<Pair<ExplorerLocation, String>> = emptyList(),
    val explorerForwardStack: List<Pair<ExplorerLocation, String>> = emptyList(),
    val explorerViewMode: ExplorerViewMode = ExplorerViewMode.LIST,
    val explorerSortMode: DesktopSortMode = DesktopSortMode.NAME,
    val explorerSearchQuery: String = "",
    val explorerSelectedRelPath: String? = null,
    val explorerClipboard: ClipboardItem? = null,
    val explorerStatusMessage: String? = null,
    val explorerPropertiesOpen: Boolean = false,
    val explorerPreviewFileTitle: String? = null,
    val explorerPreviewFileContent: String? = null,
    val safTreeUri: Uri? = null,
    val safCurrentDocId: String? = null,
    val safDocStack: List<String> = emptyList(),
    val safEntries: List<SafEntry> = emptyList(),
    val safTreeLabel: String = "Phone Folder",
    val workspaceUsedBytes: Long = 0L,
    val externalStorageSummary: String = "",
    // Settings
    val settingsCategory: SettingsCategory = SettingsCategory.SYSTEM,
    val settingsSearchQuery: String = "",
    // Task Manager
    val taskManagerTab: TaskManagerTab = TaskManagerTab.PROCESSES,
    // Terminal
    val terminalLines: List<String> = listOf(
        "AeroDesk Terminal [Version 2.0-Phase2A]",
        "Powered by Always Possible. Type 'help' for built-in commands.",
        ""
    ),
    val terminalCwdRel: String = "Desktop",
    val terminalCommandHistory: List<String> = emptyList()
)

class AeroDeskController(
    context: Context,
    private val onRequestExit: () -> Unit = {}
) {
    private val appContext = context.applicationContext
    private val uncaughtCoroutineHandler = CoroutineExceptionHandler { _, throwable ->
        AeroDiagnostics.logError(
            LogCategory.APP_CRASHES,
            "Handled coroutine error: ${throwable::class.java.simpleName}: ${throwable.message ?: "unknown"}"
        )
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + uncaughtCoroutineHandler)

    private val personalizationPrefs = PersonalizationPrefs(appContext)
    val workspaceFs = WorkspaceFs(appContext)
    val phoneStorage = PhoneStorageManager(appContext)
    val browserController = BrowserController(
        context = appContext,
        workspaceFs = workspaceFs,
        phoneStorage = phoneStorage,
        isNetworkOffline = { _uiState.value.networkStatus.transport == NetworkTransport.OFFLINE },
        getNetworkLabel = { _uiState.value.networkStatus.label },
        isDarkTheme = { _uiState.value.personalization.themeMode != ThemeMode.LIGHT },
        onRefreshExplorer = { refreshExplorer() }
    )
    private val androidAppsRepo = AndroidAppRepository(appContext)
    private val profiler = CapabilityProfiler(appContext)
    private val privilegeManager = PrivilegeManager(appContext)
    private val freeformHelper = FreeformPolicyHelper(privilegeManager)
    private val hostBridgeDaemon = HostBridgeDaemon(appContext)
    private val hostBridgeClient = HostBridgeClient(
        socketFile = hostBridgeDaemon.socketFile,
        sessionTokenHex = hostBridgeDaemon.sessionTokenHex
    )
    val packManager = PackManager()
    private val updater = AeroDeskUpdater(appContext, packManager)
    private val packCancelFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val packQueueLock = Any()
    private val packDownloadQueue = ArrayDeque<RuntimePack>()
    private var packQueueJob: Job? = null
    private var appUpdateCancelFlag: AtomicBoolean? = null
    private val activeEmbeddedSessions = ConcurrentHashMap<String, VirtualDisplaySession>()
    private val embeddedCollectors = ConcurrentHashMap<String, Job>()

    private var x11EngineRef: NativeX11Engine? = null
    val nativeX11Engine: NativeX11Engine = NativeX11Engine(appContext) { level, msg ->
        val lvl = when (level) {
            "ERROR" -> LogLevel.ERROR
            "WARN" -> LogLevel.WARN
            else -> LogLevel.INFO
        }
        AeroDiagnostics.log(LogCategory.X11_ENGINE, lvl, msg)
        val status = x11EngineRef?.status?.value
        if (status != null) {
            _uiState.update { it.copy(x11Status = status) }
        }
    }.also { x11EngineRef = it }
    private var x11WindowPollJob: Job? = null

    private val backends: List<RuntimeBackend> = listOf(
        WineBackend(
            context = appContext,
            displayTransport = NativeX11SocketTransport(
                x11UnixDir = nativeX11Engine.x11UnixDir,
                x11SocketFile = nativeX11Engine.x11SocketFile
            ),
            ensureX11Started = {
                // Ensure NativeX11SurfaceView is mounted & laid out at full workspace pixels BEFORE Wine connects
                nativeX11Engine.ensureLibraryLoaded()
                _uiState.update { it.copy(x11Status = nativeX11Engine.status.value) }
                nativeX11Engine.waitForSurfaceReady(3_000L)
                val wineDir = packManager.getInstalledPackDir(appContext, WineBackend.PACK_ID)
                val xkbDir = wineDir?.let { File(it, "usr/share/X11/xkb") }
                    ?.takeIf { it.isDirectory }?.absolutePath
                val ok = nativeX11Engine.startServer(xkbConfigRoot = xkbDir)
                _uiState.update { it.copy(x11Status = nativeX11Engine.status.value) }
                ok
            },
            providerResolver = { _uiState.value.privilegeSnapshot?.activeProvider ?: StandardProvider() }
        ),
        LinuxDevBackend(appContext) {
            _uiState.value.privilegeSnapshot?.activeProvider ?: StandardProvider()
        },
        AvfVmBackend()
    )

    private val _uiState = MutableStateFlow(
        AeroDeskUiState(personalization = personalizationPrefs.load())
    )
    val uiState: StateFlow<AeroDeskUiState> = _uiState.asStateFlow()

    private var telemetryJob: Job? = null
    private val networkObserver = NetworkStatusObserver(appContext) { status ->
        _uiState.update { it.copy(networkStatus = status) }
    }
    private var nextZIndex = 2
    private var viewportWidthDp: Float = 800f
    private var viewportHeightDp: Float = 400f

    fun initialize() {
        AeroDiagnostics.installCrashHandler(appContext)
        AeroDiagnostics.logInfo(LogCategory.PACK_MANAGER, "AeroDesk initialized.")
        val savedPers = _uiState.value.personalization
        if (savedPers.lastUpdateCheckMs > 0L) {
            _uiState.update {
                it.copy(updateState = it.updateState.copy(lastCheckedMs = savedPers.lastUpdateCheckMs))
            }
        }
        networkObserver.start()
        val bootStartMs = System.currentTimeMillis()
        scope.launch {
            _uiState.update { it.copy(bootProgress = 0.25f) }
            workspaceFs.ensureInitialized()
            refreshPhoneStorageStatus()
            refreshDesktopFolders()
            navigateExplorer(ExplorerLocation.THIS_PC, pushHistory = false)

            _uiState.update { it.copy(bootProgress = 0.50f) }
            startHostBridge()
            loadRuntimeManifest()

            _uiState.update { it.copy(bootProgress = 0.75f) }
            refreshProfileAwait()
            _uiState.value.privilegeSnapshot?.activeProvider?.let { prov ->
                scope.launch(Dispatchers.IO) {
                    AeroDiagnostics.collectHistoricalExitReasons(appContext)
                    AeroDiagnostics.ingestNativeLogFile(nativeX11Engine.nativeLogFile, LogCategory.X11_ENGINE)
                    updater.consumeRootInstallLogIfPresent(prov)
                    AeroDiagnostics.captureRootCrashLogcat(appContext, prov)
                }
            }
            refreshAndroidApps()
            startTelemetryPolling()

            _uiState.update { it.copy(bootProgress = 1.0f) }
            val elapsed = System.currentTimeMillis() - bootStartMs
            val minSplashMs = 1_050L
            if (elapsed < minSplashMs) {
                delay(minSplashMs - elapsed)
            }
            _uiState.update { it.copy(isBootSplashVisible = false) }
            if (_uiState.value.personalization.autoCheckUpdates) {
                checkForUpdates(manual = false)
            }
        }
    }

    private suspend fun refreshProfileAwait() {
        val forceUnrooted = _uiState.value.forceUnrootedTestMode
        _uiState.update { it.copy(isProfiling = true) }

        val snapshot = privilegeManager.recheckPrivilege(forceUnrootedTestMode = forceUnrooted)
        hostBridgeDaemon.updatePrivilegeProvider(snapshot.activeProvider)

        val profile = profiler.profile(
            rootGrantVerified = snapshot.rootStatus.granted,
            shizukuAvailable = snapshot.shizukuStatus.granted,
            forceUnrootedTestMode = forceUnrooted
        )
        val freeform = freeformHelper.readSettings(forceUnrooted)

        val cards = backends.map { backend ->
            val supported = backend.supports(profile)
            val prepared = runCatching { backend.prepare(profile) }.getOrNull()
            BackendCardState(
                backend = backend,
                running = backend.isRunning(),
                supported = supported,
                prepareResult = prepared
            )
        }

        _uiState.update { state ->
            state.copy(
                isProfiling = false,
                profile = profile,
                privilegeSnapshot = snapshot,
                freeformReadiness = freeform,
                backendCards = cards,
                notifications = buildNotifications(profile, state.telemetry)
            )
        }
    }

    fun refreshNetworkStatus() {
        networkObserver.emitCurrent()
    }

    fun appContextRef(): Context = appContext

    fun shutdown() {
        x11WindowPollJob?.cancel()
        networkObserver.stop()
        telemetryJob?.cancel()
        val linuxBackend = backends.filterIsInstance<LinuxDevBackend>().firstOrNull()
        val wineBackend = backends.filterIsInstance<WineBackend>().firstOrNull()
        if ((linuxBackend != null && linuxBackend.isRunning()) || (wineBackend != null && wineBackend.isRunning())) {
            CoroutineScope(Dispatchers.IO).launch {
                if (linuxBackend != null && linuxBackend.isRunning()) {
                    runCatching { linuxBackend.stop() }
                }
                if (wineBackend != null && wineBackend.isRunning()) {
                    runCatching { wineBackend.stop() }
                }
            }
        }
        // Keep Xlorie singleton alive for OS process lifetime (only detach surface safely)
        nativeX11Engine.detachSurface()
        stopAllEmbeddedSessions()
        browserController.destroyAllTabs()
        hostBridgeDaemon.stop()
    }

    fun getEmbeddedSession(sessionId: String?): VirtualDisplaySession? {
        if (sessionId.isNullOrBlank()) return null
        return activeEmbeddedSessions[sessionId]
    }

    fun updateViewportSize(widthDp: Float, heightDp: Float) {
        if (widthDp > 0f && heightDp > 0f) {
            viewportWidthDp = widthDp
            viewportHeightDp = heightDp
        }
    }

    // Android Apps Launcher & Freeform Mode
    fun refreshAndroidApps() {
        scope.launch {
            val apps = androidAppsRepo.loadLaunchableApps()
            _uiState.update { it.copy(androidApps = apps, androidAppsLoading = false) }
        }
    }

    suspend fun loadAndroidAppIcon(packageName: String): ImageBitmap? {
        return androidAppsRepo.loadIcon(packageName)
    }

    fun setAndroidAppLaunchMode(mode: AndroidAppLaunchMode) {
        updatePersonalization { it.copy(androidAppLaunchMode = mode) }
    }

    fun setMaxEmbeddedWindows(limit: Int) {
        updatePersonalization { it.copy(maxEmbeddedWindows = limit.coerceAtLeast(0)) }
    }

    fun setEmbeddedTargetFps(fps: Int) {
        val normalized = if (fps == 60) 60 else 30
        updatePersonalization { it.copy(embeddedTargetFps = normalized) }
        syncEmbeddedFocusAndThrottling()
    }

    fun launchAndroidAppDirect(packageName: String) {
        androidAppsRepo.launchApp(packageName)
        dismissOverlays()
    }

    fun injectEmbeddedTap(displayId: Int, normX: Float, normY: Float) {
        if (displayId <= 0) return
        val session = activeEmbeddedSessions.values.firstOrNull {
            it.state.value.displayId == displayId
        }
        val targetW = session?.widthPx ?: EMBEDDED_WIDTH_PX
        val targetH = session?.heightPx ?: EMBEDDED_HEIGHT_PX
        val xPx = (normX * targetW).toInt().coerceIn(0, targetW - 1)
        val yPx = (normY * targetH).toInt().coerceIn(0, targetH - 1)
        scope.launch {
            freeformHelper.injectDisplayTap(
                displayId = displayId,
                xPx = xPx,
                yPx = yPx,
                forceUnrootedTestMode = _uiState.value.forceUnrootedTestMode
            )
        }
    }

    fun setFreeformPolicyEnabled(enabled: Boolean) {
        scope.launch {
            val forceUnrooted = _uiState.value.forceUnrootedTestMode
            val res = freeformHelper.setFreeformEnabled(enabled, forceUnrooted)
            res.onSuccess { readiness ->
                _uiState.update {
                    it.copy(
                        freeformReadiness = readiness,
                        androidLaunchNotice = "System freeform settings updated (${readiness.detail})."
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(androidLaunchNotice = err.message ?: "Could not update freeform flags.")
                }
            }
        }
    }

    fun launchAndroidApp(packageName: String, activityName: String? = null) {
        val state = _uiState.value
        val mode = state.personalization.androidAppLaunchMode
        val activeKind = state.privilegeSnapshot?.activeProvider?.kind ?: PrivilegeKind.STANDARD

        if (mode == AndroidAppLaunchMode.EMBEDDED_VIRTUAL_DISPLAY) {
            launchEmbeddedAndroidApp(packageName, activityName)
            return
        }

        // FREEFORM_WINDOW: never capped by RAM tier (unlimited concurrent windows)
        if (mode == AndroidAppLaunchMode.PC_FREEFORM) {
            val bounds = androidAppsRepo.computeCenteredWindowBoundsPx()
            if (activeKind != PrivilegeKind.STANDARD) {
                scope.launch {
                    val res = freeformHelper.launchPackageFreeform(
                        packageName = packageName,
                        activityName = activityName,
                        left = bounds.left,
                        top = bounds.top,
                        right = bounds.right,
                        bottom = bounds.bottom,
                        forceUnrootedTestMode = state.forceUnrootedTestMode
                    )
                    if (res.exitCode == 0) {
                        _uiState.update {
                            it.copy(androidLaunchNotice = "Launched $packageName in PC Freeform Window via ${activeKind.name}.")
                        }
                        dismissOverlays()
                    } else {
                        androidAppsRepo.launchApp(packageName, bounds)
                        _uiState.update {
                            it.copy(androidLaunchNotice = "Freeform shell fallback (${res.stderr.ifBlank { "exit ${res.exitCode}" }}); launched via ActivityOptions.")
                        }
                        dismissOverlays()
                    }
                }
                return
            } else {
                androidAppsRepo.launchApp(packageName, bounds)
                _uiState.update {
                    it.copy(androidLaunchNotice = "True PC Freeform requires Root or Shizuku; launched $packageName with ActivityOptions fallback.")
                }
                dismissOverlays()
                return
            }
        }

        androidAppsRepo.launchApp(packageName).onSuccess {
            _uiState.update { it.copy(androidLaunchNotice = null) }
            dismissOverlays()
        }
    }

    private fun launchEmbeddedAndroidApp(packageName: String, activityName: String?) {
        val state = _uiState.value
        val userCap = state.personalization.maxEmbeddedWindows
        if (userCap > 0 && activeEmbeddedSessions.size >= userCap) {
            _uiState.update {
                it.copy(
                    androidLaunchNotice = "User-configured Max Embedded Windows ($userCap) reached. Set to Unlimited in Settings -> Apps to open more."
                )
            }
            return
        }

        val appLabel = state.androidApps.firstOrNull { it.packageName == packageName }?.label ?: packageName
        val sessionId = "${System.currentTimeMillis()}_${activeEmbeddedSessions.size + 1}"
        val targetFps = state.personalization.embeddedTargetFps
        val desktopProfilePkg = isDesktopLayoutPackage(packageName)
        val vdWidth = if (desktopProfilePkg) 1280 else EMBEDDED_WIDTH_PX
        val vdHeight = if (desktopProfilePkg) 720 else EMBEDDED_HEIGHT_PX
        val vdDpi = if (desktopProfilePkg) 160 else 240
        val session = VirtualDisplaySession(
            context = appContext,
            sessionId = sessionId,
            packageName = packageName,
            appLabel = appLabel,
            widthPx = vdWidth,
            heightPx = vdHeight,
            densityDpi = vdDpi,
            initialFps = targetFps
        )

        val startRes = session.start()
        if (startRes.isFailure) {
            session.stop()
            _uiState.update {
                it.copy(androidLaunchNotice = "Embedded VirtualDisplay error: ${startRes.exceptionOrNull()?.message}")
            }
            return
        }

        val displayId = startRes.getOrThrow()
        activeEmbeddedSessions[sessionId] = session
        embeddedCollectors[sessionId] = scope.launch {
            session.state.collect { vdState ->
                _uiState.update { s ->
                    s.copy(embeddedSessions = s.embeddedSessions + (sessionId to vdState))
                }
            }
        }

        val compactLandscape = viewportHeightDp < 520f
        val z = nextZIndex++
        val offset = (_uiState.value.windows.size % 5) * 20f
        val win = DesktopWindow(
            id = "win-vd-$sessionId",
            kind = WindowKind.ANDROID_EMBEDDED,
            title = appLabel,
            xDp = 24f + offset,
            yDp = 16f + offset,
            widthDp = (viewportWidthDp * 0.68f).coerceIn(320f, 640f),
            heightDp = (viewportHeightDp * 0.78f).coerceIn(220f, 440f),
            maximized = compactLandscape,
            snapLayout = if (compactLandscape) SnapLayout.FULL else SnapLayout.NONE,
            zIndex = z,
            embeddedSessionId = sessionId
        )

        _uiState.update { s ->
            s.copy(
                windows = s.windows + win,
                startMenuOpen = false,
                startPowerMenuOpen = false,
                quickSettingsOpen = false,
                calendarFlyoutOpen = false,
                hiddenTrayOpen = false,
                taskViewOpen = false
            )
        }
        syncEmbeddedFocusAndThrottling()

        scope.launch {
            val activeKind = _uiState.value.privilegeSnapshot?.activeProvider?.kind ?: PrivilegeKind.STANDARD
            if (activeKind != PrivilegeKind.STANDARD) {
                val res = freeformHelper.launchPackageOnDisplay(
                    packageName = packageName,
                    activityName = activityName,
                    displayId = displayId,
                    forceUnrootedTestMode = _uiState.value.forceUnrootedTestMode
                )
                if (res.exitCode != 0) {
                    androidAppsRepo.launchAppOnDisplay(packageName, displayId).onFailure { err ->
                        session.setStatusDetail("Display #$displayId ready; launch blocked (${err.message}). Tap Pop Out for Freeform.")
                    }
                }
            } else {
                androidAppsRepo.launchAppOnDisplay(packageName, displayId).onFailure {
                    session.setStatusDetail("Display #$displayId (${session.state.value.encoderKind.label}) ready; launching 3rd-party apps inside VirtualDisplay requires Root/Shizuku. Tap Pop Out for ActivityOptions.")
                }
            }
        }
    }

    private fun stopEmbeddedSession(sessionId: String?) {
        if (sessionId.isNullOrBlank()) return
        embeddedCollectors.remove(sessionId)?.cancel()
        activeEmbeddedSessions.remove(sessionId)?.stop()
        _uiState.update { s -> s.copy(embeddedSessions = s.embeddedSessions - sessionId) }
    }

    private fun stopAllEmbeddedSessions() {
        embeddedCollectors.values.forEach { it.cancel() }
        embeddedCollectors.clear()
        activeEmbeddedSessions.values.forEach { it.stop() }
        activeEmbeddedSessions.clear()
        _uiState.update { s -> s.copy(embeddedSessions = emptyMap()) }
    }

    private fun syncEmbeddedFocusAndThrottling() {
        val state = _uiState.value
        val focusedId = state.windows.filterNot { it.minimized }.maxByOrNull { it.zIndex }?.id
        val configuredFps = state.personalization.embeddedTargetFps
        state.windows.forEach { win ->
            val sessionId = win.embeddedSessionId ?: return@forEach
            val session = activeEmbeddedSessions[sessionId] ?: return@forEach
            session.updateWindowFocusState(
                isFocused = win.id == focusedId && !win.minimized,
                isMinimized = win.minimized,
                configuredFps = configuredFps
            )
        }
    }

    fun openAndroidAppInfo(packageName: String) {
        androidAppsRepo.openAppInfo(packageName).onSuccess {
            dismissOverlays()
        }
    }

    fun togglePinAndroidApp(packageName: String) {
        updatePersonalization { p ->
            val next = p.pinnedAndroidPackages.toMutableSet()
            if (!next.add(packageName)) {
                next.remove(packageName)
            }
            p.copy(pinnedAndroidPackages = next)
        }
    }

    fun setStartMenuTab(tab: StartMenuTab) {
        _uiState.update { it.copy(startMenuTab = tab) }
    }

    fun setStartMenuFilter(filter: StartMenuFilter) {
        _uiState.update {
            val mappedTab = when (filter) {
                StartMenuFilter.ANDROID_APPS -> StartMenuTab.ANDROID_APPS
                StartMenuFilter.DESKTOP, StartMenuFilter.WORK_PINNED -> StartMenuTab.WINDOWS_SHELL
                StartMenuFilter.ALL -> it.startMenuTab
            }
            it.copy(startMenuFilter = filter, startMenuTab = mappedTab)
        }
    }

    fun setWebAppInstallerOpen(open: Boolean) {
        _uiState.update { it.copy(webAppInstallerOpen = open) }
    }

    fun installWebApp(shortcut: WebAppShortcut, openImmediately: Boolean = true) {
        updatePersonalization { p ->
            p.copy(webApps = (p.webApps.filterNot { it.id == shortcut.id } + shortcut))
        }
        _uiState.update { it.copy(webAppInstallerOpen = false) }
        if (openImmediately) {
            openWebApp(shortcut)
        }
    }

    fun removeWebApp(id: String) {
        updatePersonalization { p ->
            p.copy(webApps = p.webApps.filterNot { it.id == id })
        }
    }

    fun openWebApp(shortcut: WebAppShortcut) {
        val compactLandscape = viewportHeightDp < 520f
        val winId = "win-webapp-${shortcut.id}"
        _uiState.update { state ->
            val z = nextZIndex++
            val existing = state.windows.firstOrNull { it.id == winId }
            val updatedWindows = if (existing != null) {
                state.windows.map {
                    if (it.id == winId) it.copy(minimized = false, zIndex = z) else it
                }
            } else {
                val offset = (state.windows.size % 4) * 22f
                state.windows + DesktopWindow(
                    id = winId,
                    kind = WindowKind.BROWSER,
                    title = shortcut.name,
                    xDp = 24f + offset,
                    yDp = 16f + offset,
                    widthDp = (viewportWidthDp * 0.74f).coerceIn(320f, 700f),
                    heightDp = (viewportHeightDp * 0.82f).coerceIn(240f, 480f),
                    maximized = compactLandscape,
                    snapLayout = if (compactLandscape) SnapLayout.FULL else SnapLayout.NONE,
                    zIndex = z,
                    standaloneWebApp = shortcut
                )
            }
            state.copy(
                windows = updatedWindows,
                startMenuOpen = false,
                startPowerMenuOpen = false,
                quickSettingsOpen = false,
                calendarFlyoutOpen = false,
                hiddenTrayOpen = false,
                taskViewOpen = false
            )
        }
        syncEmbeddedFocusAndThrottling()
    }

    fun openFileInNotepad(file: File) {
        _uiState.update { it.copy(pendingNotepadFilePath = file.absolutePath) }
        openWindow(WindowKind.NOTEPAD)
    }

    fun clearPendingNotepadFile() {
        _uiState.update { it.copy(pendingNotepadFilePath = null) }
    }

    fun addExplorerTab(location: ExplorerLocation = ExplorerLocation.HOME) {
        val nextId = "tab-${System.currentTimeMillis()}"
        val rel = location.relPath ?: "Desktop"
        _uiState.update { state ->
            val nextTabs = state.explorerTabs + ExplorerTab(
                id = nextId,
                label = location.label,
                location = location,
                relPath = rel
            )
            state.copy(
                explorerTabs = nextTabs,
                activeExplorerTabIndex = nextTabs.lastIndex
            )
        }
        navigateExplorer(location, rel, pushHistory = false)
    }

    fun selectExplorerTab(index: Int) {
        val tab = _uiState.value.explorerTabs.getOrNull(index) ?: return
        _uiState.update { it.copy(activeExplorerTabIndex = index) }
        val explicitRel = if (tab.location == ExplorerLocation.PHONE_STORAGE) tab.phoneRelPath else tab.relPath
        navigateExplorer(tab.location, explicitRel, pushHistory = false)
    }

    fun closeExplorerTab(index: Int) {
        val tabs = _uiState.value.explorerTabs
        if (tabs.size <= 1 || index !in tabs.indices) return
        val nextTabs = tabs.toMutableList().apply { removeAt(index) }
        val currentIdx = _uiState.value.activeExplorerTabIndex
        val nextActive = when {
            currentIdx == index -> (index - 1).coerceAtLeast(0)
            currentIdx > index -> currentIdx - 1
            else -> currentIdx
        }.coerceIn(0, nextTabs.lastIndex)
        _uiState.update { it.copy(explorerTabs = nextTabs, activeExplorerTabIndex = nextActive) }
        val target = nextTabs[nextActive]
        val explicitRel = if (target.location == ExplorerLocation.PHONE_STORAGE) target.phoneRelPath else target.relPath
        navigateExplorer(target.location, explicitRel, pushHistory = false)
    }

    private fun isDesktopLayoutPackage(packageName: String): Boolean {
        val lower = packageName.lowercase()
        val keywords = listOf(
            "chrome", "browser", "firefox", "edge", "brave", "vivaldi", "opera",
            "docs", "sheets", "office", "slack", "teams", "notion", "obsidian", "code"
        )
        return keywords.any { lower.contains(it) }
    }

    // Phone Storage Permission
    fun refreshPhoneStorageStatus() {
        val granted = phoneStorage.hasAllFilesAccess()
        val prev = _uiState.value.hasPhoneStoragePermission
        _uiState.update {
            it.copy(
                hasPhoneStoragePermission = granted,
                externalStorageSummary = if (granted) {
                    "Full Phone Storage (D:) access granted"
                } else {
                    "Phone Storage restricted (tap Grant Access in D: or Settings)"
                }
            )
        }
        if (granted && (!prev || _uiState.value.explorerLocation == ExplorerLocation.PHONE_STORAGE)) {
            refreshExplorer()
        }
    }

    fun openPhoneStorageSettings() {
        phoneStorage.openAllFilesSettings()
    }

    private fun startHostBridge() {
        val result = hostBridgeDaemon.start()
        val token = hostBridgeDaemon.sessionTokenHex
        val masked = if (token.length >= 12) {
            "${token.take(6)}••••${token.takeLast(6)} (256-bit)"
        } else {
            "Session token active"
        }

        _uiState.update { state ->
            state.copy(
                hostBridgeRunning = result.isSuccess && hostBridgeDaemon.isRunning(),
                hostBridgeSocketPath = hostBridgeDaemon.socketFile.absolutePath,
                hostBridgeTokenPreview = masked,
                hostBridgeLog = state.hostBridgeLog + if (result.isSuccess) {
                    "Daemon listening on ${hostBridgeDaemon.socketFile.absolutePath}"
                } else {
                    "Daemon start error: ${result.exceptionOrNull()?.message}"
                }
            )
        }

        scope.launch {
            hostBridgeClient.call("process.fix_limits").onSuccess { json ->
                val guide = json.optJSONObject("result")?.optString("guideText").orEmpty()
                if (guide.isNotEmpty()) {
                    _uiState.update { it.copy(phantomProcessGuide = guide) }
                }
            }
        }
    }

    private fun startTelemetryPolling() {
        telemetryJob?.cancel()
        telemetryJob = scope.launch {
            while (isActive) {
                val snapshot = runCatching { TelemetryCollector.collect(appContext) }.getOrNull()
                if (snapshot != null) {
                    val usedRatio = if (snapshot.totalRamMb > 0L) {
                        ((snapshot.totalRamMb - snapshot.availableRamMb).toFloat() / snapshot.totalRamMb.toFloat())
                            .coerceIn(0f, 1f)
                    } else {
                        0f
                    }
                    val usedBytes = workspaceFs.usedWorkspaceBytes()
                    val lowRam = snapshot.availableRamMb in 1L until LOW_RAM_WARNING_MB
                    _uiState.update { state ->
                        val nextHistory = (state.ramHistory + usedRatio).takeLast(24)
                        state.copy(
                            telemetry = snapshot,
                            isLowMemoryWarning = lowRam,
                            ramHistory = nextHistory,
                            workspaceUsedBytes = usedBytes,
                            notifications = buildNotifications(state.profile, snapshot)
                        )
                    }
                }
                delay(2_500L)
            }
        }
    }

    private fun buildNotifications(
        profile: DeviceProfile?,
        telemetry: TelemetrySnapshot?
    ): List<AeroNotification> {
        val list = mutableListOf<AeroNotification>()
        val freeMb = telemetry?.freeStorageMb ?: profile?.freeInternalStorageMb ?: Long.MAX_VALUE
        if (freeMb in 0L until StorageFormatter.LOW_STORAGE_THRESHOLD_MB) {
            list.add(
                AeroNotification(
                    id = "low-storage",
                    title = "Low Internal Storage",
                    detail = "Only ${StorageFormatter.formatMb(freeMb)} free on internal storage (< 20.0 GiB).",
                    severity = NotificationSeverity.WARNING
                )
            )
        }
        val freeRamMb = telemetry?.availableRamMb ?: Long.MAX_VALUE
        if (freeRamMb in 1L until LOW_RAM_WARNING_MB) {
            list.add(
                AeroNotification(
                    id = "low-ram",
                    title = "Low Free Memory (< 1024 MiB)",
                    detail = "Only ${StorageFormatter.formatMb(freeRamMb)} RAM free. Unfocused windows are auto-throttled to 5 fps.",
                    severity = NotificationSeverity.WARNING
                )
            )
        }
        if (profile?.needsPhantomProcessNotice == true) {
            list.add(
                AeroNotification(
                    id = "phantom-process",
                    title = "Background Process Limit Advisory",
                    detail = "Android ${profile.androidRelease} non-root: view Phantom Process Killer mitigation in Settings -> Privacy & security.",
                    severity = NotificationSeverity.INFO
                )
            )
        }
        if (list.isEmpty()) {
            list.add(
                AeroNotification(
                    id = "all-clear",
                    title = "System Healthy",
                    detail = "AeroDesk desktop shell and local Host Bridge are running normally.",
                    severity = NotificationSeverity.INFO
                )
            )
        }
        return list
    }

    private fun loadRuntimeManifest() {
        scope.launch(Dispatchers.IO) {
            runCatching {
                appContext.assets.open("packs.json").bufferedReader().use { it.readText() }
            }.mapCatching { raw ->
                packManager.parseManifest(raw)
            }.onSuccess { manifest ->
                val stateMap = manifest.packs.associate { p ->
                    p.id to packManager.getPackState(appContext, p.id)
                }
                val versions = manifest.packs.mapNotNull { p ->
                    packManager.getInstalledVersion(appContext, p.id)?.let { p.id to it }
                }.toMap()
                _uiState.update {
                    it.copy(
                        packManifest = manifest,
                        manifestError = null,
                        packStates = stateMap,
                        packInstalledVersions = versions
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(manifestError = err.message ?: "Failed to load packs.json")
                }
            }
        }
    }

    fun refreshPackStates() {
        val manifest = _uiState.value.packManifest ?: return
        val updated = manifest.packs.associate { p ->
            p.id to packManager.getPackState(appContext, p.id)
        }
        val versions = manifest.packs.mapNotNull { p ->
            packManager.getInstalledVersion(appContext, p.id)?.let { p.id to it }
        }.toMap()
        _uiState.update { state ->
            val cleanedMsgs = state.packStatusMessages.filterNot { (id, msg) ->
                updated[id] == PackInstallState.INSTALLED && msg.contains("cancelled", ignoreCase = true)
            }
            val syncedPackUpdates = state.updateState.packUpdates.map { entry ->
                val inst = updated[entry.pack.id] == PackInstallState.INSTALLED
                val instVer = versions[entry.pack.id]
                val updAvail = inst && !entry.isPlaceholder && entry.pack.version.isNotBlank() &&
                    (instVer.isNullOrBlank() || instVer != entry.pack.version)
                entry.copy(
                    installed = inst,
                    installedVersion = instVer,
                    updateAvailable = updAvail
                )
            }
            state.copy(
                packStates = updated,
                packInstalledVersions = versions,
                packStatusMessages = cleanedMsgs,
                updateState = state.updateState.copy(packUpdates = syncedPackUpdates)
            )
        }
    }

    fun repairPack(pack: RuntimePack) {
        updatePack(pack)
    }

    fun downloadAndVerifyPack(pack: RuntimePack) {
        var queuePosition = -1
        var alreadyActive = false
        synchronized(packQueueLock) {
            if (_uiState.value.activePackDownloadId == pack.id) {
                alreadyActive = true
            } else if (packDownloadQueue.any { it.id == pack.id }) {
                queuePosition = packDownloadQueue.indexOfFirst { it.id == pack.id } + 1
            } else {
                packDownloadQueue.addLast(pack)
                queuePosition = packDownloadQueue.size
            }
            _uiState.update { it.copy(queuedPackIds = packDownloadQueue.map { p -> p.id }) }
        }
        if (alreadyActive) return

        val activeId = _uiState.value.activePackDownloadId
        if (activeId != null && queuePosition > 0) {
            val msg = "Queued (#$queuePosition) — waiting for $activeId..."
            AeroDiagnostics.logInfo(LogCategory.PACK_MANAGER, "${pack.id}: $msg")
            _uiState.update {
                it.copy(packStatusMessages = it.packStatusMessages + (pack.id to msg))
            }
        }
        ensurePackQueueWorkerRunning()
    }

    private fun ensurePackQueueWorkerRunning() {
        synchronized(packQueueLock) {
            if (packQueueJob?.isActive == true) return
            packQueueJob = scope.launch(Dispatchers.IO) {
                while (true) {
                    val nextPack = synchronized(packQueueLock) {
                        val p = packDownloadQueue.removeFirstOrNull()
                        _uiState.update {
                            it.copy(
                                queuedPackIds = packDownloadQueue.map { item -> item.id },
                                activePackDownloadId = p?.id
                            )
                        }
                        p
                    } ?: break

                    val cancelFlag = AtomicBoolean(false)
                    packCancelFlags[nextPack.id] = cancelFlag

                    try {
                        _uiState.update {
                            it.copy(
                                packStatusMessages = it.packStatusMessages + (nextPack.id to "Checking storage & manifest...")
                            )
                        }
                        val dl = packManager.downloadPack(
                            context = appContext,
                            pack = nextPack,
                            isCancelled = { cancelFlag.get() },
                            onProgress = { progress ->
                                _uiState.update { s ->
                                    s.copy(packProgress = s.packProgress + (nextPack.id to progress))
                                }
                            },
                            onLog = { level, msg ->
                                val lvl = when (level) {
                                    "ERROR" -> LogLevel.ERROR
                                    "WARN" -> LogLevel.WARN
                                    else -> LogLevel.INFO
                                }
                                AeroDiagnostics.log(LogCategory.PACK_MANAGER, lvl, msg)
                            }
                        )
                        if (dl.success) {
                            val install = packManager.installDownloadedPack(
                                context = appContext,
                                pack = nextPack,
                                onProgress = { progress ->
                                    _uiState.update { s ->
                                        s.copy(packProgress = s.packProgress + (nextPack.id to progress))
                                    }
                                }
                            )
                            AeroDiagnostics.log(
                                LogCategory.PACK_MANAGER,
                                if (install.success) LogLevel.INFO else LogLevel.ERROR,
                                install.message
                            )
                            _uiState.update { s ->
                                val nextCards = if (install.success) {
                                    s.backendCards.map { card ->
                                        val matchesPack = (nextPack.id == LinuxDevBackend.PACK_ID && card.backend.id == "linux-dev") ||
                                            (nextPack.id == WineBackend.PACK_ID && card.backend.id == "wine-desktop")
                                        if (matchesPack) card.copy(lastLaunchMessage = null) else card
                                    }
                                } else s.backendCards
                                s.copy(
                                    packStatusMessages = s.packStatusMessages + (nextPack.id to install.message),
                                    packProgress = s.packProgress - nextPack.id,
                                    backendCards = nextCards
                                )
                            }
                        } else {
                            _uiState.update { s ->
                                s.copy(
                                    packStatusMessages = s.packStatusMessages + (nextPack.id to dl.message),
                                    packProgress = s.packProgress - nextPack.id
                                )
                            }
                        }
                    } catch (t: Throwable) {
                        val errMsg = "Pack download error: ${t.message ?: t::class.java.simpleName}"
                        AeroDiagnostics.logError(LogCategory.PACK_MANAGER, "${nextPack.id}: $errMsg")
                        _uiState.update { s ->
                            s.copy(
                                packStatusMessages = s.packStatusMessages + (nextPack.id to errMsg),
                                packProgress = s.packProgress - nextPack.id
                            )
                        }
                    } finally {
                        packCancelFlags.remove(nextPack.id)
                        synchronized(packQueueLock) {
                            _uiState.update { it.copy(activePackDownloadId = null) }
                        }
                        refreshPackStates()
                        refreshBackendCardsOnly()
                    }
                }
            }
        }
    }

    fun cancelPackDownload(packId: String) {
        var removedFromQueue = false
        synchronized(packQueueLock) {
            removedFromQueue = packDownloadQueue.removeAll { it.id == packId }
            if (removedFromQueue) {
                _uiState.update {
                    it.copy(
                        queuedPackIds = packDownloadQueue.map { p -> p.id },
                        packStatusMessages = it.packStatusMessages + (packId to "Removed from download queue.")
                    )
                }
            }
        }
        if (!removedFromQueue) {
            packCancelFlags[packId]?.set(true)
        }
    }

    fun importLocalPackArchive(pack: RuntimePack, uri: Uri, optionalSha256: String? = null) {
        scope.launch(Dispatchers.IO) {
            try {
                val fileName = resolveDisplayName(uri)
                _uiState.update {
                    it.copy(
                        packStatusMessages = it.packStatusMessages + (pack.id to "Importing '$fileName'...")
                    )
                }
                val res = packManager.importLocalPack(
                    context = appContext,
                    inputStreamFactory = { appContext.contentResolver.openInputStream(uri) },
                    originalFileName = fileName,
                    pack = pack,
                    expectedSha256Override = optionalSha256,
                    onProgress = { progress ->
                        _uiState.update { s ->
                            s.copy(packProgress = s.packProgress + (pack.id to progress))
                        }
                    }
                )
                AeroDiagnostics.log(
                    LogCategory.PACK_MANAGER,
                    if (res.success) LogLevel.INFO else LogLevel.ERROR,
                    res.message
                )
                _uiState.update { s ->
                    val nextCards = if (res.success) {
                        s.backendCards.map { card ->
                            val matchesPack = (pack.id == LinuxDevBackend.PACK_ID && card.backend.id == "linux-dev") ||
                                (pack.id == WineBackend.PACK_ID && card.backend.id == "wine-desktop")
                            if (matchesPack) card.copy(lastLaunchMessage = null) else card
                        }
                    } else s.backendCards
                    s.copy(
                        packStatusMessages = s.packStatusMessages + (pack.id to res.message),
                        packProgress = s.packProgress - pack.id,
                        backendCards = nextCards
                    )
                }
            } catch (t: Throwable) {
                val msg = "Import error: ${t.message ?: t::class.java.simpleName}"
                AeroDiagnostics.logError(LogCategory.PACK_MANAGER, msg)
                _uiState.update { s ->
                    s.copy(
                        packStatusMessages = s.packStatusMessages + (pack.id to msg),
                        packProgress = s.packProgress - pack.id
                    )
                }
            } finally {
                refreshPackStates()
                refreshBackendCardsOnly()
            }
        }
    }

    fun checkForUpdates(manual: Boolean) {
        if (_uiState.value.updateState.checking) return
        scope.launch(Dispatchers.IO) {
            _uiState.update {
                it.copy(updateState = it.updateState.copy(checking = true, error = null))
            }
            val s = _uiState.value
            val installedIds = s.packStates.filterValues { it == PackInstallState.INSTALLED }.keys
            val res = updater.checkForUpdates(
                currentVersionName = BuildConfig.VERSION_NAME,
                includePrereleases = s.personalization.includePrereleases,
                bundledManifest = s.packManifest,
                installedVersions = s.packInstalledVersions,
                installedPackIds = installedIds,
                etagApp = s.personalization.updateEtagApp,
                etagPacks = s.personalization.updateEtagPacks,
                cachedAppUpdate = s.updateState.appUpdate,
                cachedPackUpdates = s.updateState.packUpdates
            )
            updatePersonalization { p ->
                p.copy(
                    lastUpdateCheckMs = res.checkedAtMs,
                    updateEtagApp = res.updatedEtagApp,
                    updateEtagPacks = res.updatedEtagPacks
                )
            }
            _uiState.update { cur ->
                cur.copy(
                    updateState = cur.updateState.copy(
                        checking = false,
                        appUpdate = res.appUpdate,
                        packUpdates = res.packUpdates,
                        error = if (manual) res.error else cur.updateState.error,
                        lastCheckedMs = res.checkedAtMs
                    )
                )
            }
        }
    }

    fun downloadAndInstallAppUpdate(update: AppUpdateInfo) {
        val cancelFlag = AtomicBoolean(false)
        appUpdateCancelFlag = cancelFlag
        scope.launch(Dispatchers.IO) {
            _uiState.update {
                it.copy(
                    updateState = it.updateState.copy(
                        installStatus = "Downloading ${update.apkName}...",
                        unknownSourcesNeeded = false
                    )
                )
            }
            val dlResult = updater.downloadAndVerifyApk(
                update = update,
                isCancelled = { cancelFlag.get() },
                onProgress = { progress ->
                    _uiState.update {
                        it.copy(updateState = it.updateState.copy(apkDownloadProgress = progress))
                    }
                }
            )
            appUpdateCancelFlag = null
            dlResult.onSuccess { (file, sha) ->
                _uiState.update {
                    it.copy(
                        updateState = it.updateState.copy(
                            apkDownloadProgress = null,
                            downloadedApkPath = file.absolutePath,
                            downloadedApkSha256 = sha,
                            installStatus = "Verified! Starting installer..."
                        )
                    )
                }
                val provider = _uiState.value.privilegeSnapshot?.activeProvider ?: StandardProvider()
                val outcome = updater.installVerifiedApk(file, provider)
                _uiState.update {
                    it.copy(
                        updateState = it.updateState.copy(
                            installStatus = outcome.message,
                            unknownSourcesNeeded = outcome.needsUnknownSourcesPermission
                        )
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        updateState = it.updateState.copy(
                            apkDownloadProgress = null,
                            installStatus = err.message ?: "Update download failed."
                        )
                    )
                }
            }
        }
    }

    fun installDownloadedAppUpdate() {
        val path = _uiState.value.updateState.downloadedApkPath ?: return
        scope.launch(Dispatchers.IO) {
            val provider = _uiState.value.privilegeSnapshot?.activeProvider ?: StandardProvider()
            val outcome = updater.installVerifiedApk(File(path), provider)
            _uiState.update {
                it.copy(
                    updateState = it.updateState.copy(
                        installStatus = outcome.message,
                        unknownSourcesNeeded = outcome.needsUnknownSourcesPermission
                    )
                )
            }
        }
    }

    fun cancelAppUpdateDownload() {
        appUpdateCancelFlag?.set(true)
    }

    fun openUrlInBrowser(url: String) {
        val isLocal = browserController.isLocalHostUrl(url)
        browserController.openUrl(
            rawUrl = url,
            desktopSite = !isLocal,
            zoomPercent = 100,
            collapseBookmarksIfLocal = true
        )
        openWindow(WindowKind.BROWSER)
    }

    fun clearPendingBrowserUrl() {
        _uiState.update { it.copy(pendingBrowserUrl = null) }
    }

    fun openUrlExternal(url: String) {
        runCatching {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(intent)
        }.onFailure { err ->
            appendBackendLog("Could not open external browser: ${err.message}")
        }
    }

    fun deletePack(packId: String) {
        scope.launch(Dispatchers.IO) {
            if (packId == LinuxDevBackend.PACK_ID) {
                val linuxBackend = backends.filterIsInstance<LinuxDevBackend>().firstOrNull()
                val installedDir = packManager.getInstalledPackDir(appContext, packId)
                if (linuxBackend != null && installedDir != null) {
                    appendBackendLog("Stopping code-server and unmounting mounts before deleting $packId...")
                    runCatching { linuxBackend.stopAndUnmountRootfs(installedDir) { appendBackendLog(it) } }
                }
            } else if (packId == WineBackend.PACK_ID) {
                val wineBackend = backends.filterIsInstance<WineBackend>().firstOrNull()
                val installedDir = packManager.getInstalledPackDir(appContext, packId)
                if (wineBackend != null && installedDir != null) {
                    appendBackendLog("Stopping Wine Desktop and unmounting mounts before deleting $packId...")
                    runCatching { wineBackend.stopAndUnmountRootfs(installedDir) { appendBackendLog(it) } }
                }
                // Keep Xlorie singleton alive on :0; only clear mapped window state
                _uiState.update {
                    it.copy(
                        x11Windows = emptyList(),
                        focusedX11WindowId = null,
                        x11ForceShowSurface = false,
                        activeWineLabel = null,
                        x11Status = nativeX11Engine.status.value
                    )
                }
            }
            packManager.deletePack(appContext, packId)
            _uiState.update { s ->
                s.copy(
                    packStatusMessages = s.packStatusMessages + (packId to "Deleted pack and staging archives."),
                    backendCards = s.backendCards.map { card ->
                        val matchesPack = (packId == LinuxDevBackend.PACK_ID && card.backend.id == "linux-dev") ||
                            (packId == WineBackend.PACK_ID && card.backend.id == "wine-desktop")
                        if (matchesPack) card.copy(running = false, lastLaunchMessage = null) else card
                    }
                )
            }
            refreshPackStates()
            refreshBackendCardsOnly()
        }
    }

    private fun resolveDisplayName(uri: Uri): String {
        runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) {
                            val name = cursor.getString(idx)
                            if (!name.isNullOrBlank()) return name
                        }
                    }
                }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "pack.tar.gz"
    }

    fun refreshProfile() {
        scope.launch {
            refreshProfileAwait()
        }
    }

    private fun refreshBackendCardsOnly() {
        val profile = _uiState.value.profile ?: return
        scope.launch {
            val cards = backends.map { backend ->
                val prev = _uiState.value.backendCards.firstOrNull { it.backend.id == backend.id }
                val prepared = runCatching { backend.prepare(profile) }.getOrNull()
                BackendCardState(
                    backend = backend,
                    supported = backend.supports(profile),
                    running = backend.isRunning(),
                    prepareResult = prepared,
                    lastLaunchMessage = prev?.lastLaunchMessage
                )
            }
            _uiState.update { it.copy(backendCards = cards) }
        }
    }

    fun recheckPrivilege() {
        refreshProfile()
    }

    fun setForceUnrootedTestMode(enabled: Boolean) {
        _uiState.update { it.copy(forceUnrootedTestMode = enabled) }
        refreshProfile()
    }

    fun setHostBridgeShellExecEnabled(enabled: Boolean) {
        hostBridgeDaemon.setShellExecEnabled(enabled)
        _uiState.update { state ->
            state.copy(
                hostBridgeShellExecEnabled = enabled,
                hostBridgeLog = (state.hostBridgeLog + "shell.exec ${if (enabled) "ENABLED" else "DISABLED"}")
                    .takeLast(20)
            )
        }
    }

    fun runHostBridgeRpcTest(method: String, params: JSONObject = JSONObject()) {
        scope.launch {
            val result = hostBridgeClient.call(method, params)
            val entry = result.fold(
                onSuccess = { json -> "$method -> $json" },
                onFailure = { err -> "$method FAILED: ${err.message}" }
            )
            _uiState.update { state ->
                state.copy(hostBridgeLog = (state.hostBridgeLog + entry).takeLast(20))
            }
        }
    }

    // Personalization updates
    fun updatePersonalization(transform: (PersonalizationState) -> PersonalizationState) {
        _uiState.update { state ->
            val updated = transform(state.personalization)
            personalizationPrefs.save(updated)
            state.copy(personalization = updated)
        }
    }

    fun importCustomWallpaper(uri: Uri) {
        scope.launch(Dispatchers.IO) {
            personalizationPrefs.importCustomWallpaper(uri).onSuccess { path ->
                updatePersonalization {
                    it.copy(
                        wallpaperPreset = WallpaperPreset.CUSTOM_IMAGE,
                        customWallpaperPath = path
                    )
                }
            }
        }
    }

    fun importAvatar(uri: Uri) {
        scope.launch(Dispatchers.IO) {
            personalizationPrefs.importAvatar(uri).onSuccess { path ->
                updatePersonalization { it.copy(avatarPath = path) }
            }
        }
    }

    // Desktop icons & sorting
    fun refreshDesktopFolders() {
        val entries = workspaceFs.list("Desktop").getOrDefault(emptyList())
        _uiState.update { state ->
            state.copy(desktopFolders = sortEntries(entries, state.desktopSortMode))
        }
    }

    fun setDesktopSortMode(mode: DesktopSortMode) {
        _uiState.update { state ->
            state.copy(
                desktopSortMode = mode,
                desktopFolders = sortEntries(state.desktopFolders, mode)
            )
        }
    }

    fun selectDesktopItem(id: String?) {
        _uiState.update { it.copy(selectedDesktopId = id) }
    }

    fun createDesktopFolder(name: String) {
        workspaceFs.createFolder("Desktop", name).onSuccess {
            refreshDesktopFolders()
            if (_uiState.value.explorerLocation == ExplorerLocation.DESKTOP) {
                refreshExplorer()
            }
        }
    }

    fun createDesktopTextDocument(baseName: String = "New Text Document.txt") {
        val dir = workspaceFs.resolveSafe("Desktop") ?: return
        var target = File(dir, baseName)
        var counter = 2
        while (target.exists() && counter < 50) {
            val stem = baseName.substringBeforeLast('.')
            val ext = baseName.substringAfterLast('.', "txt")
            target = File(dir, "$stem ($counter).$ext")
            counter++
        }
        runCatching { target.writeText("", Charsets.UTF_8) }.onSuccess {
            refreshDesktopFolders()
            if (_uiState.value.explorerLocation == ExplorerLocation.DESKTOP) {
                refreshExplorer()
            }
            openFileInNotepad(target)
        }
    }

    // Flyouts, Start Menu, Task View, Lock Screen
    fun toggleStartMenu(focusSearch: Boolean = false) {
        _uiState.update {
            val nextOpen = if (focusSearch && !it.startMenuOpen) true else !it.startMenuOpen
            it.copy(
                startMenuOpen = nextOpen,
                win32Focused = if (nextOpen) false else it.win32Focused,
                startSearchFocused = focusSearch && nextOpen,
                startPowerMenuOpen = false,
                quickSettingsOpen = false,
                calendarFlyoutOpen = false,
                hiddenTrayOpen = false,
                taskViewOpen = false
            )
        }
    }

    fun setStartSearchQuery(query: String) {
        _uiState.update { it.copy(startSearchQuery = query) }
    }

    fun toggleStartAllApps() {
        _uiState.update { it.copy(startShowAllApps = !it.startShowAllApps) }
    }

    fun toggleStartPowerMenu() {
        _uiState.update { it.copy(startPowerMenuOpen = !it.startPowerMenuOpen) }
    }

    fun toggleTaskView() {
        _uiState.update {
            it.copy(
                taskViewOpen = !it.taskViewOpen,
                win32Focused = if (!it.taskViewOpen) false else it.win32Focused,
                startMenuOpen = false,
                quickSettingsOpen = false,
                calendarFlyoutOpen = false,
                hiddenTrayOpen = false
            )
        }
    }

    fun toggleQuickSettings() {
        _uiState.update {
            it.copy(
                quickSettingsOpen = !it.quickSettingsOpen,
                startMenuOpen = false,
                calendarFlyoutOpen = false,
                hiddenTrayOpen = false,
                taskViewOpen = false
            )
        }
    }

    fun toggleCalendarFlyout() {
        _uiState.update {
            it.copy(
                calendarFlyoutOpen = !it.calendarFlyoutOpen,
                startMenuOpen = false,
                quickSettingsOpen = false,
                hiddenTrayOpen = false,
                taskViewOpen = false
            )
        }
    }

    fun toggleHiddenTray() {
        _uiState.update {
            it.copy(
                hiddenTrayOpen = !it.hiddenTrayOpen,
                startMenuOpen = false,
                quickSettingsOpen = false,
                calendarFlyoutOpen = false,
                taskViewOpen = false
            )
        }
    }

    fun dismissOverlays() {
        _uiState.update {
            it.copy(
                startMenuOpen = false,
                startSearchFocused = false,
                startPowerMenuOpen = false,
                quickSettingsOpen = false,
                calendarFlyoutOpen = false,
                hiddenTrayOpen = false,
                taskViewOpen = false,
                selectedDesktopId = null
            )
        }
    }

    fun lockScreen() {
        dismissOverlays()
        _uiState.update { it.copy(isLocked = true) }
    }

    fun unlockScreen() {
        _uiState.update { it.copy(isLocked = false) }
    }

    fun restartShell() {
        stopAllEmbeddedSessions()
        _uiState.update {
            it.copy(
                windows = emptyList(),
                startMenuOpen = false,
                startPowerMenuOpen = false,
                taskViewOpen = false,
                quickSettingsOpen = false,
                calendarFlyoutOpen = false,
                hiddenTrayOpen = false
            )
        }
        refreshDesktopFolders()
        refreshAndroidApps()
        refreshProfile()
    }

    fun exitAeroDesk() {
        onRequestExit()
    }

    // Window Management
    fun openWindow(
        kind: WindowKind,
        explorerTarget: ExplorerLocation? = null,
        explorerRelPath: String? = null,
        settingsCategory: SettingsCategory? = null
    ) {
        if (kind == WindowKind.EXPLORER && explorerTarget != null) {
            navigateExplorer(explorerTarget, explorerRelPath, pushHistory = true)
        }
        if (kind == WindowKind.SETTINGS && settingsCategory != null) {
            _uiState.update { it.copy(settingsCategory = settingsCategory) }
        }

        _uiState.update { state ->
            val z = nextZIndex++
            val existing = if (kind == WindowKind.ANDROID_EMBEDDED) {
                null
            } else if (kind == WindowKind.BROWSER) {
                state.windows.firstOrNull { it.kind == WindowKind.BROWSER && it.standaloneWebApp == null }
            } else {
                state.windows.firstOrNull { it.kind == kind }
            }
            val updatedTitle = when {
                kind == WindowKind.EXPLORER && explorerTarget != null -> explorerTarget.label
                else -> kind.defaultTitle
            }

            val updatedWindows = if (existing != null) {
                state.windows.map {
                    if (it.id == existing.id) {
                        it.copy(title = updatedTitle, minimized = false, zIndex = z)
                    } else {
                        it
                    }
                }
            } else {
                val offset = (state.windows.size % 5) * 24f
                val defaultW = (viewportWidthDp * 0.80f).coerceIn(320f, (viewportWidthDp - 24f).coerceAtLeast(320f))
                val defaultH = (viewportHeightDp * 0.82f).coerceIn(220f, (viewportHeightDp - 24f).coerceAtLeast(220f))
                val maxX = (viewportWidthDp - defaultW).coerceAtLeast(0f)
                val maxY = (viewportHeightDp - defaultH).coerceAtLeast(0f)
                val created = DesktopWindow(
                    id = "win-${kind.name.lowercase()}",
                    kind = kind,
                    title = updatedTitle,
                    xDp = (18f + offset).coerceIn(0f, maxX),
                    yDp = (12f + offset * 0.75f).coerceIn(0f, maxY),
                    widthDp = defaultW,
                    heightDp = defaultH,
                    maximized = false,
                    snapLayout = SnapLayout.NONE,
                    zIndex = z
                )
                state.windows + created
            }

            val recEntry = RecommendedItem(
                title = updatedTitle,
                subtitle = if (kind == WindowKind.EXPLORER) "File Explorer" else "AeroDesk App",
                windowKind = kind,
                explorerLocation = explorerTarget
            )
            val updatedRecommended = (listOf(recEntry) + state.recommendedItems
                .filterNot { it.title == recEntry.title }).take(5)

            state.copy(
                windows = updatedWindows,
                recommendedItems = updatedRecommended,
                win32Focused = false,
                startMenuOpen = false,
                startPowerMenuOpen = false,
                quickSettingsOpen = false,
                calendarFlyoutOpen = false,
                hiddenTrayOpen = false,
                taskViewOpen = false,
                allMinimizedBeforeShowDesktop = false
            )
        }
        syncEmbeddedFocusAndThrottling()
    }

    fun openWorkspaceFolderInExplorer(relPath: String) {
        val loc = when {
            relPath == "Desktop" || relPath.startsWith("Desktop/") -> ExplorerLocation.DESKTOP
            relPath == "Downloads" || relPath.startsWith("Downloads/") -> ExplorerLocation.DOWNLOADS
            relPath == "Documents" || relPath.startsWith("Documents/") -> ExplorerLocation.DOCUMENTS
            relPath == "Pictures" || relPath.startsWith("Pictures/") -> ExplorerLocation.PICTURES
            relPath == "RecycleBin" || relPath.startsWith("RecycleBin/") -> ExplorerLocation.RECYCLE_BIN
            else -> ExplorerLocation.DESKTOP
        }
        openWindow(WindowKind.EXPLORER, explorerTarget = loc, explorerRelPath = relPath)
    }

    fun focusOrToggleWindowFromTaskbar(kind: WindowKind) {
        val existing = _uiState.value.windows.firstOrNull { it.kind == kind }
        if (existing == null) {
            openWindow(kind)
            return
        }
        val topVisible = _uiState.value.windows
            .filterNot { it.minimized }
            .maxByOrNull { it.zIndex }
        if (!existing.minimized && topVisible?.id == existing.id) {
            toggleMinimize(existing.id)
        } else {
            focusWindow(existing.id)
        }
    }

    fun focusWindow(id: String) {
        val z = nextZIndex++
        _uiState.update { state ->
            state.copy(
                win32Focused = false,
                windows = state.windows.map {
                    if (it.id == id) it.copy(minimized = false, zIndex = z) else it
                },
                startMenuOpen = false,
                quickSettingsOpen = false,
                calendarFlyoutOpen = false,
                hiddenTrayOpen = false,
                taskViewOpen = false
            )
        }
        syncEmbeddedFocusAndThrottling()
    }

    fun closeWindow(id: String) {
        val win = _uiState.value.windows.firstOrNull { it.id == id }
        stopEmbeddedSession(win?.embeddedSessionId)
        if (win?.kind == WindowKind.BROWSER && win.standaloneWebApp == null) {
            browserController.destroyAllTabs()
        }
        _uiState.update { state ->
            state.copy(windows = state.windows.filterNot { it.id == id })
        }
        syncEmbeddedFocusAndThrottling()
    }

    fun closeAllWindows() {
        stopAllEmbeddedSessions()
        browserController.destroyAllTabs()
        _uiState.update { it.copy(windows = emptyList(), taskViewOpen = false) }
    }

    fun toggleMinimize(id: String) {
        _uiState.update { state ->
            state.copy(
                windows = state.windows.map {
                    if (it.id == id) it.copy(minimized = !it.minimized) else it
                }
            )
        }
        syncEmbeddedFocusAndThrottling()
    }

    fun toggleMaximize(id: String) {
        val z = nextZIndex++
        _uiState.update { state ->
            state.copy(
                windows = state.windows.map {
                    if (it.id == id) {
                        val nextMax = !it.maximized
                        it.copy(
                            maximized = nextMax,
                            snapLayout = if (nextMax) SnapLayout.FULL else SnapLayout.NONE,
                            minimized = false,
                            zIndex = z
                        )
                    } else {
                        it
                    }
                }
            )
        }
        syncEmbeddedFocusAndThrottling()
    }

    fun snapWindow(id: String, layout: SnapLayout, workW: Float, workH: Float) {
        val z = nextZIndex++
        _uiState.update { state ->
            state.copy(
                windows = state.windows.map { win ->
                    if (win.id != id) return@map win
                    when (layout) {
                        SnapLayout.FULL -> win.copy(
                            maximized = true,
                            snapLayout = SnapLayout.FULL,
                            minimized = false,
                            zIndex = z
                        )
                        SnapLayout.LEFT_HALF -> win.copy(
                            maximized = false,
                            snapLayout = SnapLayout.LEFT_HALF,
                            xDp = 0f,
                            yDp = 0f,
                            widthDp = (workW / 2f).coerceAtLeast(260f),
                            heightDp = workH.coerceAtLeast(200f),
                            minimized = false,
                            zIndex = z
                        )
                        SnapLayout.RIGHT_HALF -> {
                            val w = (workW / 2f).coerceAtLeast(260f)
                            win.copy(
                                maximized = false,
                                snapLayout = SnapLayout.RIGHT_HALF,
                                xDp = (workW - w).coerceAtLeast(0f),
                                yDp = 0f,
                                widthDp = w,
                                heightDp = workH.coerceAtLeast(200f),
                                minimized = false,
                                zIndex = z
                            )
                        }
                        SnapLayout.LEFT_60 -> win.copy(
                            maximized = false,
                            snapLayout = SnapLayout.LEFT_60,
                            xDp = 0f,
                            yDp = 0f,
                            widthDp = (workW * 0.60f).coerceAtLeast(260f),
                            heightDp = workH.coerceAtLeast(200f),
                            minimized = false,
                            zIndex = z
                        )
                        SnapLayout.RIGHT_40 -> {
                            val w = (workW * 0.40f).coerceAtLeast(260f)
                            win.copy(
                                maximized = false,
                                snapLayout = SnapLayout.RIGHT_40,
                                xDp = (workW - w).coerceAtLeast(0f),
                                yDp = 0f,
                                widthDp = w,
                                heightDp = workH.coerceAtLeast(200f),
                                minimized = false,
                                zIndex = z
                            )
                        }
                        SnapLayout.TOP_LEFT -> win.copy(
                            maximized = false,
                            snapLayout = SnapLayout.TOP_LEFT,
                            xDp = 0f,
                            yDp = 0f,
                            widthDp = (workW / 2f).coerceAtLeast(260f),
                            heightDp = (workH / 2f).coerceAtLeast(180f),
                            minimized = false,
                            zIndex = z
                        )
                        SnapLayout.TOP_RIGHT -> {
                            val w = (workW / 2f).coerceAtLeast(260f)
                            win.copy(
                                maximized = false,
                                snapLayout = SnapLayout.TOP_RIGHT,
                                xDp = (workW - w).coerceAtLeast(0f),
                                yDp = 0f,
                                widthDp = w,
                                heightDp = (workH / 2f).coerceAtLeast(180f),
                                minimized = false,
                                zIndex = z
                            )
                        }
                        SnapLayout.BOTTOM_LEFT -> {
                            val h = (workH / 2f).coerceAtLeast(180f)
                            win.copy(
                                maximized = false,
                                snapLayout = SnapLayout.BOTTOM_LEFT,
                                xDp = 0f,
                                yDp = (workH - h).coerceAtLeast(0f),
                                widthDp = (workW / 2f).coerceAtLeast(260f),
                                heightDp = h,
                                minimized = false,
                                zIndex = z
                            )
                        }
                        SnapLayout.BOTTOM_RIGHT -> {
                            val w = (workW / 2f).coerceAtLeast(260f)
                            val h = (workH / 2f).coerceAtLeast(180f)
                            win.copy(
                                maximized = false,
                                snapLayout = SnapLayout.BOTTOM_RIGHT,
                                xDp = (workW - w).coerceAtLeast(0f),
                                yDp = (workH - h).coerceAtLeast(0f),
                                widthDp = w,
                                heightDp = h,
                                minimized = false,
                                zIndex = z
                            )
                        }
                        SnapLayout.NONE -> win.copy(
                            maximized = false,
                            snapLayout = SnapLayout.NONE,
                            minimized = false,
                            zIndex = z
                        )
                    }
                }
            )
        }
    }

    fun moveWindow(id: String, deltaXDp: Float, deltaYDp: Float, workW: Float, workH: Float) {
        _uiState.update { state ->
            state.copy(
                windows = state.windows.map { win ->
                    if (win.id == id && !win.maximized) {
                        val maxX = (workW - 120f).coerceAtLeast(0f)
                        val maxY = (workH - 48f).coerceAtLeast(0f)
                        win.copy(
                            xDp = (win.xDp + deltaXDp).coerceIn(0f, maxX),
                            yDp = (win.yDp + deltaYDp).coerceIn(0f, maxY),
                            snapLayout = SnapLayout.NONE
                        )
                    } else {
                        win
                    }
                }
            )
        }
    }

    fun resizeWindow(id: String, deltaWDp: Float, deltaHDp: Float, workW: Float, workH: Float) {
        _uiState.update { state ->
            state.copy(
                windows = state.windows.map { win ->
                    if (win.id == id && !win.maximized) {
                        val maxW = (workW - win.xDp).coerceAtLeast(260f)
                        val maxH = (workH - win.yDp).coerceAtLeast(190f)
                        win.copy(
                            widthDp = (win.widthDp + deltaWDp).coerceIn(260f, maxW),
                            heightDp = (win.heightDp + deltaHDp).coerceIn(190f, maxH),
                            snapLayout = SnapLayout.NONE
                        )
                    } else {
                        win
                    }
                }
            )
        }
    }

    fun toggleShowDesktop() {
        _uiState.update { state ->
            val anyVisible = state.windows.any { !it.minimized }
            if (anyVisible) {
                state.copy(
                    windows = state.windows.map { it.copy(minimized = true) },
                    allMinimizedBeforeShowDesktop = true,
                    startMenuOpen = false,
                    quickSettingsOpen = false,
                    calendarFlyoutOpen = false,
                    hiddenTrayOpen = false,
                    taskViewOpen = false
                )
            } else {
                state.copy(
                    windows = state.windows.map { it.copy(minimized = false) },
                    allMinimizedBeforeShowDesktop = false
                )
            }
        }
        syncEmbeddedFocusAndThrottling()
    }

    fun resetWindowLayout() {
        val compact = viewportHeightDp < 520f
        _uiState.update { state ->
            state.copy(
                windows = state.windows.mapIndexed { idx, win ->
                    val offset = (idx % 4) * 24f
                    win.copy(
                        xDp = 20f + offset,
                        yDp = 16f + offset,
                        widthDp = (viewportWidthDp * 0.72f).coerceIn(320f, 680f),
                        heightDp = (viewportHeightDp * 0.80f).coerceIn(240f, 480f),
                        maximized = compact,
                        snapLayout = if (compact) SnapLayout.FULL else SnapLayout.NONE,
                        minimized = false
                    )
                }
            )
        }
    }

    // File Explorer operations (Workspace + Phone Storage D:)
    fun navigateExplorer(
        location: ExplorerLocation,
        explicitRelPath: String? = null,
        pushHistory: Boolean = true
    ) {
        val prevState = _uiState.value
        val hasPhonePerm = phoneStorage.hasAllFilesAccess()

        val targetRel = when (location) {
            ExplorerLocation.PHONE_STORAGE -> explicitRelPath ?: ""
            else -> explicitRelPath ?: location.relPath ?: prevState.explorerRelPath
        }

        var restrictedNotice: String? = null
        var statusMsg: String? = null

        val entries = when (location) {
            ExplorerLocation.DESKTOP,
            ExplorerLocation.DOWNLOADS,
            ExplorerLocation.DOCUMENTS,
            ExplorerLocation.PICTURES,
            ExplorerLocation.RECYCLE_BIN -> workspaceFs.list(targetRel).getOrDefault(emptyList())
            ExplorerLocation.PHONE_STORAGE -> {
                val res = phoneStorage.list(targetRel)
                restrictedNotice = res.restrictedNotice
                statusMsg = res.error
                res.entries
            }
            ExplorerLocation.Z_DRIVE -> listHostBridgeZDrive()
            else -> emptyList()
        }

        _uiState.update { state ->
            val prevPath = if (state.explorerLocation == ExplorerLocation.PHONE_STORAGE) {
                state.phoneStorageRelPath
            } else {
                state.explorerRelPath
            }
            val back = if (pushHistory && (state.explorerLocation != location || prevPath != targetRel)) {
                (state.explorerBackStack + (state.explorerLocation to prevPath)).takeLast(20)
            } else {
                state.explorerBackStack
            }
            val updatedWinTitle = state.windows.map { win ->
                if (win.kind == WindowKind.EXPLORER) win.copy(title = location.label) else win
            }
            val nextExplorerRel = if (location == ExplorerLocation.PHONE_STORAGE) state.explorerRelPath else targetRel
            val nextPhoneRel = if (location == ExplorerLocation.PHONE_STORAGE) targetRel else state.phoneStorageRelPath
            val updatedTabs = state.explorerTabs.mapIndexed { idx, tab ->
                if (idx == state.activeExplorerTabIndex) {
                    tab.copy(
                        label = location.label,
                        location = location,
                        relPath = nextExplorerRel,
                        phoneRelPath = nextPhoneRel
                    )
                } else {
                    tab
                }
            }
            state.copy(
                windows = updatedWinTitle,
                hasPhoneStoragePermission = hasPhonePerm,
                explorerLocation = location,
                explorerRelPath = nextExplorerRel,
                phoneStorageRelPath = nextPhoneRel,
                explorerTabs = updatedTabs,
                phoneRestrictedNotice = restrictedNotice,
                explorerEntries = sortEntries(entries, state.explorerSortMode),
                explorerBackStack = back,
                explorerForwardStack = if (pushHistory) emptyList() else state.explorerForwardStack,
                explorerSelectedRelPath = null,
                explorerStatusMessage = statusMsg
            )
        }
    }

    private fun listHostBridgeZDrive(): List<WorkspaceEntry> {
        val root = appContext.filesDir
        return root.listFiles()?.map { f ->
            WorkspaceEntry(
                name = f.name,
                relativePath = f.name,
                isDirectory = f.isDirectory,
                sizeBytes = if (f.isFile) f.length() else 0L,
                lastModifiedMs = f.lastModified()
            )
        }.orEmpty()
    }

    fun explorerBack() {
        val state = _uiState.value
        val prev = state.explorerBackStack.lastOrNull() ?: return
        val newBack = state.explorerBackStack.dropLast(1)
        val currPath = if (state.explorerLocation == ExplorerLocation.PHONE_STORAGE) {
            state.phoneStorageRelPath
        } else {
            state.explorerRelPath
        }
        val newForward = state.explorerForwardStack + (state.explorerLocation to currPath)
        _uiState.update { it.copy(explorerBackStack = newBack, explorerForwardStack = newForward) }
        navigateExplorer(prev.first, prev.second, pushHistory = false)
    }

    fun explorerForward() {
        val state = _uiState.value
        val next = state.explorerForwardStack.lastOrNull() ?: return
        val newForward = state.explorerForwardStack.dropLast(1)
        val currPath = if (state.explorerLocation == ExplorerLocation.PHONE_STORAGE) {
            state.phoneStorageRelPath
        } else {
            state.explorerRelPath
        }
        val newBack = state.explorerBackStack + (state.explorerLocation to currPath)
        _uiState.update { it.copy(explorerBackStack = newBack, explorerForwardStack = newForward) }
        navigateExplorer(next.first, next.second, pushHistory = false)
    }

    fun explorerUp() {
        val state = _uiState.value
        if (state.explorerLocation == ExplorerLocation.SAF_TREE) {
            val uri = state.safTreeUri ?: return
            if (state.safDocStack.size > 1) {
                val nextStack = state.safDocStack.dropLast(1)
                val parentId = nextStack.last()
                val safList = workspaceFs.listSafTree(uri, parentId).getOrDefault(emptyList())
                _uiState.update {
                    it.copy(safDocStack = nextStack, safCurrentDocId = parentId, safEntries = safList)
                }
            } else {
                navigateExplorer(ExplorerLocation.THIS_PC)
            }
            return
        }

        if (state.explorerLocation == ExplorerLocation.PHONE_STORAGE) {
            val curr = state.phoneStorageRelPath.trim('/')
            if (curr.isEmpty()) {
                navigateExplorer(ExplorerLocation.THIS_PC)
            } else {
                val parent = curr.substringBeforeLast('/', "")
                navigateExplorer(ExplorerLocation.PHONE_STORAGE, parent)
            }
            return
        }

        val currentRel = state.explorerRelPath.trim('/')
        if (currentRel.contains('/')) {
            val parent = currentRel.substringBeforeLast('/')
            navigateExplorer(state.explorerLocation, parent)
        } else {
            navigateExplorer(ExplorerLocation.THIS_PC)
        }
    }

    fun refreshExplorer() {
        val state = _uiState.value
        when (state.explorerLocation) {
            ExplorerLocation.SAF_TREE -> {
                if (state.safTreeUri != null) {
                    val list = workspaceFs.listSafTree(state.safTreeUri, state.safCurrentDocId)
                        .getOrDefault(emptyList())
                    _uiState.update { it.copy(safEntries = list) }
                }
            }
            ExplorerLocation.PHONE_STORAGE -> {
                navigateExplorer(ExplorerLocation.PHONE_STORAGE, state.phoneStorageRelPath, pushHistory = false)
            }
            else -> {
                navigateExplorer(state.explorerLocation, state.explorerRelPath, pushHistory = false)
            }
        }
        refreshDesktopFolders()
    }

    fun openSafPhoneFolder(treeUri: Uri) {
        val label = treeUri.lastPathSegment?.substringAfterLast(':')?.ifBlank { "Phone Folder" }
            ?: "Phone Folder"
        val entries = workspaceFs.listSafTree(treeUri, null).getOrElse { err ->
            _uiState.update {
                it.copy(explorerStatusMessage = "Cannot open folder: ${err.message}")
            }
            return
        }
        val rootDocId = runCatching {
            android.provider.DocumentsContract.getTreeDocumentId(treeUri)
        }.getOrNull()
        _uiState.update {
            it.copy(
                safTreeUri = treeUri,
                safTreeLabel = label,
                safCurrentDocId = rootDocId,
                safDocStack = listOfNotNull(rootDocId),
                safEntries = entries,
                explorerStatusMessage = null
            )
        }
        openWindow(WindowKind.EXPLORER, explorerTarget = ExplorerLocation.SAF_TREE)
    }

    fun openSafSubfolder(docId: String) {
        val uri = _uiState.value.safTreeUri ?: return
        val entries = workspaceFs.listSafTree(uri, docId).getOrDefault(emptyList())
        _uiState.update {
            it.copy(
                safCurrentDocId = docId,
                safDocStack = it.safDocStack + docId,
                safEntries = entries
            )
        }
    }

    fun setExplorerViewMode(mode: ExplorerViewMode) {
        _uiState.update { it.copy(explorerViewMode = mode) }
    }

    fun setExplorerSortMode(mode: DesktopSortMode) {
        _uiState.update { state ->
            state.copy(
                explorerSortMode = mode,
                explorerEntries = sortEntries(state.explorerEntries, mode)
            )
        }
    }

    fun setExplorerSearchQuery(query: String) {
        _uiState.update { it.copy(explorerSearchQuery = query) }
    }

    fun selectExplorerEntry(relPath: String?) {
        _uiState.update { it.copy(explorerSelectedRelPath = relPath) }
    }

    fun openExplorerEntry(entry: WorkspaceEntry) {
        val loc = _uiState.value.explorerLocation
        if (entry.isDirectory) {
            navigateExplorer(loc, entry.relativePath)
            return
        }
        if (loc == ExplorerLocation.PHONE_STORAGE) {
            phoneStorage.openFile(entry.relativePath).onFailure { err ->
                _uiState.update {
                    it.copy(explorerStatusMessage = "Cannot open file: ${err.message}")
                }
            }
            return
        }
        if (loc != ExplorerLocation.Z_DRIVE) {
            val content = workspaceFs.readText(entry.relativePath)
                .getOrElse { "Binary or unreadable file (${formatBytes(entry.sizeBytes)})." }
            _uiState.update {
                it.copy(
                    explorerPreviewFileTitle = entry.name,
                    explorerPreviewFileContent = content
                )
            }
        }
    }

    fun closeExplorerFilePreview() {
        _uiState.update {
            it.copy(explorerPreviewFileTitle = null, explorerPreviewFileContent = null)
        }
    }

    fun createExplorerFolder(name: String) {
        val state = _uiState.value
        if (state.explorerLocation == ExplorerLocation.PHONE_STORAGE) {
            phoneStorage.createFolder(state.phoneStorageRelPath, name)
                .onSuccess { refreshExplorer() }
                .onFailure { err -> _uiState.update { it.copy(explorerStatusMessage = err.message) } }
            return
        }
        val parentRel = state.explorerLocation.relPath?.let {
            if (state.explorerRelPath.startsWith(it)) state.explorerRelPath else it
        } ?: return
        workspaceFs.createFolder(parentRel, name)
            .onSuccess { refreshExplorer() }
            .onFailure { err -> _uiState.update { it.copy(explorerStatusMessage = err.message) } }
    }

    fun renameSelectedExplorerEntry(newName: String) {
        val state = _uiState.value
        val sel = state.explorerSelectedRelPath ?: return
        val res = if (state.explorerLocation == ExplorerLocation.PHONE_STORAGE) {
            phoneStorage.rename(sel, newName)
        } else {
            workspaceFs.rename(sel, newName)
        }
        res.onSuccess { refreshExplorer() }
            .onFailure { err -> _uiState.update { it.copy(explorerStatusMessage = err.message) } }
    }

    fun copyOrCutSelected(isCut: Boolean) {
        val state = _uiState.value
        val sel = state.explorerSelectedRelPath ?: return
        val name = sel.substringAfterLast('/')
        _uiState.update {
            it.copy(
                explorerClipboard = ClipboardItem(
                    relativePath = sel,
                    name = name,
                    isCut = isCut,
                    isPhoneStorage = state.explorerLocation == ExplorerLocation.PHONE_STORAGE
                ),
                explorerStatusMessage = "${if (isCut) "Cut" else "Copied"} '$name'"
            )
        }
    }

    fun pasteIntoCurrentFolder() {
        val state = _uiState.value
        val clip = state.explorerClipboard ?: return
        val isDestPhone = state.explorerLocation == ExplorerLocation.PHONE_STORAGE

        if (clip.isPhoneStorage != isDestPhone) {
            _uiState.update {
                it.copy(explorerStatusMessage = "Cross-drive paste between C: and D: is not enabled in Phase 2A.")
            }
            return
        }

        val res = if (isDestPhone) {
            phoneStorage.copyOrMove(clip.relativePath, state.phoneStorageRelPath, move = clip.isCut)
        } else {
            val destRel = state.explorerLocation.relPath?.let {
                if (state.explorerRelPath.startsWith(it)) state.explorerRelPath else it
            } ?: return
            workspaceFs.copyOrMove(clip.relativePath, destRel, move = clip.isCut)
        }

        res.onSuccess {
            _uiState.update {
                it.copy(
                    explorerClipboard = if (clip.isCut) null else clip,
                    explorerStatusMessage = "Pasted '${clip.name}'"
                )
            }
            refreshExplorer()
        }.onFailure { err ->
            _uiState.update { it.copy(explorerStatusMessage = err.message) }
        }
    }

    fun pasteIntoDesktop() {
        val state = _uiState.value
        val clip = state.explorerClipboard ?: return
        if (clip.isPhoneStorage) {
            _uiState.update {
                it.copy(explorerStatusMessage = "Select a folder in D: to paste Phone Storage items.")
            }
            return
        }
        workspaceFs.copyOrMove(clip.relativePath, "Desktop", move = clip.isCut).onSuccess {
            _uiState.update {
                it.copy(
                    explorerClipboard = if (clip.isCut) null else clip,
                    explorerStatusMessage = "Pasted '${clip.name}' to Desktop"
                )
            }
            refreshDesktopFolders()
            if (state.explorerLocation == ExplorerLocation.DESKTOP) {
                refreshExplorer()
            }
        }
    }

    fun deleteSelectedExplorerEntry() {
        val state = _uiState.value
        val sel = state.explorerSelectedRelPath ?: return
        val res = if (state.explorerLocation == ExplorerLocation.PHONE_STORAGE) {
            phoneStorage.deletePermanent(sel)
        } else {
            workspaceFs.softDelete(sel)
        }
        res.onSuccess { refreshExplorer() }
            .onFailure { err -> _uiState.update { it.copy(explorerStatusMessage = err.message) } }
    }

    fun restoreSelectedFromRecycleBin() {
        val sel = _uiState.value.explorerSelectedRelPath ?: return
        val itemName = sel.substringAfterLast('/')
        workspaceFs.restoreFromRecycleBin(itemName)
            .onSuccess { refreshExplorer() }
            .onFailure { err -> _uiState.update { it.copy(explorerStatusMessage = err.message) } }
    }

    fun restoreAllRecycleBin() {
        workspaceFs.restoreAllFromRecycleBin()
            .onSuccess { count ->
                _uiState.update { it.copy(explorerStatusMessage = "Restored $count item(s)") }
                refreshExplorer()
            }
    }

    fun emptyRecycleBin() {
        workspaceFs.emptyRecycleBin()
            .onSuccess {
                _uiState.update { it.copy(explorerStatusMessage = "Recycle Bin emptied") }
                refreshExplorer()
            }
    }

    fun setExplorerPropertiesOpen(open: Boolean) {
        _uiState.update { it.copy(explorerPropertiesOpen = open) }
    }

    // Settings & Task Manager
    fun setSettingsCategory(category: SettingsCategory) {
        _uiState.update { it.copy(settingsCategory = category) }
    }

    fun setSettingsSearchQuery(query: String) {
        _uiState.update { it.copy(settingsSearchQuery = query) }
    }

    fun setTaskManagerTab(tab: TaskManagerTab) {
        _uiState.update { it.copy(taskManagerTab = tab) }
    }

    fun prepareBackend(backendId: String) {
        refreshBackendCardsOnly()
    }

    fun readWineDiagnosticLogs(): List<String> {
        return backends.filterIsInstance<WineBackend>().firstOrNull()?.readRecentLogs()
            ?: emptyList()
    }

    fun launchBackend(backendId: String, command: String? = null) {
        val profile = _uiState.value.profile ?: return
        val backend = backends.firstOrNull { it.id == backendId } ?: return
        if (backendId == "wine-desktop") {
            val label = command?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "Wine X11"
            _uiState.update {
                it.copy(
                    win32Focused = true,
                    activeWineLabel = label,
                    wineStatusToast = if (command != null) "Starting ${command.substringAfterLast('/')}..." else "Starting Wine 10.0 on Native X11..."
                )
            }
        }
        scope.launch {
            appendBackendLog("Launching ${backend.displayName}...")
            val launchResult = backend.launch(profile, command) { line ->
                appendBackendLog(line)
                if (backendId == "wine-desktop" && line.contains("Initializing Wine 10.0 prefix", ignoreCase = true)) {
                    _uiState.update { it.copy(wineStatusToast = "Initializing Wine 10.0 prefix (first boot ~30s)...") }
                }
                if (backendId == "wine-desktop" && line.contains("dimensions:")) {
                    Regex("dimensions:\\s*(\\d+)x(\\d+)").find(line)?.let { m ->
                        val aw = m.groupValues[1].toIntOrNull() ?: 0
                        val ah = m.groupValues[2].toIntOrNull() ?: 0
                        if (aw > 0 && ah > 0) {
                            nativeX11Engine.syncActualXorgSize(aw, ah)
                            _uiState.update { it.copy(x11Status = nativeX11Engine.status.value) }
                        }
                    }
                }
            }
            _uiState.update { state ->
                val updatedCards = state.backendCards.map { card ->
                    if (card.backend.id == backendId) {
                        card.copy(
                            running = backend.isRunning(),
                            lastLaunchMessage = launchResult.message
                        )
                    } else {
                        card
                    }
                }
                state.copy(
                    backendCards = updatedCards,
                    x11Status = nativeX11Engine.status.value,
                    wineStatusToast = if (backendId == "wine-desktop") launchResult.message else state.wineStatusToast
                )
            }
            refreshBackendCardsOnly()
            if (launchResult.launched) {
                when (backendId) {
                    "linux-dev" -> openVsCodeWindow()
                    "wine-desktop" -> startX11WindowWatcherLoop()
                    else -> if (!launchResult.serviceUrl.isNullOrBlank()) {
                        openUrlInBrowser(launchResult.serviceUrl!!)
                    }
                }
            }
        }
    }

    fun handleSystemBack(): Boolean {
        val s = _uiState.value
        if (s.webAppInstallerOpen || s.explorerPropertiesOpen || s.explorerPreviewFileTitle != null) {
            _uiState.update {
                it.copy(
                    webAppInstallerOpen = false,
                    explorerPropertiesOpen = false,
                    explorerPreviewFileTitle = null,
                    explorerPreviewFileContent = null
                )
            }
            return true
        }
        if (s.startMenuOpen || s.startPowerMenuOpen || s.quickSettingsOpen ||
            s.calendarFlyoutOpen || s.hiddenTrayOpen || s.taskViewOpen
        ) {
            dismissOverlays()
            return true
        }
        val focused = s.windows.filterNot { it.minimized }.maxByOrNull { it.zIndex }
        if (focused?.kind == WindowKind.BROWSER && focused.standaloneWebApp == null) {
            if (browserController.handleBackPress()) return true
        }
        return false
    }

    fun stopBackend(backendId: String) {
        val backend = backends.firstOrNull { it.id == backendId } ?: return
        scope.launch {
            backend.stop()
            if (backendId == "wine-desktop") {
                x11WindowPollJob?.cancel()
                // Do NOT stop Xlorie singleton or unlink X0 — only clear Win32 UI state
                _uiState.update {
                    it.copy(
                        x11Windows = emptyList(),
                        focusedX11WindowId = null,
                        x11ForceShowSurface = false,
                        activeWineLabel = null,
                        x11Status = nativeX11Engine.status.value
                    )
                }
            }
            _uiState.update { state ->
                state.copy(
                    backendCards = state.backendCards.map { card ->
                        if (card.backend.id == backendId) {
                            card.copy(running = false, lastLaunchMessage = null)
                        } else {
                            card
                        }
                    },
                    x11Windows = if (backendId == "wine-desktop") emptyList() else state.x11Windows,
                    focusedX11WindowId = if (backendId == "wine-desktop") null else state.focusedX11WindowId,
                    x11ForceShowSurface = if (backendId == "wine-desktop") false else state.x11ForceShowSurface,
                    activeWineLabel = if (backendId == "wine-desktop") null else state.activeWineLabel,
                    x11Status = nativeX11Engine.status.value
                )
            }
            appendBackendLog("Stopped ${backend.displayName}.")
            refreshBackendCardsOnly()
        }
    }

    fun updatePack(pack: RuntimePack) {
        scope.launch(Dispatchers.IO) {
            if (pack.id == WineBackend.PACK_ID) {
                val wineBackend = backends.filterIsInstance<WineBackend>().firstOrNull()
                val installedDir = packManager.getInstalledPackDir(appContext, pack.id)
                if (wineBackend != null && installedDir != null) {
                    appendBackendLog("[wine-x11] Stopping Wine and unmounting old pack before updating to ${pack.version}...")
                    runCatching { wineBackend.stopAndUnmountRootfs(installedDir) { appendBackendLog(it) } }
                }
                // Keep Xlorie singleton alive on :0; only clear mapped window state
                _uiState.update {
                    it.copy(
                        x11Windows = emptyList(),
                        focusedX11WindowId = null,
                        x11ForceShowSurface = false,
                        activeWineLabel = null
                    )
                }
            } else if (pack.id == LinuxDevBackend.PACK_ID) {
                val linuxBackend = backends.filterIsInstance<LinuxDevBackend>().firstOrNull()
                val installedDir = packManager.getInstalledPackDir(appContext, pack.id)
                if (linuxBackend != null && installedDir != null) {
                    appendBackendLog("[linux-dev] Stopping code-server before updating to ${pack.version}...")
                    runCatching { linuxBackend.stopAndUnmountRootfs(installedDir) { appendBackendLog(it) } }
                }
            }
            packManager.deletePack(appContext, pack.id)
            refreshPackStates()
            downloadAndVerifyPack(pack)
        }
    }

    fun toggleX11SurfaceVisible() {
        _uiState.update {
            val next = !it.x11ForceShowSurface
            it.copy(x11ForceShowSurface = next, win32Focused = if (next) true else it.win32Focused)
        }
    }

    fun clearAllDiagnosticsLogs() {
        val provider = _uiState.value.privilegeSnapshot?.activeProvider
        scope.launch(Dispatchers.IO) {
            AeroDiagnostics.clearAllLogs(appContext, provider)
        }
    }

    fun startX11WindowWatcherLoop() {
        if (x11WindowPollJob?.isActive == true) return
        x11WindowPollJob = scope.launch(Dispatchers.IO) {
            val watchStartedMs = System.currentTimeMillis()
            var warnedNoWindow = false
            var everMappedWindow = false
            var lastWatchLogCount = 0
            var lastWineLogCount = 0
            while (true) {
                val wineBackend = backends.filterIsInstance<WineBackend>().firstOrNull()
                if (wineBackend == null || !wineBackend.isRunning()) {
                    _uiState.update { it.copy(x11Windows = emptyList(), focusedX11WindowId = null) }
                    break
                }
                val file = wineBackend.getX11WindowStateFile()
                var list = if (file != null && file.exists() && file.canRead()) {
                    X11WindowListParser.parseFile(file)
                } else emptyList()

                // ROOT_SU fallback if /tmp/aerodesk-x11-windows.json was written root-only (0600)
                if (list.isEmpty() && file != null) {
                    val provider = _uiState.value.privilegeSnapshot?.activeProvider
                    if (provider != null && provider.kind == PrivilegeKind.ROOT_SU) {
                        val fp = file.absolutePath.replace("'", "'\\''")
                        val res = runCatching {
                            provider.exec(
                                "if [ -f '$fp' ]; then chmod 0644 '$fp' 2>/dev/null || true; cat '$fp'; fi",
                                timeoutMs = 2_000L
                            )
                        }.getOrNull()
                        val raw = res?.stdout?.trim().orEmpty()
                        if (raw.startsWith("{")) {
                            list = runCatching { X11WindowListParser.parseJson(raw) }.getOrDefault(emptyList())
                        }
                    }
                }

                // Stream new watcher & wine log lines into Diagnostics & Logs live
                val watchLines = wineBackend.readWatchLogs()
                if (watchLines.size > lastWatchLogCount) {
                    watchLines.drop(lastWatchLogCount).forEach { wl ->
                        val lvl = if (wl.contains("error", true)) LogLevel.ERROR else LogLevel.INFO
                        AeroDiagnostics.log(LogCategory.X11_ENGINE, lvl, wl)
                    }
                    lastWatchLogCount = watchLines.size
                }
                val wineLines = wineBackend.readRecentLogs()
                if (wineLines.size > lastWineLogCount) {
                    wineLines.drop(lastWineLogCount).forEach { line ->
                        val lvl = if (line.contains("error", true) || line.contains("err:", true) || line.contains("failed", true)) {
                            LogLevel.ERROR
                        } else LogLevel.INFO
                        AeroDiagnostics.log(LogCategory.WINE_BOX64, lvl, line)
                    }
                    lastWineLogCount = wineLines.size
                }

                val prevIds = _uiState.value.x11Windows.map { it.id }.toSet()
                if (list.isNotEmpty()) {
                    everMappedWindow = true
                    list.filter { it.id !in prevIds }.forEach { nw ->
                        AeroDiagnostics.logInfo(
                            LogCategory.X11_ENGINE,
                            "Mapped Win32 window: id=${nw.id} title=\"${nw.title}\" rect=(${nw.x},${nw.y},${nw.width}x${nw.height}) decorated=${nw.decorated}"
                        )
                    }
                }

                val timeoutMs = if (wineBackend.wasLastLaunchFirstInit) 60_000L else 25_000L
                if (!everMappedWindow && !warnedNoWindow && System.currentTimeMillis() - watchStartedMs >= timeoutMs) {
                    warnedNoWindow = true
                    val tailErr = wineLines
                        .lastOrNull {
                            it.contains("error", true) || it.contains("not owned", true) ||
                                it.contains("failed", true) || it.contains("err:", true)
                        } ?: wineLines.lastOrNull()
                    val timeoutSec = timeoutMs / 1000L
                    val msg = if (!tailErr.isNullOrBlank()) {
                        "No Win32 window after ${timeoutSec}s: ${tailErr.take(90)} (check Diagnostics & Logs)"
                    } else {
                        "No Win32 window mapped after ${timeoutSec}s — check Settings -> Diagnostics & Logs"
                    }
                    AeroDiagnostics.logWarn(LogCategory.WINE_BOX64, msg)
                    _uiState.update { it.copy(wineStatusToast = msg) }
                    val dump = wineBackend.captureX11TimeoutDump()
                    if (dump.isNotEmpty()) {
                        AeroDiagnostics.logWarn(LogCategory.X11_ENGINE, "=== X11 25s timeout diagnostic dump ===")
                        dump.forEach { dLine ->
                            AeroDiagnostics.log(LogCategory.X11_ENGINE, LogLevel.WARN, dLine)
                        }
                    }
                }

                nativeX11Engine.setHighRefreshPump(list.isNotEmpty())
                _uiState.update {
                    it.copy(
                        x11Windows = list,
                        x11Status = nativeX11Engine.status.value,
                        win32Focused = if (list.isNotEmpty() && list.any { nw -> nw.id !in prevIds }) true else it.win32Focused,
                        focusedX11WindowId = if (it.focusedX11WindowId != null && list.any { w -> w.id == it.focusedX11WindowId }) {
                            it.focusedX11WindowId
                        } else {
                            list.lastOrNull()?.id
                        }
                    )
                }
                delay(250L)
            }
        }
    }

    fun focusX11Window(winId: String) {
        _uiState.update { it.copy(focusedX11WindowId = winId, win32Focused = true, startMenuOpen = false, taskViewOpen = false) }
        val win = _uiState.value.x11Windows.firstOrNull { it.id == winId } ?: return
        nativeX11Engine.sendMouseEvent(win.x + 12f, win.y + 12f, NativeX11Engine.BUTTON_LEFT, true)
        nativeX11Engine.sendMouseEvent(win.x + 12f, win.y + 12f, NativeX11Engine.BUTTON_LEFT, false)
    }

    fun closeX11Window(winId: String) {
        val provider = _uiState.value.privilegeSnapshot?.activeProvider ?: return
        val packDir = packManager.getInstalledPackDir(appContext, WineBackend.PACK_ID) ?: return
        if (provider.kind != PrivilegeKind.ROOT_SU) return
        scope.launch(Dispatchers.IO) {
            val rootPath = runCatching { packDir.canonicalPath }.getOrNull() ?: return@launch
            val cmd = "chroot '${rootPath.replace("'", "'\\''")}' /usr/bin/env -i DISPLAY=:0 xdotool windowclose '$winId' 2>/dev/null || true"
            provider.exec(cmd, timeoutMs = 4_000L)
        }
    }

    fun clearWineToast() {
        _uiState.update { it.copy(wineStatusToast = null) }
    }

    fun runDiagnosticsSelfCheck() {
        scope.launch(Dispatchers.IO) {
            val s = _uiState.value
            val p = s.profile
            val priv = s.privilegeSnapshot
            val wineBackend = backends.filterIsInstance<WineBackend>().firstOrNull()
            val wineDiag = wineBackend?.probeDiagnostics()
            // Thread-safe, idempotent native X11 library probe so idle self-check reports real status
            val x11LibOk = nativeX11Engine.ensureLibraryLoaded()
            val x11 = nativeX11Engine.status.value
            _uiState.update { it.copy(x11Status = x11) }
            AeroDiagnostics.collectHistoricalExitReasons(appContext)
            AeroDiagnostics.ingestNativeLogFile(nativeX11Engine.nativeLogFile, LogCategory.X11_ENGINE)
            priv?.activeProvider?.let { AeroDiagnostics.captureRootCrashLogcat(appContext, it) }
            val linuxInstalled = packManager.getInstalledPackDir(appContext, LinuxDevBackend.PACK_ID) != null
            val linuxRunning = backends.filterIsInstance<LinuxDevBackend>().firstOrNull()?.isRunning() == true
            val manifestWine = s.packManifest?.packs?.firstOrNull { it.id == WineBackend.PACK_ID }
            val wineOutdated = wineDiag != null && wineDiag.packInstalled &&
                manifestWine != null && wineDiag.installedVersion != manifestWine.version

            val items = buildList {
                add(
                    HealthCheckItem(
                        "Privilege Mode",
                        when (priv?.activeProvider?.kind) {
                            PrivilegeKind.ROOT_SU -> HealthStatus.OK
                            PrivilegeKind.SHIZUKU -> HealthStatus.WARN
                            else -> HealthStatus.WARN
                        },
                        priv?.statusDetail ?: "Unknown"
                    )
                )
                if (wineDiag != null) {
                    val mountDetail = if (wineDiag.activeMounts.isEmpty()) {
                        if (wineDiag.packInstalled) "idle (not mounted yet)" else "pack not installed"
                    } else {
                        wineDiag.activeMounts.entries.joinToString(" ") { (k, v) -> "$k=${if (v) "OK" else "NO"}" }
                    }
                    add(
                        HealthCheckItem(
                            "Chroot Mounts",
                            if (wineDiag.activeMounts.isEmpty()) HealthStatus.WARN
                            else if (wineDiag.activeMounts.values.all { it }) HealthStatus.OK
                            else HealthStatus.WARN,
                            mountDetail
                        )
                    )
                    add(
                        HealthCheckItem(
                            "GPU /dev/kgsl-3d0",
                            if (wineDiag.kgslPresent) HealthStatus.OK else HealthStatus.WARN,
                            if (wineDiag.kgslPresent) "Present (Adreno)" else "Absent"
                        )
                    )
                    add(
                        HealthCheckItem(
                            "Wine Pack",
                            when {
                                !wineDiag.packInstalled -> HealthStatus.WARN
                                wineOutdated -> HealthStatus.WARN
                                else -> HealthStatus.OK
                            },
                            if (wineOutdated) "${wineDiag.installedVersion} -> update to ${manifestWine?.version}" else wineDiag.installedVersion
                        )
                    )
                    add(
                        HealthCheckItem(
                            "Wine ELF Arch",
                            when (wineDiag.wineBinaryArch) {
                                "x86-64" -> HealthStatus.OK
                                "missing", "aarch64" -> HealthStatus.FAIL
                                else -> HealthStatus.WARN
                            },
                            wineDiag.wineBinaryArch
                        )
                    )
                    add(
                        HealthCheckItem(
                            "Box64",
                            if (wineDiag.box64Version.contains("Box64", true)) HealthStatus.OK
                            else if (wineDiag.box64Version == "missing") HealthStatus.FAIL
                            else HealthStatus.WARN,
                            wineDiag.box64Version
                        )
                    )
                    add(
                        HealthCheckItem(
                            "Turnip ICD",
                            if (wineDiag.turnipIcdPresent) HealthStatus.OK else HealthStatus.WARN,
                            if (wineDiag.turnipIcdPresent) "freedreno_icd.aarch64.json OK" else "Missing"
                        )
                    )
                }
                add(
                    HealthCheckItem(
                        "libXlorie.so",
                        if (x11LibOk && x11.libraryLoaded) HealthStatus.OK else HealthStatus.FAIL,
                        if (x11LibOk && x11.libraryLoaded) "Loaded (arm64-v8a)" else (x11.lastError ?: "Load failed")
                    )
                )
                val x11BoundNow = nativeX11Engine.isServerRunning
                add(
                    HealthCheckItem(
                        "X11 Socket X0",
                        if (x11BoundNow) HealthStatus.OK else HealthStatus.WARN,
                        if (x11BoundNow) "Bound (${nativeX11Engine.x11SocketFile.canonicalPath})" else "Idle"
                    )
                )
                add(
                    HealthCheckItem(
                        "Mapped Win32",
                        if (s.x11Windows.isNotEmpty()) HealthStatus.OK else HealthStatus.WARN,
                        "${s.x11Windows.size} window(s)"
                    )
                )
                add(
                    HealthCheckItem(
                        "Linux Dev",
                        if (linuxRunning) HealthStatus.OK else if (linuxInstalled) HealthStatus.WARN else HealthStatus.WARN,
                        if (linuxRunning) "Running (:8443)" else if (linuxInstalled) "Installed (stopped)" else "Not installed"
                    )
                )
                val t = s.telemetry
                add(
                    HealthCheckItem(
                        "RAM / Storage",
                        if (t != null && t.availableRamMb >= 1024) HealthStatus.OK else HealthStatus.WARN,
                        if (t != null) "${StorageFormatter.formatMb(t.availableRamMb)} RAM free · ${StorageFormatter.formatMb(t.freeStorageMb)} free" else (p?.let { "${it.totalRamMb} MB RAM" } ?: "--")
                    )
                )
            }
            AeroDiagnostics.updateHealthItems(items)
            wineDiag?.wineLogTail?.takeLast(10)?.forEach { line ->
                val lvl = if (line.contains("error", true) || line.contains("err:", true) || line.contains("failed", true)) {
                    LogLevel.ERROR
                } else LogLevel.INFO
                AeroDiagnostics.log(LogCategory.WINE_BOX64, lvl, line)
            }
        }
    }

    fun openVsCodeWindow() {
        openWindow(WindowKind.VS_CODE)
    }

    fun openWineWindow(exePath: String? = null, title: String? = null) {
        // Option A: Never open a boxed desktop-inside-desktop container — launch straight onto rootless native X11 overlay
        launchBackend("wine-desktop", command = exePath)
    }

    fun wineDisplayEndpoint(): WineDisplayEndpoint {
        return backends.filterIsInstance<WineBackend>().firstOrNull()?.displayTransport?.endpoint()
            ?: WineDisplayEndpoint.NativeX11Socket(
                socketDir = nativeX11Engine.x11UnixDir.absolutePath,
                socketFile = nativeX11Engine.x11SocketFile.absolutePath
            )
    }

    fun isWinePackInstalled(): Boolean {
        return packManager.getInstalledPackDir(appContext, WineBackend.PACK_ID) != null
    }

    fun listCandidateExeFiles(): List<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val wsRoot = File(appContext.filesDir, "desktop-fs")
        listOf("Downloads", "Desktop", "Documents").forEach { sub ->
            val dir = File(wsRoot, sub)
            dir.listFiles()?.filter { it.isFile && it.name.endsWith(".exe", ignoreCase = true) }
                ?.take(12)
                ?.forEach { f ->
                    val rel = "$sub/${f.name}"
                    out.add("C:\\$sub\\${f.name}" to "/workspace/$rel")
                }
        }
        val phoneRoot = phoneStorage.phoneRootDir
        if (phoneStorage.hasAllFilesAccess()) {
            listOf("Download", "Documents").forEach { sub ->
                val dir = File(phoneRoot, sub)
                runCatching {
                    dir.listFiles()?.filter { it.isFile && it.name.endsWith(".exe", ignoreCase = true) }
                        ?.take(15)
                        ?.forEach { f ->
                            out.add("D:\\$sub\\${f.name}" to "/mnt/phone/$sub/${f.name}")
                        }
                }
            }
        }
        return out.distinctBy { it.second }
    }

    fun launchWineExe(pathOrChroot: String) {
        val trimmed = pathOrChroot.trim()
        if (trimmed.isEmpty()) return
        val mapped = mapToWineChrootPath(trimmed)
        if (mapped == null) {
            val msg = "Unsupported path for Wine chroot: $trimmed (place .exe in Workspace or Phone Storage D:)."
            appendBackendLog("[wine-desktop] $msg")
            _uiState.update { it.copy(explorerStatusMessage = msg) }
            return
        }
        val title = mapped.substringAfterLast('/').ifBlank { "Windows App" }
        openWineWindow(exePath = mapped, title = title)
    }

    fun runExplorerEntryWithWine(entry: WorkspaceEntry) {
        if (entry.isDirectory || !entry.name.endsWith(".exe", ignoreCase = true)) return
        val loc = _uiState.value.explorerLocation
        val chrootPath = when (loc) {
            ExplorerLocation.PHONE_STORAGE -> "/mnt/phone/${entry.relativePath.trimStart('/')}"
            ExplorerLocation.Z_DRIVE, ExplorerLocation.HOME, ExplorerLocation.THIS_PC, ExplorerLocation.SAF_TREE -> null
            else -> "/workspace/${entry.relativePath.trimStart('/')}"
        }
        if (chrootPath == null) {
            _uiState.update {
                it.copy(explorerStatusMessage = "Copy this .exe to Workspace (C:) or Phone Storage (D:) to run with Wine.")
            }
            return
        }
        launchWineExe(chrootPath)
    }

    private fun mapToWineChrootPath(raw: String): String? {
        if (raw.startsWith("/workspace/") || raw.startsWith("/mnt/phone/")) return raw
        val wsRoot = File(appContext.filesDir, "desktop-fs").canonicalPath
        val phoneRoot = runCatching { phoneStorage.phoneRootDir.canonicalPath }.getOrDefault("/storage/emulated/0")
        val canon = runCatching { File(raw).canonicalPath }.getOrDefault(raw)
        return when {
            canon.startsWith("$wsRoot/") -> "/workspace/${canon.removePrefix("$wsRoot/")}"
            canon.startsWith("$phoneRoot/") -> "/mnt/phone/${canon.removePrefix("$phoneRoot/")}"
            canon.startsWith("/storage/emulated/0/") -> "/mnt/phone/${canon.removePrefix("/storage/emulated/0/")}"
            else -> null
        }
    }

    private fun appendBackendLog(line: String) {
        val category = when {
            line.startsWith("[wine") || line.contains("box64", ignoreCase = true) -> LogCategory.WINE_BOX64
            line.startsWith("[x11") || line.contains("libXlorie", ignoreCase = true) -> LogCategory.X11_ENGINE
            line.startsWith("[linux-dev]") || line.startsWith("[code-server]") -> LogCategory.LINUX_DEV
            else -> LogCategory.PACK_MANAGER
        }
        val level = when {
            line.contains("error", ignoreCase = true) || line.contains("failed", ignoreCase = true) || line.contains("err:", ignoreCase = true) -> LogLevel.ERROR
            line.contains("warn", ignoreCase = true) -> LogLevel.WARN
            else -> LogLevel.INFO
        }
        AeroDiagnostics.log(category, level, line)
        _uiState.update { state ->
            val nextTerminal = if (
                line.startsWith("[linux-dev]") ||
                line.startsWith("[code-server]") ||
                line.startsWith("[wine-desktop]") ||
                line.startsWith("[wine-x11]") ||
                line.startsWith("[wine]")
            ) {
                (state.terminalLines + line).takeLast(250)
            } else {
                state.terminalLines
            }
            state.copy(
                backendLogs = (state.backendLogs + line).takeLast(120),
                terminalLines = nextTerminal
            )
        }
    }

    // Terminal built-in shell
    fun executeTerminalCommand(rawInput: String) {
        val cmdLine = rawInput.trim()
        if (cmdLine.isEmpty()) return

        val state = _uiState.value
        val promptPrefix = "C:\\${state.terminalCwdRel.replace('/', '\\')}> $cmdLine"

        val parts = cmdLine.split(Regex("\\s+"))
        val cmd = parts.first().lowercase()
        val args = parts.drop(1)

        if (cmd == "clear" || cmd == "cls") {
            _uiState.update {
                it.copy(
                    terminalLines = emptyList(),
                    terminalCommandHistory = (it.terminalCommandHistory + cmdLine).takeLast(30)
                )
            }
            return
        }

        val outputLines: List<String> = when (cmd) {
            "help" -> listOf(
                "Built-in commands:",
                "  help              Show this command list",
                "  sysinfo           Hardware, GPU, RAM, storage & backend summary",
                "  pwd / ls          Current workspace path / list directory",
                "  cd <dir>          Change workspace directory (Desktop, Documents, ..)",
                "  mkdir <dir>       Create folder in current workspace directory",
                "  cat <file>        Print text file contents",
                "  rm <name>         Move workspace item to Recycle Bin",
                "  ps                List active AeroDesk windows & Host Bridge",
                "  rootcheck         Re-check root / Shizuku status live",
                "  fixlimits [--apply] Show or apply Phantom Process Killer fix",
                "  packs             List runtime packs and installed status",
                "  whoami            Active user & privilege mode",
                "  date              Current system date & time",
                "  clear             Clear console output"
            )
            "pwd" -> listOf("C:\\${state.terminalCwdRel.replace('/', '\\')}")
            "ls", "dir" -> {
                val entries = workspaceFs.list(state.terminalCwdRel).getOrDefault(emptyList())
                if (entries.isEmpty()) {
                    listOf("(empty directory)")
                } else {
                    entries.map { e ->
                        val kind = if (e.isDirectory) "<DIR>" else formatBytes(e.sizeBytes)
                        "${kind.padEnd(11)} ${e.name}"
                    }
                }
            }
            "cd" -> {
                val target = args.firstOrNull().orEmpty()
                val nextRel = when {
                    target.isEmpty() || target == "\\" || target == "/" -> ""
                    target == ".." -> state.terminalCwdRel.substringBeforeLast('/', "")
                    state.terminalCwdRel.isEmpty() -> target
                    else -> "${state.terminalCwdRel}/$target"
                }
                val resolved = workspaceFs.resolveSafe(nextRel)
                if (resolved != null && resolved.isDirectory) {
                    _uiState.update { it.copy(terminalCwdRel = nextRel.trim('/')) }
                    listOf("C:\\${nextRel.trim('/').replace('/', '\\')}")
                } else {
                    listOf("cd: directory not found: $target")
                }
            }
            "mkdir" -> {
                val name = args.joinToString(" ")
                if (name.isBlank()) {
                    listOf("Usage: mkdir <folder_name>")
                } else {
                    workspaceFs.createFolder(state.terminalCwdRel, name).fold(
                        onSuccess = {
                            refreshExplorer()
                            listOf("Created folder '${it.name}'")
                        },
                        onFailure = { listOf("mkdir error: ${it.message}") }
                    )
                }
            }
            "cat", "type" -> {
                val name = args.joinToString(" ")
                if (name.isBlank()) {
                    listOf("Usage: cat <filename>")
                } else {
                    val path = if (state.terminalCwdRel.isEmpty()) name else "${state.terminalCwdRel}/$name"
                    workspaceFs.readText(path).fold(
                        onSuccess = { it.lines() },
                        onFailure = { listOf("cat error: ${it.message}") }
                    )
                }
            }
            "rm", "del" -> {
                val name = args.joinToString(" ")
                if (name.isBlank()) {
                    listOf("Usage: rm <name>")
                } else {
                    val path = if (state.terminalCwdRel.isEmpty()) name else "${state.terminalCwdRel}/$name"
                    workspaceFs.softDelete(path).fold(
                        onSuccess = {
                            refreshExplorer()
                            listOf("Moved '$name' to Recycle Bin.")
                        },
                        onFailure = { listOf("rm error: ${it.message}") }
                    )
                }
            }
            "date" -> listOf(SimpleDateFormat("yyyy-MM-dd HH:mm:ss z", Locale.getDefault()).format(Date()))
            "whoami" -> listOf(
                "aerodesk\\always-possible (mode=${state.profile?.privilegeMode?.name ?: "STANDARD"})"
            )
            "ps" -> buildList {
                add("HostBridgeDaemon   running=${state.hostBridgeRunning}  shell.exec=${state.hostBridgeShellExecEnabled}")
                state.windows.forEach { w ->
                    add("Window[${w.id}]  ${w.title}  minimized=${w.minimized}  maximized=${w.maximized}")
                }
            }
            "sysinfo" -> {
                val p = state.profile
                if (p == null) {
                    listOf("Hardware profile still initializing...")
                } else {
                    listOf(
                        "Device:      ${p.manufacturer} ${p.deviceModel}",
                        "Android:     ${p.androidRelease} (SDK ${p.androidSdkInt})",
                        "Memory:      ${StorageFormatter.formatMb(p.availableRamMb)} / ${StorageFormatter.formatMb(p.totalRamMb)} free (cap ${StorageFormatter.formatMb(p.ramCapMb)} / ${p.ramCapPercent}%)",
                        "Storage:     ${StorageFormatter.formatMb(p.freeInternalStorageMb)} / ${StorageFormatter.formatMb(p.totalInternalStorageMb)} free",
                        "GPU:         ${p.gpuRenderer} (${p.gpuFamily.name})",
                        "Driver Pack: ${p.driverPackId}",
                        "Privilege:   ${p.privilegeMode.name}",
                        "Backend:     ${p.recommendedBackend.name}",
                        "/dev/kvm:    ${p.hasDevKvm} | AVF Feature: ${p.hasAvfSystemFeature}"
                    )
                }
            }
            "rootcheck" -> {
                scope.launch {
                    val snap = privilegeManager.recheckPrivilege(_uiState.value.forceUnrootedTestMode)
                    refreshProfile()
                    _uiState.update { s ->
                        s.copy(
                            terminalLines = (s.terminalLines + listOf(
                                "[rootcheck] active=${snap.activeProvider.kind.name}",
                                "[rootcheck] ${snap.statusDetail}",
                                ""
                            )).takeLast(250)
                        )
                    }
                }
                listOf("Checking root & Shizuku privileges...")
            }
            "fixlimits" -> {
                if (args.firstOrNull() == "--apply") {
                    scope.launch {
                        val res = freeformHelper.applyPhantomProcessFix(_uiState.value.forceUnrootedTestMode)
                        val msg = if (res.exitCode == 0) {
                            "[fixlimits] Applied max_phantom_processes=2147483647 successfully."
                        } else {
                            "[fixlimits] ${res.stderr.ifBlank { "Requires Root, Shizuku, or ADB." }}"
                        }
                        _uiState.update { s ->
                            s.copy(terminalLines = (s.terminalLines + msg + "").takeLast(250))
                        }
                    }
                    listOf("Applying Phantom Process Killer fix...")
                } else {
                    (state.phantomProcessGuide.ifEmpty {
                        "adb shell \"/system/bin/device_config put activity_manager max_phantom_processes 2147483647\""
                    } + "\nTip: run 'fixlimits --apply' if Root or Shizuku is active.").lines()
                }
            }
            "packs" -> {
                val packs = state.packManifest?.packs.orEmpty()
                if (packs.isEmpty()) {
                    listOf("No runtime packs loaded.")
                } else {
                    packs.map { p ->
                        val st = state.packStates[p.id] ?: PackInstallState.NOT_INSTALLED
                        "${p.id}  [$st]  ~${p.approxSizeMb} MiB  sha256=${p.sha256}"
                    }
                }
            }
            else -> {
                if (!state.hostBridgeShellExecEnabled) {
                    listOf(
                        "'$cmd' is not a built-in AeroDesk Terminal command.",
                        "Host Bridge shell.exec is currently DISABLED (enable in Settings -> Privacy & security to allow host shell commands)."
                    )
                } else {
                    scope.launch {
                        val res = hostBridgeClient.call("shell.exec", JSONObject().put("command", cmdLine))
                        val lines = res.fold(
                            onSuccess = { json ->
                                val err = json.optJSONObject("error")
                                if (err != null) {
                                    listOf("RPC error: ${err.optString("message")}")
                                } else {
                                    val r = json.optJSONObject("result")
                                    val out = r?.optString("stdout").orEmpty()
                                    val errOut = r?.optString("stderr").orEmpty()
                                    (out.lines() + errOut.lines()).filter { it.isNotBlank() }
                                        .ifEmpty { listOf("(exit ${r?.optInt("exitCode")})") }
                                }
                            },
                            onFailure = { listOf("Host Bridge call failed: ${it.message}") }
                        )
                        _uiState.update { s ->
                            s.copy(terminalLines = (s.terminalLines + lines + "").takeLast(250))
                        }
                    }
                    listOf("[executing via Host Bridge shell.exec...]")
                }
            }
        }

        _uiState.update { s ->
            s.copy(
                terminalLines = (s.terminalLines + promptPrefix + outputLines + "").takeLast(250),
                terminalCommandHistory = (s.terminalCommandHistory + cmdLine).takeLast(30)
            )
        }
    }

    fun formatBytes(bytes: Long): String = StorageFormatter.formatBytes(bytes)

    fun formatMb(mb: Long): String = StorageFormatter.formatMb(mb)

    private fun sortEntries(entries: List<WorkspaceEntry>, mode: DesktopSortMode): List<WorkspaceEntry> {
        return when (mode) {
            DesktopSortMode.NAME -> entries.sortedWith(
                compareByDescending<WorkspaceEntry> { it.isDirectory }.thenBy { it.name.lowercase() }
            )
            DesktopSortMode.TYPE -> entries.sortedWith(
                compareByDescending<WorkspaceEntry> { it.isDirectory }
                    .thenBy { it.name.substringAfterLast('.', "").lowercase() }
                    .thenBy { it.name.lowercase() }
            )
        }
    }

    companion object {
        private const val LOW_RAM_WARNING_MB = 1024L
        private const val EMBEDDED_WIDTH_PX = 960
        private const val EMBEDDED_HEIGHT_PX = 540
    }
}
