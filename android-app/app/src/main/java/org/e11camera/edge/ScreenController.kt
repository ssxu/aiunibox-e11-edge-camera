package org.e11camera.edge

import android.util.Log

/**
 * 屏幕电源控制：供 HA 定时自动化开关设备自带屏幕。
 *
 * 开关走 root `input keyevent KEYCODE_POWER`，因为普通应用无法调用
 * `PowerManager.goToSleep()`（需要 DEVICE_POWER 权限）。为避免误反转，
 * 先读 `dumpsys display` 的实际状态，只有状态与目标不一致时才发按键。
 * 读状态不需要 root；按键失败时返回当前真实状态，不乐观上报。
 */
object ScreenController {
    private const val TAG = "ScreenController"
    private val SCREEN_ON_RE = Regex("mScreenOn=(true|false)")
    private val GLOBAL_STATE_RE = Regex("mGlobalDisplayState=(ON|OFF)")
    private val SCREEN_STATE_RE = Regex("mScreenState=(ON|OFF)")
    private val WAKE_LOCK_UID_RE = Regex("ws=WorkSource\\{(\\d+)\\}")
    private val INPUT_EVENT_AGE_RE = Regex("(KeyEvent|MotionEvent), age=(\\d+)ms")

    /** 设备屏幕当前是否点亮；无法判断时返回 null。 */
    fun isScreenOn(): Boolean? {
        val dump = ShellUtil.execSu("dumpsys display")
        SCREEN_ON_RE.find(dump)?.let { return it.groupValues[1] == "true" }
        GLOBAL_STATE_RE.find(dump)?.let { return it.groupValues[1] == "ON" }
        SCREEN_STATE_RE.find(dump)?.let { return it.groupValues[1] == "ON" }
        return null
    }

    /** 打开屏幕；已经点亮时不重复按键。返回当前真实状态。 */
    fun turnOn(): Boolean {
        val on = isScreenOn()
        if (on == null) {
            // 读不到状态，只能盲发一次唤醒按键。
            ShellUtil.execSu("input keyevent KEYCODE_WAKEUP")
            Log.w(TAG, "屏幕状态未知，已盲发唤醒")
            return isScreenOn() ?: true
        }
        if (!on) {
            ShellUtil.execSu("input keyevent KEYCODE_WAKEUP")
            Log.i(TAG, "唤醒屏幕")
        }
        return isScreenOn() ?: on
    }

    /** 熄灭屏幕；已经熄灭时不重复按键。返回当前真实状态。 */
    fun turnOff(): Boolean {
        val on = isScreenOn()
        if (on == null) {
            ShellUtil.execSu("input keyevent KEYCODE_SLEEP")
            Log.w(TAG, "屏幕状态未知，已盲发送休眠")
            return isScreenOn() ?: false
        }
        if (on) {
            ShellUtil.execSu("input keyevent KEYCODE_SLEEP")
            Log.i(TAG, "熄灭屏幕")
        }
        return isScreenOn() ?: on
    }

    /**
     * 设置系统屏幕超时（毫秒）。交给 Android 原生超时和唤醒锁机制处理：
     * 视频播放等保持屏幕唤醒的应用运行时不熄屏，用户操作后按超时时间熄屏。
     */
    fun applyScreenTimeout(timeoutMs: Int) {
        ShellUtil.execSu("settings put system screen_off_timeout $timeoutMs")
        Log.i(TAG, "系统屏幕超时设置为 ${timeoutMs}ms")
    }

    /**
     * 最近一次真实按键/触摸事件距现在多少毫秒。
     * 比 mLastUserActivityTime 更可靠：桌面天气等应用会不断调用 userActivity()，
     * 但那不是用户操作。
     */
    fun lastInputEventAgoMs(): Long? = parseLastInputEventAgoMs(ShellUtil.execSu("dumpsys input"))

    internal fun parseLastInputEventAgoMs(dump: String): Long? {
        val queue = dump.substringAfter("RecentQueue:", "").substringBefore("PendingEvent:")
        return queue.lineSequence()
            .mapNotNull { INPUT_EVENT_AGE_RE.find(it)?.groupValues?.get(2)?.toLongOrNull() }
            .minOrNull()
    }

    /**
     * 是否有非桌面应用持有屏幕唤醒锁。
     * 桌面应用可能常驻 SCREEN_BRIGHT_WAKE_LOCK，需要忽略；
     * 视频播放器等通过 FLAG_KEEP_SCREEN_ON 持有的唤醒锁仍然生效。
     */
    fun screenWakeLockHeld(ignoreUid: Int? = null): Boolean =
        parseScreenWakeLockHeld(ShellUtil.execSu("dumpsys power"), ignoreUid)

    internal fun parseScreenWakeLockHeld(dump: String, ignoreUid: Int?): Boolean {
        return dump.lineSequence().any { line ->
            if (!line.contains("SCREEN_BRIGHT_WAKE_LOCK") && !line.contains("SCREEN_DIM_WAKE_LOCK")) {
                return@any false
            }
            val uid = WAKE_LOCK_UID_RE.find(line)?.groupValues?.get(1)?.toIntOrNull()
            uid == null || uid != ignoreUid
        }
    }
}
