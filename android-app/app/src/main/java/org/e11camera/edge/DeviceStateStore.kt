package org.e11camera.edge

import android.content.Context
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * 保存 Home Assistant 需要的设备状态。
 *
 * 云台没有可靠的硬件绝对零点，因此这里只维护“软件位置”。首次部署时当前位置为 0，
 * 之后每次由本应用发出的转动都会更新位置；外部直接调用厂商工具会造成位置漂移。
 */
class DeviceStateStore(context: Context) {
    companion object {
        private const val PREFS = "e11_device_state"
        private const val KEY_POSITION = "pan_position_steps"
        private const val KEY_PRESETS = "pan_presets"
        private const val KEY_PRIVACY = "privacy_mode"
        private const val KEY_SCENE = "scene_mode"
        private const val KEY_IRCUT = "ircut"
        private const val KEY_FILL_LIGHT = "fill_light"
        private const val KEY_MOTION_DETECTION = "motion_detection_enabled"
        private const val KEY_MOTION_SENSITIVITY = "motion_sensitivity"
        private const val KEY_MOTION_ROI = "motion_roi"
        private const val KEY_VISION_CLASSES = "vision_classes"
        private const val KEY_SMB_ENABLED = "smb_enabled"
        private const val KEY_SMB_HOST = "smb_host"
        private const val KEY_SMB_PORT = "smb_port"
        private const val KEY_SMB_SHARE = "smb_share"
        private const val KEY_SMB_USER = "smb_user"
        private const val KEY_SMB_PASSWORD = "smb_password"
        private const val KEY_SMB_DIR = "smb_dir"
        private const val KEY_CLIP_RETENTION_DAYS = "clip_retention_days"
        private const val KEY_BARK_KEY = "bark_key"
        private const val KEY_BARK_TARGETS = "bark_targets"
        private const val KEY_SCREEN_IDLE_MINUTES = "screen_idle_minutes"
        private const val KEY_SCREEN_NIGHT_IDLE_MINUTES = "screen_night_idle_minutes"
        private const val KEY_SCREEN_NIGHT_ENABLED = "screen_night_enabled"
        private const val KEY_SCREEN_NIGHT_START = "screen_night_start"
        private const val KEY_SCREEN_NIGHT_END = "screen_night_end"
        private const val KEY_SCREEN_PERSON_WAKE = "screen_person_wake_enabled"
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val position = AtomicInteger(prefs.getInt(KEY_POSITION, 0))
    private val bootCount = android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)

    /** 同一次开机内保留手动暂停；设备重启默认恢复，隐私开关另行保留。 */
    var captureEnabled: Boolean
        get() = prefs.getInt("capture_boot", -2) != bootCount || prefs.getBoolean("capture_enabled", true)
        set(value) { prefs.edit().putInt("capture_boot", bootCount).putBoolean("capture_enabled", value).apply() }

    fun positionSteps(): Int = position.get()

    fun positionDegrees(): Double =
        position.get() * 360.0 / MotorController.STEPS_PER_CIRCLE

    @Synchronized
    fun applyMovement(deltaSteps: Int) {
        val half = MotorController.STEPS_PER_CIRCLE / 2
        var next = (position.get() + deltaSteps) % MotorController.STEPS_PER_CIRCLE
        if (next > half) next -= MotorController.STEPS_PER_CIRCLE
        if (next < -half) next += MotorController.STEPS_PER_CIRCLE
        position.set(next)
        prefs.edit().putInt(KEY_POSITION, next).apply()
    }

    fun setSoftZero() {
        position.set(0)
        prefs.edit().putInt(KEY_POSITION, 0).apply()
    }

    @Synchronized
    fun savePreset(name: String): Boolean {
        if (!name.matches(Regex("[A-Za-z0-9_-]{1,32}"))) return false
        val presets = readPresets()
        presets.put(name, position.get())
        prefs.edit().putString(KEY_PRESETS, presets.toString()).apply()
        return true
    }

    @Synchronized
    fun presetPosition(name: String): Int? {
        val presets = readPresets()
        return if (presets.has(name)) presets.optInt(name) else null
    }

