package com.example.domain

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import com.example.data.local.FocusModeDao
import com.example.data.local.FocusModeEntity

/**
 * Seeds the default daily Night Focus Mode (10:00 PM – 6:00 AM, excluding Thursday night)
 * blocking all common installed social media and browser apps on first launch.
 *
 * Seeded strictly once so manual user edits, schedule changes, or deletions are always preserved.
 */
object DefaultFocusModeSeeder {

    private const val PREFS_NAME = "wellbeing_lock_defaults"
    private const val KEY_NIGHT_FOCUS_SEEDED = "default_night_focus_seeded_v1"

    // Mon(0)=1, Tue(1)=2, Wed(2)=4, Thu(3)=EXCLUDED(0), Fri(4)=16, Sat(5)=32, Sun(6)=64 => 0b1110111
    const val MASK_ALL_EXCEPT_THURSDAY_NIGHT = 0b1110111
    const val START_10_PM_MINUTES = 22 * 60
    const val END_6_AM_MINUTES = 6 * 60

    private val KNOWN_SOCIAL_PACKAGES = setOf(
        "com.instagram.android",
        "com.instagram.lite",
        "com.instagram.barcelona", // Threads
        "com.zhiliaoapp.musically", // TikTok
        "com.ss.android.ugc.trill", // TikTok Asia
        "com.ss.android.ugc.aweme",
        "com.zhiliaoapp.musically.go",
        "com.facebook.katana",
        "com.facebook.lite",
        "com.facebook.orca", // Messenger
        "com.twitter.android", // X / Twitter
        "com.reddit.frontpage",
        "com.snapchat.android",
        "com.google.android.youtube",
        "com.pinterest",
        "com.tumblr",
        "com.linkedin.android",
        "tv.twitch.android.app",
        "com.discord",
        "org.telegram.messenger",
        "org.telegram.messenger.web",
        "com.quora.android",
        "xyz.blueskyweb.app",
        "org.joinmastodon.android",
        "com.whatsapp",
        "com.whatsapp.w4b",
        "com.vkontakte.android",
        "com.sina.weibo",
        "com.lemon.lvoverseas"
    )

    private val KNOWN_BROWSER_PACKAGES = setOf(
        "com.android.chrome",
        "com.chrome.beta",
        "com.chrome.dev",
        "com.chrome.canary",
        "org.mozilla.firefox",
        "org.mozilla.firefox_beta",
        "org.mozilla.fenix",
        "org.mozilla.focus",
        "com.brave.browser",
        "com.microsoft.emmx",
        "com.opera.browser",
        "com.opera.mini.native",
        "com.opera.gx",
        "com.sec.android.app.sbrowser",
        "com.duckduckgo.mobile.android",
        "com.vivaldi.browser",
        "com.kiwibrowser.browser",
        "org.torproject.torbrowser",
        "com.UCMobile.intl",
        "mark.via.gp",
        "com.mi.globalbrowser",
        "com.android.browser",
        "com.ecosia.android",
        "com.yandex.browser",
        "com.cloudmosa.puffinFree",
        "com.hsv.freeadblockerbrowser",
        "com.qwant.liberty",
        "com.alohamobile.browser"
    )

    private val SOCIAL_OR_BROWSER_KEYWORDS = listOf(
        "browser", "chrome", "firefox", "opera", "brave", "vivaldi", "duckduckgo",
        "instagram", "tiktok", "facebook", "twitter", "reddit", "snapchat",
        "youtube", "threads", "pinterest", "twitch", "discord", "bluesky", "mastodon"
    )

    const val DEFAULT_NIGHT_FOCUS_NAME = "Night Focus (10 PM – 6 AM)"

    suspend fun seedIfNeeded(context: Context, focusModeDao: FocusModeDao) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val existingModes = focusModeDao.getAllFocusModesOnce()

        // Ensure no previously seeded Night Focus remains stuck with isDefaultLocked = true
        existingModes.filter { it.isDefaultLocked }.forEach { lockedMode ->
            focusModeDao.upsertFocusMode(lockedMode.copy(isDefaultLocked = false))
        }

        if (prefs.getBoolean(KEY_NIGHT_FOCUS_SEEDED, false)) return

        if (existingModes.isEmpty()) {
            val detectedPackages = detectInstalledSocialAndBrowserPackages(context)
            val targetsCsv = if (detectedPackages.isNotEmpty()) {
                detectedPackages.joinToString(",")
            } else {
                "com.android.chrome,com.google.android.youtube,com.instagram.android,com.zhiliaoapp.musically,com.facebook.katana,com.twitter.android,com.reddit.frontpage"
            }
            focusModeDao.upsertFocusMode(
                FocusModeEntity(
                    name = DEFAULT_NIGHT_FOCUS_NAME,
                    targetPackagesCsv = targetsCsv,
                    scheduleType = FocusModeEntity.TYPE_DAILY,
                    daysOfWeekMask = MASK_ALL_EXCEPT_THURSDAY_NIGHT,
                    startMinuteOfDay = START_10_PM_MINUTES,
                    endMinuteOfDay = END_6_AM_MINUTES,
                    isEnabled = true,
                    isDefaultLocked = false
                )
            )
        }
        prefs.edit().putBoolean(KEY_NIGHT_FOCUS_SEEDED, true).apply()
    }

    fun detectInstalledSocialAndBrowserPackages(context: Context): List<String> {
        val pm = context.packageManager
        val ownPkg = context.packageName
        val matched = LinkedHashSet<String>()

        // 1. Dynamically discover ALL installed web browsers via ACTION_VIEW https://
        runCatching {
            val browserIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).apply {
                addCategory(Intent.CATEGORY_BROWSABLE)
            }
            val browsers = pm.queryIntentActivities(browserIntent, PackageManager.MATCH_ALL)
            browsers.forEach { info ->
                val pkg = info.activityInfo?.packageName
                if (!pkg.isNullOrBlank() && pkg != ownPkg && pkg != "android") {
                    matched.add(pkg)
                }
            }
        }

        // 2. Scan all launchable apps for known social/browser packages, CATEGORY_SOCIAL, or keywords
        runCatching {
            val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }
            val apps = pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
            apps.forEach { info ->
                val pkg = info.activityInfo?.packageName ?: return@forEach
                if (pkg == ownPkg) return@forEach

                val appInfo = info.activityInfo?.applicationInfo
                val labelLower = info.loadLabel(pm).toString().lowercase()
                val pkgLower = pkg.lowercase()

                val isKnown = pkg in KNOWN_SOCIAL_PACKAGES || pkg in KNOWN_BROWSER_PACKAGES
                val isSocialCategory = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                    appInfo?.category == ApplicationInfo.CATEGORY_SOCIAL
                val matchesKeyword = SOCIAL_OR_BROWSER_KEYWORDS.any { kw ->
                    pkgLower.contains(kw) || labelLower.contains(kw)
                }

                if (isKnown || isSocialCategory || matchesKeyword) {
                    matched.add(pkg)
                }
            }
        }

        return matched.sorted()
    }
}
