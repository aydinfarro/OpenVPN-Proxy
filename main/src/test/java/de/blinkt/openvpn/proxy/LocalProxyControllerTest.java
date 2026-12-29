package de.blinkt.openvpn.proxy;

import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.net.*;
import java.net.*;
import org.robolectric.shadows.*;
import static org.robolectric.Shadows.shadowOf;
import org.junit.*;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import de.blinkt.openvpn.core.ConnectionStatus;
import de.blinkt.openvpn.core.VpnStatus;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 28, application = Application.class)
public class LocalProxyControllerTest {
    private Context context;
    private LocalProxyController controller;

    @Before public void setup() {
        context = RuntimeEnvironment.getApplication();
        context.getSharedPreferences("local_proxy", Context.MODE_PRIVATE).edit().clear().commit();
        VpnStatus.updateStateString("NOPROCESS", "", 0, ConnectionStatus.LEVEL_NOTCONNECTED);
        controller = new LocalProxyController(context);
    }

    @After public void cleanup() {
        controller.close();
        VpnStatus.updateStateString("NOPROCESS", "", 0, ConnectionStatus.LEVEL_NOTCONNECTED);
    }

    @Test public void recordedSessionsSurviveControllerRestart() {
        controller.onState(ConnectionStatus.LEVEL_CONNECTED);
        controller.sample(240, 100, 2);
        controller.onState(ConnectionStatus.LEVEL_CONNECTED);
        assertEquals(120, controller.snapshot().getLong("downRate"));
        assertEquals(1, controller.snapshot().getLong("sessions"));
        controller.onState(ConnectionStatus.LEVEL_NONETWORK);
        controller.sample(800, 900, 2);
        controller.onState(ConnectionStatus.LEVEL_CONNECTED);
        controller.sample(5, 6, 2);
        controller.onState(ConnectionStatus.LEVEL_NOTCONNECTED);
        controller.close();
        controller = new LocalProxyController(context);
        Bundle data = controller.snapshot();
        assertEquals(2, data.getLong("sessions"));
        assertEquals(1, data.getLong("interruptions"));
        assertEquals(245, data.getLong("totalDown"));
        assertEquals(106, data.getLong("totalUp"));
        assertEquals(0, data.getLong("started"));
    }

    private Bundle settings() {
        Bundle b = new Bundle();
        b.putBoolean("enabled", true);
        b.putBoolean("socks", true);
        b.putBoolean("http", true);
        b.putInt("socksPort", 10808);
        b.putInt("httpPort", 10809);
        return b;
    }

    @Test public void authFailureSurvivesTeardownUntilNextAttempt() {
        controller.onState(ConnectionStatus.LEVEL_AUTH_FAILED);
        controller.onState(ConnectionStatus.LEVEL_NOTCONNECTED);
        assertEquals("LEVEL_AUTH_FAILED", controller.snapshot().getString("level"));
        controller.onState(ConnectionStatus.LEVEL_START);
        assertEquals("LEVEL_START", controller.snapshot().getString("level"));
    }

    @Test public void switchFromProxyToVpnStopsProxyAndRestoresProfileRouting() {
        Bundle config = settings();
        config.putBoolean("proxyOnly", true);
        controller.configure(config);
        assertTrue(controller.isProxyOnly());
        config.putBoolean("proxyOnly", false);
        config.putBoolean("enabled", false);
        assertEquals("disabled", controller.configure(config).getString("status"));
        assertFalse(controller.isProxyOnly());
    }

    @Test public void defaultsDoNotOpenListeners() {
        assertEquals("disabled", controller.snapshot().getString("status"));
        assertFalse(controller.isProxyOnly());
    }

    @Test public void enabledProxyWaitsForVpnAndItsNetwork() {
        assertEquals("disconnected", controller.configure(settings()).getString("status"));
        controller.onState(ConnectionStatus.LEVEL_CONNECTED);
        assertEquals("waiting", controller.snapshot().getString("status"));
        controller.onState(ConnectionStatus.LEVEL_NOTCONNECTED);
        assertEquals("disconnected", controller.snapshot().getString("status"));
    }

    @Test public void proxyModeCannotStartWithoutAPrivatePacketStream() {
        Bundle config = settings();
        config.putBoolean("proxyOnly", true);
        controller.configure(config);
        controller.onState(ConnectionStatus.LEVEL_CONNECTED);
        assertEquals("waiting", controller.snapshot().getString("status"));
        controller.endSession();
        assertEquals("disconnected", controller.snapshot().getString("status"));
    }

    @Test public void settingsSurviveControllerRecreation() {
        Bundle b = settings(); b.putBoolean("proxyOnly", true); b.putInt("socksPort", 11080);
        assertNull(controller.configure(b).getString("validationError"));
        controller.close();
        controller = new LocalProxyController(context);
        assertTrue(controller.isProxyOnly());
        assertEquals(11080, controller.snapshot().getInt("socksPort"));
        assertEquals("disconnected", controller.snapshot().getString("status"));
    }

