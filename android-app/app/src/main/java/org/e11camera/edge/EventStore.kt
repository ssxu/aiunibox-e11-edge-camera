package org.e11camera.edge

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.UUID

/** 一条可解释的移动侦测事件。时间戳统一保存为 epoch millis，页面按东八区显示。 */
data class EventEntry(
    val id: String,
    val occurredAt: Long,
    val kind: String,
    val title: String,
    val summary: String,
    val decision: String,
    val reason: String,
    val personCount: Int,
    val lastOccurredAt: Long = occurredAt,
    val motionCount: Int = 0,
    val notificationSent: Boolean = false,
    val observations: List<EventObservation> = emptyList(),
    val clipStatus: String = EventStore.CLIP_NONE,
    val clipStorage: String = EventStore.CLIP_STORAGE_LOCAL,
    val clipFileName: String? = null,
    val clipDurationMs: Long = 0L,
    val clipSizeBytes: Long = 0L,
    val clipError: String? = null
)

data class EventObservation(
    val occurredAt: Long,
    val kind: String,
    val summary: String,
    val decision: String,
    val reason: String,
    val personCount: Int
)

data class EventMutation(
    val event: EventEntry,
    val created: Boolean,
    val shouldNotify: Boolean = false
)

data class ClipStorageInfo(
    val clipCount: Int,
    val totalBytes: Long,
    val maxClipCount: Int,
    val maxBytes: Long
)

data class ClipCleanupResult(
    val deletedCount: Int,
    val failedCount: Int,
    val freedBytes: Long
)

/**
 * 事件和短片都保存在应用私有目录 files/motion-events/。
 *
 * 时间线最多保留 200 条；视频最多保留 60 段或 256 MiB，达到上限时只淘汰最旧
 * 的短片、保留解释记录。用户也可以在网页逐条删除短片。
 */
class EventStore(context: Context) {
    companion object {
        private const val TAG = "EventStore"
        private const val STORE_VERSION = 1
        private const val MAX_EVENTS = 200
        private const val MAX_OBSERVATIONS = 30
        const val MAX_CLIPS = 60
        const val MAX_CLIP_BYTES = 256L * 1024L * 1024L

        const val CLIP_STORAGE_LOCAL = "local"
        const val CLIP_STORAGE_SMB = "smb"

        const val CLIP_NONE = "none"
        const val CLIP_PENDING = "pending"
        const val CLIP_READY = "ready"
        const val CLIP_FAILED = "failed"
        const val CLIP_DELETED = "deleted"
        const val CLIP_EXPIRED = "expired"

        private const val STORAGE_INFO_TTL_MS = 5_000L
    }

    private var cachedStorageInfo: ClipStorageInfo? = null
    private var cachedStorageInfoAt = 0L

    private val rootDir = File(context.filesDir, "motion-events")
    private val clipsDir = File(rootDir, "clips")
    private val metadataFile = File(rootDir, "events.json")
    private val events = mutableListOf<EventEntry>()
    private val localClips = LocalClipStorage(clipsDir)

    /** 由 MonitorService 按配置注入；为 null 时所有短片落本地。 */
    @Volatile var smbClips: SmbClipStorage? = null

    /** 短片保留天数；0 表示只按数量与容量上限淘汰。 */
    @Volatile var clipRetentionDays: Int = 0

    private fun storageFor(kind: String): ClipStorage =
        if (kind == CLIP_STORAGE_SMB) smbClips ?: localClips else localClips

    init {
        clipsDir.mkdirs()
        load()
    }

    @Synchronized
    fun addTriggered(
        kind: String,
        title: String,
        summary: String,
        decision: String,
        reason: String,
        personCount: Int
    ): EventEntry = addLocked(
        EventEntry(
            id = UUID.randomUUID().toString(),
            occurredAt = System.currentTimeMillis(),
            kind = kind,
            title = title,
            summary = summary,
            decision = decision,
            reason = reason,
            personCount = personCount,
            clipStatus = CLIP_PENDING
        )
    )

