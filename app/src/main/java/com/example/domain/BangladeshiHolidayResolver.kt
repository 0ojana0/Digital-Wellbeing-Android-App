package com.example.domain

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class HolidayStatus(
    val isHolidayNow: Boolean,
    val holidayName: String? = null,
    val sourceLabel: String? = null,
    val endsAtEpochMs: Long = 0L
)

data class UpcomingHoliday(
    val dayKey: String,
    val displayDate: String,
    val title: String,
    val fromCalendar: Boolean
)

/**
 * Pure interface so [StrictEnforcementEngine] can be unit-tested on JVM without Android ContentResolver.
 */
interface HolidayScheduleProvider {
    fun evaluateHoliday(nowMs: Long): HolidayStatus
    fun getUpcomingHolidays(nowMs: Long, limit: Int = 3): List<UpcomingHoliday> = emptyList()
    fun invalidateCache() {}
}

/**
 * Evaluates unrestricted holiday windows for Bangladesh:
 * 1. Weekly weekend holiday: Thursday 6:00 PM (18:00) through Friday 6:00 PM (18:00).
 * 2. Bangladeshi public holidays from the device's Android Calendar (`CalendarContract`, e.g.
 *    Google Calendar's "Holidays in Bangladesh" covering lunar Eid/Puja/Shab-e-Barat dates +
 *    custom government holidays) when READ_CALENDAR is granted.
 * 3. Built-in fixed-date Bangladeshi national public holidays (Feb 21, Mar 26, Apr 14, May 1,
 *    Aug 5, Dec 16, Dec 25) so fixed holidays work immediately even before Calendar sync.
 *
 * All queries are cached per logical day for fast 0ms synchronous lookups from AccessibilityService.
 */
