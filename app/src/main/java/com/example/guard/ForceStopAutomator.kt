package com.example.guard

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Automated Force-Stop helper that runs invisibly behind [AccessibilityBlockOverlayController]
 * to genuinely SIGKILL a blocked target app on stock non-rooted Android 14–16 (where
 * ActivityManager.killBackgroundProcesses() is a no-op for third-party packages).
 *
 * Strictly bounded by a 2.5-second timeout and verifies the App Info screen belongs to the exact
 * target app before clicking "Force stop" -> "OK", then immediately returns to Home.
 */
class ForceStopAutomator(
    private val service: AccessibilityService,
    private val scope: CoroutineScope
) {
    private enum class Stage {
        IDLE,
        WAITING_FOR_APP_INFO,
        WAITING_FOR_CONFIRM
    }

    @Volatile
    private var stage: Stage = Stage.IDLE

    @Volatile
    var activeTargetPackage: String? = null
        private set

    @Volatile
    private var activeTargetLabel: String = ""

    private var timeoutJob: Job? = null
    private var lastKillAttemptByPkg = HashMap<String, Long>()

    val isRunning: Boolean
        get() = stage != Stage.IDLE

    fun requestForceStop(
        targetPackage: String,
        targetLabel: String,
        onCompleted: () -> Unit
    ) {
        if (targetPackage.isBlank() || targetPackage == service.packageName) {
            onCompleted()
            return
        }

        val now = System.currentTimeMillis()
        val lastAttempt = lastKillAttemptByPkg[targetPackage] ?: 0L
        if (isRunning || now - lastAttempt < 4_000L) {
            onCompleted()
            return
        }
        lastKillAttemptByPkg[targetPackage] = now

        activeTargetPackage = targetPackage
        activeTargetLabel = targetLabel.lowercase()
        stage = Stage.WAITING_FOR_APP_INFO

        timeoutJob?.cancel()
        timeoutJob = scope.launch(Dispatchers.Main) {
            delay(2_600L)
            if (stage != Stage.IDLE) {
                finishAndReturnHome(onCompleted)
            }
        }

        scope.launch(Dispatchers.Main) {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$targetPackage")
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION or
                        Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                )
            }
            val launched = runCatching {
                service.startActivity(intent)
                true
            }.getOrDefault(false)

            if (!launched) {
                finishAndReturnHome(onCompleted)
            }
        }
    }

    /**
     * Called from AccessibilityService whenever Settings window state/content updates while
     * [isRunning] is true. Returns true if this event was handled by the automator.
     */
    fun onSettingsWindowUpdated(root: AccessibilityNodeInfo?, onCompleted: () -> Unit): Boolean {
        if (stage == Stage.IDLE || root == null) return false

        when (stage) {
            Stage.WAITING_FOR_APP_INFO -> {
                // Verify we are on the target app's App Info page (never touch Wellbeing Lock!)
                val pageText = collectCompactText(root, maxNodes = 80).lowercase()
                if (pageText.contains("wellbeing lock") || pageText.contains(service.packageName.lowercase())) {
                    finishAndReturnHome(onCompleted)
                    return true
                }
                val targetPkg = activeTargetPackage?.lowercase().orEmpty()
                val matchesTarget = (activeTargetLabel.isNotBlank() && pageText.contains(activeTargetLabel)) ||
                    (targetPkg.isNotBlank() && pageText.contains(targetPkg))
                if (!matchesTarget) return true

                val forceStopNode = findForceStopButton(root) ?: return true
                val clickable = findClickableNode(forceStopNode)
                if (clickable == null || !forceStopNode.isEnabled || !clickable.isEnabled) {
                    // Target app is already stopped!
                    finishAndReturnHome(onCompleted)
                    return true
                }

                stage = Stage.WAITING_FOR_CONFIRM
                clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                return true
            }

            Stage.WAITING_FOR_CONFIRM -> {
                val confirmButton = findConfirmDialogButton(root) ?: return true
                val clickable = findClickableNode(confirmButton) ?: return true
                if (clickable.isEnabled) {
                    clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    scope.launch(Dispatchers.Main) {
                        delay(120L)
                        finishAndReturnHome(onCompleted)
                    }
                }
                return true
            }

            Stage.IDLE -> return false
        }
    }

    fun cancel() {
        timeoutJob?.cancel()
        timeoutJob = null
        stage = Stage.IDLE
        activeTargetPackage = null
        activeTargetLabel = ""
    }

    private fun finishAndReturnHome(onCompleted: () -> Unit) {
        timeoutJob?.cancel()
        timeoutJob = null
        stage = Stage.IDLE
        activeTargetPackage = null
        activeTargetLabel = ""
        service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)
        onCompleted()
    }

    private fun findForceStopButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        for (resId in FORCE_STOP_VIEW_IDS) {
            val byId = root.findAccessibilityNodeInfosByViewId(resId)
            val match = byId?.firstOrNull { node ->
                val txt = (node.text?.toString().orEmpty() + " " + node.contentDescription?.toString().orEmpty()).lowercase()
                txt.contains("force stop") || txt.contains("force close") || txt == "stop"
            }
            if (match != null) return match
        }
        for (label in FORCE_STOP_LABELS) {
            val byText = root.findAccessibilityNodeInfosByText(label)
            val match = byText?.firstOrNull { node ->
                val txt = node.text?.toString()?.trim()?.lowercase().orEmpty()
                txt == label || txt.contains("force stop")
            }
            if (match != null) return match
        }
        return null
    }

    private fun findConfirmDialogButton(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val byButton1 = root.findAccessibilityNodeInfosByViewId("android:id/button1")
        if (!byButton1.isNullOrEmpty()) {
            return byButton1.first()
        }
        for (label in CONFIRM_LABELS) {
            val byText = root.findAccessibilityNodeInfosByText(label)
            val match = byText?.firstOrNull { node ->
                val cls = node.className?.toString().orEmpty()
                val txt = node.text?.toString()?.trim()?.lowercase().orEmpty()
                (cls.contains("Button", ignoreCase = true) || node.isClickable) &&
                    (txt == "ok" || txt == "force stop" || txt == "stop")
            }
            if (match != null) return match
        }
        return null
    }

    private fun findClickableNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        var cur: AccessibilityNodeInfo? = node
        var depth = 0
        while (cur != null && depth < 5) {
            if (cur.isClickable) return cur
            cur = cur.parent
            depth++
        }
        return null
    }

    private fun collectCompactText(
        node: AccessibilityNodeInfo?,
        maxNodes: Int,
        out: StringBuilder = StringBuilder(),
        count: IntArray = intArrayOf(0)
    ): String {
        if (node == null || count[0] >= maxNodes) return out.toString()
        count[0]++
        node.text?.let { if (it.isNotBlank()) out.append(it).append(' ') }
        node.contentDescription?.let { if (it.isNotBlank()) out.append(it).append(' ') }
        for (i in 0 until node.childCount) {
            if (count[0] >= maxNodes) break
            collectCompactText(node.getChild(i), maxNodes, out, count)
        }
        return out.toString()
    }

    companion object {
        private val FORCE_STOP_VIEW_IDS = listOf(
            "com.android.settings:id/button2",
            "com.android.settings:id/right_button",
            "com.android.settings:id/button3",
            "com.android.settings:id/force_stop"
        )
        private val FORCE_STOP_LABELS = listOf("force stop", "force close")
        private val CONFIRM_LABELS = listOf("ok", "force stop")
    }
}