    /**
     * 将 1 分钟内的动作事件归入同一事件会话。
     * 每个会话最多返回一次 shouldNotify=true，由调用方实际发送。
     */
    @Synchronized
    fun addOrMergeTriggered(
        kind: String,
        summary: String,
        decision: String,
        reason: String,
        personCount: Int,
        canNotify: Boolean,
        captureClip: Boolean = true,
        now: Long = System.currentTimeMillis()
    ): EventMutation {
        require(kind == "motion") { "unsupported incident kind: $kind" }
        val observation = EventObservation(
            occurredAt = now,
            kind = kind,
            summary = summary,
            decision = decision,
            reason = reason,
            personCount = personCount
        )
        val existingIndex = events.indexOfFirst {
            it.kind == "incident" && EventIncidentPolicy.canMerge(it.occurredAt, now)
        }
        if (existingIndex < 0) {
            val motionCount = 1
            val event = EventEntry(
                id = UUID.randomUUID().toString(),
                occurredAt = now,
                lastOccurredAt = now,
                kind = "incident",
                title = EventIncidentPolicy.title(motionCount),
                summary = EventIncidentPolicy.summary(motionCount),
                decision = decision,
                reason = reason,
                personCount = personCount,
                motionCount = motionCount,
                notificationSent = canNotify,
                observations = listOf(observation),
                clipStatus = if (captureClip) CLIP_PENDING else CLIP_NONE
            )
            addLocked(event)
            return EventMutation(event, created = true, shouldNotify = canNotify)
        }

        val existing = events[existingIndex]
        val motionCount = existing.motionCount + 1
        val shouldNotify = canNotify && !existing.notificationSent
        val notificationSent = existing.notificationSent || shouldNotify
        val mergedObservation = if (canNotify && existing.notificationSent) {
            observation.copy(
                decision = "merged",
                reason = "$reason；同一事件会话已发送过通知，本次不重复推送"
            )
        } else {
            observation
        }
        val mergedReason = if (existing.notificationSent && !shouldNotify) {
            "本会话已处理过一次通知，后续信号仅合并记录。最近判断：$reason"
        } else {
            reason
        }
        val updated = existing.copy(
            lastOccurredAt = now,
            title = EventIncidentPolicy.title(motionCount),
            summary = EventIncidentPolicy.summary(motionCount),
            decision = if (notificationSent) "notified" else decision,
            reason = mergedReason,
            personCount = personCount,
            motionCount = motionCount,
            notificationSent = notificationSent,
            observations = (existing.observations + mergedObservation).takeLast(MAX_OBSERVATIONS)
        )
        events.removeAt(existingIndex)
        events.add(0, updated)
        persistLocked()
        return EventMutation(updated, created = false, shouldNotify = shouldNotify)
    }

    /** 同一事件会话在短片尚未创建时，可补建一段短片。 */
    @Synchronized
    fun requestClip(eventId: String): Boolean {
        val index = events.indexOfFirst { it.id == eventId }
        if (index < 0 || events[index].clipStatus != CLIP_NONE) return false
        events[index] = events[index].copy(clipStatus = CLIP_PENDING)
        persistLocked()
        return true
    }

    @Synchronized
    fun list(limit: Int = 50): List<EventEntry> =
        events.take(limit.coerceIn(1, MAX_EVENTS)).toList()

    /** 本地短片落盘完成（保留旧签名，内部转 StoredClip）。 */
    @Synchronized
    fun markClipReady(eventId: String, file: File, durationMs: Long) {
        if (!isManagedClip(file)) return
        markClipReady(eventId, StoredClip(CLIP_STORAGE_LOCAL, file.name, file.length(), durationMs))
    }

    /** 短片已保存到指定存储（本地或 SMB）。 */
    @Synchronized
    fun markClipReady(eventId: String, clip: StoredClip) {        val updated = updateLocked(eventId) {
            it.copy(
                clipStatus = CLIP_READY,
                clipStorage = clip.storage,
                clipFileName = clip.path,
                clipDurationMs = clip.durationMs,
                clipSizeBytes = clip.size,
                clipError = null
            )
        }
        if (!updated) {
            storageFor(clip.storage).delete(clip)
            return
        }
        enforceLimitsLocked()
        persistLocked()
    }

