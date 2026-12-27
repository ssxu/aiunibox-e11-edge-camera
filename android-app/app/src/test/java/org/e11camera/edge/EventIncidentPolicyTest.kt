package org.e11camera.edge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EventIncidentPolicyTest {
    @Test
    fun `signals at one minute boundary remain in the same incident`() {
        assertTrue(EventIncidentPolicy.canMerge(10_000L, 70_000L))
        assertFalse(EventIncidentPolicy.canMerge(10_000L, 70_001L))
    }

    @Test
    fun `clock rollback never merges incidents`() {
        assertFalse(EventIncidentPolicy.canMerge(10_000L, 9_999L))
    }

    @Test
    fun `motion summary preserves the count`() {
        assertEquals("移动侦测：动作事件", EventIncidentPolicy.title(1))
        assertEquals("移动侦测：动作事件 ×3", EventIncidentPolicy.title(3))
        assertEquals("1 分钟事件会话：画面动作 ×3", EventIncidentPolicy.summary(3))
    }
}
