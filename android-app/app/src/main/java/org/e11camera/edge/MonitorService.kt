package org.e11camera.edge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import java.io.File
import java.util.concurrent.ScheduledFuture
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 监控前台服务：持有摄像头采集器 + Web 服务器生命周期。
 * 启动后，局域网可访问 http://设备IP:8080。
 */
class MonitorService : Service() {

    companion object {
        private const val TAG = "MonitorService"
        private const val CHANNEL_ID = "e11_edge_camera"
        private const val NOTIFICATION_ID = 1
        const val PORT = 8080
        const val ACTION_RESTART_CAMERA = "org.e11camera.edge.RESTART_CAMERA"

        @Volatile
        var instance: MonitorService? = null
    }

    private var streamer: CameraStreamer? = null
    private var motor: MotorController? = null
    private var server: WebServer? = null
    private var viewerWatcher: ViewerWatcher? = null
    private var rtspPublisher: RtspPublisher? = null
    private var credentialsStore: CredentialsStore? = null
    private var tokenManager: TokenManager? = null
    private var deviceState: DeviceStateStore? = null
    private var motionDetector: MotionDetector? = null
    private var npuDetector: NpuDetector? = null
    private var barkNotifier: BarkNotifier? = null
    private var eventStore: EventStore? = null
    private var eventClipRecorder: EventClipRecorder? = null
    private var startedAtMs: Long = 0
    private val runtimeScheduler = Executors.newSingleThreadScheduledExecutor()
    private val screenScheduler = Executors.newSingleThreadScheduledExecutor()
    private val videoDemand = VideoDemandPolicy()
    @Volatile private var appliedScreenTimeoutMs = -1
    @Volatile private var lastMediaPlayingAtMs = 0L
    @Volatile private var lastInputEventAtMs = 0L
    @Volatile private var homeUidCache: Int? = null
    @Volatile private var videoRuntimeMode = VideoDemandPolicy.Mode.MANUAL_PAUSED
    private var runtimeVideoWanted = false
    private var runtimeActivatedAtMs = 0L
    private var runtimeCheckFuture: ScheduledFuture<*>? = null
    private val npuStartupExecutor = Executors.newSingleThreadExecutor()
    private val npuStartupGeneration = AtomicLong(0)
    @Volatile private var npuStartupFuture: Future<*>? = null
    @Volatile private var initializing = false
    @Volatile private var resourcesClosing = true

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Log.i(TAG, "MonitorService onCreate")
        lastInputEventAtMs = SystemClock.elapsedRealtime()
        instance = this
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Log.i(TAG, "启动监控服务")
        startForeground(NOTIFICATION_ID, buildNotification())

