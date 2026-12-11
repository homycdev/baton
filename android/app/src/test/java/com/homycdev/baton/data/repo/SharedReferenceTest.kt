package com.homycdev.baton.data.repo

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * A transcript's subscription is reference counted ([BatonRepositoryImpl.transcript]); every collection that acquired
 * a reference must release it, also one cancelled between acquire() and its own resumption (a Compare-answers page
 * disposed while the main thread is busy composing the next one), or the subscription is never torn down.
 */
class SharedReferenceTest {

    private class Holder {
        var refs = 0
        val state = MutableStateFlow(0)
    }

    private val serial = Dispatchers.Default.limitedParallelism(1)

    private fun flowOf(holder: Holder, inAcquire: () -> Unit) = sharedReference(
        context = serial,
        acquire = {
            holder.refs++
            inAcquire()
            holder
        },
        release = { it.refs = (it.refs - 1).coerceAtLeast(0) },
        content = { it.state },
    )

    @Test
    fun aCollectorCancelledWhileCollectingReleases() {
        val main = Executors.newSingleThreadExecutor()
        try {
            val holder = Holder()
            val collecting = CountDownLatch(1)
            val job = CoroutineScope(SupervisorJob() + main.asCoroutineDispatcher()).launch {
                flowOf(holder) {}.collect { collecting.countDown() }
            }
            check(collecting.await(5, TimeUnit.SECONDS))
            job.cancel()
            runBlocking { job.join() }
            assertEquals(0, runBlocking { withContext(serial) { holder.refs } })
        } finally {
            main.shutdown()
        }
    }

    @Test
    fun aCollectorCancelledRightAfterAcquireReleases() {
        val main = Executors.newSingleThreadExecutor()
        try {
            val holder = Holder()
            val acquiring = CountDownLatch(1)
            val mayReturn = CountDownLatch(1)
            val mainBusy = CountDownLatch(1)
            val frameDone = CountDownLatch(1)
            val job = CoroutineScope(SupervisorJob() + main.asCoroutineDispatcher()).launch {
                flowOf(holder) {
                    acquiring.countDown()
                    mayReturn.await(5, TimeUnit.SECONDS) // acquire() is still running on the serial thread
                }.collect { }
            }
            check(acquiring.await(5, TimeUnit.SECONDS))
            // The main thread starts a long frame; acquire() returns and the collector's resumption queues behind it.
            main.execute {
                mainBusy.countDown()
                frameDone.await(5, TimeUnit.SECONDS)
            }
            check(mainBusy.await(5, TimeUnit.SECONDS))
            mayReturn.countDown()
            Thread.sleep(200)
            job.cancel() // the frame disposes the collector before it resumed
            frameDone.countDown()
            runBlocking { job.join() }
            assertEquals("the reference acquired before the cancellation is released", 0, runBlocking { withContext(serial) { holder.refs } })
        } finally {
            main.shutdown()
        }
    }
}
