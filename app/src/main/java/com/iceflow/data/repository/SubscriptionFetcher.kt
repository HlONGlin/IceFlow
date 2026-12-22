package com.iceflow.data.repository

import com.iceflow.BuildConfig
import com.iceflow.data.HttpsDownload
import com.iceflow.data.model.Subscription
import com.iceflow.data.model.SubscriptionUrl
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

internal fun trafficHeader(value: String?, key: String): Long = value.orEmpty().split(';')
    .firstOrNull { it.substringBefore('=').trim().equals(key, true) }
    ?.substringAfter('=')?.trim()?.toLongOrNull()?.coerceAtLeast(0) ?: 0

data class SubscriptionDownload(val body: String, val userInfo: String?, val downloadedBytes: Long) {
    val totalBytes get() = trafficHeader(userInfo, "total")
    val expireAt get() = trafficHeader(userInfo, "expire")
}

object SubscriptionFetcher {
    suspend fun fetch(subscription: Subscription, socksPort: Int? = null, socksUser: String = "", socksPass: String = "") =
        fetch(subscription.url, subscription.userAgent, subscription.customHeaders, socksPort, socksUser, socksPass)

    suspend fun fetch(url: String, userAgent: String = "", customHeaders: Map<String, String> = emptyMap(),
                      socksPort: Int? = null, socksUser: String = "", socksPass: String = "") = withContext(Dispatchers.IO) {
        val headers = customHeaders.toMutableMap()
        if (headers.keys.none { it.equals("User-Agent", true) })
            headers["User-Agent"] = userAgent.ifBlank { "IceFlow/${BuildConfig.VERSION_NAME}" }
        val body = ByteArrayOutputStream()
        val response = HttpsDownload(socksPort, socksUser, socksPass).get(url.trim(), headers,
            4L * 1024 * 1024, body, rejectCrossOrigin = customHeaders.isNotEmpty() || userAgent.isNotBlank())
        check(response.status in 200..299) { "HTTP ${response.status}" }
        SubscriptionDownload(body.toString("UTF-8"), response.headers["subscription-userinfo"], response.bytes)
    }

    internal fun requireHttpsUri(value: String) = SubscriptionUrl.requireHttpsUri(value)
}
