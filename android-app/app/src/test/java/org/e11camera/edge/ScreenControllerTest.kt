package org.e11camera.edge

import org.junit.Assert.*
import org.junit.Test

class ScreenControllerTest {
    @Test fun `last input event uses the most recent key or motion event`() {
        val dump = """
            RecentQueue: length=3
              KeyEvent, age=8754ms
              MotionEvent, age=1672ms
              FocusEvent(hasFocus=true), age=1200ms
            PendingEvent: <none>
        """.trimIndent()
        assertEquals(1672L, ScreenController.parseLastInputEventAgoMs(dump))
    }

    @Test fun `focus events are not treated as user input`() {
        val dump = """
            RecentQueue: length=1
              FocusEvent(hasFocus=true), age=1200ms
            PendingEvent: <none>
        """.trimIndent()
        assertNull(ScreenController.parseLastInputEventAgoMs(dump))
    }

    @Test fun `home wake lock is ignored but other wake locks are respected`() {
        val dump = """
            Wake Locks: size=2
              PARTIAL_WAKE_LOCK 'mindmr:dmr_wakelock' ACQ=-2h (uid=10112 pid=1845)
              SCREEN_BRIGHT_WAKE_LOCK 'WindowManager' ON_AFTER_RELEASE ACQ=-1m (uid=1000 pid=508 ws=WorkSource{10110})
        """.trimIndent()
        assertFalse(ScreenController.parseScreenWakeLockHeld(dump, ignoreUid = 10110))
        assertTrue(ScreenController.parseScreenWakeLockHeld(dump, ignoreUid = 99999))
    }

    @Test fun `other app screen wake lock is respected`() {
        val dump = """
            SCREEN_BRIGHT_WAKE_LOCK 'WindowManager' ON_AFTER_RELEASE ACQ=-1m (uid=1000 pid=508 ws=WorkSource{10113})
        """.trimIndent()
        assertTrue(ScreenController.parseScreenWakeLockHeld(dump, ignoreUid = 10110))
    }
}
