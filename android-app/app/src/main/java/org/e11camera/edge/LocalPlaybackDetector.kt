package org.e11camera.edge

/**
 * 检测本机是否有视频/音频正在播放。
 * 用于在播放视频时保持屏幕常亮，避免被自动熄屏。
 */
object LocalPlaybackDetector {
    fun isPlaying(): Boolean = mediaSessionPlaying() || audioPlaying()

    private fun mediaSessionPlaying(): Boolean =
        isMediaSessionPlaying(ShellUtil.execSu("dumpsys media_session"))

    private fun audioPlaying(): Boolean =
        isAudioPlaying(ShellUtil.execSu("dumpsys audio"))

    internal fun isMediaSessionPlaying(dump: String): Boolean =
        Regex("state=PlaybackState \\{state=3,").containsMatchIn(dump)

    internal fun isAudioPlaying(dump: String): Boolean {
        val players = dump.substringAfter("players:", "").substringBefore("Audio event log")
        return players.lineSequence().any { line ->
            line.contains("state:started") &&
                (line.contains("usage=USAGE_MEDIA") || line.contains("usage=USAGE_UNKNOWN")) &&
                (line.contains("type:android.media.MediaPlayer") ||
                    line.contains("type:android.media.ExoPlayer") ||
                    line.contains("type:com.google.android.exoplayer"))
        }
    }
}