    /**
     * 把本地临时短片保存到目标存储：SMB 已配置则上传，失败或未配置回退本地。
     * 上传 SMB 成功后删除本地临时文件；返回最终存储描述。
     */
    @Synchronized
    fun saveClip(eventId: String, temp: File, durationMs: Long): StoredClip? {
        val smb = smbClips
        val stored = if (smb != null) {
            smb.save(eventId, temp, durationMs) ?: localClips.save(eventId, temp, durationMs)
        } else {
            localClips.save(eventId, temp, durationMs)
        }
        if (stored?.storage == CLIP_STORAGE_SMB) temp.delete()
        return stored
    }

    @Synchronized
    fun markClipFailed(eventId: String, error: String) {
        updateLocked(eventId) {
            it.copy(
                clipStatus = CLIP_FAILED,
                clipFileName = null,
                clipDurationMs = 0L,
                clipSizeBytes = 0L,
                clipError = error.take(120)
            )
        }
        persistLocked()
    }

    /** 立即按当前保留天数与容量上限清理过期短片。 */
    @Synchronized
    fun applyRetention() {
        enforceLimitsLocked()
        persistLocked()
    }

    /** 删除视频文件但保留时间线和当时的判断原因。 */
    @Synchronized
    fun deleteClip(eventId: String): Boolean {        val index = events.indexOfFirst { it.id == eventId }
        if (index < 0) return false
        val current = events[index]
        current.toStoredClip()?.let { storageFor(it.storage).delete(it) }
        events[index] = current.copy(
            clipStatus = CLIP_DELETED,
            clipFileName = null,
            clipSizeBytes = 0L,
            clipError = null
        )
        persistLocked()
        return true
    }

    /** 一键删除所有已生成的历史短片，保留事件时间、检测结果和判断原因。 */
    @Synchronized
    fun clearHistoryClips(): ClipCleanupResult {
        var deletedCount = 0
        var failedCount = 0
        var freedBytes = 0L
        clipsDir.listFiles()
            ?.filter { it.extension == "mp4" && isManagedClip(it) }
            ?.forEach { file ->
                val size = file.length()
                if (file.delete() || !file.exists()) {
                    deletedCount++
                    freedBytes += size
                } else {
                    failedCount++
                }
            }

        for (i in events.indices) {
            val event = events[i]
            if (event.clipStatus != CLIP_READY) continue
            if (event.clipStorage == CLIP_STORAGE_SMB) {
                val clip = event.toStoredClip()
                if (clip != null) {
                    if (storageFor(clip.storage).delete(clip)) {
                        deletedCount++
                        freedBytes += clip.size
                    } else {
                        failedCount++
                    }
                }
            }
            events[i] = event.copy(
                clipStatus = CLIP_DELETED,
                clipFileName = null,
                clipSizeBytes = 0L,
                clipError = null
            )
        }
        persistLocked()
        return ClipCleanupResult(deletedCount, failedCount, freedBytes)
    }

    @Synchronized
    fun clipFor(eventId: String): StoredClip? {
        val event = events.firstOrNull { it.id == eventId && it.clipStatus == CLIP_READY }
            ?: return null
        return event.toStoredClip()
    }

    /** 按范围打开短片流（本地或 SMB），供 HTTP 播放。 */
    @Synchronized
    fun openClipRange(clip: StoredClip, start: Long, length: Long): InputStream? =
        storageFor(clip.storage).openRange(clip, start, length)

    /** 保留旧接口：仅在本地存储时返回文件。 */
    @Synchronized
    fun clipFile(eventId: String): File? {
        val event = events.firstOrNull { it.id == eventId && it.clipStatus == CLIP_READY }
            ?: return null
        if (event.clipStorage != CLIP_STORAGE_LOCAL) return null
        val file = event.clipFileName?.let { safeClipFile(it) } ?: return null
        return file.takeIf { it.isFile }
    }

    @Synchronized
    fun storageInfo(): ClipStorageInfo {
        // /api/status 每秒轮询，避免每次查询 SMB；直接用记录时的 size 统计。
        cachedStorageInfo?.let {
            if (System.currentTimeMillis() - cachedStorageInfoAt < STORAGE_INFO_TTL_MS) return it
        }
        val clips = events.filter { it.clipStatus == CLIP_READY }.mapNotNull { it.toStoredClip() }
        val info = ClipStorageInfo(
            clipCount = clips.size,
            totalBytes = clips.sumOf { it.size },
            maxClipCount = MAX_CLIPS,
            maxBytes = MAX_CLIP_BYTES
        )
        cachedStorageInfo = info
        cachedStorageInfoAt = System.currentTimeMillis()
        return info
    }

