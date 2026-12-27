package org.e11camera.edge

import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/**
 * 内置屏幕节能策略：按白天/夜晚选择系统屏幕超时时间。
 *
 * 实际熄屏交给 Android 原生屏幕超时和唤醒锁机制处理：
 * 视频播放等保持屏幕唤醒的应用运行时不会熄屏，用户操作后按超时时间熄屏。
 */
data class ScreenPolicy(
    val dayIdleMinutes: Int = 1,
    val nightIdleMinutes: Int = 1,
    val nightEnabled: Boolean = false,
    val nightStart: String = "22:00",
    val nightEnd: String = "06:00",
    val personWakeEnabled: Boolean = true
) {
    val enabled: Boolean get() = dayIdleMinutes > 0 || nightIdleMinutes > 0 || nightEnabled

    fun isNight(now: LocalTime): Boolean {
        if (!nightEnabled) return false
        val start = parseTime(nightStart) ?: return false
        val end = parseTime(nightEnd) ?: return false
        if (start == end) return false
        return if (start < end) {
            !now.isBefore(start) && now.isBefore(end)
        } else {
            !now.isBefore(start) || now.isBefore(end)
        }
    }

    /** 当前时刻适用的等待分钟数；0 表示该时段不自动熄屏。 */
    fun idleMinutesAt(now: LocalTime): Int = if (isNight(now)) nightIdleMinutes else dayIdleMinutes

    /** 白天且启用人感亮屏时，检出人才能点亮屏幕；夜间不触发。 */
    fun personWakeActive(now: LocalTime, personPresent: Boolean): Boolean =
        personWakeEnabled && personPresent && !isNight(now)

    /** 转换成系统 screen_off_timeout 毫秒值；0 分钟映射为“永不”。 */
    fun timeoutMsAt(now: LocalTime): Int {
        val minutes = idleMinutesAt(now).coerceIn(0, 1440)
        return if (minutes <= 0) Int.MAX_VALUE else minutes * 60_000
    }

    companion object {
        private val TIME_FORMAT = DateTimeFormatter.ofPattern("HH:mm")
        private val TIME_ZONE: ZoneId = ZoneId.of("Asia/Shanghai")

        /** 与画面时间戳保持一致，固定按东八区判断夜晚时段。 */
        fun now(): LocalTime = LocalTime.now(TIME_ZONE)

        fun parseTime(value: String): LocalTime? = try {
            LocalTime.parse(value.trim(), TIME_FORMAT)
        } catch (_: DateTimeParseException) {
            null
        }

        fun isValidTime(value: String): Boolean = parseTime(value) != null
    }
}
