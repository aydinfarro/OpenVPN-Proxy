package io.github.aydinfarro.openvpnproxy;

/** Local listeners only. Port zero disables that protocol. */
public final class ProxyConfig {
    public final int socksPort;
    public final int httpPort;
    public final int maxConnections;
    public final int idleTimeoutMillis;

    public ProxyConfig(int socksPort, int httpPort, int maxConnections, int idleTimeoutMillis) {
        checkPort(socksPort);
        checkPort(httpPort);
        if (socksPort == 0 && httpPort == 0) throw new IllegalArgumentException("Enable at least one proxy protocol.");
        if (socksPort != 0 && socksPort == httpPort) throw new IllegalArgumentException("Use different SOCKS5 and HTTP ports.");
        if (maxConnections < 1 || maxConnections > 64) throw new IllegalArgumentException("Connection limit must be 1–64.");
        if (idleTimeoutMillis < 1000 || idleTimeoutMillis > 3600000) throw new IllegalArgumentException("Invalid idle timeout.");
        this.socksPort = socksPort;
        this.httpPort = httpPort;
        this.maxConnections = maxConnections;
        this.idleTimeoutMillis = idleTimeoutMillis;
    }

    private static void checkPort(int port) {
        if (port != 0 && (port < 1024 || port > 65535)) throw new IllegalArgumentException("Ports must be between 1024 and 65535.");
    }
}
