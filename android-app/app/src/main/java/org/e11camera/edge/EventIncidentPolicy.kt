package org.e11camera.edge

/** 事件会话的纯逻辑，便于在不启动 Android 的单元测试中验证边界。 */
internal object EventIncidentPolicy {
    const val MERGE_WINDOW_MS = 60_000L

    fun canMerge(incidentStartedAt: Long, now: Long): Boolean =
        incidentStartedAt > 0L && now >= incidentStartedAt && now - incidentStartedAt <= MERGE_WINDOW_MS

    fun title(motionCount: Int): String =
        if (motionCount > 1) "移动侦测：动作事件 ×$motionCount" else "移动侦测：动作事件"

    fun summary(motionCount: Int): String =
        "1 分钟事件会话：画面动作 ×$motionCount"
}
