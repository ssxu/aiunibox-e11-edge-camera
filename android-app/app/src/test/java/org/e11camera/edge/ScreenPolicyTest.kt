package org.e11camera.edge

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalTime

class ScreenPolicyTest {
    @Test fun `night range works across midnight`() {
        val policy = ScreenPolicy(nightEnabled = true, nightStart = "22:00", nightEnd = "06:00")
        assertTrue(policy.isNight(LocalTime.of(23, 30)))
        assertTrue(policy.isNight(LocalTime.of(5, 59)))
        assertFalse(policy.isNight(LocalTime.of(6, 0)))
        assertFalse(policy.isNight(LocalTime.of(21, 59)))
    }

    @Test fun `same-day night range works`() {
        val policy = ScreenPolicy(nightEnabled = true, nightStart = "12:00", nightEnd = "14:00")
        assertTrue(policy.isNight(LocalTime.of(12, 0)))
        assertTrue(policy.isNight(LocalTime.of(13, 59)))
        assertFalse(policy.isNight(LocalTime.of(14, 0)))
    }

    @Test fun `day and night use separate idle waits`() {
        val policy = ScreenPolicy(
            dayIdleMinutes = 1, nightIdleMinutes = 5,
            nightEnabled = true, nightStart = "22:00", nightEnd = "06:00"
        )
        assertEquals(1, policy.idleMinutesAt(LocalTime.of(12, 0)))
        assertEquals(5, policy.idleMinutesAt(LocalTime.of(23, 0)))
    }

    @Test fun `zero idle minutes maps to never timeout`() {
        val policy = ScreenPolicy(
            dayIdleMinutes = 0, nightIdleMinutes = 1,
            nightEnabled = true, nightStart = "22:00", nightEnd = "06:00"
        )
        assertEquals(Int.MAX_VALUE, policy.timeoutMsAt(LocalTime.of(12, 0)))
        assertEquals(60_000, policy.timeoutMsAt(LocalTime.of(23, 0)))
    }

    @Test fun `timeout converts minutes to milliseconds`() {
        val policy = ScreenPolicy(
            dayIdleMinutes = 2, nightIdleMinutes = 3,
            nightEnabled = true, nightStart = "22:00", nightEnd = "06:00"
        )
        assertEquals(120_000, policy.timeoutMsAt(LocalTime.of(12, 0)))
        assertEquals(180_000, policy.timeoutMsAt(LocalTime.of(23, 0)))
    }

    @Test fun `person wake only triggers in daytime`() {
        val policy = ScreenPolicy(
            personWakeEnabled = true,
            nightEnabled = true,
            nightStart = "22:00",
            nightEnd = "06:00"
        )
        assertTrue(policy.personWakeActive(LocalTime.of(12, 0), personPresent = true))
        assertFalse(policy.personWakeActive(LocalTime.of(23, 0), personPresent = true))
        assertFalse(policy.personWakeActive(LocalTime.of(12, 0), personPresent = false))
    }

    @Test fun `person wake can be disabled`() {
        val policy = ScreenPolicy(personWakeEnabled = false)
        assertFalse(policy.personWakeActive(LocalTime.of(12, 0), personPresent = true))
    }

    @Test fun `invalid time is rejected`() {
        assertFalse(ScreenPolicy.isValidTime("25:00"))
        assertFalse(ScreenPolicy.isValidTime("6:00"))
        assertTrue(ScreenPolicy.isValidTime("06:00"))
    }
}