    @Synchronized
    fun presetNames(): List<String> {
        val presets = readPresets()
        val names = mutableListOf<String>()
        val keys = presets.keys()
        while (keys.hasNext()) names += keys.next()
        if ("home" !in names) {
            presets.put("home", 0)
            prefs.edit().putString(KEY_PRESETS, presets.toString()).apply()
            names += "home"
        }
        return names.sorted()
    }

    private fun readPresets(): JSONObject =
        try {
            JSONObject(prefs.getString(KEY_PRESETS, """{"home":0}""") ?: """{"home":0}""")
        } catch (_: Exception) {
            JSONObject("""{"home":0}""")
        }

    var privacyMode: Boolean
        get() = prefs.getBoolean(KEY_PRIVACY, false)
        set(value) {
            prefs.edit().putBoolean(KEY_PRIVACY, value).apply()
        }

    var sceneMode: Int
        get() = prefs.getInt(KEY_SCENE, 2)
        set(value) {
            prefs.edit().putInt(KEY_SCENE, value.coerceIn(0, 2)).apply()
        }

    var ircutEnabled: Boolean
        get() = prefs.getBoolean(KEY_IRCUT, false)
        set(value) {
            prefs.edit().putBoolean(KEY_IRCUT, value).apply()
        }

    var fillLightLevel: Int
        get() = prefs.getInt(KEY_FILL_LIGHT, 0)
        set(value) {
            prefs.edit().putInt(KEY_FILL_LIGHT, value.coerceIn(0, 255)).apply()
        }

    /** 移动侦测总开关（动作检测 + NPU 人体上下文 + 事件短片）。
     *  用同步 commit：守护脚本 force-stop 重启 App 时，apply 的异步落盘可能丢失。 */
    var motionDetectionEnabled: Boolean
        get() = prefs.getBoolean(KEY_MOTION_DETECTION, false)
        set(value) {
            prefs.edit().putBoolean(KEY_MOTION_DETECTION, value).commit()
        }

    /** 移动侦测灵敏度：0=低 1=中 2=高 */
    var motionSensitivity: Int
        get() = prefs.getInt(KEY_MOTION_SENSITIVITY, 1)
        set(value) {
            prefs.edit().putInt(KEY_MOTION_SENSITIVITY, value.coerceIn(0, 2)).commit()
        }

    /** 动作检测重点区域："x,y,w,h" 归一化坐标（0-1），默认全画面。 */
    var motionRoi: String
        get() = prefs.getString(KEY_MOTION_ROI, "0,0,1,1") ?: "0,0,1,1"
        set(value) {
            prefs.edit().putString(KEY_MOTION_ROI, value).commit()
        }

    /** 视觉检测启用的 COCO 类别 id 集合，逗号分隔存储；默认只 person(0)。 */
    var visionClasses: Set<Int>
        get() = prefs.getString(KEY_VISION_CLASSES, "0")
            ?.split(",")
            ?.mapNotNull { it.trim().toIntOrNull() }
            ?.filter { it in 0 until NpuDetector.COCO_LABELS.size }
            ?.toSet()
            ?.ifEmpty { setOf(0) }
            ?: setOf(0)
        set(value) {
            val normalized = value.filter { it in 0 until NpuDetector.COCO_LABELS.size }
            val effective = normalized.ifEmpty { setOf(0) }
            prefs.edit().putString(KEY_VISION_CLASSES, effective.sorted().joinToString(",")).commit()
        }