        if (intent?.action == ACTION_RESTART_CAMERA) {
            restartCamera()
            return START_STICKY
        }
        if (streamer != null || initializing) {
            Log.i(TAG, "监控服务已运行，忽略重复启动")
            return START_STICKY
        }
        initializing = true
        try {
            val s = CameraStreamer(this)
            val state = DeviceStateStore(this)
            Thread {
                LedController.allOff()
                state.fillLightLevel = 0
            }.start()
            val m = MotorController(state)
            val bark = BarkNotifier(state)
            val store = EventStore(this)
            applySmbStorage(store, state)
            val clipRecorder = EventClipRecorder(store)
            val motion = MotionDetector(s, state, m) { notifyMotionEvent() }
            val npu = NpuDetector(this, s)

            // 局域网 HTTP 控制服务。
            val credentials = CredentialsStore(File(filesDir, "e11_credentials"))
            val tokens = TokenManager(credentials)
            val security = ApiSecurity(credentials, tokens)
            credentialsStore = credentials
            tokenManager = tokens
            val srv = WebServer(this, s, m, state, security, PORT)
            srv.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
            Log.i(TAG, "HTTP 服务已启动，端口 $PORT")
            streamer = s
            s.onEncoderReady = { encoder -> startEncoderConsumers(s, encoder) }
            motor = m
            deviceState = state
            startScreenPolicyScheduler()
            server = srv
            motionDetector = motion
            npuDetector = npu
            npu.onPersonPresentChanged = { present ->
                if (present) {
                    try {
                        screenScheduler.execute { applyScreenTimeoutPolicy() }
                    } catch (_: java.util.concurrent.RejectedExecutionException) {
                    }
                }
            }
            barkNotifier = bark
            eventStore = store
            eventClipRecorder = clipRecorder
            resourcesClosing = false
            startedAtMs = System.currentTimeMillis()

            val watcher = ViewerWatcher(
                markerPath = File(filesDir, "viewer-state/watchers").absolutePath,
                onWatchingChanged = {
                    if (!runtimeScheduler.isShutdown) {
                        try {
                            runtimeScheduler.execute { onWatchingChanged() }
                        } catch (_: java.util.concurrent.RejectedExecutionException) { }
                    }
                }
            )
            viewerWatcher = watcher
            watcher.start()
            synchronized(this) {
                if (state.captureEnabled && !state.privacyMode) videoDemand.touch(SystemClock.elapsedRealtime())
                reconcileVideoRuntime()
            }

            // 移动侦测：开机若已启用则恢复。
            if (state.motionDetectionEnabled && !state.privacyMode && state.captureEnabled) {
                startMotionMonitoring(s)
            }

            runtimeScheduler.scheduleAtFixedRate({
                val current = streamer ?: return@scheduleAtFixedRate
                if (!videoRuntimeMode.needsVideo) return@scheduleAtFixedRate
                if (SystemClock.elapsedRealtime() - runtimeActivatedAtMs < 10_000L) return@scheduleAtFixedRate
                val encoderHealthy = current.h264Encoder?.isOutputHealthy(10_000) == true
                if (!current.isRunning || !encoderHealthy) {
                    Log.w(
                        TAG,
                        "摄像头健康检查失败 camera=${current.isRunning} encoder=$encoderHealthy，准备恢复"
                    )
                    current.restartCapture()
                }
            }, 15, 10, TimeUnit.SECONDS)
        } catch (e: Exception) {
            Log.e(TAG, "服务启动失败", e)
            cleanupResources()
        } finally {
            initializing = false
        }

