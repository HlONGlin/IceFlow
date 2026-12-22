package com.iceflow.data.storage

import java.time.LocalDate

data class TrafficDelta(val nodeId: String, val date: LocalDate, val upload: Long, val download: Long)

class TrafficDeltaBuffer(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val persist: (List<TrafficDelta>) -> Unit,
) {
    private val entries = linkedMapOf<Pair<String, LocalDate>, TrafficDelta>()
    private var count = 0
    private var started = clockMs()

    @Synchronized fun add(nodeId: String, date: LocalDate, upload: Long, download: Long) {
        require(upload >= 0 && download >= 0)
        val key = nodeId to date
        val prev = entries[key]
        entries[key] = TrafficDelta(nodeId, date,
            Math.addExact(prev?.upload ?: 0L, upload), Math.addExact(prev?.download ?: 0L, download))
        count++
        flushIfDue()
    }

    @Synchronized fun flushIfDue() {
        if (count >= 64 || clockMs() - started >= 30_000) forceFlush()
    }

    @Synchronized fun forceFlush() {
        if (count == 0) return
        persist(entries.values.toList())
        entries.clear()
        count = 0
        started = clockMs()
    }
}
