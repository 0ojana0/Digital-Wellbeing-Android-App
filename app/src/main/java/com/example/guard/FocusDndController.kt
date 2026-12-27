package com.example.guard

import android.app.NotificationManager
import android.content.Context

/**
 * Automatically enables Do Not Disturb (Priority Only) while any Focus Mode is active and
 * restores the user's prior interruption filter once Focus Mode ends, using standard
 * ACCESS_NOTIFICATION_POLICY permission (no ADB or root required).
 */
class FocusDndController(private val context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun syncWithFocusState(isFocusActive: Boolean) {
        if (!GuardPermissionsHelper.isDoNotDisturbGranted(context)) return
        if (isFocusActive) {
            enableFocusDnd()
        } else {
            restoreFocusDnd()
        }
    }

    private fun enableFocusDnd() {
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            if (!prefs.getBoolean(KEY_DND_APPLIED_BY_US, false)) {
                prefs.edit()
                    .putInt(KEY_PREV_DND_FILTER, nm.currentInterruptionFilter)
                    .putBoolean(KEY_DND_APPLIED_BY_US, true)
                    .apply()
            }
            if (nm.currentInterruptionFilter != NotificationManager.INTERRUPTION_FILTER_PRIORITY) {
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
            }
        }
    }

    private fun restoreFocusDnd() {
        if (!prefs.getBoolean(KEY_DND_APPLIED_BY_US, false)) return
        runCatching {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                ?: return
            val prevFilter = prefs.getInt(KEY_PREV_DND_FILTER, NotificationManager.INTERRUPTION_FILTER_ALL)
            nm.setInterruptionFilter(prevFilter)
            prefs.edit().putBoolean(KEY_DND_APPLIED_BY_US, false).apply()
        }
    }

    companion object {
        private const val PREFS_NAME = "wellbeing_lock_focus_dnd"
        private const val KEY_DND_APPLIED_BY_US = "dnd_applied_by_us"
        private const val KEY_PREV_DND_FILTER = "prev_dnd_filter"
    }
}