    internal fun newClipFile(eventId: String): File = File(clipsDir, "$eventId.mp4")

    @Synchronized
    private fun addLocked(event: EventEntry): EventEntry {
        events.add(0, event)
        while (events.size > MAX_EVENTS) {
            val removed = events.removeLast()
            removed.toStoredClip()?.let { storageFor(it.storage).delete(it) }
        }
        persistLocked()
        return event
    }

    private fun updateLocked(
        eventId: String,
        block: (EventEntry) -> EventEntry
    ): Boolean {
        val index = events.indexOfFirst { it.id == eventId }
        if (index < 0) return false
        events[index] = block(events[index])
        return true
    }

    private fun load() {
        synchronized(this) {
            if (!metadataFile.isFile) return
            try {
                val root = JSONObject(metadataFile.readText())
                val array = root.optJSONArray("events") ?: JSONArray()
                for (i in 0 until array.length()) {
                    val parsed = fromJson(array.optJSONObject(i) ?: continue) ?: continue
                    events.add(
                        if (parsed.clipStatus == CLIP_PENDING) {
                            parsed.copy(clipStatus = CLIP_FAILED, clipError = "设备重启前短片未完成")
                        } else parsed
                    )
                }
                events.sortByDescending { it.lastOccurredAt }
                enforceLimitsLocked()
                persistLocked()
            } catch (e: Exception) {
                Log.w(TAG, "读取事件记录失败，将从空时间线继续: ${e.message}")
                events.clear()
                enforceLimitsLocked()
                persistLocked()
            }
        }
    }

    private fun enforceLimitsLocked() {
        val retentionMs = clipRetentionDays.coerceAtLeast(0) * 86_400_000L
        val cutoff = if (retentionMs > 0L) System.currentTimeMillis() - retentionMs else 0L
        var kept = 0
        var bytes = 0L
        for (i in events.indices) {
            val event = events[i]
            if (event.clipStatus != CLIP_READY) continue
            // 超过保留天数先按时间淘汰，再按数量与容量上限。
            if (cutoff > 0L && event.lastOccurredAt < cutoff) {
                event.toStoredClip()?.let { storageFor(it.storage).delete(it) }
                events[i] = event.copy(
                    clipStatus = CLIP_EXPIRED,
                    clipFileName = null,
                    clipSizeBytes = 0L,
                    clipError = null
                )
                continue
            }
            val clip = event.toStoredClip()
            if (clip == null) {
                events[i] = event.copy(
                    clipStatus = CLIP_EXPIRED,
                    clipFileName = null,
                    clipSizeBytes = 0L,
                    clipError = null
                )
                continue
            }
            val keep = kept < MAX_CLIPS && bytes + clip.size <= MAX_CLIP_BYTES
            if (keep) {
                kept++
                bytes += clip.size
            } else {
                storageFor(clip.storage).delete(clip)
                events[i] = event.copy(
                    clipStatus = CLIP_EXPIRED,
                    clipFileName = null,
                    clipSizeBytes = 0L,
                    clipError = null
                )
            }
        }
        // 只清理本地目录里未被引用的文件；SMB 文件按事件记录处理。
        val referenced = events.mapNotNullTo(mutableSetOf()) { event ->
            if (event.clipStatus == CLIP_READY && event.clipStorage == CLIP_STORAGE_LOCAL) {
                event.clipFileName
            } else null
        }
        clipsDir.listFiles()?.forEach { file ->
            if (file.extension == "tmp" || (file.extension == "mp4" && file.name !in referenced)) {
                file.delete()
            }
        }
    }

    private fun persistLocked() {
        try {
            rootDir.mkdirs()
            val array = JSONArray()
            events.forEach { array.put(toJson(it)) }
            val root = JSONObject().put("version", STORE_VERSION).put("events", array)
            val temp = File(rootDir, "events.json.tmp")
            FileOutputStream(temp).use { output ->
                output.write(root.toString().toByteArray(Charsets.UTF_8))
                output.fd.sync()
            }
            if (!temp.renameTo(metadataFile)) {
                temp.copyTo(metadataFile, overwrite = true)
                temp.delete()
            }
        } catch (e: Exception) {
            Log.w(TAG, "保存事件记录失败: ${e.message}")
        }
    }