        return START_STICKY
    }

    override fun onDestroy() {
        Log.i(TAG, "MonitorService onDestroy")
        runtimeScheduler.shutdownNow()
        cleanupResources()
        screenScheduler.shutdownNow()
        npuStartupExecutor.shutdownNow()
        instance = null
        super.onDestroy()
    }

    private fun cleanupResources() {
        synchronized(this) {
            resourcesClosing = true
            streamer?.onEncoderReady = null
            runtimeVideoWanted = false
            videoRuntimeMode = VideoDemandPolicy.Mode.MANUAL_PAUSED
            runtimeCheckFuture?.cancel(false)
            runtimeCheckFuture = null
            videoDemand.clear()
        }
        cancelNpuStartup()
        cleanupSafely("HTTP 服务") { server?.stop() }
        cleanupSafely("RTSP 推流") { rtspPublisher?.stop() }
        cleanupSafely("事件短片") { eventClipRecorder?.release() }
        cleanupSafely("动作检测") { motionDetector?.stop() }
        cleanupSafely("NPU 人体检测") { npuDetector?.stop() }
        cleanupSafely("观看状态") { viewerWatcher?.stop() }
        cleanupSafely("摄像头编码") { streamer?.stop() }
        cleanupSafely("云台电机") { motor?.shutdown() }
        rtspPublisher = null
        motionDetector = null
        npuDetector = null
        eventClipRecorder = null
        eventStore = null
        viewerWatcher = null
        server = null
        streamer = null
        motor = null
        deviceState = null
    }

    private inline fun cleanupSafely(name: String, action: () -> Unit) {
        try {
            action()
        } catch (e: Exception) {
            Log.w(TAG, "$name 停止异常", e)
        }
    }

    /** 获取采集器（供 MainActivity 设置预览 Surface） */
    fun getStreamer(): CameraStreamer? = streamer

    /** 重启摄像头（预览 Surface 变化时调用，重新绑定 capture session） */
    fun restartCamera() {
        if (deviceState?.privacyMode == true || deviceState?.captureEnabled == false) return
        val s = streamer ?: return
        try {
            synchronized(this) { videoDemand.touch(SystemClock.elapsedRealtime()); reconcileVideoRuntime() }
            s.restartCapture()
            Log.i(TAG, "摄像头会话正在重建（含预览）")
        } catch (e: Exception) {
            Log.w(TAG, "重启摄像头异常", e)
        }
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val ch = NotificationChannel(
                CHANNEL_ID, "E11 边缘摄像头服务", NotificationManager.IMPORTANCE_LOW
            )
            mgr.createNotificationChannel(ch)
        }
        val ip = NetworkUtil.getIpAddress(this)
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("AIUniBOX-E11 摄像头运行中")
            .setContentText("http://$ip:$PORT")
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setOngoing(true)
            .build()
    }

    fun isWebRunning(): Boolean = try {
        server != null
    } catch (_: Exception) {
        false
    }

    fun uptimeSeconds(): Long =
        if (startedAtMs == 0L) 0 else (System.currentTimeMillis() - startedAtMs) / 1000

    fun isRtspPublishing(): Boolean = rtspPublisher?.connected == true

    data class RuntimeHealth(
        val state: String, val captureEnabled: Boolean, val privacy: Boolean,
        val cameraExpected: Boolean, val cameraOn: Boolean, val streamReady: Boolean,
        val rtspPublishing: Boolean, val warmingUp: Boolean,
        val activeRequests: Int, val externalDemands: Int
    )

    @Synchronized
    fun runtimeHealth(): RuntimeHealth {
        val state = deviceState
        val s = streamer
        return RuntimeHealth(
            videoRuntimeMode.value, state?.captureEnabled == true, state?.privacyMode == true,
            videoRuntimeMode.needsVideo, s?.isRunning == true,
            s?.h264Encoder?.isOutputHealthy() == true, isRtspPublishing(),
            videoRuntimeMode.needsVideo && SystemClock.elapsedRealtime() - runtimeActivatedAtMs < 10_000L,
            videoDemand.requestCount, videoDemand.externalCount
        )
    }

    /** Held until a media response closes; manual pause/privacy still overrides it. */
    interface VideoLease : AutoCloseable {
        val isActive: Boolean
    }

    @Synchronized
    fun acquireVideoDemand(): VideoLease? {
        if (resourcesClosing) return null
        val state = deviceState ?: return null
        if (!state.captureEnabled || state.privacyMode || streamer == null) return null
        val lease = videoDemand.acquire(SystemClock.elapsedRealtime())
        reconcileVideoRuntime()
        return object : VideoLease {
            private val closed = java.util.concurrent.atomic.AtomicBoolean(false)
            override val isActive: Boolean get() = synchronized(this@MonitorService) {
                !closed.get() && !resourcesClosing && videoDemand.hasRequest(lease) &&
                    state.captureEnabled && !state.privacyMode
            }
            override fun close() {
                if (!closed.compareAndSet(false, true)) return
                synchronized(this@MonitorService) {
                    videoDemand.release(lease, SystemClock.elapsedRealtime())
                    reconcileVideoRuntime()
                }
            }
        }
    }

    /** MediaMTX on-demand hook renews this finite lease while its reader exists. */
    @Synchronized
    fun renewMediaDemand(enabled: Boolean): Boolean {
        if (resourcesClosing) return false
        val state = deviceState ?: return false
        if (enabled && (!state.captureEnabled || state.privacyMode)) return false
        videoDemand.renewExternal("mediamtx", enabled, SystemClock.elapsedRealtime())
        reconcileVideoRuntime()
        return true
    }

    @Synchronized
    private fun onWatchingChanged() {
        if (streamer == null) return
        videoDemand.touch(SystemClock.elapsedRealtime())
        reconcileVideoRuntime()
    }

    private fun demandInput(): VideoDemandPolicy.Input {
        val state = deviceState
        return VideoDemandPolicy.Input(
            state?.captureEnabled == true, state?.privacyMode == true,
            state?.motionDetectionEnabled == true,
            viewerWatcher?.isWatching == true, streamer?.previewSurface?.isValid == true
        )
    }

    @Synchronized
    private fun reconcileVideoRuntime() {
        val s = streamer ?: return
        if (resourcesClosing || runtimeScheduler.isShutdown) return
        val now = SystemClock.elapsedRealtime()
        val input = demandInput()
        val mode = videoDemand.mode(input, now)
        videoRuntimeMode = mode
        if (mode.needsVideo != runtimeVideoWanted) {
            runtimeVideoWanted = mode.needsVideo
            if (mode.needsVideo) {
                runtimeActivatedAtMs = now
                s.resume()
            } else {
                rtspPublisher?.stop()
                rtspPublisher = null
                eventClipRecorder?.stop()
                s.pause()
            }
            Log.i(TAG, "视频运行状态 ${mode.value}")
        }
        runtimeCheckFuture?.cancel(false)
        runtimeCheckFuture = videoDemand.nextCheckAt(input, now)?.let { deadline ->
            runtimeScheduler.schedule({ reconcileVideoRuntime() }, (deadline - now).coerceAtLeast(1L), TimeUnit.MILLISECONDS)
        }
    }

    fun isWatching(): Boolean = viewerWatcher?.isWatching == true

    @Synchronized
    fun setPrivacyMode(enabled: Boolean): Boolean {
        val s = streamer ?: return false
        val state = deviceState ?: return false
        if (state.privacyMode == enabled) return true
        state.privacyMode = enabled
        if (enabled) {
            stopMotionMonitoring()
            videoDemand.clear()
        } else if (state.captureEnabled) {
            videoDemand.touch(SystemClock.elapsedRealtime())
        }
        reconcileVideoRuntime()
        if (!enabled && state.motionDetectionEnabled && state.captureEnabled) startMotionMonitoring(s)
        return true
    }

    /** 手动开关决定是否允许采集，自动待机不修改用户选择。 */
    @Synchronized
    fun setCaptureEnabled(enabled: Boolean): Boolean {
        val s = streamer ?: return false
        val state = deviceState ?: return false
        if (state.captureEnabled == enabled) return true
        state.captureEnabled = enabled
        stopMotionMonitoring()
        if (enabled && !state.privacyMode) videoDemand.touch(SystemClock.elapsedRealtime()) else videoDemand.clear()
        reconcileVideoRuntime()
        if (state.motionDetectionEnabled && !state.privacyMode && enabled) startMotionMonitoring(s)
        return true
    }

    /** 屏幕节能策略：按白天/夜晚切换系统屏幕超时时间。 */
    fun screenPolicy(): ScreenPolicy {
        val state = deviceState
        return if (state == null) ScreenPolicy() else ScreenPolicy(
            dayIdleMinutes = state.screenDayIdleMinutes,
            nightIdleMinutes = state.screenNightIdleMinutes,
            nightEnabled = state.screenNightEnabled,
            nightStart = state.screenNightStart,
            nightEnd = state.screenNightEnd,
            personWakeEnabled = state.screenPersonWakeEnabled
        )
    }

    @Synchronized
    fun updateScreenPolicy(
        dayIdleMinutes: Int? = null,
        nightIdleMinutes: Int? = null,
        nightEnabled: Boolean? = null,
        nightStart: String? = null,
        nightEnd: String? = null,
        personWakeEnabled: Boolean? = null
    ): Boolean {
        val state = deviceState ?: return false
        dayIdleMinutes?.let { state.screenDayIdleMinutes = it }
        nightIdleMinutes?.let { state.screenNightIdleMinutes = it }
        nightEnabled?.let { state.screenNightEnabled = it }
        nightStart?.let { state.screenNightStart = it }
        nightEnd?.let { state.screenNightEnd = it }
        personWakeEnabled?.let { state.screenPersonWakeEnabled = it }
        applyScreenTimeoutPolicy()
        return true
    }

    fun isNightScreenActive(): Boolean = screenPolicy().isNight(ScreenPolicy.now())

    fun isPersonWakeActive(): Boolean {
        val policy = screenPolicy()
        return policy.personWakeActive(ScreenPolicy.now(), isPersonPresent())
    }

    private fun startScreenPolicyScheduler() {
        screenScheduler.scheduleAtFixedRate({
            try {
                applyScreenTimeoutPolicy()
            } catch (e: Exception) {
                Log.w(TAG, "屏幕超时策略检查失败", e)
            }
        }, 1, 10, TimeUnit.SECONDS)
    }

    /**
     * 按系统最后用户操作时间判断是否熄屏；视频播放等媒体播放期间保持常亮。
     * 桌面应用可能常驻 SCREEN_BRIGHT_WAKE_LOCK，因此不能只依赖系统唤醒锁。
     */
    private fun applyScreenTimeoutPolicy() {
        if (resourcesClosing) return
        val policy = screenPolicy()
        val nowTime = ScreenPolicy.now()
        val timeoutMs = policy.timeoutMsAt(nowTime)
        if (timeoutMs != appliedScreenTimeoutMs) {
            ScreenController.applyScreenTimeout(timeoutMs)
            appliedScreenTimeoutMs = timeoutMs
        }

        val now = SystemClock.elapsedRealtime()
        if (policy.personWakeActive(nowTime, npuDetector?.personPresent == true)) {
            if (ScreenController.isScreenOn() != true) {
                ScreenController.turnOn()
                Log.i(TAG, "白天检测到人，点亮屏幕")
            }
            // 有人在附近期间持续刷新空闲基准，离开后再按等待时间熄灭。
            lastInputEventAtMs = now
            return
        }
        if (timeoutMs == Int.MAX_VALUE) return

        if (LocalPlaybackDetector.isPlaying()) {
            lastMediaPlayingAtMs = now
            return
        }
        if (ScreenController.screenWakeLockHeld(homeUid())) return
        val screenOn = ScreenController.isScreenOn() ?: return
        if (!screenOn) return

        val inputAgeMs = ScreenController.lastInputEventAgoMs()
        if (inputAgeMs != null) {
            val eventAt = now - inputAgeMs
            if (eventAt > lastInputEventAtMs) lastInputEventAtMs = eventAt
        }
        val systemIdleMs = now - lastInputEventAtMs
        val mediaIdleMs = if (lastMediaPlayingAtMs > 0) now - lastMediaPlayingAtMs else Long.MAX_VALUE
        val idleMs = minOf(systemIdleMs, mediaIdleMs)
        if (idleMs >= timeoutMs) {
            Log.i(TAG, "屏幕超时：最后操作 ${idleMs}ms 前 >= ${timeoutMs}ms，熄灭屏幕")
            ScreenController.turnOff()
        }
    }

    /** 桌面应用 uid；它的常驻屏幕唤醒锁需要忽略。 */
    private fun homeUid(): Int? {
        homeUidCache?.let { return it }
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val pkg = packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName
            ?: ShellUtil.execSu(
                "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME"
            ).lineSequence().lastOrNull()?.substringBefore('/')?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val uid = try {
            packageManager.getApplicationInfo(pkg, 0).uid
        } catch (_: Exception) {
            Regex("userId=(\\d+)").find(ShellUtil.execSu("dumpsys package $pkg"))
                ?.groupValues?.get(1)?.toIntOrNull()
        }
        homeUidCache = uid
        return uid
    }

    /** 移动侦测总开关：动作检测 + NPU 人体上下文 + 事件短片。 */
    @Synchronized
    fun setMotionDetectionEnabled(enabled: Boolean): Boolean {
        val state = deviceState ?: return false
        state.motionDetectionEnabled = enabled
        if (enabled && !state.privacyMode && state.captureEnabled) {
            streamer?.let { startMotionMonitoring(it) }
        } else {
            stopMotionMonitoring()
        }
        reconcileVideoRuntime()
        return true
    }

    @Synchronized
    private fun startMotionMonitoring(currentStreamer: CameraStreamer) {
        val generation = beginNpuStartup()
        eventClipRecorder?.start(currentStreamer.h264Encoder)
        motionDetector?.start()
        npuStartupFuture = npuStartupExecutor.submit {
            if (!isNpuStartupCurrent(generation)) return@submit
            npuDetector?.let { npu ->
                npu.enabledClasses = deviceState?.visionClasses ?: setOf(0)
                npu.start()
            }
        }
    }

    @Synchronized
    private fun stopMotionMonitoring() {
        cancelNpuStartup()
        eventClipRecorder?.stop()
        motionDetector?.stop()
        npuDetector?.stop()
    }

    private fun beginNpuStartup(): Long {
        cancelNpuStartup()
        return npuStartupGeneration.get()
    }

    private fun cancelNpuStartup() {
        npuStartupGeneration.incrementAndGet()
        npuStartupFuture?.cancel(true)
        npuStartupFuture = null
    }

    private fun isNpuStartupCurrent(generation: Long): Boolean =
        npuStartupGeneration.get() == generation &&
            !Thread.currentThread().isInterrupted &&
            deviceState?.motionDetectionEnabled == true

    fun setMotionSensitivity(level: Int) {
        deviceState?.motionSensitivity = level
    }

    fun barkTargets(): List<BarkNotifier.Target> =
        barkNotifier?.targets() ?: emptyList()

    fun barkAdd(name: String, key: String): Boolean =
        barkNotifier?.add(name, key) == true

    fun barkRemove(key: String) {
        barkNotifier?.remove(key)
    }

    fun barkSetEnabled(key: String, enabled: Boolean) {
        barkNotifier?.setEnabled(key, enabled)
    }

    fun isBarkConfigured(): Boolean = barkNotifier?.configured == true

    /** key 为空时测试所有启用目标。 */
    fun sendTestBark(key: String?) {
        if (key.isNullOrBlank()) {
            barkNotifier?.notify("移动侦测测试", "收到这条说明设备直推链路正常")
        } else {
            barkNotifier?.notifyOne(key, "移动侦测测试", "收到这条说明该设备推送正常")
        }
    }

    fun invalidateMotionReference() {
        motionDetector?.notifyReferenceInvalid()
    }

    fun isMotionActive(): Boolean = motionDetector?.isActive == true

    fun isNpuModelLoaded(): Boolean = npuDetector?.modelLoaded == true

    fun isPersonPresent(): Boolean = npuDetector?.personPresent == true

    fun personConfidence(): Float = npuDetector?.personConfidence ?: 0f

    fun personBox(): FloatArray = npuDetector?.personBox ?: FloatArray(0)

    fun personCount(): Int = npuDetector?.personCount ?: 0

    fun personBoxes(): List<FloatArray> = npuDetector?.personBoxes ?: emptyList()

    fun npuAnalyzedAt(): Long = npuDetector?.lastAnalyzedAt ?: 0L

    fun npuSourceCapturedAt(): Long = npuDetector?.lastSourceCapturedAt ?: 0L

    fun npuInferenceMs(): Long = npuDetector?.lastInferenceMs ?: 0L

    /** 配置是唯一真相来源：移动侦测关闭时 NPU 未启动，检测器里只有默认的 person。 */
    fun npuEnabledClasses(): Set<Int> =
        deviceState?.visionClasses ?: npuDetector?.enabledClasses ?: setOf(0)

    fun npuDetections(): List<NpuDetector.Detection> = npuDetector?.lastDetections ?: emptyList()

    fun npuLastSeen(): Map<Int, Long> = npuDetector?.lastSeenMap() ?: emptyMap()

    /** 更新视觉检测启用类别：落盘并立即对运行中的检测器生效。 */
    fun setNpuClasses(classes: Set<Int>) {
        val normalized = classes.filter { it in 0 until NpuDetector.COCO_LABELS.size }
            .ifEmpty { setOf(0) }
            .toSet()
        deviceState?.visionClasses = normalized
        npuDetector?.enabledClasses = normalized
    }

    fun isMotionDetectionEnabled(): Boolean = deviceState?.motionDetectionEnabled == true

    fun isPrivacyModeOn(): Boolean = deviceState?.privacyMode == true

    fun lastEventAt(): Long? = eventStore?.list(1)?.firstOrNull()?.lastOccurredAt

    /** 动作事件（新→旧）。 */
    fun recentEvents(): List<Pair<Long, String>> =
        (eventStore?.list(50) ?: emptyList())
            .flatMap { event ->
                if (event.kind == "incident") {
                    event.observations.filter { it.kind == "motion" }
                        .map { it.occurredAt to it.kind }
                } else if (event.kind == "motion") {
                    listOf(event.occurredAt to event.kind)
                } else {
                    emptyList()
                }
            }
            .sortedByDescending { it.first }
            .take(20)

    fun events(limit: Int): List<EventEntry> =
        eventStore?.list(limit) ?: emptyList()

    fun eventClipFile(eventId: String): java.io.File? =
        eventStore?.clipFile(eventId)

    fun eventClipFor(eventId: String): StoredClip? =
        eventStore?.clipFor(eventId)

    fun openEventClipRange(eventId: String, start: Long, length: Long): java.io.InputStream? {
        val store = eventStore ?: return null
        val clip = store.clipFor(eventId) ?: return null
        return store.openClipRange(clip, start, length)
    }

    private fun applySmbStorage(store: EventStore, state: DeviceStateStore) {
        store.smbClips = if (state.smbConfigured()) {
            SmbClipStorage(
                state.smbHost, state.smbPort, state.smbShare,
                state.smbUser, state.smbPassword, state.smbDir
            )
        } else null
        store.clipRetentionDays = state.clipRetentionDays
        // EventStore 构造时保留天数尚未注入，这里补一次清理，避免重启后超期短片残留。
        store.applyRetention()
    }

    /** 修改短片保留天数并立即按新策略清理；0 表示不限天数。 */
    fun setClipRetentionDays(days: Int): Int {
        val value = days.coerceIn(0, 3650)
        deviceState?.clipRetentionDays = value
        eventStore?.clipRetentionDays = value
        eventStore?.applyRetention()
        return value
    }

    fun clipRetentionDays(): Int = deviceState?.clipRetentionDays ?: 0

    /** 保存 SMB 配置并立即重建存储；未传入的字段保持原值，便于单独切换启用状态。 */
    fun updateSmbConfig(
        enabled: Boolean? = null,
        host: String? = null,
        port: Int? = null,
        share: String? = null,
        user: String? = null,
        password: String? = null,
        dir: String? = null
    ): Boolean {
        val state = deviceState ?: return false
        enabled?.let { state.smbEnabled = it }
        host?.let { state.smbHost = it }
        port?.let { state.smbPort = it }
        share?.let { state.smbShare = it }
        user?.let { state.smbUser = it }
        if (!password.isNullOrEmpty()) state.smbPassword = password
        dir?.let { state.smbDir = it }
        val store = eventStore ?: return false
        applySmbStorage(store, state)
        return state.smbConfigured()
    }

    /**
     * 测试 SMB 连接：优先用传入的表单值，未传时用已保存配置。
     * 不要求已启用，方便用户在保存前直接验证。
     */
    fun testSmbConnection(
        host: String? = null,
        port: Int? = null,
        share: String? = null,
        user: String? = null,
        password: String? = null,
        dir: String? = null
    ): SmbTestResult {
        val state = deviceState ?: return SmbTestResult(false, "服务未就绪")
        val storage = SmbClipStorage(
            host = host?.trim()?.ifEmpty { null } ?: state.smbHost,
            port = port ?: state.smbPort,
            shareName = share?.trim()?.ifEmpty { null } ?: state.smbShare,
            username = user?.trim()?.ifEmpty { null } ?: state.smbUser,
            password = password?.ifEmpty { null } ?: state.smbPassword,
            baseDir = dir?.trim()?.ifEmpty { null } ?: state.smbDir
        )
        return storage.testConnection()
    }

    fun smbConfigured(): Boolean = deviceState?.smbConfigured() == true

    fun smbConfigSnapshot(): Map<String, Any> {
        val state = deviceState ?: return emptyMap()
        return mapOf(
            "enabled" to state.smbEnabled,
            "host" to state.smbHost,
            "port" to state.smbPort,
            "share" to state.smbShare,
            "user" to state.smbUser,
            "dir" to state.smbDir,
            "hasPassword" to state.smbPassword.isNotEmpty()
        )
    }

    fun deleteEventClip(eventId: String): Boolean =
        eventStore?.deleteClip(eventId) == true

    fun clearHistoryClips(): ClipCleanupResult =
        eventStore?.clearHistoryClips() ?: ClipCleanupResult(0, 0, 0L)

    fun clipStorageInfo(): ClipStorageInfo =
        eventStore?.storageInfo()
            ?: ClipStorageInfo(0, 0L, EventStore.MAX_CLIPS, EventStore.MAX_CLIP_BYTES)

    /** 手动验证端侧短片链路，不发送 Bark。 */
    fun createTestClip(): Boolean {
        if (deviceState?.motionDetectionEnabled != true) return false
        val store = eventStore ?: return false
        val recorder = eventClipRecorder ?: return false
        val event = store.addTriggered(
            kind = "test",
            title = "短片录制测试",
            summary = "手动发起端侧画面短片测试",
            decision = "recorded",
            reason = "仅验证事件前后画面的保存和播放，不会发送 Bark 通知",
            personCount = npuDetector?.personCount ?: 0
        )
        return recorder.capture(event.id)
    }

    /**
     * 动作事件：写入或合并 60 秒事件会话，创建/延长端侧短片，
     * 并在未配置通知设备时只记录。
     */
    private fun notifyMotionEvent() {
        val state = deviceState ?: return
        if (!state.motionDetectionEnabled) return
        val personCount = npuDetector?.personCount ?: 0
        val configured = barkNotifier?.configured == true
        val decision = if (configured) "notified" else "not_configured"
        val reason = if (configured) {
            "画面检测到持续动作，已触发 Bark 通知"
        } else {
            "画面检测到持续动作，但尚未配置可用的通知设备"
        }
        val mutation = eventStore?.addOrMergeTriggered(
            kind = "motion",
            summary = "画面检测到持续动作",
            decision = decision,
            reason = reason,
            personCount = personCount,
            canNotify = configured,
            captureClip = true
        )
        mutation?.let { m ->
            when {
                m.created -> eventClipRecorder?.capture(m.event.id)
                m.event.clipStatus == EventStore.CLIP_NONE && eventStore?.requestClip(m.event.id) == true ->
                    eventClipRecorder?.capture(m.event.id)
                else -> eventClipRecorder?.extend(m.event.id)
            }
        }
        if (mutation?.shouldNotify == true) {
            barkNotifier?.notify("移动侦测：检测到动作", "画面检测到持续动作，打开控制页查看实时画面")
        } else if (configured) {
            Log.i(TAG, "检测到动作，已合并到一分钟事件会话，不重复发送 Bark")
        }
    }

    @Synchronized
    private fun startEncoderConsumers(s: CameraStreamer, encoder: H264Encoder) {
        // 内置 RTSP 直推：使用 MediaCodec 原始 PTS，避免裸流经过
        // HTTP/ffmpeg 后时间戳成批、浏览器出现周期性停顿。
        if (resourcesClosing || runtimeScheduler.isShutdown || streamer !== s || s.currentStreamingEncoder !== encoder || !videoRuntimeMode.needsVideo ||
            deviceState?.captureEnabled != true || deviceState?.privacyMode != false) return
        rtspPublisher?.stop()
        val creds = credentialsStore?.get()
        val pubUser = creds?.username ?: ""
        val pubPass = tokenManager?.issueVideoToken() ?: ""
        val pub = RtspPublisher(encoder, path = "cam", user = pubUser, password = pubPass)
        pub.start()
        rtspPublisher = pub
        if (deviceState?.motionDetectionEnabled == true) {
            // 快速暂停/恢复时，旧编码器可能尚未关闭；短片缓存须换绑到新实例。
            eventClipRecorder?.stop()
            eventClipRecorder?.start(encoder)
        }
    }
}
