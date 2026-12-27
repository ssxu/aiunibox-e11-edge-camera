package org.e11camera.edge

import org.junit.Assert.*
import org.junit.Test

class LocalPlaybackDetectorTest {
    @Test fun `media session playing state is detected`() {
        val dump = """
            Sessions Stack - have 1 sessions:
              com.example.player/.PlayerService
                active=true
                state=PlaybackState {state=3, position=1000, buffered position=2000, speed=1.0}
        """.trimIndent()
        assertTrue(LocalPlaybackDetector.isMediaSessionPlaying(dump))
    }

    @Test fun `media session idle state is not detected`() {
        val dump = """
            Sessions Stack - have 1 sessions:
              com.android.bluetooth/BluetoothMediaBrowserService
                active=false
                state=PlaybackState {state=7, position=0, buffered position=0, speed=0.0}
        """.trimIndent()
        assertFalse(LocalPlaybackDetector.isMediaSessionPlaying(dump))
    }

    @Test fun `active media audio player is detected`() {
        val dump = """
            players:
              AudioPlaybackConfiguration piid:42 type:android.media.MediaPlayer u/pid:10110/876 state:started attr:AudioAttributes: usage=USAGE_MEDIA content=CONTENT_TYPE_MOVIE
            Audio event log: playback activity
        """.trimIndent()
        assertTrue(LocalPlaybackDetector.isAudioPlaying(dump))
    }

    @Test fun `active media player with unknown usage is detected`() {
        val dump = """
            players:
              AudioPlaybackConfiguration piid:31 type:android.media.MediaPlayer u/pid:1000/5117 state:started attr:AudioAttributes: usage=USAGE_UNKNOWN content=CONTENT_TYPE_UNKNOWN
            Audio event log: playback activity
        """.trimIndent()
        assertTrue(LocalPlaybackDetector.isAudioPlaying(dump))
    }

    @Test fun `idle sound pool is not detected as media playback`() {
        val dump = """
            players:
              AudioPlaybackConfiguration piid:23 type:android.media.SoundPool u/pid:10110/876 state:idle attr:AudioAttributes: usage=USAGE_ASSISTANCE_SONIFICATION
            Audio event log: playback activity
        """.trimIndent()
        assertFalse(LocalPlaybackDetector.isAudioPlaying(dump))
    }
}
