package org.e11camera.edge

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * RK3566 NPU 端侧人体检测（YOLOv8n COCO person）。
 *
 * 每 2 秒分析一帧 JPEG 快照，输出 personPresent / 全部人体框 / 人数，
 * 作为移动侦测事件的画面上下文。与编码链路完全解耦（复用 JPEG 快照，
 * 不触碰 Camera2 回调线程）。只识别通用人体，不区分年龄或身份。
 *
 * 依赖：filesDir/yolov8n_rk3566.rknn（部署者自行转换，仓库不分发权重）、
 * APK 内置 librknnrt.so（airockchip v2.3.0）与 libe11npu.so（JNI 桥）。
 */
class NpuDetector(
    private val context: android.content.Context,
    private val streamer: CameraStreamer
) {
    /** 每次 start 的独立代次；旧任务只释放自己这一代的在途标记。 */
    private class SnapshotWorker(
        val executor: ExecutorService,
        val scheduler: ScheduledExecutorService,
        val inFlight: AtomicBoolean = AtomicBoolean(false)
    )

    companion object {
        private const val TAG = "NpuDetector"
        private const val MODEL_FILE = "yolov8n_rk3566.rknn"
        private const val SAMPLE_INTERVAL_SEC = 2L
        private const val INPUT_SIZE = 640

        /** COCO class 0 = person */
        private const val PERSON_CLASS = 0
        private const val CONF_THRESHOLD = 0.35f
        private const val NMS_IOU = 0.45f
        private const val DFL_CHANNELS = 64
        private const val N_CLASSES = 80
        private const val ENTER_WINDOW = 3
        private const val ENTER_HITS = 2
        private const val LEAVE_DELAY_MS = 10_000L

        /** COCO 80 类标签，索引即 class id。 */
        val COCO_LABELS = arrayOf(
            "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck",
            "boat", "traffic light", "fire hydrant", "stop sign", "parking meter", "bench",
            "bird", "cat", "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra",
            "giraffe", "backpack", "umbrella", "handbag", "tie", "suitcase", "frisbee",
            "skis", "snowboard", "sports ball", "kite", "baseball bat", "baseball glove",
            "skateboard", "surfboard", "tennis racket", "bottle", "wine glass", "cup",
            "fork", "knife", "spoon", "bowl", "banana", "apple", "sandwich", "orange",
            "broccoli", "carrot", "hot dog", "pizza", "donut", "cake", "chair", "couch",
            "potted plant", "bed", "dining table", "toilet", "tv", "laptop", "mouse",
            "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink",
            "refrigerator", "book", "clock", "vase", "scissors", "teddy bear",
            "hair drier", "toothbrush"
        )

        fun labelOf(classId: Int): String =
            COCO_LABELS.getOrElse(classId) { "class_$classId" }
    }

    /** 一次推理命中的目标；box 为归一化 [x,y,w,h]。 */
    data class Detection(
        val classId: Int,
        val confidence: Float,
        val box: FloatArray
    )

    private val running = AtomicBoolean(false)
    private val inferenceLock = Any()
    private val recentDetections = ArrayDeque<Boolean>(ENTER_WINDOW)
    private var scheduler: ScheduledExecutorService? = null
    @Volatile private var snapshotWorker: SnapshotWorker? = null

    private var handle = 0L
    private var inputW = INPUT_SIZE
    private var inputH = INPUT_SIZE
    private var outputCount = 0

    @Volatile var modelLoaded: Boolean = false
        private set

    @Volatile var personPresent: Boolean = false
        private set

    /** 人体存在状态变化回调；在推理线程调用，调用方应避免阻塞。 */
    @Volatile var onPersonPresentChanged: ((Boolean) -> Unit)? = null

    @Volatile var personConfidence: Float = 0f
        private set

    /** 归一化 [x, y, w, h]，无目标时为空数组 */
    @Volatile var personBox: FloatArray = FloatArray(0)
        private set

    /** 当前一次 NPU 推理得到的全部人体框，元素为 [x,y,w,h,confidence]。 */
    @Volatile var personBoxes: List<FloatArray> = emptyList()
        private set

    @Volatile var personCount: Int = 0
        private set

    /** 用户启用的类别集合；默认只 person。 */
    @Volatile var enabledClasses: Set<Int> = setOf(PERSON_CLASS)

    /** 最近一次推理命中的全部目标（已按启用类别过滤）。 */
    @Volatile var lastDetections: List<Detection> = emptyList()

    /** 每个类别最近一次命中的时间戳（毫秒）。 */
    private val lastSeenByClass = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    @Volatile var lastSeenAt: Long = 0
        private set

    @Volatile var lastAnalyzedAt: Long = 0L
        private set

    @Volatile var lastSourceCapturedAt: Long = 0L
        private set

    @Volatile var lastInferenceMs: Long = 0L
        private set

    @Synchronized
    fun start() {
        if (running.get()) return
        if (!loadNativeAndModel()) return
        val executor = Executors.newSingleThreadScheduledExecutor()
        scheduler = executor
        val worker = SnapshotWorker(
            Executors.newSingleThreadExecutor { task -> Thread(task, "npu-snapshot") },
            executor
        )
        snapshotWorker = worker
        running.set(true)
        executor.scheduleAtFixedRate({ tick(worker) }, 2, SAMPLE_INTERVAL_SEC, TimeUnit.SECONDS)
        Log.i(TAG, "NPU 人体检测已启动（YOLOv8n @${inputW}×${inputH}，每 ${SAMPLE_INTERVAL_SEC}s 一帧）")
    }

    @Synchronized
    fun stop() {
        val wasRunning = running.getAndSet(false)
        val worker = snapshotWorker
        snapshotWorker = null
        worker?.executor?.shutdownNow()
        if (!wasRunning && handle == 0L) return
        scheduler?.shutdownNow()
        scheduler = null
        synchronized(inferenceLock) {
            destroyModel()
            resetPresence()
        }
        Log.i(TAG, "NPU 人体检测已停止")
    }

    private fun loadNativeAndModel(): Boolean {
        try {
            System.loadLibrary("rknnrt")
            System.loadLibrary("e11npu")
        } catch (e: UnsatisfiedLinkError) {
            Log.w(TAG, "native 库加载失败，NPU 检测停用: ${e.message}")
            return false
        }
        val modelFile = File(context.filesDir, MODEL_FILE)
        if (!modelFile.exists()) {
            Log.w(TAG, "未找到 $MODEL_FILE，NPU 检测停用")
            return false
        }
        handle = synchronized(NpuExecutionGate.lock) { nativeCreate(modelFile.readBytes()) }
        if (handle == 0L) {
            Log.w(TAG, "rknn_init 失败，NPU 检测停用")
            return false
        }
        val q = nativeQuery(handle)
        if (q.size < 6 || q[0] != 1 || q[1] != 1 || q[2] !in setOf(6, 9)) {
            Log.w(TAG, "模型输入输出不符合 Rockchip YOLOv8 优化版契约: ${q.joinToString()}")
            destroyModel()
            return false
        }
        outputCount = q[2]
        inputW = q[3]
        inputH = q[4]
        modelLoaded = true
        return true
    }

    private fun destroyModel() {
        if (handle != 0L) {
            synchronized(NpuExecutionGate.lock) { nativeDestroy(handle) }
            handle = 0
        }
        modelLoaded = false
        outputCount = 0
    }

    private fun isSnapshotWorkerCurrent(worker: SnapshotWorker): Boolean =
        running.get() && snapshotWorker === worker && scheduler === worker.scheduler

    private fun tick(worker: SnapshotWorker) {
        // 取帧不占用调度线程；最多一个常规采样在取帧或等待推理。
        if (!isSnapshotWorkerCurrent(worker) || !worker.inFlight.compareAndSet(false, true)) return
        try {
            worker.executor.execute snapshot@{
                var handedOff = false
                try {
                    if (!isSnapshotWorkerCurrent(worker)) return@snapshot
                    val snapshot = streamer.requestJpegSnapshot() ?: return@snapshot
                    if (!isSnapshotWorkerCurrent(worker) || snapshot.bytes.isEmpty()) return@snapshot
                    worker.scheduler.execute inference@{
                        try {
                            synchronized(inferenceLock) {
                                if (!isSnapshotWorkerCurrent(worker)) return@inference
                                runInference(snapshot)
                            }
                        } catch (e: Exception) {
                            if (e is InterruptedException) Thread.currentThread().interrupt()
                            Log.w(TAG, "常规 NPU 分析异常", e)
                        } finally {
                            worker.inFlight.set(false)
                        }
                    }
                    handedOff = true
                } catch (_: RejectedExecutionException) {
                    // stop 可以在取帧完成到提交推理之间关闭这一代调度器。
                } catch (e: Exception) {
                    if (e is InterruptedException) Thread.currentThread().interrupt()
                    Log.w(TAG, "请求 NPU 快照异常", e)
                } finally {
                    if (!handedOff) worker.inFlight.set(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            worker.inFlight.set(false)
        } catch (e: Exception) {
            worker.inFlight.set(false)
            Log.w(TAG, "tick 异常", e)
        }
    }

    private fun runInference(source: CameraStreamer.JpegSnapshot) = synchronized(inferenceLock) {
        if (handle == 0L) return@synchronized
        val t0 = SystemClock.elapsedRealtime()
        val detections = detect(source.bytes) ?: return@synchronized
        val cost = SystemClock.elapsedRealtime() - t0
        lastSourceCapturedAt = source.capturedAtMs
        lastInferenceMs = cost
        lastAnalyzedAt = System.currentTimeMillis()
        updatePresence(detections, cost)
    }

    private fun updatePresence(detections: List<Detection>, costMs: Long) {
        val now = System.currentTimeMillis()
        lastDetections = detections
        for (d in detections) lastSeenByClass[d.classId] = now

        val personDetections = detections.filter { it.classId == PERSON_CLASS }
        val detected = personDetections.isNotEmpty()
        personBoxes = personDetections.map { it.box.copyOf() }
        personCount = personDetections.size

        if (recentDetections.size == ENTER_WINDOW) recentDetections.removeFirst()
        recentDetections.addLast(detected)

        if (detected) {
            val best = personDetections.maxByOrNull { it.confidence } ?: return
            lastSeenAt = now
            personConfidence = best.confidence
            personBox = best.box.copyOf()
        }

        val wasPresent = personPresent
        if (!personPresent && recentDetections.count { it } >= ENTER_HITS) {
            personPresent = true
        } else if (personPresent && now - lastSeenAt >= LEAVE_DELAY_MS) {
            personPresent = false
            personConfidence = 0f
            personBox = FloatArray(0)
        } else if (!personPresent && !detected) {
            personConfidence = 0f
            personBox = FloatArray(0)
        }

        if (personPresent != wasPresent) {
            Log.i(
                TAG,
                "personPresent=$personPresent count=$personCount " +
                    "conf=${"%.2f".format(personConfidence)} (${costMs}ms)"
            )
            try {
                onPersonPresentChanged?.invoke(personPresent)
            } catch (e: Exception) {
                Log.w(TAG, "人体存在回调异常", e)
            }
        } else {
            val labels = detections.groupingBy { labelOf(it.classId) }.eachCount()
            Log.d(TAG, "detect=$detected count=$personCount labels=$labels (${costMs}ms)")
        }
    }

    private fun resetPresence() {
        recentDetections.clear()
        personPresent = false
        personConfidence = 0f
        personBox = FloatArray(0)
        personBoxes = emptyList()
        personCount = 0
        lastDetections = emptyList()
        lastSeenByClass.clear()
        lastSeenAt = 0L
        lastAnalyzedAt = 0L
        lastSourceCapturedAt = 0L
        lastInferenceMs = 0L
    }

    /** 各类别最近一次命中的时间戳（毫秒），供 API 展示。 */
    fun lastSeenMap(): Map<Int, Long> = lastSeenByClass.toMap()

    /** JPEG → letterbox 640 → NPU 推理 → yolov8 解码 → NMS → 启用类别的检测（归一化 x,y,w,h）。 */
    private fun detect(jpeg: ByteArray): List<Detection>? {
        val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
        val srcW = bmp.width
        val srcH = bmp.height
        val scale = min(inputW.toFloat() / srcW, inputH.toFloat() / srcH)
        val nw = max(1, (srcW * scale).toInt())
        val nh = max(1, (srcH * scale).toInt())
        val scaled = Bitmap.createScaledBitmap(bmp, nw, nh, true)
        if (scaled !== bmp) bmp.recycle()
        val letterboxed = Bitmap.createBitmap(inputW, inputH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(letterboxed)
        // 与 Rockchip model zoo 的 RKNN 示例一致，letterbox 空白区填黑。
        canvas.drawColor(0xFF000000.toInt())
        val padX = (inputW - nw) / 2f
        val padY = (inputH - nh) / 2f
        canvas.drawBitmap(scaled, padX, padY, null)
        scaled.recycle()

        val px = IntArray(inputW * inputH)
        letterboxed.getPixels(px, 0, inputW, 0, 0, inputW, inputH)
        letterboxed.recycle()
        val rgb = ByteArray(inputW * inputH * 3)
        for (i in px.indices) {
            val c = px[i]
            rgb[i * 3] = (c shr 16 and 0xFF).toByte()
            rgb[i * 3 + 1] = (c shr 8 and 0xFF).toByte()
            rgb[i * 3 + 2] = (c and 0xFF).toByte()
        }

        val outputs = synchronized(NpuExecutionGate.lock) {
            nativeRun(handle, rgb, inputW, inputH)
        } ?: return null
        if (outputs.size != outputCount || outputs.size !in setOf(6, 9)) return null
        val enabled = enabledClasses
        val candidates = mutableListOf<Detection>()
        val outputPerBranch = outputs.size / 3
        for (branch in 0 until 3) {
            val stride = 1 shl (branch + 3) // 8, 16, 32
            val gridW = inputW / stride
            val gridH = inputH / stride
            val offset = branch * outputPerBranch
            decodeBranch(outputs[offset], outputs[offset + 1], gridW, gridH, stride, enabled, candidates)
        }
        val kept = nms(candidates)
        // letterbox 坐标 → 原图归一化坐标
        val mapped = kept.map { d ->
            val b = d.box
            val x1 = ((b[0] - padX) / scale / srcW).coerceIn(0f, 1f)
            val y1 = ((b[1] - padY) / scale / srcH).coerceIn(0f, 1f)
            val x2 = ((b[2] - padX) / scale / srcW).coerceIn(0f, 1f)
            val y2 = ((b[3] - padY) / scale / srcH).coerceIn(0f, 1f)
            Detection(d.classId, d.confidence, floatArrayOf(x1, y1, x2 - x1, y2 - y1))
        }.filter { it.box[2] > 0.01f && it.box[3] > 0.01f }
        return removeNestedByClass(mapped)
    }

    /**
     * Rockchip 优化版单尺度输出：box=(1,64,H,W)，class=(1,80,H,W)，均为 NCHW。
     * box 中每个方向的 16 个值仍是 DFL logits，需要在 CPU 上 softmax 后求期望。
     */
    private fun decodeBranch(
        box: FloatArray,
        scores: FloatArray,
        gridW: Int,
        gridH: Int,
        stride: Int,
        enabled: Set<Int>,
        sink: MutableList<Detection>
    ) {
        val cells = gridW * gridH
        if (box.size != DFL_CHANNELS * cells || scores.size != N_CLASSES * cells) return
        for (gy in 0 until gridH) {
            for (gx in 0 until gridW) {
                val cell = gy * gridW + gx
                var bestClass = -1
                var bestScore = CONF_THRESHOLD
                for (cls in enabled) {
                    val score = scores[cls * cells + cell]
                    if (score > bestScore) {
                        bestScore = score
                        bestClass = cls
                    }
                }
                if (bestClass < 0) continue
                val dist = FloatArray(4)
                for (side in 0 until 4) {
                    val baseChannel = side * 16
                    var maxLogit = Float.NEGATIVE_INFINITY
                    for (k in 0 until 16) {
                        maxLogit = max(maxLogit, box[(baseChannel + k) * cells + cell])
                    }
                    var denominator = 0.0
                    var weighted = 0.0
                    for (k in 0 until 16) {
                        val probability = exp((box[(baseChannel + k) * cells + cell] - maxLogit).toDouble())
                        denominator += probability
                        weighted += probability * k
                    }
                    dist[side] = (weighted / denominator).toFloat()
                }
                val cx = gx + 0.5f
                val cy = gy + 0.5f
                sink.add(
                    Detection(
                        bestClass,
                        bestScore,
                        floatArrayOf(
                            (cx - dist[0]) * stride,
                            (cy - dist[1]) * stride,
                            (cx + dist[2]) * stride,
                            (cy - dist[3]) * stride
                        )
                    )
                )
            }
        }
    }

    private fun nms(detections: List<Detection>): List<Detection> {
        val sorted = detections.sortedByDescending { it.confidence }
        val kept = mutableListOf<Detection>()
        for (b in sorted) {
            var overlap = false
            for (k in kept) {
                val ix1 = max(b.box[0], k.box[0]); val iy1 = max(b.box[1], k.box[1])
                val ix2 = min(b.box[2], k.box[2]); val iy2 = min(b.box[3], k.box[3])
                val iw = max(0f, ix2 - ix1); val ih = max(0f, iy2 - iy1)
                val inter = iw * ih
                val union = (b.box[2] - b.box[0]) * (b.box[3] - b.box[1]) +
                    (k.box[2] - k.box[0]) * (k.box[3] - k.box[1]) - inter
                if (union > 0 && inter / union > NMS_IOU) {
                    overlap = true
                    break
                }
            }
            if (!overlap) kept.add(b)
        }
        return kept
    }

    /**
     * 按类别分别去掉高度嵌套的重复框。普通 IoU 对“大框包含小框”不敏感，
     * 直接拿框数量判断个数时会把同一个目标误算成两个。
     */
    private fun removeNestedByClass(detections: List<Detection>): List<Detection> {
        val result = mutableListOf<Detection>()
        for (group in detections.groupBy { it.classId }.values) {
            val kept = mutableListOf<Detection>()
            for (box in group.sortedByDescending { it.confidence }) {
                val area = box.box[2] * box.box[3]
                val nested = kept.any { other ->
                    val x1 = max(box.box[0], other.box[0])
                    val y1 = max(box.box[1], other.box[1])
                    val x2 = min(box.box[0] + box.box[2], other.box[0] + other.box[2])
                    val y2 = min(box.box[1] + box.box[3], other.box[1] + other.box[3])
                    val intersection = max(0f, x2 - x1) * max(0f, y2 - y1)
                    val smallerArea = min(area, other.box[2] * other.box[3])
                    smallerArea > 0f && intersection / smallerArea >= 0.70f
                }
                if (!nested) kept.add(box)
            }
            result.addAll(kept)
        }
        return result
    }

    private external fun nativeCreate(model: ByteArray): Long
    private external fun nativeQuery(handle: Long): IntArray
    private external fun nativeRun(handle: Long, input: ByteArray, w: Int, h: Int): Array<FloatArray>?
    private external fun nativeDestroy(handle: Long)
}