    var smbEnabled: Boolean
        get() = prefs.getBoolean(KEY_SMB_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_SMB_ENABLED, value).commit() }

    var smbHost: String
        get() = prefs.getString(KEY_SMB_HOST, "") ?: ""
        set(value) { prefs.edit().putString(KEY_SMB_HOST, value.trim()).commit() }

    var smbPort: Int
        get() = prefs.getInt(KEY_SMB_PORT, 445)
        set(value) { prefs.edit().putInt(KEY_SMB_PORT, value.coerceIn(1, 65535)).commit() }

    var smbShare: String
        get() = prefs.getString(KEY_SMB_SHARE, "") ?: ""
        set(value) { prefs.edit().putString(KEY_SMB_SHARE, value.trim()).commit() }

    var smbUser: String
        get() = prefs.getString(KEY_SMB_USER, "") ?: ""
        set(value) { prefs.edit().putString(KEY_SMB_USER, value.trim()).commit() }

    var smbPassword: String
        get() = prefs.getString(KEY_SMB_PASSWORD, "") ?: ""
        set(value) { prefs.edit().putString(KEY_SMB_PASSWORD, value).commit() }

    var smbDir: String
        get() = prefs.getString(KEY_SMB_DIR, "e11-events") ?: "e11-events"
        set(value) { prefs.edit().putString(KEY_SMB_DIR, value.trim()).commit() }

    /** SMB 配置是否完整可尝试连接。 */
    fun smbConfigured(): Boolean =
        smbEnabled && smbHost.isNotBlank() && smbShare.isNotBlank()

    /** 短片保留天数；0 表示只按数量与容量上限淘汰。 */
    var clipRetentionDays: Int
        get() = prefs.getInt(KEY_CLIP_RETENTION_DAYS, 0).coerceIn(0, 3650)
        set(value) { prefs.edit().putInt(KEY_CLIP_RETENTION_DAYS, value.coerceIn(0, 3650)).commit() }

    /** 白天无活动自动熄屏等待分钟数；0 表示关闭，默认 1 分钟。 */
    var screenDayIdleMinutes: Int
        get() = prefs.getInt(KEY_SCREEN_IDLE_MINUTES, 1).coerceIn(0, 1440)
        set(value) { prefs.edit().putInt(KEY_SCREEN_IDLE_MINUTES, value.coerceIn(0, 1440)).commit() }

    /** 夜晚无活动自动熄屏等待分钟数；0 表示整夜熄灭，默认 1 分钟。 */
    var screenNightIdleMinutes: Int
        get() = prefs.getInt(KEY_SCREEN_NIGHT_IDLE_MINUTES, 1).coerceIn(0, 1440)
        set(value) { prefs.edit().putInt(KEY_SCREEN_NIGHT_IDLE_MINUTES, value.coerceIn(0, 1440)).commit() }

    /** 夜晚固定熄屏开关；时间段默认 22:00-06:00，跨午夜。 */
    var screenNightEnabled: Boolean
        get() = prefs.getBoolean(KEY_SCREEN_NIGHT_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_SCREEN_NIGHT_ENABLED, value).commit() }

    var screenNightStart: String
        get() = prefs.getString(KEY_SCREEN_NIGHT_START, "22:00") ?: "22:00"
        set(value) {
            val normalized = value.trim()
            if (ScreenPolicy.isValidTime(normalized)) {
                prefs.edit().putString(KEY_SCREEN_NIGHT_START, normalized).commit()
            }
        }

    var screenNightEnd: String
        get() = prefs.getString(KEY_SCREEN_NIGHT_END, "06:00") ?: "06:00"
        set(value) {
            val normalized = value.trim()
            if (ScreenPolicy.isValidTime(normalized)) {
                prefs.edit().putString(KEY_SCREEN_NIGHT_END, normalized).commit()
            }
        }

    /** 白天 NPU 检出人时点亮屏幕并保持；夜间不触发。 */
    var screenPersonWakeEnabled: Boolean
        get() = prefs.getBoolean(KEY_SCREEN_PERSON_WAKE, true)
        set(value) { prefs.edit().putBoolean(KEY_SCREEN_PERSON_WAKE, value).commit() }

    /** Bark 直推 Key（旧单设备字段，仅用于向 barkTargets 迁移） */
    var barkKey: String
        get() = prefs.getString(KEY_BARK_KEY, "") ?: ""
        set(value) {
            prefs.edit().putString(KEY_BARK_KEY, value.trim()).commit()
        }

    /** Bark 推送目标列表 JSON：[{"name":"..","key":"..","enabled":true}]。
     *  首次读取时把旧单 Key 字段迁移为默认目标。 */
    var barkTargets: String
        get() {
            val stored = prefs.getString(KEY_BARK_TARGETS, "") ?: ""
            if (stored.isNotEmpty()) return stored
            val legacy = barkKey
            if (legacy.isEmpty()) return "[]"
            val seeded = org.json.JSONArray()
                .put(
                    org.json.JSONObject()
                        .put("name", "默认设备")
                        .put("key", legacy)
                        .put("enabled", true)
                )
                .toString()
            prefs.edit().putString(KEY_BARK_TARGETS, seeded).commit()
            return seeded
        }
        set(value) {
            prefs.edit().putString(KEY_BARK_TARGETS, value).commit()
        }
}
