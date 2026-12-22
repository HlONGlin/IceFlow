package com.iceflow.service

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.Process
import android.system.OsConstants
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap

/**
 * Android API 29+ 连接归属 UID/包名解析器。
 *
 * 通过 `ConnectivityManager.getConnectionOwnerUid` 将进入 TUN 的五元组映射到应用 UID，
 * 再结合内存缓存解析包名（支持共享 UID 时以逗号返回全部共享包名，供 IceCore App Lock
 * 与实时连接面板精确归属）。
 */
class AndroidUidResolver(context: Context) {

    private val appContext = context.applicationContext
    private val connectivity: ConnectivityManager? =
        appContext.getSystemService(ConnectivityManager::class.java)
    private val packageManager = appContext.packageManager
    private val uidCache = ConcurrentHashMap<Int, String>()

    fun clearCache() {
        uidCache.clear()
    }

    /** 检查给定包名是否与其他已安装应用共享同一 UID（用于 UI 提示共享 UID 风险）。 */
    fun sharedPackagesFor(packageName: String): List<String> = runCatching {
        val uid = packageManager.getApplicationInfo(packageName, 0).uid
        packageManager.getPackagesForUid(uid)?.toList().orEmpty()
    }.getOrDefault(emptyList())

    /**
     * JNI 回调入口（签名：`(ZLjava/lang/String;ILjava/lang/String;I)Ljava/lang/String;`）。
     * 返回格式：`"FOUND:<uid>|<pkg1,pkg2>"` / `"DENIED"` / `"AMBIGUOUS"` / `""`。
     */
    @Suppress("unused")
    fun resolveOwner(
        isUdp: Boolean,
        srcIp: String,
        srcPort: Int,
        dstIp: String,
        dstPort: Int,
    ): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return ""
        val cm = connectivity ?: return ""
        if (srcIp.isBlank() || srcPort !in 1..65535 || dstIp.isBlank() || dstPort !in 1..65535) return ""
        return try {
            val localAddr = InetAddress.getByName(srcIp)
            val remoteAddr = InetAddress.getByName(dstIp)
            val proto = if (isUdp) OsConstants.IPPROTO_UDP else OsConstants.IPPROTO_TCP
            val local = InetSocketAddress(localAddr, srcPort)
            val remote = InetSocketAddress(remoteAddr, dstPort)
            val uid = cm.getConnectionOwnerUid(proto, local, remote)
            if (uid == Process.INVALID_UID || uid < 0) {
                // Android 的 getConnectionOwnerUid 不支持 127.0.0.1/::1 回环连接，
                // 本应用内置探针（ConnectionProbe）经本地 SOCKS5 测速时归属到自身包名，避免被严格模式误杀。
                return if (localAddr.isLoopbackAddress && remoteAddr.isLoopbackAddress) {
                    "FOUND:${Process.myUid()}|${appContext.packageName.lowercase()}"
                } else {
                    ""
                }
            }
            val pkgs = resolvePackages(uid)
            if (pkgs.isEmpty()) "" else "FOUND:$uid|$pkgs"
        } catch (_: SecurityException) {
            "DENIED"
        } catch (_: Throwable) {
            ""
        }
    }

    private fun resolvePackages(uid: Int): String {
        uidCache[uid]?.let { return it }
        val resolved = runCatching {
            packageManager.getPackagesForUid(uid)
                ?.map { it.trim().lowercase() }
                ?.filter { it.isNotEmpty() }
                ?.distinct()
                ?.joinToString(",")
                .orEmpty()
        }.getOrDefault("")
        if (resolved.isNotEmpty()) {
            if (uidCache.size > 512) uidCache.clear()
            uidCache[uid] = resolved
        }
        return resolved
    }
}
