package com.iceflow.core

import android.net.VpnService
import android.util.Log
import com.iceflow.service.AndroidUidResolver

/**
 * Pure-Rust IceCore JNI bridge backed by libiceflow_core.so.
 */
internal object IceCoreBridge {
    private const val TAG = "IceCoreBridge"

    val isAvailable: Boolean = try {
        System.loadLibrary("iceflow_core")
        true
    } catch (e: Throwable) {
        runCatching { Log.w(TAG, "libiceflow_core.so not available: ${e.message}") }
        false
    }

    private external fun nativeSetVpnService(service: Any?): Boolean
    private external fun nativeSetUidResolver(resolver: Any?): Boolean
    private external fun nativePrepareAssets(dir: String)
    private external fun nativeValidateAsset(path: String, kind: String): String?
    private external fun nativeValidateConfig(configJson: String): String?
    private external fun nativeStart(configJson: String): String?
    private external fun nativeReload(configJson: String, closeExisting: Boolean): String?
    private external fun nativeAttachTun(
        fd: Int,
        mtu: Int,
        ipv4: String,
        ipv6: String,
        dnsHijack: Boolean,
        overrideDestination: Boolean,
    ): String?
    private external fun nativeStopTun()
    private external fun nativeStop()
    private external fun nativeOnNetworkChange(): String?
    private external fun nativeIsCoreRunning(): Boolean
    private external fun nativeIsHealthy(): Boolean
    private external fun nativeStats(): LongArray
    private external fun nativeQueryStats(): String
    private external fun nativeUpdateAppLocks(configJson: String): String
    private external fun nativeAppLockDiagnostics(): String
    private external fun nativeConnectionsSnapshot(): String
    private external fun nativeCloseConnection(id: String): Boolean
    private external fun nativeCloseConnections(filterKind: String, filterValue: String): String
    private external fun nativeMeasureDelay(
        configJson: String,
        targetTag: String,
        url: String,
        timeoutMs: Long,
    ): String
    private external fun nativeProbeUdp(
        configJson: String,
        targetTag: String,
        dnsHost: String,
        dnsPort: Int,
        timeoutMs: Long,
    ): String
    private external fun nativeNormalizeMieruLink(link: String): String
    private external fun nativeVersion(): String

    fun setVpnService(service: VpnService?): Boolean {
        if (!isAvailable) return false
        return runCatching { nativeSetVpnService(service) }.getOrDefault(false)
    }

    fun setUidResolver(resolver: AndroidUidResolver?): Boolean {
        if (!isAvailable) return false
        return runCatching { nativeSetUidResolver(resolver) }.getOrDefault(false)
    }

    fun prepareAssets(dir: String) {
        if (!isAvailable) return
        nativePrepareAssets(dir)
    }

    fun validateAsset(path: String, kind: String) {
        check(isAvailable) { "IceCore 原生库未就绪" }
        val error = nativeValidateAsset(path, kind)
        require(error.isNullOrBlank()) { error ?: "路由资源校验失败" }
    }

    fun validateConfig(configJson: String) {
        if (!isAvailable) return
        val error = nativeValidateConfig(configJson)
        require(error.isNullOrBlank()) { error ?: "IceCore 配置校验失败" }
    }

    fun start(configJson: String) {
        check(isAvailable) { "IceCore 原生库未就绪" }
        val error = nativeStart(configJson)
        check(error.isNullOrBlank()) { error ?: "IceCore 启动失败" }
    }

    fun reload(configJson: String, closeExisting: Boolean) {
        check(isAvailable) { "IceCore 原生库未就绪" }
        val error = nativeReload(configJson, closeExisting)
        check(error.isNullOrBlank()) { error ?: "IceCore 热重载失败" }
    }

    fun attachTun(
        fd: Int,
        mtu: Int,
        ipv4: String,
        ipv6: String,
        dnsHijack: Boolean,
        overrideDestination: Boolean,
    ) {
        check(isAvailable) { "IceCore 原生库未就绪" }
        val error = nativeAttachTun(fd, mtu, ipv4, ipv6, dnsHijack, overrideDestination)
        check(error.isNullOrBlank()) { error ?: "IceCore TUN 挂载失败" }
    }

    fun stopTun() {
        if (!isAvailable) return
        nativeStopTun()
    }

    fun stop() {
        if (!isAvailable) return
        nativeStop()
    }

    fun onNetworkChange() {
        if (!isAvailable || !isCoreRunning()) return
        val error = nativeOnNetworkChange()
        if (!error.isNullOrBlank()) {
            Log.w(TAG, "onNetworkChange: $error")
        }
    }

    fun isCoreRunning(): Boolean = isAvailable && nativeIsCoreRunning()

    fun isHealthy(): Boolean = isAvailable && nativeIsHealthy()

    fun stats(): LongArray = if (isAvailable) nativeStats() else longArrayOf(0L, 0L)

    fun queryStats(): String = if (isAvailable) nativeQueryStats() else ""

    fun updateAppLocks(configJson: String): String {
        check(isAvailable) { "IceCore 原生库未就绪" }
        val raw = nativeUpdateAppLocks(configJson)
        if (raw.startsWith("OK:")) return raw.removePrefix("OK:")
        error(raw.removePrefix("ERR:").ifBlank { "更新应用锁定失败" })
    }

    fun appLockDiagnostics(): String = if (isAvailable) nativeAppLockDiagnostics() else "{}"

    fun connectionsSnapshot(): String = if (isAvailable) nativeConnectionsSnapshot() else "[]"

    fun closeConnection(id: String): Boolean = isAvailable && nativeCloseConnection(id)

    fun closeConnections(filterKind: String, filterValue: String = ""): String {
        if (!isAvailable) return """{"matched":0,"cancelled":0,"remaining":0}"""
        val raw = nativeCloseConnections(filterKind, filterValue)
        if (raw.startsWith("OK:")) return raw.removePrefix("OK:")
        error(raw.removePrefix("ERR:").ifBlank { "关闭连接失败" })
    }

    fun measureDelay(configJson: String, targetTag: String, url: String, timeoutMs: Long): Int {
        check(isAvailable) { "IceCore 原生库未就绪" }
        val raw = nativeMeasureDelay(configJson, targetTag, url, timeoutMs)
        if (raw.startsWith("OK:")) {
            val ms = raw.removePrefix("OK:").trim().toIntOrNull()
                ?: error("IceCore 测速返回值无效：$raw")
            return ms.coerceAtLeast(1)
        }
        error(raw.removePrefix("ERR:").ifBlank { "节点测速失败" })
    }

    fun probeUdp(configJson: String, targetTag: String, dnsHost: String, dnsPort: Int, timeoutMs: Long): Int {
        check(isAvailable) { "IceCore 原生库未就绪" }
        val raw = nativeProbeUdp(configJson, targetTag, dnsHost, dnsPort, timeoutMs)
        if (raw.startsWith("OK:")) {
            val ms = raw.removePrefix("OK:").trim().toIntOrNull()
                ?: error("IceCore UDP 探测返回值无效：$raw")
            return ms.coerceAtLeast(1)
        }
        error(raw.removePrefix("ERR:").ifBlank { "UDP 探测失败" })
    }

    fun normalizeMieruLink(link: String): String {
        check(isAvailable) { "IceCore 原生库未就绪" }
        val raw = nativeNormalizeMieruLink(link)
        if (raw.startsWith("OK:")) return raw.removePrefix("OK:")
        error(raw.removePrefix("ERR:").ifBlank { "mieru 链接解析失败" })
    }

    fun version(): String? = if (isAvailable) runCatching { nativeVersion() }.getOrNull() else null
}
