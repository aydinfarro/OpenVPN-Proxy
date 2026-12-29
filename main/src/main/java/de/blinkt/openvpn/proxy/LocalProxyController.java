package de.blinkt.openvpn.proxy;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.LinkProperties;
import android.net.LinkAddress;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.ParcelFileDescriptor;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;

import de.blinkt.openvpn.core.ConnectionStatus;
import de.blinkt.openvpn.core.VpnStatus;
import io.github.aydinfarro.openvpnproxy.ProxyConfig;
import io.github.aydinfarro.openvpnproxy.ProxyServer;

/** Owned by OpenVPNService in its process; no background service or cross-process preferences. */
public final class LocalProxyController implements AutoCloseable {
    private final SharedPreferences preferences;
    private final ConnectivityManager connectivity;
    private ProxyServer server;
    private Network boundNetwork;
    private boolean packetActive;
    private boolean rustListening;

    private boolean running() {
        return rustListening ? PacketTunnel.stat(0) >= 0 : server != null && server.isRunning();
    }

    public synchronized ParcelFileDescriptor openPackets(String local, String dns, int mtu) {
        stop();
        packetActive = false;
        int fd = PacketTunnel.start(local, dns, mtu);
        if (fd < 0) return null;
        packetActive = true;
        reconcile();
        return ParcelFileDescriptor.adoptFd(fd);
    }

    public synchronized void endSession() {
        onState(ConnectionStatus.LEVEL_NOTCONNECTED);
        if (packetActive) PacketTunnel.stop(true);
        packetActive = false;
        tunnelAddress = null;
    }

    private InetAddress tunnelAddress;

    public synchronized void setTunnelAddress(String address) throws IOException {
        stop();
        tunnelAddress = InetAddress.getByName(address);
        reconcile();
    }

    private boolean matchesTunnel(Network candidate) {
        LinkProperties properties = connectivity.getLinkProperties(candidate);
        if (properties == null || tunnelAddress == null) return false;
        for (LinkAddress link : properties.getLinkAddresses()) {
            if (tunnelAddress.equals(link.getAddress())) return true;
        }
        return false;
    }
    private boolean connected, closed;
    private long started, received, sent, downRate, upRate, lastSample;

    public synchronized void sample(long down, long up, int seconds) {
        if (!connected || seconds <= 0) return;
        received += Math.max(0, down);
        sent += Math.max(0, up);
        downRate = Math.max(0, down) / seconds;
        upRate = Math.max(0, up) / seconds;
        lastSample = SystemClock.elapsedRealtime();
    }

    private long total(String key) { return preferences.getLong(key, 0L); }

    private long blocked() {
        return rustListening && adFilter() == AdFilter.LOCAL ? Math.max(0, PacketTunnel.stat(3)) : 0;
    }

