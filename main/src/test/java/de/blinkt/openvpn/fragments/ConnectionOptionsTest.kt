package de.blinkt.openvpn.fragments

import android.app.Application
import android.os.Bundle
import de.blinkt.openvpn.proxy.AdFilter
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ConnectionOptionsTest {
    @Test fun profileLabelsAndLongSessions() {
        assertEquals("🇳🇱 ", Servers.flag("Office Netherlands-Smart"))
        assertEquals("", Servers.flag("Office"))
        assertEquals("26:01:03", Servers.duration(93663))
    }

    @Test fun measurementRequiresAnEnabledDirectTcpEndpoint() {
        val profile = de.blinkt.openvpn.VpnProfile("Work")
        val endpoint = profile.mConnections.first()
        assertNull(Servers.tcp(profile))
        endpoint.mUseUdp = false
        assertEquals(endpoint.mServerName to 1194, Servers.tcp(profile))
        endpoint.mEnabled = false
        assertNull(Servers.tcp(profile))
        endpoint.mEnabled = true
        endpoint.mProxyType = de.blinkt.openvpn.core.Connection.ProxyType.HTTP
        assertNull(Servers.tcp(profile))
    }

    @Test fun adFilterRoundTrip() {
        assertEquals(AdFilter.OFF, Options.read(Bundle()).filter)
        for (mode in AdFilter.values()) {
            val options = Options(proxy = true, filter = mode)
            assertEquals(options, Options.read(options.bundle()))
        }
    }

    @Test fun freshInstallDoesNotExposePorts() {
        val options = Options.read(Bundle())
        assertFalse(options.ports)
        assertFalse(options.bundle().getBoolean("enabled"))
    }

    @Test fun switchingBackToVpnDoesNotKeepStandalonePortsEnabled() {
        val proxy = Options(proxy = true, http = false, socksPort = "18080")
        assertTrue(proxy.bundle().getBoolean("enabled"))
        val restored = Options.read(proxy.bundle())
        assertEquals(proxy, restored)
        assertFalse(restored.copy(proxy = false).ports)
    }

    @Test fun vpnCanAlsoOfferLocalPorts() {
        val dual = Options(extra = true)
        assertEquals(dual, Options.read(dual.bundle()))
        assertFalse(dual.bundle().getBoolean("proxyOnly"))
    }
}
