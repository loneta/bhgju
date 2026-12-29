package ir.ahramit.app

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/** Tehran-time helpers and Jalali calendar conversion without extra libraries. */
internal object PersianCalendar {
    val zone: TimeZone = TimeZone.getTimeZone("Asia/Tehran")
    private val persianDigits = charArrayOf('۰','۱','۲','۳','۴','۵','۶','۷','۸','۹')
    val monthNames = listOf("فروردین","اردیبهشت","خرداد","تیر","مرداد","شهریور","مهر","آبان","آذر","دی","بهمن","اسفند")

    fun calendar(at: Long = System.currentTimeMillis()): Calendar = GregorianCalendar(zone, Locale.forLanguageTag("fa-IR")).apply {
        firstDayOfWeek = Calendar.SATURDAY
        minimalDaysInFirstWeek = 1
        timeInMillis = at
    }

    fun startOfDay(at: Long = System.currentTimeMillis()): Long = calendar(at).apply {
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    fun dayOffset(offset: Int, from: Long = System.currentTimeMillis()): Long = calendar(startOfDay(from)).apply {
        add(Calendar.DAY_OF_MONTH, offset)
    }.timeInMillis

    fun startOfWeek(at: Long): Long = calendar(startOfDay(at)).apply {
        val back = (get(Calendar.DAY_OF_WEEK) - Calendar.SATURDAY + 7) % 7
        add(Calendar.DAY_OF_MONTH, -back)
    }.timeInMillis

    fun periodRange(period: String, at: Long): Pair<Long, Long> {
        val (jy, jm, _) = jalaliParts(at)
        return when (period) {
            "سال" -> epochAtJalali(jy, 1, 1) to epochAtJalali(jy + 1, 1, 1)
            "ماه" -> {
                val (ny, nm) = if (jm == 12) (jy + 1) to 1 else jy to (jm + 1)
                epochAtJalali(jy, jm, 1) to epochAtJalali(ny, nm, 1)
            }
            "هفته" -> startOfWeek(at).let { it to calendar(it).apply { add(Calendar.DAY_OF_MONTH, 7) }.timeInMillis }
            else -> startOfDay(at).let { it to calendar(it).apply { add(Calendar.DAY_OF_MONTH, 1) }.timeInMillis }
        }
    }

    fun monthTitle(at: Long): String {
        val (year, month, _) = jalaliParts(at)
        return "${monthNames[month - 1]} ${fa(year)}"
    }

    fun dateLabel(at: Long, includeWeekday: Boolean = false): String {
        val c = calendar(at)
        val (year, month, day) = jalaliParts(at)
        val date = "${fa(year)} ${monthNames[month - 1]} ${fa(day)}"
        if (!includeWeekday) return date
        val days = arrayOf("", "یکشنبه", "دوشنبه", "سه‌شنبه", "چهارشنبه", "پنجشنبه", "جمعه", "شنبه")
        return "${days[c.get(Calendar.DAY_OF_WEEK)]}، $date"
    }

    fun timeLabel(at: Long): String {
        val c = calendar(at)
        return "${fa(c.get(Calendar.HOUR_OF_DAY).toString().padStart(2, '0'))}:${fa(c.get(Calendar.MINUTE).toString().padStart(2, '0'))}"
    }

    fun fa(value: Int): String = fa(value.toString())
    fun fa(value: String): String = buildString(value.length) {
        value.forEach { ch -> append(if (ch in '0'..'9') persianDigits[ch - '0'] else ch) }
    }

    fun jalaliParts(at: Long): Triple<Int, Int, Int> {
        val g = calendar(at)
        return gregorianToJalali(g.get(Calendar.YEAR), g.get(Calendar.MONTH) + 1, g.get(Calendar.DAY_OF_MONTH))
    }

    fun fromJalali(year: Int, month: Int, day: Int): Long = epochAtJalali(year, month, day)

    fun daysInJalaliMonth(year: Int, month: Int): Int = when (month) {
        in 1..6 -> 31
        in 7..11 -> 30
        12 -> if (epochAtJalali(year + 1, 1, 1) - epochAtJalali(year, 1, 1) >= 366L * 24L * 60L * 60L * 1000L) 30 else 29
        else -> 30
    }

    private fun epochAtJalali(jy: Int, jm: Int, jd: Int): Long {
        val (gy, gm, gd) = jalaliToGregorian(jy, jm, jd)
        return GregorianCalendar(zone, Locale.forLanguageTag("fa-IR")).apply {
            clear(); set(gy, gm - 1, gd, 0, 0, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
    }

    private fun gregorianToJalali(gy: Int, gm: Int, gd: Int): Triple<Int, Int, Int> {
        val gdm = intArrayOf(0, 31, 59, 90, 120, 151, 181, 212, 243, 273, 304, 334)
        val gy2 = if (gm > 2) gy + 1 else gy
        var days = 355666 + 365 * gy + (gy2 + 3) / 4 - (gy2 + 99) / 100 + (gy2 + 399) / 400 + gd + gdm[gm - 1]
        var jy = -1595 + 33 * (days / 12053)
        days %= 12053
        jy += 4 * (days / 1461)
        days %= 1461
        if (days > 365) { jy += (days - 1) / 365; days = (days - 1) % 365 }
        val jm: Int
        val jd: Int
        if (days < 186) { jm = 1 + days / 31; jd = 1 + days % 31 }
        else { jm = 7 + (days - 186) / 30; jd = 1 + (days - 186) % 30 }
        return Triple(jy, jm, jd)
    }

    private fun jalaliToGregorian(jy: Int, jm: Int, jd: Int): Triple<Int, Int, Int> {
        val jy2 = jy + 1595
        var days = -355668 + 365 * jy2 + (jy2 / 33) * 8 + ((jy2 % 33 + 3) / 4) + jd
        days += if (jm <= 6) (jm - 1) * 31 else (jm - 7) * 30 + 186
        var gy = 400 * (days / 146097)
        days %= 146097
        if (days > 36524) {
            gy += 100 * ((days - 1) / 36524)
            days = (days - 1) % 36524
            if (days >= 365) days++
        }
        gy += 4 * (days / 1461)
        days %= 1461
        if (days > 365) { gy += (days - 1) / 365; days = (days - 1) % 365 }
        var gd = days + 1
        val leap = (gy % 4 == 0 && gy % 100 != 0) || gy % 400 == 0
        val monthDays = intArrayOf(31, if (leap) 29 else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
        var gm = 0
        while (gm < 12 && gd > monthDays[gm]) { gd -= monthDays[gm]; gm++ }
        return Triple(gy, gm + 1, gd)
    }
}
