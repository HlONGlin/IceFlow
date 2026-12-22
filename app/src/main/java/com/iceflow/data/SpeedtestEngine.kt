package com.iceflow.data

import com.iceflow.data.model.ServerProfile
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong

data class NodeProbeMetric(
    val latencyMs: Int? = null,
    val udpLatencyMs: Int? = null,
    val lastLatencyKind: String = "",
    val speedMbps: Double? = null,
    val exitIpInfo: String? = null,
) {
    fun applyTo(node: ServerProfile) = node.copy(
        latencyMs = latencyMs ?: node.latencyMs,
        udpLatencyMs = udpLatencyMs ?: node.udpLatencyMs,
        lastLatencyKind = lastLatencyKind.ifEmpty { node.lastLatencyKind },
        speedMbps = speedMbps ?: node.speedMbps,
        exitIpInfo = exitIpInfo ?: node.exitIpInfo,
    )
}

class SpeedtestEngine {
    enum class Kind { TCPing, RealDelay, UdpProbe, DownloadSpeed }

    private val generation = AtomicLong()
    private var active: Job? = null
    val running get() = synchronized(this) { active != null }

    @Synchronized fun cancel() {
        generation.incrementAndGet()
        active?.cancel()
        active = null
    }

    // Callbacks run on the calling dispatcher. Progress contains only the newly finished batch.
    suspend fun run(
        nodes: List<ServerProfile>,
        kind: Kind,
        concurrency: Int = 6,
        realDelay: (suspend (ServerProfile) -> Int)? = null,
        udpProbe: (suspend (ServerProfile) -> Int)? = null,
        downloadSpeed: (suspend (ServerProfile) -> Double)? = null,
        onProgress: (Map<String, NodeProbeMetric>) -> Unit = {},
        onResults: (Map<String, NodeProbeMetric>) -> Unit,
    ) = coroutineScope {
        require(when (kind) {
            Kind.RealDelay -> realDelay != null
            Kind.UdpProbe -> udpProbe != null
            Kind.DownloadSpeed -> downloadSpeed != null
            else -> true
        })
        val job = coroutineContext.job
        val id = synchronized(this@SpeedtestEngine) {
            active?.cancel()
            active = job
            generation.incrementAndGet()
        }
        val limit = if (kind == Kind.DownloadSpeed) 1 else concurrency.coerceIn(4, 8)
        val permits = Semaphore(limit)
        val results = linkedMapOf<String, NodeProbeMetric>()
        val pending = linkedMapOf<String, NodeProbeMetric>()
        fun publish(final: Boolean) = synchronized(this@SpeedtestEngine) {
            job.ensureActive()
            if (generation.get() != id) throw CancellationException()
            if (pending.isNotEmpty()) {
                onProgress(pending.toMap())
                pending.clear()
            }
            if (final && job.isActive && generation.get() == id) onResults(results.toMap())
        }
        try {
            val queue = kotlinx.coroutines.channels.Channel<Pair<String, NodeProbeMetric>?>(128)
            val iterator = nodes.iterator()
            repeat(minOf(nodes.size, limit)) {
                launch(Dispatchers.IO) {
                    while (true) {
                        ensureActive()
                        val node = synchronized(iterator) { if (iterator.hasNext()) iterator.next() else null } ?: break
                        val metric = permits.withPermit {
                            try {
                                when (kind) {
                                    Kind.TCPing -> NodeProbeMetric(tcp(node), lastLatencyKind = "TCP")
                                    Kind.RealDelay -> NodeProbeMetric(realDelay!!(node), lastLatencyKind = "REAL")
                                    Kind.UdpProbe -> NodeProbeMetric(udpLatencyMs = udpProbe!!(node), lastLatencyKind = "UDP")
                                    Kind.DownloadSpeed -> NodeProbeMetric(speedMbps = downloadSpeed!!(node).also { require(it.isFinite()) })
                                }
                            } catch (e: CancellationException) {
                                job.cancel(e)
                                throw e
                            } catch (_: Exception) {
                                when (kind) {
                                    Kind.DownloadSpeed -> NodeProbeMetric(speedMbps = -1.0)
                                    Kind.UdpProbe -> NodeProbeMetric(udpLatencyMs = -1, lastLatencyKind = "UDP")
                                    else -> NodeProbeMetric(-1, lastLatencyKind = if (kind == Kind.TCPing) "TCP" else "REAL")
                                }
                            }
                        }
                        queue.send(node.id to metric)
                    }
                }
            }
            // A marker on the same channel avoids losing a receive to a timeout race.
            var received = 0
            var timer: Job? = null
            try {
                while (received < nodes.size) {
                    val item = queue.receive()
                    if (item != null) {
                        pending[item.first] = item.second
                        received++
                        if (timer == null && received < nodes.size) {
                            timer = launch {
                                delay(75)
                                queue.send(null)
                            }
                        }
                    }
                    if (item == null || received == nodes.size) {
                        timer?.cancel()
                        timer = null
                        results.putAll(pending)
                        publish(received == nodes.size)
                    }
                }
            } finally {
                timer?.cancel()
            }
            if (nodes.isEmpty()) publish(true)
        } finally {
            synchronized(this@SpeedtestEngine) { if (generation.get() == id) active = null }
        }
    }

    private fun tcp(node: ServerProfile): Int {
        val start = System.nanoTime()
        Socket().use { it.connect(InetSocketAddress(node.address, node.port), 3000) }
        return ((System.nanoTime() - start) / 1_000_000).toInt()
    }
}
