package com.iceflow.data.model

import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
data class RoutingProfile(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val mode: RoutingMode = RoutingMode.RULE,
    val rules: List<RoutingRule> = emptyList(),
    val remoteRuleSets: List<RemoteRoutingRuleSet> = emptyList(),
) {
    fun validate() {
        require(id.isNotBlank() && name.isNotBlank())
        RoutingRules.encode(rules)
        require(remoteRuleSets.size <= 100 && remoteRuleSets.distinctBy { it.id }.size == remoteRuleSets.size)
        remoteRuleSets.forEach(RemoteRoutingRuleSet::validate)
    }
}