    @Test public void invalidSettingsAreRejectedWithoutOverwritingStoredValues() {
        controller.configure(settings());
        Bundle invalid = settings(); invalid.putInt("socksPort", 0);
        assertNotNull(controller.configure(invalid).getString("validationError"));
        assertEquals(10808, controller.snapshot().getInt("socksPort"));
        invalid = settings(); invalid.putInt("socksPort", 10809);
        assertNotNull(controller.configure(invalid).getString("validationError"));
        invalid = settings(); invalid.putBoolean("socks", false); invalid.putBoolean("http", false);
        assertNotNull(controller.configure(invalid).getString("validationError"));
    }

    @Test public void routingModeCannotChangeDuringVpnSession() {
        controller.configure(settings());
        VpnStatus.updateStateString("CONNECTED", "", 0, ConnectionStatus.LEVEL_CONNECTED);
        Bundle changed = settings(); changed.putBoolean("proxyOnly", true);
        assertNotNull(controller.configure(changed).getString("validationError"));
        assertFalse(controller.isProxyOnly());
        Bundle disabled = settings(); disabled.putBoolean("enabled", false);
        assertEquals("disabled", controller.configure(disabled).getString("status"));
    }

    @Test public void listenerRequiresMatchingTunnelAndClosesOnPause() throws Exception {
        ConnectivityManager manager = context.getSystemService(ConnectivityManager.class);
        ShadowConnectivityManager cm = shadowOf(manager);
        Network vpn = ShadowNetwork.newInstance(188);
        NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
        shadowOf(caps).addTransportType(NetworkCapabilities.TRANSPORT_VPN);
        cm.addNetwork(vpn, manager.getActiveNetworkInfo());
        cm.setNetworkCapabilities(vpn, caps);
        LinkProperties properties = new LinkProperties();
        LinkAddress address = LinkAddress.class.getConstructor(InetAddress.class, int.class).newInstance(InetAddress.getByName("10.8.0.2"), 24);
        LinkProperties.class.getMethod("addLinkAddress", LinkAddress.class).invoke(properties, address);
        cm.setLinkProperties(vpn, properties);
        Bundle config = settings();
        config.putBoolean("http", false);
        try (ServerSocket free = new ServerSocket(0)) {
            config.putInt("socksPort", free.getLocalPort());
        }
        controller.configure(config);
        controller.setTunnelAddress("10.8.0.3");
        controller.onState(ConnectionStatus.LEVEL_CONNECTED);
        assertEquals("waiting", controller.snapshot().getString("status"));
        controller.setTunnelAddress("10.8.0.2");
        assertEquals("running", controller.snapshot().getString("status"));
        try (Socket client = new Socket("127.0.0.1", config.getInt("socksPort"))) {
            client.setSoTimeout(3000);
            client.getOutputStream().write(new byte[]{5, 1, 0});
            assertEquals(5, client.getInputStream().read());
            assertEquals(0, client.getInputStream().read());
            controller.onState(ConnectionStatus.LEVEL_VPNPAUSED);
            assertEquals(-1, client.getInputStream().read());
        }
    }

    @Test public void filterDefaultsToOffAndSurvivesRecreation() {
        assertEquals(AdFilter.OFF, controller.adFilter());
        Bundle b = settings();
        b.putString("adFilter", "LOCAL");
        assertNotNull(controller.configure(b).getString("validationError"));
        b.putBoolean("proxyOnly", true);
        assertNull(controller.configure(b).getString("validationError"));
        controller.close();
        controller = new LocalProxyController(context);
        assertEquals("LOCAL", controller.snapshot().getString("adFilter"));
        controller.onState(ConnectionStatus.LEVEL_CONNECTED);
        b.putString("adFilter", "FAMILY");
        assertNotNull(controller.configure(b).getString("validationError"));
        assertEquals(AdFilter.LOCAL, controller.adFilter());
    }

    @Test public void dnsFilteringWorksWithoutProxyListeners() {
        Bundle b = settings();
        b.putBoolean("enabled", false);
        b.putString("adFilter", "STANDARD");
        assertNull(controller.configure(b).getString("validationError"));
        assertEquals(AdFilter.STANDARD, controller.adFilter());
        assertFalse(controller.snapshot().getBoolean("enabled"));
        b.putString("adFilter", "UNKNOWN");
        assertNotNull(controller.configure(b).getString("validationError"));
        assertEquals(AdFilter.STANDARD, controller.adFilter());
    }

    @Test public void resolversMatchTunnelFamilies() throws Exception {
        for (AdFilter mode : AdFilter.values()) {
            assertEquals(mode.usesDns() ? 4 : 0, mode.servers(true,true).size());
            for (String address : mode.servers(true,false))
                assertTrue(InetAddress.getByName(address) instanceof Inet4Address);
            for (String address : mode.servers(false,true))
                assertTrue(InetAddress.getByName(address) instanceof Inet6Address);
        }
        assertEquals("94.140.14.14", AdFilter.STANDARD.servers(true,false).get(0));
        assertEquals("94.140.14.15", AdFilter.FAMILY.servers(true,false).get(0));
    }
}
