package com.iceflow.core

import android.net.VpnService
import android.util.Log

/**
 * Pure-Rust IceCore JNI bridge backed by libiceflow_core.so.
 *
 * Replaces the legacy dual-core Xray (Go) + tun2proxy (Rust) stack inside the
 * `dual` upgrade channel while preserving seamless in-place updates for existing
 * dual-variant installations.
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
    private external fun nativePrepareAssets(dir: String)
    private external fun nativeValidateAsset(path: String, kind: String): String?
    private external fun nativeValidateConfig(configJson: String): String?
    private external fun nativeStart(configJson: String): String?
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
    private external fun nativeMeasureDelay(
        configJson: String,
        targetTag: String,
        url: String,
        timeoutMs: Long,
    ): String
    private external fun nativeNormalizeMieruLink(link: String): String
    private external fun nativeVersion(): String

    fun setVpnService(service: VpnService?): Boolean {
        if (!isAvailable) return false
        return runCatching { nativeSetVpnService(service) }.getOrDefault(false)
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

    fun normalizeMieruLink(link: String): String {
        check(isAvailable) { "IceCore 原生库未就绪" }
        val raw = nativeNormalizeMieruLink(link)
        if (raw.startsWith("OK:")) return raw.removePrefix("OK:")
        error(raw.removePrefix("ERR:").ifBlank { "mieru 链接解析失败" })
    }

    fun version(): String? = if (isAvailable) runCatching { nativeVersion() }.getOrNull() else null
}
