package com.iceflow.service

import com.iceflow.data.model.AppLockAction
import com.iceflow.data.model.AppLockConfig
import com.iceflow.data.model.AppLockRule
import com.iceflow.data.model.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VpnConfigDiffTest {

    @Test
    fun extractTunDnsIpsFiltersOutUriEndpointsAndRespectsIpv6() {
        val mixed = listOf(
            "https://dns.google/dns-query",
            "tls://1.1.1.1",
            "quic://dns.adguard.com",
            "8.8.8.8",
            "2606:4700:4700::1111",
            "8.8.8.8",
        )
        assertEquals(listOf("8.8.8.8"), VpnConfigDiff.extractTunDnsIps(mixed, ipv6Enabled = false))
        assertEquals(listOf("8.8.8.8", "2606:4700:4700::1111"), VpnConfigDiff.extractTunDnsIps(mixed, ipv6Enabled = true))
        assertEquals(listOf("1.1.1.1"), VpnConfigDiff.extractTunDnsIps(listOf("https://1.1.1.1/dns-query"), ipv6Enabled = true))
    }

    @Test
    fun classifyPrefersHotReloadWhenTunSignatureUnchanged() {
        val settings = AppSettings(tunMtu = 1480, ipv6Enabled = true)
        val tunSig = VpnConfigDiff.tunSignature(settings)

        assertEquals(
            ReloadAction.NONE,
            VpnConfigDiff.classify(tunSig, tunSig, "{a}", "{a}", "n1", "n1", "rk1", "rk1", supportsHotReload = true),
        )
        assertEquals(
            ReloadAction.HOT_RELOAD_CLOSE_CONNECTIONS,
            VpnConfigDiff.classify(tunSig, tunSig, "{a}", "{b}", "n1", "n2", "rk1", "rk2", supportsHotReload = true),
        )
        assertEquals(
            ReloadAction.HOT_RELOAD_KEEP_CONNECTIONS,
            VpnConfigDiff.classify(tunSig, tunSig, "{a}", "{b}", "n1", "n1", "rk1", "rk1", supportsHotReload = true),
        )
        assertEquals(
            ReloadAction.REBUILD_TUN_AND_CORE,
            VpnConfigDiff.classify(tunSig, tunSig, "{a}", "{b}", "n1", "n2", "rk1", "rk2", supportsHotReload = false),
        )

        val lockedSettings = settings.copy(
            appLock = AppLockConfig(
                enabled = true,
                rules = listOf(AppLockRule(id = "1", packageName = "com.example.app", action = AppLockAction.PROXY_ONLY)),
            ),
        )
        val lockedSig = VpnConfigDiff.tunSignature(lockedSettings)
        assertEquals(
            ReloadAction.REBUILD_TUN_AND_CORE,
            VpnConfigDiff.classify(tunSig, lockedSig, "{a}", "{b}", "n1", "n1", "rk1", "rk2", supportsHotReload = true),
        )
        assertTrue("com.example.app" in lockedSig.lockedPackages)
        assertFalse(VpnConfigDiff.isPlainIp("https://1.1.1.1/dns-query"))
    }
}
