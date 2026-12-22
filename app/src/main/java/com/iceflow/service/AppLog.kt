package com.iceflow.service

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class LogEntry(
    val id: Long,
    val timestamp: String,
    val level: String,
    val message: String,
) {
    val formattedLine: String get() = "$timestamp [$level] $message"
}

/**
 * 异步环缓日志器：
 * - 内存保留最近 500 条供实时日志面板零 I/O 读取；
 * - 磁盘写入按 4 KiB 或 5 秒周期在专用后台线程批量刷盘，绝不阻塞主线程。
 */
object AppLog {
    private const val FILE_NAME = "iceflow.log"
    private const val PREVIOUS = "iceflow.previous.log"
    private const val MAX_BYTES = 256 * 1024
    private const val RING_CAPACITY = 500
    private const val FLUSH_THRESHOLD_BYTES = 4 * 1024
    private const val FLUSH_INTERVAL_SECONDS = 5L

    private val lock = Any()
    private val ring = ArrayDeque<LogEntry>(RING_CAPACITY)
    private val pendingLines = StringBuilder()
    private var nextId = 1L
    @Volatile private var appFilesDir: File? = null
    private var flushScheduled = false

    private val _entries = MutableStateFlow<List<LogEntry>>(emptyList())
    val entries: StateFlow<List<LogEntry>> = _entries.asStateFlow()

    private val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "IceFlow-AppLog").apply { isDaemon = true }
    }

    fun write(context: Context, level: String, message: String) {
        val dir = runCatching { context.applicationContext.filesDir }.getOrNull() ?: return
        val timestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        var flushNow = false
        var scheduleDelayed = false
        synchronized(lock) {
            appFilesDir = dir
            val entry = LogEntry(nextId++, timestamp, level, message)
            if (ring.size >= RING_CAPACITY) ring.removeFirst()
            ring.addLast(entry)
            _entries.value = ring.toList()
            pendingLines.append(entry.formattedLine).append('\n')
            if (pendingLines.length >= FLUSH_THRESHOLD_BYTES) {
                flushNow = true
            } else if (!flushScheduled) {
                flushScheduled = true
                scheduleDelayed = true
            }
        }
        if (flushNow) {
            executor.execute { flushInternal() }
        } else if (scheduleDelayed) {
            executor.schedule({ flushInternal() }, FLUSH_INTERVAL_SECONDS, TimeUnit.SECONDS)
        }
    }

    fun flushSync() {
        flushInternal()
    }

    fun clear(context: Context) {
        val dir = runCatching { context.applicationContext.filesDir }.getOrNull()
        synchronized(lock) {
            ring.clear()
            pendingLines.setLength(0)
            _entries.value = emptyList()
        }
        if (dir != null) {
            executor.execute {
                runCatching {
                    File(dir, FILE_NAME).delete()
                    File(dir, PREVIOUS).delete()
                }
            }
        }
    }

    private fun flushInternal() {
        val dir: File
        val payload: String
        synchronized(lock) {
            flushScheduled = false
            dir = appFilesDir ?: return
            if (pendingLines.isEmpty()) return
            payload = pendingLines.toString()
            pendingLines.setLength(0)
        }
        runCatching {
            val file = File(dir, FILE_NAME)
            if (file.length() + payload.length >= MAX_BYTES) {
                val previous = File(dir, PREVIOUS)
                previous.delete()
                file.renameTo(previous)
            }
            file.appendText(payload)
        }
    }

    fun read(context: Context): String {
        flushInternal()
        return runCatching {
            listOf(PREVIOUS, FILE_NAME)
                .map { File(context.filesDir, it) }
                .filter { it.exists() }
                .joinToString("") { file ->
                    RandomAccessFile(file, "r").use { reader ->
                        val start = (reader.length() - MAX_BYTES).coerceAtLeast(0)
                        reader.seek(start)
                        val bytes = ByteArray((reader.length() - start).toInt())
                        reader.readFully(bytes)
                        val text = bytes.toString(Charsets.UTF_8)
                        if (start > 0) text.substringAfter('\n', "") else text
                    }
                }
                .ifBlank { "暂无日志" }
        }.getOrDefault("无法读取日志")
    }

    fun cleanOldLogs(context: Context, retentionDays: Int) {
        if (retentionDays <= 0) return
        flushInternal()
        runCatching {
            val cutoffTime = System.currentTimeMillis() - (retentionDays * 24 * 60 * 60 * 1000L)
            val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

            listOf(FILE_NAME, PREVIOUS).forEach { fileName ->
                val file = File(context.filesDir, fileName)
                if (!file.exists()) return@forEach

                val lines = file.readLines()
                val filteredLines = lines.filter { line ->
                    val timestamp = line.substringBefore(" [").trim()
                    val logTime = runCatching { dateFormat.parse(timestamp)?.time }.getOrNull()
                    logTime == null || logTime >= cutoffTime
                }

                if (filteredLines.size < lines.size) {
                    val rewritten = filteredLines.joinToString("\n")
                    file.writeText(if (rewritten.isEmpty()) "" else "$rewritten\n")
                }
            }
        }
    }
}
