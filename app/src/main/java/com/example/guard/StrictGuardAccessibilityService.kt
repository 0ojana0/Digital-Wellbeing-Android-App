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

    override fun onServiceConnected() {
        super.onServiceConnected()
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
            }
        }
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
                    handleForegroundPackageEvent(pkg)
                }
            }

            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                inspectAllVisibleWindows()
            }

            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED -> {
                if (pkg != null && isSettingsOrInstallerPackage(pkg)) {
                    inspectSettingsBypassTree(pkg)
                }
            }
        }
    }

    override fun onInterrupt() {
        // Keep enforcement active
    }

    override fun onDestroy() {
        monitorTickerJob?.cancel()
        cacheObserverJob?.cancel()
        if (::forceStopAutomator.isInitialized) forceStopAutomator.cancel()
        if (::overlayController.isInitialized) overlayController.dismiss()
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
            inspectSettingsBypassTree(pkg)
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
        val todayKey = state.currentLogicalDayKey
        val label = app.container.usageStatsRepository.getAppLabel(pkg)

        // 1. Active Focus Mode
        val blockingFocus = cachedFocusModes.firstOrNull { mode ->
            engine.isFocusModeActive(mode, trustedNow) && pkg in mode.targetPackageSet()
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
     * Multi-window / Split-screen / Picture-in-Picture guard: inspects every visible TYPE_APPLICATION
     * window on screen synchronously via cache + asynchronously via engine.
     */
    private fun inspectAllVisibleWindows() {
        val visibleApps = collectVisibleNonLauncherAppPackages()
        if (visibleApps.isEmpty()) return

        for (pkg in visibleApps) {
            if (isSettingsOrInstallerPackage(pkg)) {
                inspectSettingsBypassTree(pkg)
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

                if (::forceStopAutomator.isInitialized && forceStopAutomator.isRunning) {
                    continue
                }

                val isInteractive = powerManager?.isInteractive ?: true
                if (!isInteractive) {
                    lastTrackedForegroundPackage = null
                    activeSessionPkg = null
                    continue
                }

                val visibleApps = collectVisibleNonLauncherAppPackages()
                val activePkg = visibleApps.firstOrNull() ?: queryRecentForegroundPackageFromUsageStats()

                if (activePkg == null) {
                    activeSessionPkg = null
                    continue
                }

                if (isSettingsOrInstallerPackage(activePkg)) {
                    activeSessionPkg = null
                    inspectSettingsBypassTree(activePkg)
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

    private fun inspectSettingsBypassTree(settingsPkg: String) {
        if (::forceStopAutomator.isInitialized && forceStopAutomator.isRunning) return

        val rootNode = runCatching { rootInActiveWindow }.getOrNull() ?: return
        val collectedText = StringBuilder()
        collectNodeText(rootNode, collectedText, maxNodes = 120)
        val screenText = collectedText.toString().lowercase()
        if (screenText.isBlank()) return

        val mentionsOurApp = screenText.contains("wellbeing lock") ||
            screenText.contains(packageName.lowercase())

        val isDateTimeScreen = DATE_TIME_KEYWORDS.any { screenText.contains(it) }
        val isDangerousAppControl = mentionsOurApp && DANGEROUS_SETTINGS_KEYWORDS.any { screenText.contains(it) }
        val isPackageInstallerOnUs = settingsPkg.contains("packageinstaller") && mentionsOurApp

        if (!isDateTimeScreen && !isDangerousAppControl && !isPackageInstallerOnUs) return

        val reasonDetail = when {
            isDateTimeScreen ->
                "Changing system Date & Time or Timezone is blocked while strict rules are active."
            isPackageInstallerOnUs ->
                "Uninstalling Wellbeing Lock is blocked by the Anti-Bypass Shield."
            else ->
                "Modifying Wellbeing Lock permissions, Force Stop, Clear Data, Accessibility, or Device Admin is blocked."
        }

        serviceScope.launch {
            val engine = WellbeingLockApplication.from(this@StrictGuardAccessibilityService)
                .container.enforcementEngine
            val (shouldShield, unlockEpochMs) = engine.shouldShieldSettingsNow()
            if (shouldShield) {
                maskKillAndEjectTarget(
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
        }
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
        val count = node.childCount
        for (i in 0 until count) {
            if (counter[0] >= maxNodes) break
            collectNodeText(node.getChild(i), out, maxNodes, counter)
        }
    }

    /**
     * Multi-layer immediate mask + audio stop + genuine Force-Stop SIGKILL + Home ejection:
     */
    private fun maskKillAndEjectTarget(decision: BlockDecision) {
        val targetPkg = decision.targetPackage
        val isRealAppTarget = targetPkg.isNotBlank() &&
            targetPkg != packageName &&
            !isSettingsOrInstallerPackage(targetPkg)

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

        // 4. Optional BlockedActivity launch if overlay permission granted
        if (!isRealAppTarget && GuardPermissionsHelper.canDrawOverlays(this)) {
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
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
            runCatching { startActivity(homeIntent) }
            delay(180L)

            if (targetPkg.isNotBlank() &&
                targetPkg != packageName &&
                !isSettingsOrInstallerPackage(targetPkg)
            ) {
                runCatching {
                    val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                    am?.killBackgroundProcesses(targetPkg)
                }
            }

            if (dismissOverlayAfter && ::overlayController.isInitialized) {
                delay(140L)
                val stillVisible = collectVisibleNonLauncherAppPackages().contains(targetPkg)
                if (!stillVisible) {
                    lastOverlayDismissedAtMs = System.currentTimeMillis()
                    overlayController.dismiss()
                } else {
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
        if (blockedPkg !in visible) {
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
        return pkg == "com.android.settings" ||
            pkg == "com.google.android.packageinstaller" ||
            pkg == "com.android.packageinstaller" ||
            pkg == "com.samsung.android.settings" ||
            pkg == "com.miui.securitycenter" ||
            pkg == "com.coloros.safecenter"
    }

    private fun isIgnoredSystemTransient(pkg: String): Boolean {
        return pkg == "com.android.systemui" ||
            pkg == "android" ||
            pkg.contains("inputmethod") ||
            pkg.contains("keyboard") ||
            pkg.contains("gboard")
    }

    companion object {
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

        private val DANGEROUS_SETTINGS_KEYWORDS = listOf(
            "force stop",
            "uninstall",
            "clear storage",
            "clear data",
            "disable",
            "deactivate",
            "stop",
            "use wellbeing lock",
            "permit usage access",
            "device admin",
            "accessibility"
        )
    }
}
