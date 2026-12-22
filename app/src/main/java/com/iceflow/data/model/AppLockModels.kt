package com.iceflow.data.model

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
enum class AppLockAction { PROXY_ONLY, DIRECT_ONLY, BLOCK }

@Serializable
data class AppLockRule(
    val id: String = UUID.randomUUID().toString(),
    val enabled: Boolean = true,
    val packageName: String,
    val action: AppLockAction = AppLockAction.PROXY_ONLY,
    val targetOutboundId: String? = null,
)

@Serializable
data class AppLockConfig(
    val enabled: Boolean = false,
    val rules: List<AppLockRule> = emptyList(),
    val closeConnections: Boolean = true,
    val strictUnknown: Boolean = false,
) {
    // A null binding follows the current proxy. Never rewrite an unresolved explicit binding.
    fun invalidBindings(store: ServerStore) = rules.filter {
        it.action == AppLockAction.PROXY_ONLY && it.targetOutboundId != null &&
            runCatching { RoutingOutboundTargets.resolve(it.targetOutboundId, store) }.getOrNull() == null
    }

    fun validate() {
        require(rules.all { it.id.isNotBlank() && it.packageName.isNotBlank() })
        require(rules.distinctBy { it.id }.size == rules.size)
        val active = rules.filter { it.enabled }
        require(active.distinctBy { it.packageName }.size == active.size)
    }
}
