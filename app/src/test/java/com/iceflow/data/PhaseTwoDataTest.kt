package com.iceflow.data

import com.iceflow.data.model.*
import com.iceflow.data.repository.ServerRepository
import com.iceflow.data.storage.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate

class PhaseTwoDataTest {
    @get:Rule val temp = TemporaryFolder()
    private val node = ServerProfile(name = "A", protocol = Protocol.SOCKS, address = "localhost", port = 1080)
    private fun repo() = ServerRepository(temp.root.resolve("servers.json"))

    @Test fun legacyDefaultsAndValidation() {
        val before = ServerStore(servers = listOf(node))
        assertEquals(before, decodeLegacy(Json.encodeToString(before)))
        assertThrows(IllegalArgumentException::class.java) { decodeLegacy("{}") }
        assertThrows(IllegalArgumentException::class.java) {
            decodeLegacy(Json.encodeToString(before.copy(servers = listOf(node, node))))
        }
        assertEquals(6, Json.decodeFromString<AppSettings>("{}").speedTestConcurrency)
        assertEquals(node.copy(uploadBytes = 0), node.copy(uploadBytes = 9, udpLatencyMs = 1).cold())
    }

    @Test fun effectiveRouteAndLockAffectConnection() {
        val p = RoutingProfile(name = "p", mode = RoutingMode.DIRECT)
        val base = AppSettings()
        val withProfile = base.copy(routingProfiles = listOf(p))
        assertTrue(base.hasSameConnection(withProfile.copy(floatingBubbleEnabled = true, speedTestConcurrency = 8,
            checkUpdateViaProxy = false)))
        val active = withProfile.copy(activeRoutingProfileId = p.id)
        assertFalse(base.hasSameConnection(active))
        assertFalse(active.hasSameConnection(active.copy(routingProfiles = listOf(p.copy(mode = RoutingMode.GLOBAL)))))
        assertFalse(base.hasSameConnection(base.copy(appLock = AppLockConfig(enabled = true))))
        assertThrows(IllegalArgumentException::class.java) { base.copy(activeRoutingProfileId = "missing").validate() }
    }

    @Test fun switchingProfilesClearsExpandedCachesAndOrderingIsStable() {
        val a = RoutingProfile(name = "a")
        val b = RoutingProfile(name = "b")
        val settings = AppSettings(routingProfiles = listOf(a, b),
            expandedRemoteRules = listOf(RoutingRule(name = "cache", domains = listOf("example.org"))))
        val next = settings.reorderRoutingProfiles(listOf(b.id, b.id)).selectRoutingProfile(a.id)
        assertEquals(listOf(b, a), next.routingProfiles)
        assertEquals(a, next.activeRoutingProfile)
        assertTrue(next.expandedRemoteRules.isEmpty())
        assertEquals(next, BackupCodec.decode(BackupCodec.encode(ServerStore(), next)).settings)
    }

    @Test fun warningsPreserveExplicitBrokenBinding() {
        val lock = AppLockRule(packageName = "a.b", targetOutboundId = "node:${node.id}")
        val config = AppLockConfig(true, listOf(lock))
        assertTrue(config.invalidBindings(ServerStore(listOf(node))).isEmpty())
        val backup = BackupCodec.encode(ServerStore(), AppSettings(appLock = config))
        val result = BackupCodec.decodeWithWarnings(backup.replaceFirst("{", """{"future":1,"""))
        assertEquals(2, result.document.version)
        assertTrue(result.warnings.any { "future" in it })
        assertEquals(listOf(lock), result.document.settings.appLock.invalidBindings(ServerStore()))
        assertEquals(1, BackupCodec.decode(BackupCodec.encode(ServerStore(), AppSettings())).version)
    }

    @Test fun dedupeIgnoresHotFieldsAndRepairsSelection() {
        val repo = repo()
        val duplicate = node.copy(id = "x", latencyMs = 1, uploadBytes = 50, downloadBytes = 5,
            todayDownloadBytes = 1, todayUploadBytes = 2, speedMbps = 10.0,
            exitIpInfo = "ip", udpLatencyMs = 100, lastLatencyKind = "UDP")
        repo.replace(ServerStore(listOf(node, duplicate), selectedId = "x"))
        assertEquals(1, repo.dedupe())
        assertEquals(node.id, repo.selected?.id)
        assertEquals(node, repo().selected)
    }

    @Test fun refreshFiltersAndRetainsHistoryThenPauses() {
        val repo = repo()
        val sub = Subscription(name = "s", url = "https://example.org", includeRegex = "^A", excludeRegex = "bad")
        val old = node.copy(subscriptionId = sub.id, uploadBytes = 33, todayUploadBytes = 3, latencyMs = 50)
        repo.replace(ServerStore(listOf(old), old.id, listOf(sub)))
        repo.updateProbeMetricsBatch(mapOf(node.id to NodeProbeMetric(udpLatencyMs = 4, speedMbps = 7.5)))
        repo.upsertSubscription(sub.url, sub.name, listOf(node.copy(id = "new", name = "A2"),
            node.copy(id = "bad", name = "Abad"), node.copy(id = "B", name = "B")), userInfo = "total=20;expire=13")
        assertEquals(old.copy(name = "A2", udpLatencyMs = 4, speedMbps = 7.5), repo.store.value.servers.single())
        assertEquals(20L, repo.store.value.subscriptions.single().totalBytes)
        repo.pauseSubscriptionToLocalGroup(sub.id)
        val group = repo().store.value.localGroups.single()
        assertEquals(listOf(old.id), group.managedNodeIds)
        assertFalse(group.pausedSubscription!!.enabled)
        repo.delete(old.id)
        assertTrue(repo.store.value.localGroups.single().managedNodeIds.isEmpty())
    }

    @Test fun trafficAggregatesRetriesAndUsesSeparateDays() {
        var now = 0L
        var fail = true
        val recorded = mutableListOf<TrafficDelta>()
        val buf = TrafficDeltaBuffer({ now }) { check(!fail); recorded.addAll(it) }
        val day = LocalDate.of(2026, 1, 1)
        buf.add("a", day, 1, 2)
        buf.add("a", day, 3, 5)
        buf.add("a", day.plusDays(1), 1, 0)
        now = 30000
        assertThrows(IllegalStateException::class.java) { buf.flushIfDue() }
        fail = false
        buf.forceFlush()
        buf.forceFlush()
        assertEquals(2, recorded.size)
        assertEquals(TrafficDelta("a", day, 4, 7), recorded.first())
        repeat(64) { buf.add("b", day, 1, 0) }
        assertEquals(64L, recorded.last().upload)
    }
}
