package org.e11camera.edge

import android.content.Context
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 内嵌 HTTP 服务器。
 * 提供控制网页、视频流和 REST API。
 *
 * 路由：
 *  GET /                 控制网页
 *  GET /media/cam/...    同源代理 MediaMTX HLS 播放页、清单与分片
 *  GET /stream           MJPEG 视频流
 *  GET /api/motor        ?dir=left|right|reset [&steps=&speed=]
 *  GET /api/led          ?name=ir&level=255
 *  GET /api/filllight    ?level=0-255
 *  GET /api/ircut        ?on=true|false
 *  GET /api/scene        ?mode=0|1|2
 *  GET /api/privacy      ?on=true|false
 *  GET /api/screen       ?on=true|false（无参数=查询屏幕电源状态）
 *  GET /api/motion       ?on=true|false ?sensitivity=0-2 ?roi=x,y,w,h（无参数=查询）
 *  GET /api/notify       ?add=KEY[&name=备注] ?remove=KEY ?toggle=KEY&on= ?test=KEY|all
 *  GET /api/events       解释时间线；?deleteClip=EVENT_ID 或 ?clearClips=true 清理端侧短片
 *  GET /event-clip       ?id=EVENT_ID，支持 HTTP Range
 *  GET /api/status       状态 JSON
 */
