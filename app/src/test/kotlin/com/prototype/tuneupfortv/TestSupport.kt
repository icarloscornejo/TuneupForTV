package com.prototype.tuneupfortv

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.rules.TestWatcher
import org.junit.runner.Description

/** Puts an unconfined test dispatcher where Dispatchers.Main is, for every test of a class that declares it as a `@get:Rule`. */
@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule : TestWatcher() {
    override fun starting(description: Description) = Dispatchers.setMain(UnconfinedTestDispatcher())

    override fun finished(description: Description) = Dispatchers.resetMain()
}

/** The pauses a fake server uses to pace its answers: a timed wait that [stop] cuts short, so closing the server never waits on them. */
class Pacer {
    private val stopped = CountDownLatch(1)

    fun pause(millis: Long) {
        if (millis > 0) stopped.await(millis, TimeUnit.MILLISECONDS)
    }

    fun stop() = stopped.countDown()
}

/**
 * Waits for the flow to reach a state, woken by the state itself and not by polling; the limit only keeps a broken test from hanging.
 * Work that runs on a real background thread (a device read, a parse) is awaited through this.
 */
fun <T> StateFlow<T>.await(description: String, timeoutMillis: Long = 10_000, condition: (T) -> Boolean): T =
    try {
        runBlocking { withTimeout(timeoutMillis) { first(condition) } }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        throw AssertionError("Timed out waiting for: $description", e)
    }
