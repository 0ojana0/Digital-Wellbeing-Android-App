package com.example.guard

import android.app.admin.DeviceAdminReceiver
import android.content.Context
import android.content.Intent

/**
 * Device Administrator receiver that prevents direct uninstallation of Wellbeing Lock
 * from the home screen or Settings while uninstall protection is enrolled.
 */
class StrictDeviceAdminReceiver : DeviceAdminReceiver() {
    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        val blocked = StrictGuardAccessibilityService.onDeviceAdminDisableRequested(context)
        if (blocked) {
            val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_HOME)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            }
            runCatching { context.startActivity(homeIntent) }
        }
        return "Wellbeing Lock Anti-Bypass Shield is active. Pause Settings Shield inside Wellbeing Lock (when no lock or Focus Mode is active) to deactivate."
    }
}
