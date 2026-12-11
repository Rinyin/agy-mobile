package com.agymobile

import com.agymobile.data.remote.ExponentialBackoffPolicy
import com.agymobile.service.IdleGraceStopController
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class BackoffAndGraceTimerTest {

    @Test
    fun `exponential backoff follows exact 1s, 2s, 4s, 8s, 30s progression and resets cleanly`() {
        val backoff = ExponentialBackoffPolicy(jitterFraction = 0.0)

        assertEquals(1_000L, backoff.nextDelayMs())
        assertEquals(2_000L, backoff.nextDelayMs())
        assertEquals(4_000L, backoff.nextDelayMs())
        assertEquals(8_000L, backoff.nextDelayMs())
        assertEquals(30_000L, backoff.nextDelayMs())
        assertEquals(30_000L, backoff.nextDelayMs())
        assertEquals(30_000L, backoff.nextDelayMs())

        backoff.reset()
        assertEquals(0, backoff.currentAttempt())
        assertEquals(1_000L, backoff.nextDelayMs())
    }

    @Test
    fun `foreground service stops only after 60s continuous idle grace period`() = runTest {
        var stoppedCount = 0
        val controller = IdleGraceStopController(
            scope = this,
            gracePeriodMs = 60_000L,
            onGraceElapsed = { stoppedCount++ }
        )

        // Active running task -> no timer
        controller.onActiveTaskCountsChanged(runningCount = 1, pendingPermissionCount = 0)
        assertFalse(controller.isGraceCountdownActive())
        advanceTimeBy(120_000L)
        runCurrent()
        assertEquals(0, stoppedCount)

        // Transitions to idle -> starts 60s countdown
        controller.onActiveTaskCountsChanged(runningCount = 0, pendingPermissionCount = 0)
        assertTrue(controller.isGraceCountdownActive())
        advanceTimeBy(30_000L)
        runCurrent()
        assertEquals(0, stoppedCount)

        // New pending permission arrives at 30s -> cancels grace timer!
        controller.onActiveTaskCountsChanged(runningCount = 0, pendingPermissionCount = 1)
        assertFalse(controller.isGraceCountdownActive())
        advanceTimeBy(60_000L)
        runCurrent()
        assertEquals(0, stoppedCount)

        // Returns to idle -> fresh 60s countdown
        controller.onActiveTaskCountsChanged(runningCount = 0, pendingPermissionCount = 0)
        advanceTimeBy(59_999L)
        runCurrent()
        assertEquals(0, stoppedCount)

        advanceTimeBy(1L)
        runCurrent()
        assertEquals(1, stoppedCount)
    }
}
