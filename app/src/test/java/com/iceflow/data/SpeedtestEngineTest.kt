package com.iceflow.data

import com.iceflow.data.model.*
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.*
import org.junit.Test

class SpeedtestEngineTest {
    private val nodes = List(18) { ServerProfile(name = "n$it", protocol = Protocol.SOCKS, address = "localhost", port = 1080) }

    @Test fun concurrencyAndFinalBatch() = runBlocking {
        val engine = SpeedtestEngine()
        val count = AtomicInteger()
        val peak = AtomicInteger()
        var writes = 0
        var reports = 0
        engine.run(nodes, SpeedtestEngine.Kind.RealDelay, 4, realDelay = {
            val n = count.incrementAndGet()
            peak.updateAndGet { old -> maxOf(old, n) }
            delay(10)
            count.decrementAndGet()
            2
        }, onProgress = { reports++ }) {
            writes++
            assertEquals(nodes.size, it.size)
        }
        assertEquals(1, writes)
        assertTrue(reports in 1 until nodes.size)
        assertTrue(peak.get() in 2..4)
        assertFalse(engine.running)
    }

    @Test fun newGenerationCancelsOldAndSerialDownload() = runBlocking {
        val engine = SpeedtestEngine()
        val started = CompletableDeferred<Unit>()
        val old = launch {
            engine.run(nodes, SpeedtestEngine.Kind.UdpProbe, udpProbe = {
                started.complete(Unit)
                awaitCancellation()
            }) { fail("obsolete callback") }
        }
        started.await()
        val count = AtomicInteger()
        engine.run(nodes.take(3), SpeedtestEngine.Kind.DownloadSpeed, downloadSpeed = {
            assertEquals(1, count.incrementAndGet())
            delay(3)
            count.decrementAndGet()
            5.0
        }) { assertEquals(3, it.size) }
        old.join()
        assertTrue(old.isCancelled)
        assertFalse(engine.running)
    }

    @Test fun failureAndCancellationReleaseState() = runBlocking {
        val engine = SpeedtestEngine()
        engine.run(nodes.take(1), SpeedtestEngine.Kind.UdpProbe, udpProbe = { error("timeout") }) {
            assertEquals(-1, it.values.single().udpLatencyMs)
        }
        val task = launch {
            engine.run(nodes.take(1), SpeedtestEngine.Kind.RealDelay, realDelay = { throw CancellationException() }) {
                fail("cancelled")
            }
        }
        withTimeout(2000) { task.join() }
        assertFalse(engine.running)
    }
}

