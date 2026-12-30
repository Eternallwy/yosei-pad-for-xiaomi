package app.yosei.pad

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionRetentionTest {
    private class Fixture(scope: CoroutineScope) {
        var active = false
        var starts = 0
        var stops = 0
        var disconnects = 0
        val deadlines = mutableListOf<CompletableDeferred<Unit>>()
        val agentBusy = MutableStateFlow(false)
        val retention = SessionRetention(
            scope = scope,
            startService = {
                starts++
                active = true
            },
            stopService = {
                stops++
                active = false
            },
            awaitGrace = {
                val deadline = CompletableDeferred<Unit>()
                deadlines += deadline
                deadline.await()
                agentBusy.first { !it }
            },
            disconnect = { disconnects++ }
        )

        suspend fun connectThenHide() {
            retention.update(isVisible = true, isConnected = true)
            retention.update(isVisible = false)
            yield() // Let the timer reach its suspension point without sleeping.
        }
    }

    private fun session(block: suspend Fixture.() -> Unit) = runBlocking {
        try {
            Fixture(this).block()
        } finally {
            coroutineContext.cancelChildren()
        }
    }

    @Test
    fun startsOnlyOnceWhenVisibleSessionConnects() = session {
        retention.update(isVisible = true)
        assertEquals(0, starts)
        retention.update(isConnected = true)
        retention.update(isConnected = true)
        assertTrue(active)
        assertEquals(1, starts)
        retention.update(isConnected = false)
        assertFalse(active)
    }

    @Test
    fun hiddenUpdatesKeepTheExistingServiceWithoutExtendingGrace() = session {
        connectThenHide()
        retention.update(isVisible = false, isConnected = true)
        yield()
        assertTrue(active)
        assertEquals(1, starts)
        assertEquals(0, disconnects)
        deadlines.single().complete(Unit)
        yield()
        assertEquals(1, disconnects)
    }

    @Test
    fun returningCancelsOldTimerEvenIfHiddenAgain() = session {
        connectThenHide()
        retention.update(isVisible = true)
        retention.update(isVisible = false)
        yield()
        deadlines.first().complete(Unit)
        yield()
        assertEquals(0, disconnects)
        assertTrue(active)
        deadlines[1].complete(Unit)
        yield()
        assertEquals(1, disconnects)
    }

    @Test
    fun queuedTimeoutCannotDisconnectReplacementSession() = session {
        connectThenHide()
        deadlines.single().complete(Unit)
        // The old continuation is queued but has not resumed on this thread.
        retention.update(isConnected = false)
        retention.update(isConnected = true)
        yield()
        assertEquals(0, disconnects)
        assertEquals(1, starts)
        assertFalse(active)
        deadlines[1].complete(Unit)
        yield()
        assertEquals(1, disconnects)
    }

    @Test
    fun oldGraceReturningAfterCancellationCannotAffectNewConnection() = runBlocking {
        val expired = CompletableDeferred<Unit>()
        var disconnects = 0
        val retention = SessionRetention(
            scope = this,
            startService = {},
            stopService = {},
            awaitGrace = {
                try {
                    expired.await()
                } catch (_: CancellationException) {
                    // Simulate an external callback that finishes normally despite cancellation.
                }
            },
            disconnect = { disconnects++ }
        )
        retention.update(isConnected = true)
        yield()
        retention.update(isConnected = false)
        retention.update(isConnected = true)
        yield()
        assertEquals(0, disconnects)
        expired.complete(Unit)
        yield()
        assertEquals(1, disconnects)
    }

    @Test
    fun remoteDisconnectWhileHiddenStopsServiceImmediately() = session {
        connectThenHide()
        retention.update(isConnected = false)
        assertFalse(active)
        deadlines.single().complete(Unit)
        yield()
        assertEquals(0, disconnects)
    }

    @Test
    fun connectionCompletedWhileHiddenGetsGraceButCannotStartServiceUntilVisible() = session {
        retention.update(isVisible = true)
        retention.update(isVisible = false)
        retention.update(isConnected = true)
        yield()
        assertEquals(0, starts)
        assertEquals(1, deadlines.size)
        retention.update(isVisible = true)
        assertEquals(1, starts)
        deadlines.single().complete(Unit)
        yield()
        assertEquals(0, disconnects)
    }

    @Test
    fun backgroundTimeoutWaitsForBusyAgentToFinish() = session {
        agentBusy.value = true
        connectThenHide()
        deadlines.single().complete(Unit)
        yield()
        assertEquals(0, disconnects)
        assertTrue(active)
        agentBusy.value = false
        yield()
        assertEquals(1, disconnects)
    }

    @Test
    fun returningWhileAgentIsBusyCancelsDeferredDisconnect() = session {
        agentBusy.value = true
        connectThenHide()
        deadlines.single().complete(Unit)
        yield()
        retention.update(isVisible = true)
        agentBusy.value = false
        yield()
        assertEquals(0, disconnects)
        assertTrue(active)
    }

    @Test
    fun closeCancelsDeadlineAndIgnoresLateCallbacks() = session {
        connectThenHide()
        retention.close()
        retention.close()
        assertEquals(1, stops)
        retention.update(isVisible = true, isConnected = true)
        assertEquals(1, starts)
        assertFalse(active)
        deadlines.single().complete(Unit)
        yield()
        assertEquals(0, disconnects)
    }
}