    private fun isManagedClip(file: File): Boolean =
        try {
            file.canonicalFile.parentFile == clipsDir.canonicalFile && file.extension == "mp4"
        } catch (_: Exception) {
            false
        }

    private fun safeClipFile(name: String): File? {
        if (name.isBlank() || File(name).name != name || !name.endsWith(".mp4")) return null
        val file = File(clipsDir, name)
        return file.takeIf { isManagedClip(it) }
    }

    private fun EventEntry.toStoredClip(): StoredClip? {
        if (clipStatus != CLIP_READY) return null
        val path = clipFileName ?: return null
        return StoredClip(clipStorage, path, clipSizeBytes, clipDurationMs)
    }

    private fun toJson(event: EventEntry): JSONObject = JSONObject()
        .put("id", event.id)
        .put("occurredAt", event.occurredAt)
        .put("kind", event.kind)
        .put("title", event.title)
        .put("summary", event.summary)
        .put("decision", event.decision)
        .put("reason", event.reason)
        .put("personCount", event.personCount)
        .put("lastOccurredAt", event.lastOccurredAt)
        .put("motionCount", event.motionCount)
        .put("notificationSent", event.notificationSent)
        .put("observations", JSONArray().apply {
            event.observations.forEach { put(toJson(it)) }
        })
        .put("clipStatus", event.clipStatus)
        .put("clipStorage", event.clipStorage)
        .put("clipFileName", event.clipFileName ?: JSONObject.NULL)
        .put("clipDurationMs", event.clipDurationMs)
        .put("clipSizeBytes", event.clipSizeBytes)
        .put("clipError", event.clipError ?: JSONObject.NULL)

    private fun fromJson(json: JSONObject): EventEntry? {
        val id = json.optString("id")
        val occurredAt = json.optLong("occurredAt")
        if (id.isBlank() || occurredAt <= 0L) return null
        val kind = json.optString("kind", "incident")
        val observations = mutableListOf<EventObservation>()
        json.optJSONArray("observations")?.let { array ->
            for (i in 0 until array.length()) {
                fromObservationJson(array.optJSONObject(i) ?: continue)?.let(observations::add)
            }
        }
        return EventEntry(
            id = id,
            occurredAt = occurredAt,
            kind = kind,
            title = json.optString("title"),
            summary = json.optString("summary"),
            decision = json.optString("decision", "recorded"),
            reason = json.optString("reason"),
            personCount = json.optInt("personCount"),
            lastOccurredAt = json.optLong("lastOccurredAt", occurredAt).coerceAtLeast(occurredAt),
            motionCount = if (json.has("motionCount")) {
                json.optInt("motionCount")
            } else if (kind == "motion") 1 else 0,
            notificationSent = json.optBoolean("notificationSent", json.optString("decision") == "notified"),
            observations = observations.takeLast(MAX_OBSERVATIONS),
            clipStatus = json.optString("clipStatus", CLIP_NONE),
            clipStorage = json.optString("clipStorage", CLIP_STORAGE_LOCAL),
            clipFileName = json.optNullableString("clipFileName"),
            clipDurationMs = json.optLong("clipDurationMs"),
            clipSizeBytes = json.optLong("clipSizeBytes"),
            clipError = json.optNullableString("clipError")
        )
    }

    private fun toJson(observation: EventObservation): JSONObject = JSONObject()
        .put("occurredAt", observation.occurredAt)
        .put("kind", observation.kind)
        .put("summary", observation.summary)
        .put("decision", observation.decision)
        .put("reason", observation.reason)
        .put("personCount", observation.personCount)

    private fun fromObservationJson(json: JSONObject): EventObservation? {
        val occurredAt = json.optLong("occurredAt")
        if (occurredAt <= 0L) return null
        return EventObservation(
            occurredAt = occurredAt,
            kind = json.optString("kind", "motion"),
            summary = json.optString("summary"),
            decision = json.optString("decision", "recorded"),
            reason = json.optString("reason"),
            personCount = json.optInt("personCount")
        )
    }

    private fun JSONObject.optNullableString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
    }
}