class BangladeshiHolidayResolver(
    private val context: Context? = null
) : HolidayScheduleProvider {

    @Volatile
    private var cachedDayKey: String? = null

    @Volatile
    private var cachedAtEpochMs: Long = 0L

    @Volatile
    private var cachedCalendarHolidaysByDay: Map<String, String> = emptyMap()

    @Volatile
    private var cachedUpcomingFromCalendar: List<UpcomingHoliday> = emptyList()

    override fun invalidateCache() {
        cachedDayKey = null
        cachedAtEpochMs = 0L
        cachedCalendarHolidaysByDay = emptyMap()
        cachedUpcomingFromCalendar = emptyList()
    }

    override fun evaluateHoliday(nowMs: Long): HolidayStatus {
        // 1. Weekly Bangladesh Holiday Window: Thursday 18:00 -> Friday 18:00
        val weeklyStatus = checkWeeklyThuFriWindow(nowMs)
        if (weeklyStatus.isHolidayNow) {
            return weeklyStatus
        }

        // 2. Device Calendar Bangladeshi Holidays (e.g. "Holidays in Bangladesh" / Eid / Durga Puja)
        val dayKey = formatLocalDayKey(nowMs)
        refreshCalendarCacheIfNeeded(nowMs, dayKey)
        val calendarTitle = cachedCalendarHolidaysByDay[dayKey]
        if (!calendarTitle.isNullOrBlank()) {
            return HolidayStatus(
                isHolidayNow = true,
                holidayName = calendarTitle,
                sourceLabel = "Calendar (BD Holiday)",
                endsAtEpochMs = computeEndOfLocalDayMs(nowMs)
            )
        }

        // 3. Built-in Fixed Bangladeshi National Holidays
        val fixedHoliday = matchFixedBangladeshiHoliday(nowMs)
        if (fixedHoliday != null) {
            return HolidayStatus(
                isHolidayNow = true,
                holidayName = fixedHoliday,
                sourceLabel = "Bangladesh National Holiday",
                endsAtEpochMs = computeEndOfLocalDayMs(nowMs)
            )
        }

        return HolidayStatus(isHolidayNow = false)
    }

    override fun getUpcomingHolidays(nowMs: Long, limit: Int): List<UpcomingHoliday> {
        val todayKey = formatLocalDayKey(nowMs)
        refreshCalendarCacheIfNeeded(nowMs, todayKey)

        val merged = LinkedHashMap<String, UpcomingHoliday>()
        for (item in cachedUpcomingFromCalendar) {
            if (item.dayKey >= todayKey) {
                merged.putIfAbsent(item.dayKey, item)
            }
        }

        // Add upcoming fixed Bangladeshi holidays over the next 365 days
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val currentYear = cal.get(Calendar.YEAR)
        val dateFmt = SimpleDateFormat("EEE, MMM d", Locale.getDefault())
        for (year in currentYear..(currentYear + 1)) {
            for (fixed in FIXED_BD_HOLIDAYS) {
                val hCal = Calendar.getInstance().apply {
                    set(year, fixed.monthZeroBased, fixed.dayOfMonth, 0, 0, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                val hKey = formatLocalDayKey(hCal.timeInMillis)
                if (hKey >= todayKey) {
                    merged.putIfAbsent(
                        hKey,
                        UpcomingHoliday(
                            dayKey = hKey,
                            displayDate = dateFmt.format(Date(hCal.timeInMillis)),
                            title = fixed.title,
                            fromCalendar = false
                        )
                    )
                }
            }
        }

        return merged.values
            .sortedBy { it.dayKey }
            .take(limit)
    }

    private fun refreshCalendarCacheIfNeeded(nowMs: Long, todayKey: String) {
        val appContext = context ?: return
        val hasPerm = ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.READ_CALENDAR
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPerm) {
            cachedCalendarHolidaysByDay = emptyMap()
            cachedUpcomingFromCalendar = emptyList()
            return
        }

        if (cachedDayKey == todayKey && (nowMs - cachedAtEpochMs) in 0L until CACHE_TTL_MS) {
            return
        }

        val queried = queryBangladeshiHolidaysFromCalendar(appContext, nowMs)
        cachedCalendarHolidaysByDay = queried.first
        cachedUpcomingFromCalendar = queried.second
        cachedDayKey = todayKey
        cachedAtEpochMs = nowMs
    }

    private fun queryBangladeshiHolidaysFromCalendar(
        context: Context,
        nowMs: Long
    ): Pair<Map<String, String>, List<UpcomingHoliday>> {
        val resolver = context.contentResolver
        val bdCalendarIds = HashSet<Long>()

        // Step 1: Identify dedicated Bangladesh / Holiday calendars on the device
        runCatching {
            val calProjection = arrayOf(
                CalendarContract.Calendars._ID,
                CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                CalendarContract.Calendars.OWNER_ACCOUNT,
                CalendarContract.Calendars.NAME
            )
            resolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                calProjection,
                null,
                null,
                null
            )?.use { cursor ->
                val idIdx = cursor.getColumnIndex(CalendarContract.Calendars._ID)
                val displayIdx = cursor.getColumnIndex(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME)
                val ownerIdx = cursor.getColumnIndex(CalendarContract.Calendars.OWNER_ACCOUNT)
                val nameIdx = cursor.getColumnIndex(CalendarContract.Calendars.NAME)
                while (cursor.moveToNext()) {
                    val id = if (idIdx >= 0) cursor.getLong(idIdx) else continue
                    val display = if (displayIdx >= 0) cursor.getString(displayIdx).orEmpty().lowercase() else ""
                    val owner = if (ownerIdx >= 0) cursor.getString(ownerIdx).orEmpty().lowercase() else ""
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty().lowercase() else ""
                    val combined = "$display $owner $name"
                    val isBdHolidayCal = combined.contains("bangladesh") ||
                        owner.contains(".bd#holiday") ||
                        owner.contains("bd#holiday") ||
                        combined.contains("বাংলাদেশ") ||
                        combined.contains("সরকারি ছুটি")
                    if (isBdHolidayCal) {
                        bdCalendarIds.add(id)
                    }
                }
            }
        }

        // Step 2: Query instances from 1 day before today through 180 days ahead
        val startRange = computeStartOfLocalDayMs(nowMs) - DAY_MS
        val endRange = startRange + 182L * DAY_MS
        val byDay = LinkedHashMap<String, String>()
        val upcoming = ArrayList<UpcomingHoliday>()
        val dateFmt = SimpleDateFormat("EEE, MMM d", Locale.getDefault())

        runCatching {
            val builder = CalendarContract.Instances.CONTENT_URI.buildUpon()
            ContentUris.appendId(builder, startRange)
            ContentUris.appendId(builder, endRange)

            val instProjection = arrayOf(
                CalendarContract.Instances.CALENDAR_ID,
                CalendarContract.Instances.TITLE,
                CalendarContract.Instances.BEGIN,
                CalendarContract.Instances.END,
                CalendarContract.Instances.ALL_DAY
            )

            resolver.query(
                builder.build(),
                instProjection,
                null,
                null,
                "${CalendarContract.Instances.BEGIN} ASC"
            )?.use { cursor ->
                val calIdIdx = cursor.getColumnIndex(CalendarContract.Instances.CALENDAR_ID)
                val titleIdx = cursor.getColumnIndex(CalendarContract.Instances.TITLE)
                val beginIdx = cursor.getColumnIndex(CalendarContract.Instances.BEGIN)
                val endIdx = cursor.getColumnIndex(CalendarContract.Instances.END)
                val allDayIdx = cursor.getColumnIndex(CalendarContract.Instances.ALL_DAY)

                while (cursor.moveToNext()) {
                    val calId = if (calIdIdx >= 0) cursor.getLong(calIdIdx) else -1L
                    val title = if (titleIdx >= 0) cursor.getString(titleIdx).orEmpty().trim() else ""
                    if (title.isBlank()) continue

                    val inBdCalendar = calId in bdCalendarIds
                    if (!inBdCalendar && !isKnownBangladeshiHolidayTitle(title)) continue

                    val beginMs = if (beginIdx >= 0) cursor.getLong(beginIdx) else continue
                    val endMs = if (endIdx >= 0) cursor.getLong(endIdx) else beginMs + DAY_MS
                    val isAllDay = if (allDayIdx >= 0) cursor.getInt(allDayIdx) == 1 else false

                    val eventDayKeys = expandEventDayKeys(beginMs, endMs, isAllDay)
                    for (key in eventDayKeys) {
                        if (!byDay.containsKey(key)) {
                            byDay[key] = title
                            val parsedDate = parseLocalDayKey(key)
                            upcoming.add(
                                UpcomingHoliday(
                                    dayKey = key,
                                    displayDate = if (parsedDate != null) dateFmt.format(parsedDate) else key,
                                    title = title,
                                    fromCalendar = true
                                )
                            )
                        }
                    }
                }
            }
        }

        return byDay to upcoming
    }

    private fun expandEventDayKeys(beginMs: Long, endMs: Long, isAllDay: Boolean): List<String> {
        val result = ArrayList<String>()
        val tz = if (isAllDay) TimeZone.getTimeZone("UTC") else TimeZone.getDefault()
        val cal = Calendar.getInstance(tz).apply {
            timeInMillis = beginMs
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val effectiveEnd = if (endMs > beginMs) endMs - 1L else beginMs
        val endCal = Calendar.getInstance(tz).apply {
            timeInMillis = effectiveEnd
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        var guard = 0
        while (!cal.after(endCal) && guard < 10) {
            result.add(
                String.format(
                    Locale.US,
                    "%04d-%02d-%02d",
                    cal.get(Calendar.YEAR),
                    cal.get(Calendar.MONTH) + 1,
                    cal.get(Calendar.DAY_OF_MONTH)
                )
            )
            cal.add(Calendar.DAY_OF_YEAR, 1)
            guard++
        }
        return result
    }

    companion object {
        private const val CACHE_TTL_MS = 15L * 60_000L
        private const val DAY_MS = 24L * 3600_000L
        const val WEEKLY_HOLIDAY_START_MINUTE = 18 * 60 // Thursday 6:00 PM
        const val WEEKLY_HOLIDAY_END_MINUTE = 18 * 60   // Friday 6:00 PM

        private data class FixedHoliday(
            val monthZeroBased: Int,
            val dayOfMonth: Int,
            val title: String
        )

        private val FIXED_BD_HOLIDAYS = listOf(
            FixedHoliday(Calendar.FEBRUARY, 21, "Shaheed Day & Mother Language Day"),
            FixedHoliday(Calendar.MARCH, 26, "Independence Day (Bangladesh)"),
            FixedHoliday(Calendar.APRIL, 14, "Pahela Baishakh (Bengali New Year)"),
            FixedHoliday(Calendar.MAY, 1, "May Day"),
            FixedHoliday(Calendar.AUGUST, 5, "July Mass Uprising Day"),
            FixedHoliday(Calendar.DECEMBER, 16, "Victory Day (Bangladesh)"),
            FixedHoliday(Calendar.DECEMBER, 25, "Christmas Day")
        )

        private val BD_HOLIDAY_TITLE_KEYWORDS = listOf(
            "eid-ul-fitr", "eid ul fitr", "eid al-fitr", "eid al fitr", "ঈদুল ফিতর",
            "eid-ul-adha", "eid ul adha", "eid al-adha", "eid al adha", "ঈদুল আজহা",
            "shab-e-barat", "shab e barat", "শবে বরাত",
            "shab-e-qadr", "shab e qadr", "laylat al-qadr", "শবে কদর",
            "jumatul bidah", "jumatul wida", "জুমাতুল বিদা",
            "eid-e-milad", "eid e milad", "milad un nabi", "ঈদে মিলাদুন্নবী",
            "ashura", "আশুরা",
            "durga puja", "bijoya dashami", "vijaya dashami", "দুর্গাপূজা", "বিজয়া দশমী",
            "buddha purnima", "বুদ্ধ পূর্ণিমা",
            "janmashtami", "জন্মাষ্টমী",
            "pahela baishakh", "pohela boishakh", "bengali new year", "পহেলা বৈশাখ",
            "shaheed day", "mother language day", "ekushey", "শহীদ দিবস",
            "independence day", "স্বাধীনতা দিবস",
            "victory day", "বিজয় দিবস",
            "july mass uprising", "জুলাই গণঅভ্যুত্থান",
            "may day", "মে দিবস",
            "christmas day", "বড়দিন",
            "bangladesh holiday", "public holiday", "govt holiday", "সরকারি ছুটি"
        )

        fun checkWeeklyThuFriWindow(nowMs: Long): HolidayStatus {
            val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
            val dayOfWeek = cal.get(Calendar.DAY_OF_WEEK)
            val minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)

            val isThuEvening = dayOfWeek == Calendar.THURSDAY && minuteOfDay >= WEEKLY_HOLIDAY_START_MINUTE
            val isFriBeforeSixPm = dayOfWeek == Calendar.FRIDAY && minuteOfDay < WEEKLY_HOLIDAY_END_MINUTE

            if (isThuEvening || isFriBeforeSixPm) {
                val endCal = Calendar.getInstance().apply {
                    timeInMillis = nowMs
                    if (isThuEvening) {
                        add(Calendar.DAY_OF_YEAR, 1)
                    }
                    set(Calendar.HOUR_OF_DAY, 18)
                    set(Calendar.MINUTE, 0)
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 0)
                }
                return HolidayStatus(
                    isHolidayNow = true,
                    holidayName = "Weekly Holiday (Thu 6 PM – Fri 6 PM)",
                    sourceLabel = "Weekly Weekend Holiday",
                    endsAtEpochMs = endCal.timeInMillis
                )
            }
            return HolidayStatus(isHolidayNow = false)
        }

        fun matchFixedBangladeshiHoliday(nowMs: Long): String? {
            val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
            val month = cal.get(Calendar.MONTH)
            val day = cal.get(Calendar.DAY_OF_MONTH)
            return FIXED_BD_HOLIDAYS.firstOrNull {
                it.monthZeroBased == month && it.dayOfMonth == day
            }?.title
        }

        fun isKnownBangladeshiHolidayTitle(title: String): Boolean {
            val lower = title.lowercase(Locale.US)
            return BD_HOLIDAY_TITLE_KEYWORDS.any { lower.contains(it) }
        }

        fun formatLocalDayKey(epochMs: Long): String {
            return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(epochMs))
        }

        private fun parseLocalDayKey(dayKey: String): Date? {
            return runCatching {
                SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(dayKey)
            }.getOrNull()
        }

        private fun computeStartOfLocalDayMs(epochMs: Long): Long {
            return Calendar.getInstance().apply {
                timeInMillis = epochMs
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
        }

        private fun computeEndOfLocalDayMs(epochMs: Long): Long {
            return Calendar.getInstance().apply {
                timeInMillis = epochMs
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                add(Calendar.DAY_OF_YEAR, 1)
            }.timeInMillis
        }
    }
}
