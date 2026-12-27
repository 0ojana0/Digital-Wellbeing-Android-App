package com.example.guard

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.example.WellbeingLockApplication
import com.example.data.local.AppLimitEntity
import com.example.data.local.EnforcementStateEntity
import com.example.data.local.FocusModeEntity
import com.example.data.usage.BlockDecision
import com.example.data.usage.BlockReasonType
import com.example.domain.StrictEnforcementEngine
import com.example.ui.blocked.BlockedActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * High-precision real-time enforcement, masking, and process-killing AccessibilityService (v3.1):
 *
 * 1. ZERO-LATENCY SYNCHRONOUS MASKING: Keeps a live in-memory snapshot of all limits, Focus Modes,
 *    and active usage seconds so already-blocked apps are masked synchronously on the Main thread
 *    (< 5ms) inside onAccessibilityEvent before a single interactive frame renders.
 * 2. REAL PROCESS KILLING: Behind the 100% opaque TYPE_ACCESSIBILITY_OVERLAY mask, hijacks audio
 *    focus to immediately pause video/audio, executes ForceStopAutomator to SIGKILL the target app
 *    on Android 14–16, ejects via GLOBAL_ACTION_HOME + Home Intent, and calls killBackgroundProcesses.
 * 3. ACCURATE WINDOW FILTERING: Filters AccessibilityWindowInfo strictly by TYPE_APPLICATION and
 *    never lets the underlying Home launcher suppress detection of a foreground target app.
 * 4. EXACT-SECOND PASSIVE USAGE TIMER: Tracks monotonic elapsed milliseconds for the active app
 *    with periodic UsageStats reconciliation so timers cut off at the exact second without lag.
 */
class StrictGuardAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorTickerJob: Job? = null
    private var cacheObserverJob: Job? = null

    private lateinit var overlayController: AccessibilityBlockOverlayController
    private lateinit var forceStopAutomator: ForceStopAutomator

    // Live in-memory snapshot for 0ms synchronous blocking on Main thread
    @Volatile
    private var cachedLimits: Map<String, AppLimitEntity> = emptyMap()

    @Volatile
    private var cachedFocusModes: List<FocusModeEntity> = emptyList()

    @Volatile
    private var cachedState: EnforcementStateEntity? = null

    // Local fast-path counters updated in real time so 500ms loops never stall on UsageStatsManager
    private val cachedSecondsByPkg = ConcurrentHashMap<String, Long>()
    private val cachedLaunchesByPkg = ConcurrentHashMap<String, Int>()
    private val lastUsageSyncMsByPkg = ConcurrentHashMap<String, Long>()

    @Volatile
    private var lastTrackedForegroundPackage: String? = null

    @Volatile
    private var activeSessionPkg: String? = null

    @Volatile
    private var activeSessionLastTickElapsedMs: Long = 0L

    @Volatile
    private var lastLauncherPackages: Set<String> = emptySet()

    @Volatile
    private var lastOverlayDismissedAtMs: Long = 0L

    @Volatile
    private var isEjectingSettings: Boolean = false

    @Volatile
    private var lastSettingsEjectAtMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        val app = WellbeingLockApplication.from(this)
        overlayController = AccessibilityBlockOverlayController(
            context = this,
            clockTamperGuard = app.container.clockTamperGuard,
            mainScope = serviceScope
        )
        forceStopAutomator = ForceStopAutomator(
            service = this,
            scope = serviceScope
        )
        lastLauncherPackages = resolveHomeLauncherPackages()
        StrictGuardForegroundService.startIfPermitted(this)
        observeLivePolicySnapshot()
        startContinuousMonitorLoop()
    }

    private fun observeLivePolicySnapshot() {
        cacheObserverJob?.cancel()
        cacheObserverJob = serviceScope.launch {
            val engine = WellbeingLockApplication.from(this@StrictGuardAccessibilityService)
                .container.enforcementEngine
            val state = engine.ensureStateAndCheckMidnight()
            cachedState = state
            preloadTodayStats(state.currentLogicalDayKey)

            combine(
                engine.observeEnforcementState(),
                engine.observeAllLimits(),
                engine.observeAllFocusModes()
            ) { s, limits, focusModes ->
                Triple(s, limits, focusModes)
            }.collect { (s, limits, focusModes) ->
                val prevDayKey = cachedState?.currentLogicalDayKey
                cachedState = s
                cachedLimits = limits.associateBy { it.packageName }
                cachedFocusModes = focusModes
                if (s != null && s.currentLogicalDayKey != prevDayKey) {
                    cachedSecondsByPkg.clear()
                    cachedLaunchesByPkg.clear()
                    lastUsageSyncMsByPkg.clear()
                    preloadTodayStats(s.currentLogicalDayKey)
                }
                syncFocusDndState()
            }
        }
    }

    private fun syncFocusDndState() {
        val app = WellbeingLockApplication.from(this)
        val state = cachedState ?: return
        val trustedNow = app.container.clockTamperGuard.evaluate(state).trustedNowMs
        val anyFocusActive = cachedFocusModes.any {
            app.container.enforcementEngine.isFocusModeActive(it, trustedNow, state)
        }
        app.container.focusDndController.syncWithFocusState(anyFocusActive)
    }

    private suspend fun preloadTodayStats(dayKey: String) {
        val db = WellbeingLockApplication.from(this).container.database
        val stats = db.dailyLaunchStatDao().getStatsForDayOnce(dayKey)
        stats.forEach { stat ->
            cachedSecondsByPkg[stat.packageName] =
                maxOf(cachedSecondsByPkg[stat.packageName] ?: 0L, stat.trackedSeconds)
            cachedLaunchesByPkg[stat.packageName] =
                maxOf(cachedLaunchesByPkg[stat.packageName] ?: 0, stat.launchCount)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString()
        val className = event.className?.toString()

        // If ForceStopAutomator is actively killing a blocked app in Settings behind our opaque mask,
        // route Settings events to it and do NOT let Settings Shield interfere.
        if (::forceStopAutomator.isInitialized && forceStopAutomator.isRunning) {
            if (pkg != null && isSettingsOrInstallerPackage(pkg)) {
                val root = runCatching { rootInActiveWindow }.getOrNull()
                forceStopAutomator.onSettingsWindowUpdated(root) {
                    overlayController.updateStatusNote("Target app force-stopped & locked.")
                }
                return
            }
        }

        when (event.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED -> {
                if (!pkg.isNullOrBlank()) {
                    if (isSettingsOrInstallerPackage(pkg) || pkg == "android") {
                        lastTrackedForegroundPackage = pkg
                        activeSessionPkg = null
                        inspectSettingsBypassTree(pkg, className, event.source)
                    } else {
                        if (pkg == "com.android.vending") {
                            inspectSettingsBypassTree(pkg, className, event.source)
                        }
                        handleForegroundPackageEvent(pkg)
                    }
                }
            }

            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                inspectAllVisibleWindows(className)
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (pkg != null && isSettingsOrSystemTamperPackage(pkg)) {
                    inspectSettingsBypassTree(pkg, className, event.source)
                }
            }
        }
    }

    override fun onInterrupt() {
        // Keep enforcement active
    }

    override fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
        }
        monitorTickerJob?.cancel()
        cacheObserverJob?.cancel()
        if (::forceStopAutomator.isInitialized) forceStopAutomator.cancel()
        if (::overlayController.isInitialized) overlayController.dismissAll()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun handleForegroundPackageEvent(pkg: String) {
        if (pkg == packageName) {
            lastTrackedForegroundPackage = pkg
            activeSessionPkg = null
            return
        }

        if (isIgnoredSystemTransient(pkg)) return

        if (pkg in lastLauncherPackages) {
            lastTrackedForegroundPackage = pkg
            activeSessionPkg = null
            maybeDismissOverlayWhenSafe(pkg)
            return
        }

        if (isSettingsOrInstallerPackage(pkg)) {
            lastTrackedForegroundPackage = pkg
            activeSessionPkg = null
            inspectSettingsBypassTree(pkg, null, null)
            return
        }

        val isNewLaunch = lastTrackedForegroundPackage != pkg
        lastTrackedForegroundPackage = pkg
        if (activeSessionPkg != pkg) {
            activeSessionPkg = pkg
            activeSessionLastTickElapsedMs = SystemClock.elapsedRealtime()
        }

        // 0ms SYNCHRONOUS FAST-PATH ON MAIN THREAD!
        val instantDecision = evaluateInstantBlockSync(pkg, isNewLaunch)
        if (instantDecision != null) {
            maskKillAndEjectTarget(instantDecision)
        }

        // Persist exact launch/usage & reconcile asynchronously
        serviceScope.launch {
            val engine = WellbeingLockApplication.from(this@StrictGuardAccessibilityService)
                .container.enforcementEngine
            val shouldSyncUsage = shouldQueryUsageStatsNow(pkg, force = isNewLaunch)
            val decision = engine.evaluatePackageAccess(
                packageName = pkg,
                isNewLaunch = isNewLaunch,
                addActiveSeconds = 0L,
                querySystemUsageStats = shouldSyncUsage
            )
            syncLocalCountersFromDb(pkg)
            if (decision.isBlocked) {
                maskKillAndEjectTarget(decision)
            } else if (instantDecision == null) {
                maybeDismissOverlayWhenSafe(pkg)
            }
        }
    }

    /**
     * Evaluates blocking synchronously in RAM (< 1ms) on the Main thread so an already-locked app,
     * Focus-blocked app, or app hitting its launch/time cap is masked BEFORE a single frame renders.
     */
    private fun evaluateInstantBlockSync(pkg: String, isNewLaunch: Boolean): BlockDecision? {
        val app = WellbeingLockApplication.from(this)
        val engine = app.container.enforcementEngine
        val state = cachedState ?: return null
        val eval = app.container.clockTamperGuard.evaluate(state)
        if (eval.isMidnightReached) return null

        val trustedNow = eval.trustedNowMs
        if (engine.isHolidayUnrestrictedActive(state, trustedNow)) return null

        val todayKey = state.currentLogicalDayKey
        val label = app.container.usageStatsRepository.getAppLabel(pkg)

        // 1. Active Focus Mode
        val blockingFocus = cachedFocusModes.firstOrNull { mode ->
            engine.isFocusModeActive(mode, trustedNow, state) && pkg in mode.targetPackageSet()
        }
        if (blockingFocus != null) {
            return BlockDecision(
                isBlocked = true,
                reasonType = BlockReasonType.FOCUS_MODE,
                targetPackage = pkg,
                targetAppLabel = label,
                headline = "Blocked by Focus Mode",
                detail = "\"${blockingFocus.name}\" strictly blocks $label until the session ends.",
                unlockEpochMs = engine.getFocusModeEndEpochMs(blockingFocus, trustedNow)
            )
        }

        val limit = cachedLimits[pkg] ?: return null

        // 2. Already locked today
        if (limit.lockedDayKey == todayKey) {
            return BlockDecision(
                isBlocked = true,
                reasonType = if (limit.lockedReason?.contains("launch", ignoreCase = true) == true) {
                    BlockReasonType.LAUNCH_LIMIT
                } else {
                    BlockReasonType.TIME_LIMIT
                },
                targetPackage = pkg,
                targetAppLabel = label,
                headline = "Daily Limit Reached",
                detail = limit.lockedReason ?: "$label reached its daily limit. Unlocks at 00:00.",
                unlockEpochMs = state.midnightDeadlineEpochMs
            )
        }

        // 3. Cached time limit reached
        val timeLimitMins = limit.dailyTimeLimitMinutes
        val secondsUsed = cachedSecondsByPkg[pkg] ?: 0L
        if (timeLimitMins != null && secondsUsed >= timeLimitMins * 60L) {
            return BlockDecision(
                isBlocked = true,
                reasonType = BlockReasonType.TIME_LIMIT,
                targetPackage = pkg,
                targetAppLabel = label,
                headline = "Daily Time Limit Reached",
                detail = "$label hit its ${StrictEnforcementEngine.formatMinutesShort(timeLimitMins)} daily time limit.",
                unlockEpochMs = state.midnightDeadlineEpochMs
            )
        }

        // 4. Cached launch limit exceeded
        val launchLimit = limit.dailyLaunchLimit
        val launchesUsed = (cachedLaunchesByPkg[pkg] ?: 0) + if (isNewLaunch) 1 else 0
        if (launchLimit != null && launchesUsed > launchLimit) {
            return BlockDecision(
                isBlocked = true,
                reasonType = BlockReasonType.LAUNCH_LIMIT,
                targetPackage = pkg,
                targetAppLabel = label,
                headline = "Daily Launch Limit Reached",
                detail = "$label hit its $launchLimit-launch daily cap.",
                unlockEpochMs = state.midnightDeadlineEpochMs
            )
        }

        return null
    }

    /**
     * Multi-window / Split-screen / Picture-in-Picture guard: inspects every visible window on
     * screen synchronously (including Settings/Installer/system dialogs) + asynchronously via engine.
     */
    private fun inspectAllVisibleWindows(eventClassName: String? = null) {
        // First inspect any Settings, PackageInstaller, or Android dialog windows across ALL windows
        val tamperPkg = findVisibleSettingsOrTamperPackage()
        if (tamperPkg != null) {
            inspectSettingsBypassTree(tamperPkg, eventClassName, null)
        }

        val visibleApps = collectVisibleNonLauncherAppPackages()
        if (visibleApps.isEmpty()) return

        for (pkg in visibleApps) {
            if (isSettingsOrInstallerPackage(pkg)) {
                inspectSettingsBypassTree(pkg, eventClassName, null)
                continue
            }
            val instant = evaluateInstantBlockSync(pkg, isNewLaunch = false)
            if (instant != null) {
                maskKillAndEjectTarget(instant)
                return
            }
        }

        serviceScope.launch {
            val engine = WellbeingLockApplication.from(this@StrictGuardAccessibilityService)
                .container.enforcementEngine
            for (pkg in visibleApps) {
                if (isSettingsOrInstallerPackage(pkg)) continue
                val decision = engine.evaluatePackageAccess(
                    packageName = pkg,
                    isNewLaunch = false,
                    addActiveSeconds = 0L,
                    querySystemUsageStats = false
                )
                if (decision.isBlocked) {
                    maskKillAndEjectTarget(decision)
                    break
                }
            }
        }
    }

    /**
     * 500ms high-precision continuous loop:
     * - Inspects ONLY real TYPE_APPLICATION windows (never tricked by the underlying launcher!).
     * - Checks Settings/Installer/Dialog windows even in split-screen mode.
     * - Tracks exact monotonic elapsed seconds for the active app so passive video playback cuts off
     *   at the exact limit second.
     * - Reconciles with UsageStatsManager only every 10s per app so the loop stays instant & lag-free.
     */
    private fun startContinuousMonitorLoop() {
        monitorTickerJob?.cancel()
        monitorTickerJob = serviceScope.launch {
            val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
            val engine = WellbeingLockApplication.from(this@StrictGuardAccessibilityService)
                .container.enforcementEngine

            while (isActive) {
                delay(500L)
                syncFocusDndState()

                if (::forceStopAutomator.isInitialized && forceStopAutomator.isRunning) {
                    continue
                }

                val isInteractive = powerManager?.isInteractive ?: true
                if (!isInteractive) {
                    lastTrackedForegroundPackage = null
                    activeSessionPkg = null
                    continue
                }

                // Always check Settings / PackageInstaller / Device Admin dialogs first (even in split screen)
                val visibleTamperPkg = findVisibleSettingsOrTamperPackage()
                if (visibleTamperPkg != null) {
                    inspectSettingsBypassTree(visibleTamperPkg, null, null)
                }

                val visibleApps = collectVisibleNonLauncherAppPackages()
                val activePkg = visibleApps.firstOrNull() ?: queryRecentForegroundPackageFromUsageStats()

                if (activePkg == null) {
                    activeSessionPkg = null
                    continue
                }

                if (isSettingsOrInstallerPackage(activePkg)) {
                    activeSessionPkg = null
                    inspectSettingsBypassTree(activePkg, null, null)
                    continue
                }

                // Compute exact monotonic elapsed whole seconds for the foreground session
                val nowElapsed = SystemClock.elapsedRealtime()
                val addSeconds: Long
                if (activeSessionPkg == activePkg && activeSessionLastTickElapsedMs > 0L) {
                    val deltaSec = (nowElapsed - activeSessionLastTickElapsedMs) / 1000L
                    if (deltaSec >= 1L) {
                        addSeconds = deltaSec.coerceAtMost(3L)
                        activeSessionLastTickElapsedMs += deltaSec * 1000L
                    } else {
                        addSeconds = 0L
                    }
                } else {
                    activeSessionPkg = activePkg
                    activeSessionLastTickElapsedMs = nowElapsed
                    addSeconds = 0L
                }

                val isNewLaunch = lastTrackedForegroundPackage != activePkg
                lastTrackedForegroundPackage = activePkg

                if (addSeconds > 0L) {
                    cachedSecondsByPkg[activePkg] = (cachedSecondsByPkg[activePkg] ?: 0L) + addSeconds
                }

                val targets = if (visibleApps.isNotEmpty()) {
                    visibleApps.filterNot { isSettingsOrInstallerPackage(it) }
                } else {
                    listOf(activePkg)
                }

                for (pkg in targets) {
                    val syncUsage = shouldQueryUsageStatsNow(pkg, force = isNewLaunch)
                    val decision = engine.evaluatePackageAccess(
                        packageName = pkg,
                        isNewLaunch = isNewLaunch && pkg == activePkg,
                        addActiveSeconds = if (pkg == activePkg) addSeconds else 0L,
                        querySystemUsageStats = syncUsage
                    )
                    syncLocalCountersFromDb(pkg)
                    if (decision.isBlocked) {
                        maskKillAndEjectTarget(decision)
                        break
                    }
                }
            }
        }
    }

    private fun shouldQueryUsageStatsNow(pkg: String, force: Boolean): Boolean {
        val now = SystemClock.elapsedRealtime()
        val last = lastUsageSyncMsByPkg[pkg] ?: 0L
        if (force || now - last >= 10_000L) {
            lastUsageSyncMsByPkg[pkg] = now
            return true
        }
        return false
    }

    private suspend fun syncLocalCountersFromDb(pkg: String) {
        val dayKey = cachedState?.currentLogicalDayKey ?: return
        val db = WellbeingLockApplication.from(this).container.database
        val stat = db.dailyLaunchStatDao().getStat(pkg, dayKey) ?: return
        cachedSecondsByPkg[pkg] = maxOf(cachedSecondsByPkg[pkg] ?: 0L, stat.trackedSeconds)
        cachedLaunchesByPkg[pkg] = maxOf(cachedLaunchesByPkg[pkg] ?: 0, stat.launchCount)
    }

    /**
     * Collects ONLY non-launcher, non-system-transient application windows currently visible on screen.
     * Fixes the critical bug where the underlying Home launcher in `windows` previously shadowed
     * foreground target apps.
     */
    private fun collectVisibleNonLauncherAppPackages(): List<String> {
        val result = LinkedHashSet<String>()
        try {
            rootInActiveWindow?.packageName?.toString()?.let { pkg ->
                if (isTrackableTargetPackage(pkg)) {
                    result.add(pkg)
                }
            }
        } catch (_: Exception) {
            // Transient detachment
        }

        try {
            val currentWindows = windows
            if (currentWindows != null) {
                for (window in currentWindows) {
                    if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
                    val root = window.root ?: continue
                    val pkg = root.packageName?.toString()
                    if (!pkg.isNullOrBlank() && isTrackableTargetPackage(pkg)) {
                        result.add(pkg)
                    }
                }
            }
        } catch (_: Exception) {
            // Transient detachment
        }
        return result.toList()
    }

    private fun isTrackableTargetPackage(pkg: String): Boolean {
        return pkg.isNotBlank() &&
            pkg != packageName &&
            pkg !in lastLauncherPackages &&
            !isIgnoredSystemTransient(pkg)
    }

    private fun queryRecentForegroundPackageFromUsageStats(): String? {
        val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return null
        val now = System.currentTimeMillis()
        val windowStart = maxOf(now - 4_000L, lastOverlayDismissedAtMs + 300L)
        if (windowStart >= now) return null
        return try {
            val events = usm.queryEvents(windowStart, now)
            val event = UsageEvents.Event()
            var latestResumedPkg: String? = null
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val pkg = event.packageName ?: continue
                if (isIgnoredSystemTransient(pkg)) continue
                when (event.eventType) {
                    UsageEvents.Event.ACTIVITY_RESUMED -> latestResumedPkg = pkg
                    UsageEvents.Event.ACTIVITY_PAUSED,
                    UsageEvents.Event.ACTIVITY_STOPPED -> {
                        if (latestResumedPkg == pkg) latestResumedPkg = null
                    }
                }
            }
            if (latestResumedPkg != null && isTrackableTargetPackage(latestResumedPkg)) {
                latestResumedPkg
            } else {
                null
            }
        } catch (_: SecurityException) {
            null
        }
    }

    private fun findVisibleSettingsOrTamperPackage(): String? {
        runCatching {
            val activePkg = rootInActiveWindow?.packageName?.toString()
            if (!activePkg.isNullOrBlank() && isSettingsOrSystemTamperPackage(activePkg)) {
                return activePkg
            }
        }
        runCatching {
            val currentWindows = windows ?: return null
            for (window in currentWindows) {
                val pkg = window.root?.packageName?.toString() ?: continue
                if (isSettingsOrSystemTamperPackage(pkg)) {
                    return pkg
                }
            }
        }
        return null
    }

    private fun inspectSettingsBypassTree(
        settingsPkg: String,
        eventClassName: String?,
        eventSource: AccessibilityNodeInfo?
    ) {
        if (::forceStopAutomator.isInitialized && forceStopAutomator.isRunning) return

        val collectedText = StringBuilder()
        val counter = intArrayOf(0)
        val maxNodes = 420

        if (eventSource != null) {
            collectNodeText(eventSource, collectedText, maxNodes, counter)
        }
        runCatching { rootInActiveWindow }.getOrNull()?.let { root ->
            val rootPkg = root.packageName?.toString()
            if (rootPkg == null || rootPkg == settingsPkg || isSettingsOrSystemTamperPackage(rootPkg)) {
                collectNodeText(root, collectedText, maxNodes, counter)
            }
        }
        runCatching {
            val currentWindows = windows
            if (currentWindows != null) {
                for (window in currentWindows) {
                    if (counter[0] >= maxNodes) break
                    val root = window.root ?: continue
                    val wPkg = root.packageName?.toString() ?: continue
                    if (wPkg == settingsPkg || isSettingsOrSystemTamperPackage(wPkg)) {
                        collectNodeText(root, collectedText, maxNodes, counter)
                    }
                }
            }
        }

        val screenText = collectedText.toString().lowercase()
        val classNameLower = eventClassName?.lowercase().orEmpty()
        if (screenText.isBlank() && classNameLower.isBlank()) return

        val mentionsOurApp = screenText.contains("wellbeing lock") ||
            screenText.contains("wellbeinglock") ||
            screenText.contains("uninstall shield") ||
            screenText.contains(packageName.lowercase()) ||
            screenText.contains("strictdeviceadminreceiver") ||
            screenText.contains("disabling wellbeing lock")

        // 1. Device Admin deactivation (allow initial activation when not yet active)
        val isDeviceAdminContext = classNameLower.contains("deviceadmin") ||
            screenText.contains("device admin") ||
            screenText.contains("deactivate this device admin") ||
            screenText.contains("remove active admin") ||
            screenText.contains("uninstall shield") ||
            screenText.contains("disabling wellbeing lock")
        val hasDeactivateLanguage = screenText.contains("deactivate") ||
            screenText.contains("remove active admin") ||
            screenText.contains("disabling wellbeing lock")
        val isDeviceAdminDeactivate = isDeviceAdminContext && mentionsOurApp &&
            (GuardPermissionsHelper.isDeviceAdminActive(this) || hasDeactivateLanguage)

        // 2. Uninstall dialog / PackageInstaller / Play Store uninstall
        val hasUninstallLanguage = classNameLower.contains("uninstall") ||
            screenText.contains("uninstall") ||
            screenText.contains("do you want to delete") ||
            screenText.contains("remove this app")
        val isUninstallAttempt = mentionsOurApp && hasUninstallLanguage

        // 3. Wellbeing Lock App Info tamper (Force Stop, Clear Storage/Data, Disable)
        val isAppInfoTamper = mentionsOurApp && (
            classNameLower.contains("installedappdetails") ||
                classNameLower.contains("appinfo") ||
                screenText.contains("force stop") ||
                screenText.contains("clear storage") ||
                screenText.contains("clear data") ||
                screenText.contains("clear cache")
            )

        // 4. Accessibility Service disable (Accessibility is ALREADY running right now)
        val isAccessibilityTamper = mentionsOurApp && (
            classNameLower.contains("accessibilityservice") ||
                classNameLower.contains("toggleaccessibility") ||
                screenText.contains("use wellbeing lock") ||
                screenText.contains("wellbeing lock shortcut") ||
                screenText.contains("stop wellbeing lock") ||
                screenText.contains("use service") ||
                ((classNameLower.contains("accessibility") || screenText.contains("accessibility")) &&
                    (screenText.contains("turn off") || screenText.contains("stop") || screenText.contains("deactivate") || screenText.contains("disable")))
            )

        // 5. Revoking already-granted permissions (never blocks initial setup when not yet granted)
        val isPermissionRevokeAttempt = mentionsOurApp && (
            ((screenText.contains("permit usage access") || screenText.contains("usage access")) &&
                GuardPermissionsHelper.isUsageAccessGranted(this)) ||
                ((screenText.contains("display over other apps") || screenText.contains("appear on top")) &&
                    GuardPermissionsHelper.canDrawOverlays(this)) ||
                (screenText.contains("do not disturb") &&
                    GuardPermissionsHelper.isDoNotDisturbGranted(this)) ||
                ((screenText.contains("alarms & reminders") || screenText.contains("allow setting alarms")) &&
                    GuardPermissionsHelper.canScheduleExactAlarms(this)) ||
                ((screenText.contains("battery optimization") || screenText.contains("battery usage")) &&
                    GuardPermissionsHelper.isIgnoringBatteryOptimizations(this))
            )

        // 6. Date & Time / Timezone tampering
        val isDateTimeScreen = settingsPkg != "com.android.vending" && (
            classNameLower.contains("datetime") ||
                classNameLower.contains("timezone") ||
                DATE_TIME_KEYWORDS.any { screenText.contains(it) }
            )

        val isCriticalTamper = isDeviceAdminDeactivate ||
            isUninstallAttempt ||
            isAppInfoTamper ||
            isAccessibilityTamper ||
            isPermissionRevokeAttempt

        if (!isCriticalTamper && !isDateTimeScreen) return

        // 0ms SYNCHRONOUS SHIELD EVALUATION ON MAIN THREAD!
        val engine = WellbeingLockApplication.from(this).container.enforcementEngine
        val (shouldShield, unlockEpochMs) = engine.evaluateSettingsShieldSync(
            state = cachedState,
            limits = cachedLimits.values,
            focusModes = cachedFocusModes,
            isTamperCriticalAction = isCriticalTamper
        )
        if (!shouldShield) return

        val reasonDetail = when {
            isDeviceAdminDeactivate ->
                "Deactivating Wellbeing Lock Device Admin is blocked by the Anti-Bypass Shield."
            isUninstallAttempt ->
                "Uninstalling Wellbeing Lock is blocked by the Anti-Bypass Shield."
            isAccessibilityTamper ->
                "Disabling Wellbeing Lock Accessibility Service is blocked by the Anti-Bypass Shield."
            isDateTimeScreen ->
                "Changing system Date & Time or Timezone is blocked while strict rules are active."
            else ->
                "Modifying Wellbeing Lock permissions, Force Stop, or Clear Storage is blocked by the Anti-Bypass Shield."
        }

        killAndEjectSettingsActivity(
            BlockDecision(
                isBlocked = true,
                reasonType = BlockReasonType.ANTI_BYPASS_SHIELD,
                targetPackage = settingsPkg,
                targetAppLabel = "System Settings",
                headline = "Anti-Bypass Shield Triggered",
                detail = reasonDetail,
                unlockEpochMs = unlockEpochMs
            )
        )
    }

    private fun collectNodeText(
        node: AccessibilityNodeInfo?,
        out: StringBuilder,
        maxNodes: Int,
        counter: IntArray = intArrayOf(0)
    ) {
        if (node == null || counter[0] >= maxNodes) return
        counter[0]++
        node.text?.let { if (it.isNotBlank()) out.append(it).append(' ') }
        node.contentDescription?.let { if (it.isNotBlank()) out.append(it).append(' ') }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            node.hintText?.let { if (it.isNotBlank()) out.append(it).append(' ') }
        }
        val count = node.childCount
        for (i in 0 until count) {
            if (counter[0] >= maxNodes) break
            collectNodeText(node.getChild(i), out, maxNodes, counter)
        }
    }

    /**
     * Immediately masks and ACTUALLY KILLS/FINISHES dangerous Settings & PackageInstaller
     * activities (DeviceAdminAdd, UninstallerActivity, InstalledAppDetails, AccessibilitySettings)
     * using a GLOBAL_ACTION_BACK cascade behind our FLAG_NOT_FOCUSABLE opaque overlay, followed by
     * GLOBAL_ACTION_HOME + Home Intent + background process teardown.
     */
    private fun killAndEjectSettingsActivity(decision: BlockDecision) {
        val targetPkg = decision.targetPackage

        // 1. 0ms synchronous opaque overlay (blocks all touches immediately while letting BACK finish Settings!)
        if (::overlayController.isInitialized) {
            overlayController.show(
                decision = decision,
                statusNote = "Closing protected Settings screen…",
                onReturnHomeClicked = {
                    ejectHomeAndKillLegacy(targetPkg, dismissOverlayAfter = true)
                }
            )
        }

        val now = SystemClock.elapsedRealtime()
        if (isEjectingSettings && now - lastSettingsEjectAtMs < 450L) {
            return
        }
        isEjectingSettings = true
        lastSettingsEjectAtMs = now

        // 2. Fire first BACK synchronously on the calling thread if possible, then finish cascade on Main
        serviceScope.launch(Dispatchers.Main.immediate) {
            try {
                // Step A: Pop DeviceAdminAdd / UninstallerActivity / InstalledAppDetails / AlertDialog
                performGlobalAction(GLOBAL_ACTION_BACK)
                delay(95L)

                // Step B: Pop parent Settings screen (DeviceAdminSettings / App List / Accessibility)
                if (findVisibleSettingsOrTamperPackage() != null) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    delay(95L)
                }

                // Step C: One more BACK if still nested inside Settings
                if (findVisibleSettingsOrTamperPackage() != null) {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    delay(75L)
                }

                // Step D: Force exit to Home launcher
                performGlobalAction(GLOBAL_ACTION_HOME)
                val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
                }
                runCatching { startActivity(homeIntent) }

                delay(160L)

                // Step E: Tear down backgrounded Settings / PackageInstaller processes where OS permits
                val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                if (am != null) {
                    val killList = linkedSetOf(
                        targetPkg,
                        "com.android.settings",
                        "com.google.android.packageinstaller",
                        "com.android.packageinstaller"
                    )
                    killList.filter { it.isNotBlank() && it != packageName && it != "android" }.forEach { pkg ->
                        runCatching { am.killBackgroundProcesses(pkg) }
                    }
                }

                if (::overlayController.isInitialized) {
                    overlayController.updateStatusNote("Protected Settings activity closed.")
                }
            } finally {
                isEjectingSettings = false
            }
        }
    }

    /**
     * Multi-layer immediate mask + audio stop + genuine Force-Stop SIGKILL + Home ejection:
     */
    private fun maskKillAndEjectTarget(decision: BlockDecision) {
        val targetPkg = decision.targetPackage
        if (isSettingsOrSystemTamperPackage(targetPkg)) {
            killAndEjectSettingsActivity(decision)
            return
        }
        val isRealAppTarget = targetPkg.isNotBlank() && targetPkg != packageName

        // 1. Instant 100% opaque Accessibility mask (0ms synchronous when on Main thread!)
        if (::overlayController.isInitialized) {
            overlayController.show(
                decision = decision,
                statusNote = if (isRealAppTarget) "Force-stopping & locking app…" else "Anti-Bypass Shield active",
                onReturnHomeClicked = {
                    if (::forceStopAutomator.isInitialized) forceStopAutomator.cancel()
                    ejectHomeAndKillLegacy(targetPkg, dismissOverlayAfter = true)
                }
            )
        }

        // 2. Immediately silence any video/audio playing in the target app
        if (isRealAppTarget) {
            hijackAudioFocusBriefly()
        }

        // 3. Genuine Force-Stop (SIGKILL) behind the opaque mask for target apps
        if (isRealAppTarget && ::forceStopAutomator.isInitialized) {
            forceStopAutomator.requestForceStop(
                targetPackage = targetPkg,
                targetLabel = decision.targetAppLabel,
                onCompleted = {
                    ejectHomeAndKillLegacy(targetPkg, dismissOverlayAfter = false)
                }
            )
        } else {
            ejectHomeAndKillLegacy(targetPkg, dismissOverlayAfter = false)
        }

        // 4. Fallback BlockedActivity only if Accessibility overlay failed to attach
        if (::overlayController.isInitialized && !overlayController.isShowing && GuardPermissionsHelper.canDrawOverlays(this)) {
            serviceScope.launch(Dispatchers.Main) {
                val intent = BlockedActivity.createIntent(
                    context = this@StrictGuardAccessibilityService,
                    appLabel = decision.targetAppLabel,
                    headline = decision.headline,
                    detail = decision.detail,
                    reasonType = decision.reasonType ?: BlockReasonType.TIME_LIMIT,
                    unlockEpochMs = decision.unlockEpochMs
                )
                runCatching { startActivity(intent) }
            }
        }
    }

    private fun hijackAudioFocusBriefly() {
        runCatching {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .build()
                am.requestAudioFocus(request)
                serviceScope.launch {
                    delay(800L)
                    runCatching { am.abandonAudioFocusRequest(request) }
                }
            } else {
                @Suppress("DEPRECATION")
                am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            }
        }
    }

    private fun ejectHomeAndKillLegacy(targetPkg: String, dismissOverlayAfter: Boolean) {
        serviceScope.launch(Dispatchers.Main) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            }
            runCatching { startActivity(homeIntent) }
            delay(180L)

            if (targetPkg.isNotBlank() && targetPkg != packageName && targetPkg != "android") {
                runCatching {
                    val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                    am?.killBackgroundProcesses(targetPkg)
                }
            }

            if (dismissOverlayAfter && ::overlayController.isInitialized) {
                delay(140L)
                val stillVisible = if (isSettingsOrSystemTamperPackage(targetPkg)) {
                    findVisibleSettingsOrTamperPackage() != null
                } else {
                    collectVisibleNonLauncherAppPackages().contains(targetPkg)
                }
                if (!stillVisible) {
                    lastOverlayDismissedAtMs = System.currentTimeMillis()
                    overlayController.dismiss()
                } else {
                    performGlobalAction(GLOBAL_ACTION_BACK)
                    delay(80L)
                    performGlobalAction(GLOBAL_ACTION_HOME)
                }
            }
        }
    }

    private fun maybeDismissOverlayWhenSafe(newAllowedPkg: String) {
        if (!::overlayController.isInitialized || !overlayController.isShowing) return
        if (::forceStopAutomator.isInitialized && forceStopAutomator.isRunning) return
        val blockedPkg = overlayController.currentBlockedPackage ?: return
        if (newAllowedPkg == blockedPkg) return
        val elapsedSinceShow = System.currentTimeMillis() - overlayController.shownAtEpochMs
        if (elapsedSinceShow < 1_800L) return
        val visible = collectVisibleNonLauncherAppPackages()
        if (blockedPkg !in visible && (!isSettingsOrSystemTamperPackage(blockedPkg) || findVisibleSettingsOrTamperPackage() == null)) {
            lastOverlayDismissedAtMs = System.currentTimeMillis()
            overlayController.dismiss()
        }
    }

    private fun resolveHomeLauncherPackages(): Set<String> {
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        return runCatching {
            packageManager.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                .mapNotNull { it.activityInfo?.packageName }
                .toSet()
        }.getOrDefault(emptySet())
    }

    private fun isSettingsOrInstallerPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower == "com.android.settings" ||
            lower == "com.google.android.packageinstaller" ||
            lower == "com.android.packageinstaller" ||
            lower == "com.samsung.android.settings" ||
            lower == "com.samsung.android.packageinstaller" ||
            lower == "com.miui.securitycenter" ||
            lower == "com.miui.packageinstaller" ||
            lower == "com.coloros.safecenter" ||
            lower == "com.oplus.safecenter" ||
            lower == "com.oplus.appdetail" ||
            lower == "com.coloros.appdetail" ||
            lower == "com.oneplus.security" ||
            lower == "com.vivo.permissionmanager" ||
            lower == "com.huawei.systemmanager" ||
            lower == "com.iqoo.secure" ||
            lower.contains("packageinstaller") ||
            lower.contains("permissioncontroller") ||
            lower.endsWith(".settings") ||
            lower.contains("securitycenter") ||
            lower.contains("safecenter") ||
            lower.contains("appdetail")
    }

    private fun isSettingsOrSystemTamperPackage(pkg: String): Boolean {
        return isSettingsOrInstallerPackage(pkg) ||
            pkg == "android" ||
            pkg == "com.android.vending"
    }

    private fun isIgnoredSystemTransient(pkg: String): Boolean {
        return pkg == "com.android.systemui" ||
            pkg == "android" ||
            pkg.contains("inputmethod") ||
            pkg.contains("keyboard") ||
            pkg.contains("gboard")
    }

    companion object {
        @Volatile
        private var activeInstance: StrictGuardAccessibilityService? = null

        /**
         * Direct hook invoked by [StrictDeviceAdminReceiver.onDisableRequested] the instant
         * someone attempts to deactivate Device Admin in Android Settings.
         * Returns true if Settings Shield is armed and the deactivation screen is being killed.
         */
        fun onDeviceAdminDisableRequested(context: Context): Boolean {
            val instance = activeInstance ?: return false
            val engine = WellbeingLockApplication.from(context).container.enforcementEngine
            val (shouldShield, unlockEpochMs) = engine.evaluateSettingsShieldSync(
                state = instance.cachedState,
                limits = instance.cachedLimits.values,
                focusModes = instance.cachedFocusModes,
                isTamperCriticalAction = true
            )
            if (!shouldShield) return false

            instance.killAndEjectSettingsActivity(
                BlockDecision(
                    isBlocked = true,
                    reasonType = BlockReasonType.ANTI_BYPASS_SHIELD,
                    targetPackage = "com.android.settings",
                    targetAppLabel = "Device Admin Settings",
                    headline = "Anti-Bypass Shield Triggered",
                    detail = "Deactivating Wellbeing Lock Device Admin is blocked. Pause Settings Shield inside Wellbeing Lock (when unlocked) first.",
                    unlockEpochMs = unlockEpochMs
                )
            )
            return true
        }

        private val DATE_TIME_KEYWORDS = listOf(
            "set time automatically",
            "date & time",
            "date and time",
            "automatic date",
            "select time zone",
            "use network-provided time",
            "set date",
            "set time"
        )
    }
}