class WebServer(
    private val context: Context,
    private val streamer: CameraStreamer,
    private val motor: MotorController,
    private val state: DeviceStateStore,
    private val security: ApiSecurity,
    port: Int = 8080
) : NanoHTTPD(port) {

    companion object {
        private const val TAG = "WebServer"
        private const val BOUNDARY = "e11frame"
    }

    @Throws(Exception::class)
    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        val params = session.parms
        if (uri.startsWith(HlsProxyPolicy.PUBLIC_CAMERA_PREFIX)) {
            Log.d(TAG, "HLS 请求: ${session.method} $uri")
        } else {
            Log.i(TAG, "请求: ${session.method} $uri")
        }
        return try {
            when {
                uri == "/" || uri == "/index.html" -> serveIndex()
                uri == "/api/info" -> apiInfo()
                uri == "/api/login" -> apiLogin(session)
                uri == HlsProxyPolicy.PUBLIC_CAMERA_PREFIX ||
                    uri.startsWith("${HlsProxyPolicy.PUBLIC_CAMERA_PREFIX}/") ->
                    serveHlsProxy(session)
                uri == "/api/media-auth" -> {
                    if (!security.isLocal(session)) unauthorized() else apiMediaAuth(session)
                }
                uri == "/api/stream-demand" -> {
                    if (!security.isLocal(session)) unauthorized() else {
                        val enabled = params["on"]?.toBooleanStrictOrNull()
                        json(JSONObject().put("ok", enabled != null &&
                            MonitorService.instance?.renewMediaDemand(enabled) == true).toString())
                    }
                }
                uri == "/api/runtime-health" -> {
                    if (!security.isLocal(session)) unauthorized() else apiRuntimeHealth()
                }
                !security.isAuthorized(session) -> unauthorized()
                uri == "/stream" -> serveMjpeg()
                uri == "/snapshot" -> serveSnapshot()
                uri == "/h264" -> serveH264()
                uri == "/api/password" -> apiPassword(session)
                uri == "/event-clip" -> serveEventClip(params["id"], session.headers["range"])
                uri.startsWith("/api/motor") -> apiMotor(params)
                uri.startsWith("/api/preset") -> apiPreset(params)
                uri.startsWith("/api/position") -> apiPosition(params)
                uri.startsWith("/api/led") -> apiLed(params)
                uri.startsWith("/api/statusled") -> apiStatusLed(params)
                uri.startsWith("/api/alloff") -> apiAllOff()
                uri.startsWith("/api/filllight") -> apiFillLight(params)
                uri.startsWith("/api/ircut") -> apiIrcut(params)
                uri.startsWith("/api/scene") -> apiScene(params)
                uri == "/api/capture" -> {
                    val enabled = params["on"]?.toBooleanStrictOrNull()
                    if (enabled == null) json("""{"ok":false,"error":"on_required"}""")
                    else json(JSONObject().put("ok", MonitorService.instance?.setCaptureEnabled(enabled) == true)
                        .put("captureEnabled", state.captureEnabled).toString())
                }
                uri.startsWith("/api/privacy") -> apiPrivacy(params)
                uri.startsWith("/api/screen") -> apiScreen(params)
                uri.startsWith("/api/motion") -> apiMotion(params)
                uri.startsWith("/api/vision") -> apiVision(params)
                uri.startsWith("/api/storage") -> apiStorage(params)
                uri.startsWith("/api/notify") -> apiNotify(params)
                uri.startsWith("/api/events") -> apiEvents(params)
                uri.startsWith("/api/status") -> apiStatus()
                else -> newFixedLengthResponse(
                    Response.Status.NOT_FOUND, MIME_PLAINTEXT, "404"
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "serve 异常: $uri", e)
            json("""{"ok":false,"error":"${e.message}"}""")
        }
    }

    /** 单帧 JPEG 快照（前端 JS 定时轮询） */
    private fun serveSnapshot(): Response {
        val lease = MonitorService.instance?.acquireVideoDemand() ?: return mediaPaused()
        val frame = try {
            val captured = streamer.requestJpegSnapshot(timeoutMs = 5_000L)?.bytes ?: ByteArray(0)
            if (!lease.isActive) return mediaPaused()
            captured
        } finally { lease.close() }
        return if (frame.isEmpty()) {
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, MIME_PLAINTEXT, "无画面")
        } else {
            newFixedLengthResponse(
                Response.Status.OK, "image/jpeg",
                ByteArrayInputStream(frame), frame.size.toLong()
            )
        }
    }

    /** H.264 裸流端点（供 ffmpeg -c copy 转推 RTSP，支持多客户端） */
    private fun serveH264(): Response {
        val lease = MonitorService.instance?.acquireVideoDemand() ?: return mediaPaused()
        val deadline = android.os.SystemClock.elapsedRealtime() + 5_000L
        try {
            while (streamer.currentStreamingEncoder == null && state.captureEnabled && !state.privacyMode &&
                android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(20L)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            lease.close()
            return mediaPaused()
        }
        val enc = streamer.currentStreamingEncoder
        if (enc == null || !state.captureEnabled || state.privacyMode) {
            lease.close()
            return mediaPaused()
        }

        // 每个客户端注册独立订阅队列
        val subQueue = enc.subscribe()
        enc.requestKeyFrame()

        val pipeOut = java.io.PipedOutputStream()
        val pipeIn = java.io.PipedInputStream(pipeOut, 1024 * 1024)

        val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        Thread {
            try {
                var waitCount = 0
                while (!enc.hasSpsPps && !closed.get() && streamer.currentStreamingEncoder === enc && waitCount < 200) {
                    Thread.sleep(20); waitCount++
                }
                if (enc.hasSpsPps && streamer.currentStreamingEncoder === enc &&
                    state.captureEnabled && !state.privacyMode) {
                    pipeOut.write(enc.getSpsPps())
                }
                while (!Thread.currentThread().isInterrupted && !closed.get() &&
                    streamer.currentStreamingEncoder === enc && state.captureEnabled && !state.privacyMode) {
                    // 从该客户端专属队列取数据（不影响其他客户端）
                    val nal = subQueue.poll(50, java.util.concurrent.TimeUnit.MILLISECONDS)
                    if (nal != null && streamer.currentStreamingEncoder === enc &&
                        state.captureEnabled && !state.privacyMode) {
                        pipeOut.write(nal.data)
                    }
                }
            } catch (_: Exception) {
            } finally {
                enc.unsubscribe(subQueue)
                try { pipeOut.close() } catch (_: Exception) {}
                lease.close()
            }
        }.apply { name = "http-h264" }.start()

        val resp = newChunkedResponse(
            Response.Status.OK, "video/h264", object : FilterInputStream(pipeIn) {
                override fun close() {
                    closed.set(true)
                    try { super.close() } finally { lease.close() }
                }
            }
        )
        resp.addHeader("Cache-Control", "no-cache, private")
        resp.addHeader("Connection", "close")
        return resp
    }

    /** 返回控制网页（从 assets 读取） */
    private fun serveIndex(): Response {
        val html = context.assets.open("web/index.html").bufferedReader().use { it.readText() }
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", html).apply {
            addHeader("Cache-Control", "no-store, no-cache, must-revalidate")
        }
    }


    /**
     * 把浏览器同源的 HLS 请求流式转发到设备本机 MediaMTX。
     *
     * 该路由与首页一样不要求 Bearer Token：MediaMTX 播放页中的 video/hls.js 请求无法
     * 注入控制 API 的 Authorization 头，且原 WebRTC 端口也不受应用 API Token 保护。
     */
    private fun serveHlsProxy(session: IHTTPSession): Response {
        if (session.method != Method.GET) {
            return newFixedLengthResponse(
                Response.Status.METHOD_NOT_ALLOWED,
                MIME_PLAINTEXT,
                "仅支持 GET"
            ).apply { addHeader("Allow", "GET") }
        }

        val upstreamUrl = HlsProxyPolicy.upstreamUrl(
            session.uri,
            session.queryParameterString
        ) ?: return newFixedLengthResponse(
            Response.Status.BAD_REQUEST,
            MIME_PLAINTEXT,
            "无效的 HLS 路径"
        )

        // 视频鉴权：cookie 里的 videoToken 有效才代理，否则 401。
        val videoToken = videoTokenFromCookie(session) ?: return unauthorized()

        val lease = MonitorService.instance?.acquireVideoDemand() ?: return mediaPaused()
        var connection: HttpURLConnection? = null
        return try {
            val upstreamConnection = URL(upstreamUrl).openConnection() as HttpURLConnection
            connection = upstreamConnection
            upstreamConnection.instanceFollowRedirects = false
            upstreamConnection.connectTimeout = 2_000
            upstreamConnection.readTimeout = 20_000
            upstreamConnection.requestMethod = "GET"
            for (header in listOf("accept", "range", "if-none-match", "if-modified-since", "user-agent")) {
                session.headers[header]?.let { upstreamConnection.setRequestProperty(header, it) }
            }
            // 注入 MediaMTX Basic Auth（username:videoToken），media-auth 回调校验 videoToken。
            val creds = "${security.credentials.get().username}:$videoToken"
            upstreamConnection.setRequestProperty(
                "Authorization",
                "Basic " + android.util.Base64.encodeToString(
                    creds.toByteArray(Charsets.UTF_8), android.util.Base64.NO_WRAP
                )
            )

            val code = upstreamConnection.responseCode
            val status = Response.Status.lookup(code) ?: Response.Status.SERVICE_UNAVAILABLE
            val rawStream = if (code >= 400) upstreamConnection.errorStream else upstreamConnection.inputStream
            val body = DisconnectingInputStream(
                rawStream ?: ByteArrayInputStream(ByteArray(0)),
                upstreamConnection,
                lease
            )
            val length = upstreamConnection.contentLengthLong
            val mimeType = upstreamConnection.contentType ?: "application/octet-stream"
            val response = if (length >= 0) {
                newFixedLengthResponse(status, mimeType, body, length)
            } else {
                newChunkedResponse(status, mimeType, body)
            }
            response.setRequestMethod(session.method)

            for (header in listOf(
                "Cache-Control", "ETag", "Last-Modified", "Accept-Ranges", "Content-Range"
            )) {
                upstreamConnection.getHeaderField(header)?.let { response.addHeader(header, it) }
            }
            upstreamConnection.getHeaderField("Location")?.let {
                response.addHeader("Location", HlsProxyPolicy.rewriteLocation(it))
            }
            response.addHeader("X-Accel-Buffering", "no")
            response
        } catch (e: Exception) {
            connection?.disconnect()
            lease.close()
            Log.w(TAG, "HLS 同源代理不可用: $upstreamUrl", e)
            newFixedLengthResponse(
                Response.Status.SERVICE_UNAVAILABLE,
                MIME_PLAINTEXT,
                "HLS 服务尚未就绪"
            ).apply {
                addHeader("Cache-Control", "no-store")
                addHeader("Retry-After", "2")
            }
        }
    }

    private class DisconnectingInputStream(
        delegate: InputStream,
        private val connection: HttpURLConnection,
        private val lease: MonitorService.VideoLease
    ) : FilterInputStream(delegate) {
        override fun read(): Int = if (lease.isActive) super.read() else { close(); -1 }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            if (lease.isActive) super.read(b, off, len) else { close(); -1 }
        override fun close() {
            try {
                super.close()
            } finally {
                connection.disconnect()
                lease.close()
            }
        }
    }

    private fun mediaPaused(): Response = newFixedLengthResponse(
        Response.Status.SERVICE_UNAVAILABLE, MIME_PLAINTEXT, "视频采集已暂停或隐私模式已开启"
    ).apply { addHeader("Cache-Control", "no-store") }

    private fun apiRuntimeHealth(): Response {
        val health = MonitorService.instance?.runtimeHealth()
            ?: return json("""{"ok":false,"healthy":false,"error":"service_unavailable"}""")
        return json(JSONObject().put("ok", true)
            .put("state", health.state).put("captureEnabled", health.captureEnabled)
            .put("privacy", health.privacy).put("cameraExpected", health.cameraExpected)
            .put("cameraOn", health.cameraOn).put("streamReady", health.streamReady)
            .put("rtspPublishing", health.rtspPublishing).put("warmingUp", health.warmingUp)
            .put("healthy", !health.cameraExpected || health.warmingUp ||
                (health.cameraOn && health.streamReady && health.rtspPublishing))
            .put("activeRequests", health.activeRequests).put("externalDemands", health.externalDemands)
            .toString())
    }

    /** MJPEG 流：multipart/x-mixed-replace */
    private fun serveMjpeg(): Response {
        val lease = MonitorService.instance?.acquireVideoDemand() ?: return mediaPaused()
        val contentType = "multipart/x-mixed-replace; boundary=$BOUNDARY"
        val stream: InputStream = object : InputStream() {
            @Volatile private var running = true
            private var part = ByteArrayInputStream(ByteArray(0))
            private var nextFrameAtMs = 0L
            private var firstFrame = true

            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) == -1) -1 else one[0].toInt() and 0xff
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (off < 0 || len < 0 || off > b.size || len > b.size - off) {
                    throw IndexOutOfBoundsException()
                }
                if (len == 0) return 0
                if (!running) return -1
                if (!lease.isActive) { close(); return -1 }
                try {
                    if (part.available() == 0) {
                        // JPEG 回退保持每秒一帧，分段读取同一 part 不会再次请求相机。
                        val waitMs = nextFrameAtMs - android.os.SystemClock.elapsedRealtime()
                        if (waitMs > 0L) Thread.sleep(waitMs)
                        if (!running || !lease.isActive) { close(); return -1 }
                        val timeoutMs = if (firstFrame) 5_000L else 1_500L
                        val frame = streamer.requestJpegSnapshot(timeoutMs = timeoutMs)?.bytes
                        if (!running || !lease.isActive || frame == null || frame.isEmpty()) {
                            close()
                            return -1
                        }
                        firstFrame = false
                        nextFrameAtMs = android.os.SystemClock.elapsedRealtime() + 1_000L
                        val header = ("--$BOUNDARY\r\n" +
                            "Content-Type: image/jpeg\r\n" +
                            "Content-Length: ${frame.size}\r\n\r\n")
                            .toByteArray(Charsets.US_ASCII)
                        val packet = ByteArray(header.size + frame.size + 2)
                        System.arraycopy(header, 0, packet, 0, header.size)
                        System.arraycopy(frame, 0, packet, header.size, frame.size)
                        packet[packet.lastIndex - 1] = '\r'.code.toByte()
                        packet[packet.lastIndex] = '\n'.code.toByte()
                        part = ByteArrayInputStream(packet)
                    }
                    return part.read(b, off, len)
                } catch (e: Exception) {
                    if (e is InterruptedException) Thread.currentThread().interrupt()
                    close()
                    return -1
                }
            }

            override fun close() {
                running = false
                part = ByteArrayInputStream(ByteArray(0))
                lease.close()
            }
        }
        val resp = newChunkedResponse(Response.Status.OK, contentType, stream)
        // 让浏览器知道这是流，不要缓存
        resp.addHeader("Cache-Control", "no-cache, private")
        resp.addHeader("Pragma", "no-cache")
        // 长连接，不超时
        resp.addHeader("Connection", "close")
        return resp
    }

    private fun apiMotor(p: Map<String, String>): Response {
        val action = p["dir"] ?: p["action"]
        val speed = (p["speed"] ?: "400").toIntOrNull() ?: 400
        when (action) {
            "left" -> {
                val steps = (p["steps"] ?: "83").toIntOrNull() ?: 83
                invalidateMotionReference()
                val accepted = motor.turnLeft(steps, speed)
                invalidateMotionReference()
                return json("""{"ok":$accepted,"action":"left","steps":$steps,"speed":$speed,"busy":${motor.isBusy()}${if (accepted) "" else ",\"error\":\"motor_busy\""}}""")
            }
            "right" -> {
                val steps = (p["steps"] ?: "83").toIntOrNull() ?: 83
                invalidateMotionReference()
                val accepted = motor.turnRight(steps, speed)
                invalidateMotionReference()
                return json("""{"ok":$accepted,"action":"right","steps":$steps,"speed":$speed,"busy":${motor.isBusy()}${if (accepted) "" else ",\"error\":\"motor_busy\""}}""")
            }
            "reset" -> {
                // 厂商 -R 是硬件归零流程，不是普通居中；该设备上会持续励磁锁住电机。
                return json("""{"ok":false,"action":"reset","error":"hardware_reset_disabled"}""")
            }
            else -> return json("""{"ok":false,"error":"unknown dir: $action"}""")
        }
    }

    private fun apiPreset(p: Map<String, String>): Response {
        val action = p["action"] ?: "list"
        val name = p["name"] ?: "home"
        val speed = (p["speed"] ?: "400").toIntOrNull() ?: 400
        return when (action) {
            "list" -> json(
                JSONObject()
                    .put("ok", true)
                    .put("presets", JSONArray(state.presetNames()))
                    .toString()
            )
            "save" -> {
                val saved = state.savePreset(name)
                json(
                    JSONObject()
                        .put("ok", saved)
                        .put("action", "save")
                        .put("name", name)
                        .put("positionSteps", state.positionSteps())
                        .apply { if (!saved) put("error", "invalid_preset_name") }
                        .toString()
                )
            }
            "goto" -> {
                val target = state.presetPosition(name)
                    ?: return json("""{"ok":false,"error":"preset_not_found"}""")
                invalidateMotionReference()
                val accepted = motor.moveTo(target, speed)
                invalidateMotionReference()
                json(
                    JSONObject()
                        .put("ok", accepted)
                        .put("action", "goto")
                        .put("name", name)
                        .put("targetSteps", target)
                        .apply { if (!accepted) put("error", "motor_busy") }
                        .toString()
                )
            }
            else -> json("""{"ok":false,"error":"unknown_preset_action"}""")
        }
    }

    private fun apiPosition(p: Map<String, String>): Response {
        return when (p["action"] ?: "get") {
            "get" -> json(
                JSONObject()
                    .put("ok", true)
                    .put("positionSteps", state.positionSteps())
                    .put("positionDegrees", state.positionDegrees())
                    .toString()
            )
            "zero" -> {
                state.setSoftZero()
                json("""{"ok":true,"action":"soft_zero","positionSteps":0}""")
            }
            else -> json("""{"ok":false,"error":"unknown_position_action"}""")
        }
    }

    private fun apiLed(p: Map<String, String>): Response {
        val name = p["name"] ?: "ir"
        val level = (p["level"] ?: "0").toIntOrNull() ?: 0
        invalidateMotionReference()
        if (!LedController.setLed(name, level)) {
            return json("""{"ok":false,"error":"unsupported_led"}""")
        }
        invalidateMotionReference()
        return json("""{"ok":true,"led":"$name","level":$level}""")
    }

    private fun apiStatusLed(p: Map<String, String>): Response {
        val red = (p["r"] ?: "0").toIntOrNull()?.coerceIn(0, 255) ?: 0
        val green = (p["g"] ?: "0").toIntOrNull()?.coerceIn(0, 255) ?: 0
        val blue = (p["b"] ?: "0").toIntOrNull()?.coerceIn(0, 255) ?: 0
        LedController.setLed("red", red)
        LedController.setLed("green", green)
        LedController.setLed("blue", blue)
        return json(
            JSONObject()
                .put("ok", true)
                .put("red", red)
                .put("green", green)
                .put("blue", blue)
                .toString()
        )
    }

    private fun apiAllOff(): Response {
        invalidateMotionReference()
        LedController.allOff()
        state.fillLightLevel = 0
        invalidateMotionReference()
        return json("""{"ok":true,"action":"all_off"}""")
    }

    private fun apiFillLight(p: Map<String, String>): Response {
        val level = (p["level"] ?: "0").toIntOrNull() ?: 0
        invalidateMotionReference()
        LedController.setFillLight(level)
        invalidateMotionReference()
        state.fillLightLevel = level
        return json("""{"ok":true,"filllight":${level.coerceIn(0, 255)}}""")
    }

    private fun apiIrcut(p: Map<String, String>): Response {
        val on = p["on"]?.toBoolean() ?: false
        invalidateMotionReference()
        LedController.setIrcut(on)
        invalidateMotionReference()
        state.ircutEnabled = on
        return json("""{"ok":true,"ircut":${if (on) "night" else "day"}}""")
    }

    private fun apiScene(p: Map<String, String>): Response {
        val mode = (p["mode"] ?: "0").toIntOrNull() ?: 0
        invalidateMotionReference()
        LedController.setSceneMode(mode)
        invalidateMotionReference()
        state.sceneMode = mode
        val names = arrayOf("day", "night", "auto")
        return json("""{"ok":true,"scene":"${names[mode.coerceIn(0, 2)]}"}""")
    }

    private fun apiPrivacy(p: Map<String, String>): Response {
        val enabled = p["on"]?.toBoolean() ?: false
        val changed = MonitorService.instance?.setPrivacyMode(enabled) == true
        return json(
            JSONObject()
                .put("ok", changed)
                .put("privacy", enabled)
                .apply { if (!changed) put("error", "service_unavailable") }
                .toString()
        )
    }

    /**
     * 屏幕电源与节能策略。
     * 无参数：查询屏幕状态和策略；?on=true|false 手动开关；
     * ?dayIdleMinutes=0-1440&nightIdleMinutes=0-1440&nightEnabled=true|false
     * &nightStart=HH:mm&nightEnd=HH:mm&personWakeEnabled=true|false 保存策略。
     * idleMinutes 作为 dayIdleMinutes 的兼容别名。
     */
    private fun apiScreen(p: Map<String, String>): Response {
        val service = MonitorService.instance
            ?: return json("""{"ok":false,"error":"service_unavailable"}""")

        val on = p["on"]?.toBooleanStrictOrNull()
        if (on != null) {
            val screenOn = if (on) ScreenController.turnOn() else ScreenController.turnOff()
            return screenPolicyJson(service, screenOn)
        }

        val dayRaw = p["dayIdleMinutes"] ?: p["idleMinutes"]
        val dayIdle = dayRaw?.toIntOrNull()
        if (dayRaw != null && (dayIdle == null || dayIdle !in 0..1440)) {
            return json("""{"ok":false,"error":"invalid_day_idle_minutes"}""")
        }
        val nightIdleRaw = p["nightIdleMinutes"]
        val nightIdle = nightIdleRaw?.toIntOrNull()
        if (nightIdleRaw != null && (nightIdle == null || nightIdle !in 0..1440)) {
            return json("""{"ok":false,"error":"invalid_night_idle_minutes"}""")
        }
        val nightStart = p["nightStart"]
        if (nightStart != null && !ScreenPolicy.isValidTime(nightStart)) {
            return json("""{"ok":false,"error":"invalid_night_start"}""")
        }
        val nightEnd = p["nightEnd"]
        if (nightEnd != null && !ScreenPolicy.isValidTime(nightEnd)) {
            return json("""{"ok":false,"error":"invalid_night_end"}""")
        }
        val nightEnabled = p["nightEnabled"]?.toBooleanStrictOrNull()
        if (p["nightEnabled"] != null && nightEnabled == null) {
            return json("""{"ok":false,"error":"invalid_night_enabled"}""")
        }
        val personWakeRaw = p["personWakeEnabled"]
        val personWake = when (personWakeRaw?.lowercase()) {
            null -> null
            "true" -> true
            "false" -> false
            else -> return json("""{"ok":false,"error":"invalid_person_wake_enabled"}""")
        }

        val hasPolicy = dayRaw != null || nightIdleRaw != null || p["nightEnabled"] != null ||
            nightStart != null || nightEnd != null || personWakeRaw != null
        if (hasPolicy && !service.updateScreenPolicy(
                dayIdle, nightIdle, nightEnabled, nightStart, nightEnd, personWake
            )
        ) {
            return json("""{"ok":false,"error":"service_unavailable"}""")
        }
        return screenPolicyJson(service, ScreenController.isScreenOn())
    }

    private fun screenPolicyJson(service: MonitorService, screenOn: Boolean?): Response {
        val policy = service.screenPolicy()
        return json(
            JSONObject()
                .put("ok", true)
                .put("screenOn", screenOn ?: JSONObject.NULL)
                .put("dayIdleMinutes", policy.dayIdleMinutes)
                .put("nightIdleMinutes", policy.nightIdleMinutes)
                .put("idleMinutes", policy.dayIdleMinutes)
                .put("nightEnabled", policy.nightEnabled)
                .put("nightStart", policy.nightStart)
                .put("nightEnd", policy.nightEnd)
                .put("nightActive", policy.isNight(ScreenPolicy.now()))
                .put("personWakeEnabled", policy.personWakeEnabled)
                .put("personWakeActive", service.isPersonWakeActive())
                .toString()
        )
    }

    /** 移动侦测：开关、灵敏度和监测区域；无参数时查询。 */
    private fun apiMotion(p: Map<String, String>): Response {
        val service = MonitorService.instance
            ?: return json("""{"ok":false,"error":"service_unavailable"}""")
        try {
            p["on"]?.let { service.setMotionDetectionEnabled(it.toBoolean()) }
            p["sensitivity"]?.toIntOrNull()?.let { service.setMotionSensitivity(it) }
            p["roi"]?.let { raw ->
                val v = raw.split(",").map { it.trim().toFloatOrNull() }
                if (v.size == 4 && v.all { it != null && it in 0f..1f } &&
                    (v[2] ?: 0f) > 0f && (v[3] ?: 0f) > 0f
                ) {
                    state.motionRoi = v.joinToString(",") { "%.3f".format(it) }
                } else if (raw.equals("full", ignoreCase = true)) {
                    state.motionRoi = "0,0,1,1"
                } else {
                    return json("""{"ok":false,"error":"invalid_roi"}""")
                }
            }
        } catch (e: Exception) {
            return json("""{"ok":false,"error":"${e.message}"}""")
        }
        val roi = JSONArray()
        for (part in state.motionRoi.split(",")) roi.put(part.trim().toDouble())
        return json(
            JSONObject()
                .put("ok", true)
                .put("motionDetectionEnabled", state.motionDetectionEnabled)
                .put("motionSensitivity", state.motionSensitivity)
                .put("motionRoi", roi)
                .put("motionActive", service.isMotionActive())
                .toString()
        )
    }

    /**
     * 视觉检测：查询类别清单、启用状态与最近检出；带 classes 参数时保存启用类别。
     * GET /api/vision
     * GET /api/vision?classes=0,2,15,16
     */
    /** SMB 远程存储配置：GET 查询；带 host/enabled 参数保存；test=1 测试连接。 */
    private fun apiStorage(p: Map<String, String>): Response {
        val service = MonitorService.instance
            ?: return json("""{"ok":false,"error":"service_unavailable"}""")
        if (p.containsKey("enabled")) {
            service.updateSmbConfig(
                enabled = p["enabled"]?.toBoolean() ?: false,
                host = p["host"]?.trim(),
                port = p["port"]?.toIntOrNull(),
                share = p["share"]?.trim(),
                user = p["user"]?.trim(),
                password = p["password"],
                dir = p["dir"]?.trim()
            )
        }
        p["retentionDays"]?.toIntOrNull()?.let { service.setClipRetentionDays(it) }
        val tested = if (p["test"] == "1" || p["test"] == "true") {
            service.testSmbConnection(
                host = p["host"],
                port = p["port"]?.toIntOrNull(),
                share = p["share"],
                user = p["user"],
                password = p["password"],
                dir = p["dir"]
            )
        } else null
        val cfg = service.smbConfigSnapshot()
        val info = service.clipStorageInfo()
        return json(
            JSONObject()
                .put("ok", true)
                .put("smbConfigured", service.smbConfigured())
                .put("smb", JSONObject(cfg))
                .put("clipCount", info.clipCount)
                .put("clipBytes", info.totalBytes)
                .put("retentionDays", service.clipRetentionDays())
                .put("maxClipCount", info.maxClipCount)
                .put("maxBytes", info.maxBytes)
                .apply {
                    tested?.let {
                        put("testOk", it.ok)
                        put("testMessage", it.message)
                    }
                }
                .toString()
        )
    }

    private fun apiVision(p: Map<String, String>): Response {        val service = MonitorService.instance
            ?: return json("""{"ok":false,"error":"service_unavailable"}""")
        p["classes"]?.let { raw ->
            val ids = raw.split(",")
                .mapNotNull { it.trim().toIntOrNull() }
                .filter { it in 0 until NpuDetector.COCO_LABELS.size }
                .toSet()
            service.setNpuClasses(ids)
        }
        val enabled = service.npuEnabledClasses()
        val classesJson = JSONArray()
        for ((id, label) in NpuDetector.COCO_LABELS.withIndex()) {
            classesJson.put(
                JSONObject()
                    .put("id", id)
                    .put("name", label)
                    .put("enabled", id in enabled)
            )
        }
        val detectionsJson = JSONArray()
        for (d in service.npuDetections()) {
            detectionsJson.put(
                JSONObject()
                    .put("label", NpuDetector.labelOf(d.classId))
                    .put("classId", d.classId)
                    .put("confidence", d.confidence)
                    .put(
                        "box",
                        JSONArray().put(d.box[0].toDouble()).put(d.box[1].toDouble())
                            .put(d.box[2].toDouble()).put(d.box[3].toDouble())
                    )
            )
        }
        val lastSeenJson = JSONObject()
        for ((id, ts) in service.npuLastSeen()) {
            lastSeenJson.put(NpuDetector.labelOf(id), ts)
        }
        return json(
            JSONObject()
                .put("ok", true)
                .put("enabled", JSONArray(enabled.sorted()))
                .put("classes", classesJson)
                .put("detections", detectionsJson)
                .put("lastSeen", lastSeenJson)
                .put("npuLoaded", service.isNpuModelLoaded())
                .put("personPresent", service.isPersonPresent())
                .put("personCount", service.personCount())
                .toString()
        )
    }

    private fun apiInfo(): Response {
        val id = android.provider.Settings.Secure.getString(
            context.contentResolver,
            android.provider.Settings.Secure.ANDROID_ID
        ) ?: "unknown"
        return json(
            JSONObject()
                .put("ok", true)
                .put("name", "AIUniBOX-E11 Edge Camera")
                .put("model", android.os.Build.MODEL)
                .put("deviceId", id)
                .put("apiVersion", 11)
                .put("appVersion", BuildConfig.VERSION_NAME)
                .put("authRequired", true)
                .toString()
        )
    }

    private fun apiStatus(): Response {
        val ip = NetworkUtil.getIpAddress(context)
        val encoder = streamer.h264Encoder
        val service = MonitorService.instance
        val runtime = service?.runtimeHealth()
        val leds = JSONObject()
        for (name in LedController.allLeds) leds.put(name, LedController.getLed(name))
        val lastEvent: Any = service?.lastEventAt() ?: JSONObject.NULL
        val recentEvents = JSONArray()
        for ((ts, kind) in service?.recentEvents() ?: emptyList()) {
            recentEvents.put(JSONObject().put("t", ts).put("k", kind))
        }
        val motionRoi = JSONArray()
        for (part in state.motionRoi.split(",")) motionRoi.put(part.trim().toDouble())
        val personBoxes = JSONArray()
        for (box in service?.personBoxes() ?: emptyList()) {
            personBoxes.put(JSONArray(box.toList()))
        }
        val clipStorage = service?.clipStorageInfo()
        return json(JSONObject()
            .put("ok", true)
            .put("ip", ip)
            .put("cameraOn", streamer.isRunning)
            .put("streamReady", encoder?.isOutputHealthy() == true)
            .put("rtspPublishing", service?.isRtspPublishing() == true)
            .put("encodedFrames", encoder?.outputFrameCount ?: 0)
            .put("frameCapturedAt", streamer.latestFrameCapturedAtMs)
            .put("jpegCapturedAt", streamer.latestJpegCapturedAtMs)
            .put("yuvFrameCount", streamer.yuvFrameCount)
            .put("jpegFrameCount", streamer.jpegFrameCount)
            .put("motorBusy", motor.isBusy())
            .put("uptimeSeconds", service?.uptimeSeconds() ?: 0)
            .put("watching", service?.isWatching() == true)
            .put("privacy", state.privacyMode)
            .put("captureEnabled", state.captureEnabled)
            .put("screenOn", ScreenController.isScreenOn())
            .put("screenDayIdleMinutes", state.screenDayIdleMinutes)
            .put("screenNightIdleMinutes", state.screenNightIdleMinutes)
            .put("screenIdleMinutes", state.screenDayIdleMinutes)
            .put("screenNightEnabled", state.screenNightEnabled)
            .put("screenNightStart", state.screenNightStart)
            .put("screenNightEnd", state.screenNightEnd)
            .put("screenNightActive", service?.isNightScreenActive() == true)
            .put("screenPersonWakeEnabled", state.screenPersonWakeEnabled)
            .put("screenPersonWakeActive", service?.isPersonWakeActive() == true)
            .put("videoRuntimeState", runtime?.state ?: "unavailable")
            .put("videoStandby", runtime?.state == "standby")
            .put("videoWarmingUp", runtime?.warmingUp == true)
            .put("activeVideoRequests", runtime?.activeRequests ?: 0)
            .put("externalVideoDemands", runtime?.externalDemands ?: 0)
            .put("positionSteps", state.positionSteps())
            .put("positionDegrees", state.positionDegrees())
            .put("presets", JSONArray(state.presetNames()))
            .put("sceneMode", state.sceneMode)
            .put("ircut", state.ircutEnabled)
            .put("fillLight", state.fillLightLevel)
            .put("leds", leds)
            .put("motionDetectionEnabled", state.motionDetectionEnabled)
            .put("motionSensitivity", state.motionSensitivity)
            .put("motionActive", service?.isMotionActive() == true)
            .put("motionRoi", motionRoi)
            .put("npuModelLoaded", service?.isNpuModelLoaded() == true)
            .put("npuAnalyzedAt", service?.npuAnalyzedAt() ?: 0L)
            .put("npuSourceCapturedAt", service?.npuSourceCapturedAt() ?: 0L)
            .put("npuInferenceMs", service?.npuInferenceMs() ?: 0L)
            .put("personPresent", service?.isPersonPresent() == true)
            .put("personConfidence", service?.personConfidence() ?: 0f)
            .put("personBox", JSONArray(service?.personBox()?.toList() ?: emptyList<Float>()))
            .put("personBoxes", personBoxes)
            .put("personCount", service?.personCount() ?: 0)
            .put("barkConfigured", service?.isBarkConfigured() == true)
            .put("eventCount", service?.events(200)?.size ?: 0)
            .put("clipCount", clipStorage?.clipCount ?: 0)
            .put("clipBytes", clipStorage?.totalBytes ?: 0L)
            .put("freeStorageBytes", context.filesDir.usableSpace)
            .put("lastEventAt", lastEvent)
            .put("recentEvents", recentEvents)
            .toString()
        )
    }

    /** 可解释事件时间线，以及端侧短片的逐条删除和一键清理入口。 */
    private fun apiEvents(p: Map<String, String>): Response {
        val service = MonitorService.instance
            ?: return json("""{"ok":false,"error":"service_unavailable"}""")
        p["deleteClip"]?.let { eventId ->
            if (!service.deleteEventClip(eventId)) {
                return json("""{"ok":false,"error":"event_or_clip_not_found"}""")
            }
        }
        val cleanup = if (p["clearClips"]?.toBoolean() == true) {
            service.clearHistoryClips()
        } else {
            null
        }
        if (p["testClip"]?.toBoolean() == true && !service.createTestClip()) {
            val error = if (service.isPrivacyModeOn()) "privacy_mode" else "clip_recorder_unavailable"
            return json(JSONObject().put("ok", false).put("error", error).toString())
        }
        val limit = (p["limit"]?.toIntOrNull() ?: 40).coerceIn(1, 100)
        val items = JSONArray()
        for (event in service.events(limit)) {
            val observations = JSONArray()
            for (observation in event.observations) {
                observations.put(
                    JSONObject()
                        .put("occurredAt", observation.occurredAt)
                        .put("kind", observation.kind)
                        .put("summary", observation.summary)
                        .put("decision", observation.decision)
                        .put("reason", observation.reason)
                        .put("personCount", observation.personCount)
                )
            }
            items.put(
                JSONObject()
                    .put("id", event.id)
                    .put("occurredAt", event.occurredAt)
                    .put("lastOccurredAt", event.lastOccurredAt)
                    .put("kind", event.kind)
                    .put("title", event.title)
                    .put("summary", event.summary)
                    .put("decision", event.decision)
                    .put("reason", event.reason)
                    .put("personCount", event.personCount)
                    .put("motionCount", event.motionCount)
                    .put("notificationSent", event.notificationSent)
                    .put("observations", observations)
                    .put("clipStatus", event.clipStatus)
                    .put("clipDurationMs", event.clipDurationMs)
                    .put("clipSizeBytes", event.clipSizeBytes)
                    .put("clipError", event.clipError ?: JSONObject.NULL)
            )
        }
        val storage = service.clipStorageInfo()
        return json(
            JSONObject()
                .put("ok", true)
                .put("events", items)
                .apply {
                    cleanup?.let {
                        put(
                            "cleanup",
                            JSONObject()
                                .put("deletedCount", it.deletedCount)
                                .put("failedCount", it.failedCount)
                                .put("freedBytes", it.freedBytes)
                        )
                    }
                }
                .put(
                    "storage",
                    JSONObject()
                        .put("location", "device_internal")
                        .put("clipCount", storage.clipCount)
                        .put("totalBytes", storage.totalBytes)
                        .put("maxClipCount", storage.maxClipCount)
                        .put("maxBytes", storage.maxBytes)
                        .put("preRollSeconds", 10)
                        .put("postRollSeconds", 20)
                        .put("includesAudio", false)
                )
                .toString()
        )
    }

    /**
     * Safari/iOS 播放 MP4 会先发 Range 请求；只返回指定区间，避免把整段视频读进内存。
     */
    private fun serveEventClip(eventId: String?, rangeHeader: String?): Response {
        if (eventId.isNullOrBlank()) {
            return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "缺少事件 ID")
        }
        val stored = MonitorService.instance?.eventClipFor(eventId)
            ?: return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "短片不存在")
        val total = stored.size
        if (total <= 0L) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, MIME_PLAINTEXT, "短片为空")
        }

        var start = 0L
        var end = total - 1L
        var partial = false
        if (!rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=")) {
            val range = rangeHeader.removePrefix("bytes=").substringBefore(',').trim()
            val parts = range.split('-', limit = 2)
            try {
                if (parts.firstOrNull().isNullOrBlank()) {
                    val suffix = parts.getOrNull(1)?.toLongOrNull()?.coerceAtLeast(1L) ?: total
                    start = (total - suffix).coerceAtLeast(0L)
                } else {
                    start = parts[0].toLong().coerceAtLeast(0L)
                    end = parts.getOrNull(1)?.toLongOrNull()?.coerceAtMost(total - 1L) ?: end
                }
                partial = true
            } catch (_: Exception) {
                return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "无效 Range")
            }
        }
        if (start >= total || end < start) {
            return newFixedLengthResponse(Response.Status.BAD_REQUEST, MIME_PLAINTEXT, "无效 Range")
        }

        val length = end - start + 1L
        val source = MonitorService.instance?.openEventClipRange(eventId, start, length)
            ?: return newFixedLengthResponse(
                Response.Status.SERVICE_UNAVAILABLE, MIME_PLAINTEXT, "短片暂不可读"
            )
        val status = if (partial) Response.Status.PARTIAL_CONTENT else Response.Status.OK
        return newFixedLengthResponse(status, "video/mp4", source, length).apply {
            addHeader("Accept-Ranges", "bytes")
            addHeader("Content-Disposition", "inline; filename=guardian-event.mp4")
            addHeader("Cache-Control", "no-store")
            if (partial) addHeader("Content-Range", "bytes $start-$end/$total")
        }
    }

    /** 通知设备管理：添加/删除/启停/测试 Bark 推送目标。 */
    private fun apiNotify(p: Map<String, String>): Response {
        val service = MonitorService.instance
            ?: return json("""{"ok":false,"error":"service_unavailable"}""")
        var opError: String? = null

        p["add"]?.let { key ->
            if (!service.barkAdd(p["name"] ?: "", key)) opError = "invalid_or_duplicate_key"
        }
        p["remove"]?.let { service.barkRemove(it) }
        p["toggle"]?.let { key ->
            service.barkSetEnabled(key, p["on"]?.toBoolean() ?: true)
        }
        p["test"]?.let { target ->
            if (target == "all" || target == "true") {
                if (!service.isBarkConfigured()) opError = "no_enabled_target"
                else service.sendTestBark(null)
            } else {
                service.sendTestBark(target)
            }
        }

        val targets = JSONArray()
        for (t in service.barkTargets()) {
            targets.put(
                JSONObject()
                    .put("name", t.name)
                    .put("key", t.key)
                    .put("enabled", t.enabled)
            )
        }
        return json(
            JSONObject()
                .put("ok", opError == null)
                .put("barkConfigured", service.isBarkConfigured())
                .put("targets", targets)
                .apply { opError?.let { put("error", it) } }
                .toString()
        )
    }

    /** 硬件动作会整幅改变画面，通知动作检测丢弃参考帧。 */
    private fun invalidateMotionReference() {
        MonitorService.instance?.invalidateMotionReference()
    }

    /** 登录：POST JSON {username, password}，校验后签发 API token 与视频 token。公开端点。 */
    private fun apiLogin(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val username = body.optString("username")
        val password = body.optString("password")
        if (username.isBlank() || password.isBlank() ||
            !security.credentials.verify(username, password)) {
            return newFixedLengthResponse(
                Response.Status.UNAUTHORIZED, "application/json",
                """{"ok":false,"error":"invalid_credentials"}"""
            ).apply { addHeader("Cache-Control", "no-store") }
        }
        return authResponse()
    }

    /** 修改密码：需已认证。POST JSON {username, currentPassword, newUsername, newPassword}。 */
    private fun apiPassword(session: IHTTPSession): Response {
        val body = readJsonBody(session)
        val curUser = body.optString("username")
        val curPw = body.optString("currentPassword")
        val newUser = body.optString("newUsername")
        val newPw = body.optString("newPassword")
        security.credentials.changePassword(curUser, curPw, newUser, newPw)
            ?: return json("""{"ok":false,"error":"invalid_credentials"}""")
        return authResponse()
    }

    /**
     * MediaMTX HTTP 鉴权回调：POST JSON body（user/password/ip/action/path/protocol）。
     * 响应 20x 允许，否则拒绝。仅本机可访问。
     * 接受真实用户名密码或已签发的视频 token（作为 password 字段）。
     */
    private fun apiMediaAuth(session: IHTTPSession): Response {
        if (session.method != Method.POST) {
            return newFixedLengthResponse(
                Response.Status.METHOD_NOT_ALLOWED, MIME_PLAINTEXT, "仅支持 POST"
            ).apply { addHeader("Allow", "POST") }
        }
        val body = readJsonBody(session)
        val user = body.optString("user")
        val pw = body.optString("password")
        val allowed = security.credentials.verify(user, pw) ||
            security.tokens.validateVideoToken(pw)
        val status = if (allowed) Response.Status.OK else Response.Status.UNAUTHORIZED
        return newFixedLengthResponse(
            status, "application/json",
            if (allowed) """{"ok":true}""" else """{"ok":false}"""
        ).apply { addHeader("Cache-Control", "no-store") }
    }

    /** 登录/改密成功后的统一响应：返回新签发的 API token 与视频 token，并下发视频 cookie。 */
    private fun authResponse(): Response {
        val token = security.tokens.issueApiToken()
        val videoToken = security.tokens.issueVideoToken()
        val resp = json(JSONObject()
            .put("ok", true)
            .put("token", token)
            .put("videoToken", videoToken)
            .put("username", security.credentials.get().username)
            .toString())
        // HttpOnly cookie 供 /media/cam/* 代理读取并注入 MediaMTX 鉴权头；
        // 浏览器 iframe 的 m3u8/分片子请求会自动带上，无需 JS 传参。
        resp.addHeader(
            "Set-Cookie",
            "e11_vt=$videoToken; Path=/media; HttpOnly; SameSite=Lax"
        )
        return resp
    }

    /** 从 cookie 读取并校验视频 token；无效返回 null。 */
    private fun videoTokenFromCookie(session: IHTTPSession): String? {
        val cookie = session.headers["cookie"].orEmpty()
        val vt = cookie.split(";").map { it.trim() }
            .firstOrNull { it.startsWith("e11_vt=") }
            ?.substringAfter("e11_vt=")
        if (vt.isNullOrBlank() || !security.tokens.validateVideoToken(vt)) return null
        return vt
    }

    /**
     * 读取 POST 的 JSON body（登录、改密、MediaMTX 鉴权回调）。
     * NanoHTTPD 已把 POST body 通过 decodeParms 放进 parms；JSON 无 &/=，整体成为一个 key。
     */
    /**
     * 读取 POST 的 JSON body（登录、改密、MediaMTX 鉴权回调）。
     * NanoHTTPD 的 parseBody 把 JSON body 放到 files["postData"]。
     */
    private fun readJsonBody(session: IHTTPSession): JSONObject {
        val files = HashMap<String, String>()
        try {
            session.parseBody(files)
        } catch (e: Exception) {
            Log.w(TAG, "parseBody 失败", e)
        }
        val postData = files["postData"]
        if (!postData.isNullOrBlank() && postData.startsWith("{")) {
            return try {
                JSONObject(postData)
            } catch (e: Exception) {
                Log.w(TAG, "解析 JSON body 失败", e)
                JSONObject()
            }
        }
        return JSONObject()
    }

    private fun json(s: String): Response =
        newFixedLengthResponse(Response.Status.OK, "application/json", s).apply {
            addHeader("Cache-Control", "no-store")
        }

    private fun unauthorized(): Response =
        newFixedLengthResponse(
            Response.Status.UNAUTHORIZED,
            "application/json",
            """{"ok":false,"error":"unauthorized"}"""
        ).apply {
            addHeader("Cache-Control", "no-store")
            addHeader("WWW-Authenticate", "Bearer")
        }
}