    private void recordSession(ConnectionStatus next) {
        boolean interrupted = next != ConnectionStatus.LEVEL_NOTCONNECTED;
        preferences.edit()
            .putLong("sessions", total("sessions") + 1)
            .putLong("interruptions", total("interruptions") + (interrupted ? 1 : 0))
            .putLong("totalDown", total("totalDown") + received)
            .putLong("totalUp", total("totalUp") + sent)
            .putLong("totalBlocked", total("totalBlocked") + blocked())
            .putLong("totalTime", total("totalTime") + SystemClock.elapsedRealtime() - started)
            .apply();
        started = received = sent = downRate = upRate = lastSample = 0;
    }
    private ConnectionStatus level = ConnectionStatus.LEVEL_NOTCONNECTED;
    private String error = "";
    private final ConnectivityManager.NetworkCallback callback = new ConnectivityManager.NetworkCallback() {
        @Override public void onLinkPropertiesChanged(Network network, LinkProperties properties) { reconcile(); }
        @Override public void onAvailable(Network network) { reconcile(); }
        @Override public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) { reconcile(); }
        @Override public void onLost(Network network) {
            synchronized (LocalProxyController.this) {
                if (network.equals(boundNetwork)) stop();
                reconcile();
            }
        }
    };

    public LocalProxyController(Context context) {
        preferences = context.getSharedPreferences("local_proxy", Context.MODE_PRIVATE);
        connectivity = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
        NetworkRequest request = new NetworkRequest.Builder()
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN).build();
        connectivity.registerNetworkCallback(request, callback);
    }

    public synchronized AdFilter adFilter() {
        return AdFilter.valueOf(preferences.getString("adFilter", AdFilter.OFF.name()));
    }

    public synchronized boolean isProxyOnly() { return preferences.getBoolean("proxyOnly", false); }

    public synchronized void onState(ConnectionStatus state) {
        if (state != ConnectionStatus.LEVEL_NOTCONNECTED || level != ConnectionStatus.LEVEL_AUTH_FAILED)
            level = state;
        boolean online = state == ConnectionStatus.LEVEL_CONNECTED;
        if (connected && !online) recordSession(state);
        if (!connected && online) started = SystemClock.elapsedRealtime();
        connected = online;
        reconcile();
    }

    public synchronized Bundle configure(Bundle values) {
        if (closed) return failure("VPN service is stopping. Try again.");
        try {
            boolean socks = values.getBoolean("socks", true), http = values.getBoolean("http", true);
            int socksPort = values.getInt("socksPort", 10808), httpPort = values.getInt("httpPort", 10809);
            if (socksPort < 1024 || socksPort > 65535 || httpPort < 1024 || httpPort > 65535)
                throw new IllegalArgumentException("Ports must be between 1024 and 65535.");
            // Validate disabled protocol ports too, so enabling them later cannot surprise the user.
            new ProxyConfig(socksPort, httpPort, 32, 300000);
            if (values.getBoolean("enabled") && !socks && !http) throw new IllegalArgumentException("Enable SOCKS5 or HTTP.");
            boolean proxyOnly = values.getBoolean("proxyOnly");
            AdFilter filter = AdFilter.valueOf(values.getString("adFilter", adFilter().name()));
            if (!proxyOnly && filter == AdFilter.LOCAL)
                throw new IllegalArgumentException("Local filtering requires Proxy mode.");
            if ((connected || packetActive || VpnStatus.isVPNActive()) && filter != adFilter())
                throw new IllegalArgumentException("Disconnect before changing ad blocking.");
            if ((connected || VpnStatus.isVPNActive()) && proxyOnly != isProxyOnly()) throw new IllegalArgumentException("Disconnect the VPN before changing routing mode.");
            // A login preference or a repeated Save must not drop live TCP sessions.
            if (filter == adFilter() && proxyOnly == isProxyOnly()
                    && values.getBoolean("enabled") == preferences.getBoolean("enabled", false)
                    && socks == preferences.getBoolean("socks", true)
                    && http == preferences.getBoolean("http", true)
                    && socksPort == preferences.getInt("socksPort", 10808)
                    && httpPort == preferences.getInt("httpPort", 10809)) {
                if (!running()) reconcile();
                return snapshot();
            }
            if (!preferences.edit()
                    .putBoolean("enabled", values.getBoolean("enabled"))
                    .putBoolean("socks", socks).putBoolean("http", http)
                    .putString("adFilter", filter.name())
                    .putBoolean("proxyOnly", proxyOnly)
                    .putInt("socksPort", socksPort).putInt("httpPort", httpPort).commit()) {
                return failure("Could not save proxy settings.");
            }
            error = "";
            stop();
            reconcile();
            return snapshot();
        } catch (IllegalArgumentException e) { return failure(e.getMessage()); }
    }

    private Bundle failure(String message) {
        Bundle result = snapshot();
        result.putString("validationError", message);
        return result;
    }

    public synchronized Bundle snapshot() {
        Bundle result = new Bundle();
        result.putLong("started", started);
        result.putLong("sessionDown", received);
        result.putLong("sessionUp", sent);
        if (SystemClock.elapsedRealtime() - lastSample < 5000) {
            result.putLong("downRate", downRate);
            result.putLong("upRate", upRate);
        }
        if (connected && tunnelAddress != null) result.putString("tunnelAddress", tunnelAddress.getHostAddress());
        result.putLong("totalDown", total("totalDown") + received);
        result.putLong("totalUp", total("totalUp") + sent);
        result.putLong("totalTime", total("totalTime"));
        result.putLong("sessions", total("sessions") + (connected ? 1 : 0));
        result.putLong("interruptions", total("interruptions"));
        result.putLong("totalBlocked", total("totalBlocked") + blocked());
        result.putBoolean("enabled", preferences.getBoolean("enabled", false));
        result.putBoolean("socks", preferences.getBoolean("socks", true));
        result.putBoolean("http", preferences.getBoolean("http", true));
        result.putString("adFilter", adFilter().name());
        result.putBoolean("proxyOnly", isProxyOnly());
        result.putInt("socksPort", preferences.getInt("socksPort", 10808));
        result.putInt("httpPort", preferences.getInt("httpPort", 10809));
        result.putBoolean("vpnActive", VpnStatus.isVPNActive() || connected);
        result.putString("level", level.name());
        result.putString("status", !result.getBoolean("enabled") ? "disabled" : !error.isEmpty() ? "error" : !connected ? "disconnected" : running() ? "running" : "waiting");
        result.putString("error", error);
        if (rustListening) {
            result.putInt("connections", (int) PacketTunnel.stat(0));
            if (adFilter() == AdFilter.LOCAL) result.putLong("blocked", Math.max(0, PacketTunnel.stat(3)));
            result.putLong("uploaded", PacketTunnel.stat(1));
            result.putLong("downloaded", PacketTunnel.stat(2));
        } else if (server != null) {
            result.putInt("connections", server.activeConnections());
            result.putLong("uploaded", server.uploadedBytes());
            result.putLong("downloaded", server.downloadedBytes());
        }
        return result;
    }

    private synchronized void reconcile() {
        if (closed) return;
        if (!connected || !preferences.getBoolean("enabled", false)) { stop(); return; }
        Network vpn = null;
        boolean packets = isProxyOnly();
        if (packets && !packetActive) { stop(); return; }
        if (!packets) for (Network candidate : connectivity.getAllNetworks()) {
            NetworkCapabilities caps = connectivity.getNetworkCapabilities(candidate);
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && matchesTunnel(candidate)) { vpn = candidate; break; }
        }
        if (!packets && vpn == null) { stop(); return; }
        if ((packets || vpn.equals(boundNetwork)) && running()) return;
        stop();
        final Network selected = vpn;
        try {
            ProxyConfig config = new ProxyConfig(
                    preferences.getBoolean("socks", true) ? preferences.getInt("socksPort", 10808) : 0,
                    preferences.getBoolean("http", true) ? preferences.getInt("httpPort", 10809) : 0,
                    32, 300000);
            if (packets) {
                rustListening = PacketTunnel.listen(config.socksPort, config.httpPort, adFilter() == AdFilter.LOCAL);
                if (!rustListening) throw new IOException("Rust listener startup failed");
            } else {
                server = new ProxyServer(config, (host, port) -> connectViaVpn(selected, host, port));
            }
            boundNetwork = selected;
            error = "";

        } catch (IOException | IllegalArgumentException e) {
            error = "Cannot open the local proxy ports. Check whether another app is using them, then apply settings again.";

        }
    }

    private static Socket connectViaVpn(Network network, String host, int port) throws IOException {
        IOException last = new IOException("No reachable VPN address");
        // Both lookup and socket creation use the VPN's Network, never the default network.
        for (InetAddress address : network.getAllByName(host)) {
            if (address.isLoopbackAddress() || address.isAnyLocalAddress() || address.isMulticastAddress()) continue;
            Socket socket = network.getSocketFactory().createSocket();
            try {
                socket.connect(new InetSocketAddress(address, port), 10000);
                return socket;
            } catch (IOException e) {
                last = e;
                try { socket.close(); } catch (IOException ignored) { }
            }
        }
        throw last;
    }

    private void stop() {
        if (rustListening) {
            PacketTunnel.stop(false);
            rustListening = false;
        }
        if (server != null) { server.close(); server = null; }
        boundNetwork = null;
    }

    @Override public synchronized void close() {
        endSession();
        closed = true;
        connectivity.unregisterNetworkCallback(callback);
    }
}
