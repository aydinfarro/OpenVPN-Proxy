package io.github.aydinfarro.openvpnproxy;

import org.junit.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.Assert.*;

public class ProxyServerTest {
    private ProxyServer proxy;
    private ServerSocket target;
    private ExecutorService executor;
    private int socksPort, httpPort;
    private final AtomicReference<String> requestedHost = new AtomicReference<>();

    @Before public void setup() throws Exception {
        target = new ServerSocket(0, 10, InetAddress.getLoopbackAddress());
        executor = Executors.newCachedThreadPool();
        socksPort = freePort();
        do { httpPort = freePort(); } while (socksPort == httpPort);
        proxy = newProxyWithRetry(new ProxyConfig(socksPort, httpPort, 4, 2000), (host, port) -> {
            requestedHost.set(host);
            assertEquals(target.getLocalPort(), port);
            return new Socket(InetAddress.getLoopbackAddress(), port);
        });
    }

    @After public void cleanup() throws Exception {
        if (proxy != null) proxy.close();
        target.close();
        executor.shutdownNow();
        assertTrue("Workers did not finish", executor.awaitTermination(5, TimeUnit.SECONDS));
    }

    @Test public void socksDomainUsesSuppliedResolverAndRelaysBinaryBothWays() throws Exception {
        Future<?> echo = echo();
        try (Socket client = client(socksPort)) {
            socksHello(client);
            ByteArrayOutputStream request = new ByteArrayOutputStream();
            request.write(new byte[]{5, 1, 0, 3, 11});
            request.write("vpn.example".getBytes(StandardCharsets.US_ASCII));
            request.write(target.getLocalPort() >> 8); request.write(target.getLocalPort());
            client.getOutputStream().write(request.toByteArray());
            assertEquals(0, read(client, 10)[1]);
            byte[] data = new byte[]{0, 1, 2, 13, 10, (byte) 255};
            client.getOutputStream().write(data);
            assertArrayEquals(data, read(client, data.length));
            assertEquals("vpn.example", requestedHost.get());
        }
        echo.get(5, TimeUnit.SECONDS);
        assertTrue(proxy.uploadedBytes() >= 6);
        assertTrue(proxy.downloadedBytes() >= 6);
    }

    @Test public void socksAcceptsIpv4AndIpv6AddressTypes() throws Exception {
        for (byte type : new byte[]{1, 4}) {
            Future<?> echo = echo();
            try (Socket client = client(socksPort)) {
                socksHello(client);
                ByteArrayOutputStream request = new ByteArrayOutputStream();
                request.write(new byte[]{5, 1, 0, type});
                request.write(InetAddress.getByName(type == 1 ? "192.0.2.1" : "2001:db8::1").getAddress());
                request.write(target.getLocalPort() >> 8); request.write(target.getLocalPort());
                client.getOutputStream().write(request.toByteArray());
                assertEquals(0, read(client, 10)[1]);
                client.getOutputStream().write(42);
                assertEquals(42, client.getInputStream().read());
            }
            echo.get(5, TimeUnit.SECONDS);
        }
    }

    @Test public void socksRejectsUnsupportedAuthenticationAndUdp() throws Exception {
        try (Socket client = client(socksPort)) {
            client.getOutputStream().write(new byte[]{5, 1, 2});
            assertArrayEquals(new byte[]{5, (byte) 255}, read(client, 2));
        }
        try (Socket client = client(socksPort)) {
            socksHello(client);
            client.getOutputStream().write(new byte[]{5, 3, 0, 1});
            assertEquals(7, read(client, 10)[1]);
        }
        assertNull(requestedHost.get());
    }

    @Test public void connectSupportsHalfCloseAndDelayedResponse() throws Exception {
        Future<?> reply = executor.submit(() -> {
            try (Socket peer = target.accept()) {
                assertEquals("request", new String(peer.getInputStream().readAllBytes(), StandardCharsets.US_ASCII));
                peer.getOutputStream().write("response".getBytes(StandardCharsets.US_ASCII));
            } catch (IOException e) { throw new UncheckedIOException(e); }
        });
        try (Socket client = client(httpPort)) {
            send(client, "CONNECT vpn.example:" + target.getLocalPort() + " HTTP/1.1\r\nHost: vpn.example\r\n\r\n");
            assertTrue(header(client).startsWith("HTTP/1.1 200"));
            send(client, "request");
            client.shutdownOutput();
            assertEquals("response", new String(client.getInputStream().readAllBytes(), StandardCharsets.US_ASCII));
        }
        reply.get(5, TimeUnit.SECONDS);
    }

    @Test public void httpRewritesAbsoluteTargetAndStripsProxyHeaders() throws Exception {
        Future<String> received = executor.submit(() -> {
            try (Socket peer = target.accept()) {
                peer.setSoTimeout(2000);
                String head = header(peer);
                assertEquals("body", new String(read(peer, 4), StandardCharsets.US_ASCII));
                send(peer, "HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nOK");
                return head;
            }
        });
        try (Socket client = client(httpPort)) {
            send(client, "POST http://vpn.example:" + target.getLocalPort() + "/path?q=1 HTTP/1.1\r\nHost: wrong.example\r\nProxy-Authorization: secret\r\nProxy-Connection: keep-alive\r\nConnection: x-private\r\nX-Private: remove-me\r\nContent-Length: 4\r\n\r\nbody");
            String response = new String(client.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            assertTrue(response.endsWith("\r\n\r\nOK"));
        }
        String head = received.get(5, TimeUnit.SECONDS);
        assertTrue(head.startsWith("POST /path?q=1 HTTP/1.1\r\n"));
        assertTrue(head.contains("Host: vpn.example:"));
        assertFalse(head.contains("secret"));
        assertFalse(head.contains("remove-me"));
        assertFalse(head.contains("wrong.example"));
    }

    @Test public void rejectsAmbiguousFramingAndInvalidTargetsBeforeConnecting() throws Exception {
        for (String request : new String[]{
                "POST http://vpn.example/ HTTP/1.1\r\nContent-Length: 2\r\nContent-Length: 3\r\n\r\n",
                "GET /relative HTTP/1.1\r\n\r\n",
                "CONNECT vpn.example:443/path HTTP/1.1\r\n\r\n",
                "GET http://user:pass@vpn.example/ HTTP/1.1\r\n\r\n",
                "POST http://vpn.example/ HTTP/1.1\r\nContent-Length: -1\r\n\r\n"}) {
            try (Socket client = client(httpPort)) { send(client, request); assertTrue(header(client).startsWith("HTTP/1.1 400")); }
        }
        assertNull(requestedHost.get());
    }

    @Test public void chunkedUploadsAreExplicitlyRejected() throws Exception {
        try (Socket client = client(httpPort)) {
            send(client, "POST http://vpn.example/ HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n");
            assertTrue(header(client).startsWith("HTTP/1.1 501"));
        }
        assertNull(requestedHost.get());
    }

    @Test public void connectorFailureHasNoFallback() throws Exception {
        proxy.close();
        AtomicInteger attempts = new AtomicInteger();
        proxy = newProxyWithRetry(new ProxyConfig(socksPort, httpPort, 4, 2000), (host, port) -> { attempts.incrementAndGet(); throw new IOException("VPN gone"); });
        try (Socket client = client(httpPort)) {
            send(client, "CONNECT 127.0.0.1:" + target.getLocalPort() + " HTTP/1.1\r\n\r\n");
            assertTrue(header(client).startsWith("HTTP/1.1 502"));
        }
        assertEquals(1, attempts.get());
        target.setSoTimeout(100);
        assertThrows(SocketTimeoutException.class, () -> target.accept());
    }

    @Test public void stopClosesEstablishedSessionsAndListeners() throws Exception {
        Future<?> echo = echo();
        try (Socket client = client(httpPort)) {
            send(client, "CONNECT vpn.example:" + target.getLocalPort() + " HTTP/1.1\r\n\r\n");
            assertTrue(header(client).startsWith("HTTP/1.1 200"));
            proxy.close();
            assertEquals(-1, client.getInputStream().read());
            assertFalse(proxy.isRunning());
        }
        echo.get(5, TimeUnit.SECONDS);
        assertRefused(socksPort);
        assertRefused(httpPort);
    }

    @Test public void failedSecondBindRollsBackFirstListener() throws Exception {
        proxy.close();
        try (ServerSocket occupied = bindWithRetry(httpPort)) {
            assertThrows(IOException.class, () -> new ProxyServer(new ProxyConfig(socksPort, httpPort, 1, 2000), (h, p) -> new Socket()));
            try (ServerSocket reclaimed = bindWithRetry(socksPort)) { assertTrue(reclaimed.isBound()); }
        }
    }

    @Test public void rejectsUnsafeConfiguration() {
        assertThrows(IllegalArgumentException.class, () -> new ProxyConfig(80, 10809, 32, 2000));
        assertThrows(IllegalArgumentException.class, () -> new ProxyConfig(10808, 10808, 32, 2000));
        assertThrows(IllegalArgumentException.class, () -> new ProxyConfig(0, 0, 32, 2000));
        assertThrows(IllegalArgumentException.class, () -> new ProxyConfig(10808, 0, 1000, 2000));
    }

    @Test public void connectionLimitRejectsExcessClientsWithoutBreakingExistingTunnel() throws Exception {
        proxy.close();
        proxy = newProxyWithRetry(new ProxyConfig(socksPort, httpPort, 1, 2000), (host, port) -> new Socket("127.0.0.1", target.getLocalPort()));
        Future<?> echo = echo();
        try (Socket first = client(httpPort)) {
            send(first, "CONNECT vpn.example:" + target.getLocalPort() + " HTTP/1.1\r\n\r\n");
            assertTrue(header(first).startsWith("HTTP/1.1 200"));
            try (Socket excess = client(socksPort)) { assertEquals(-1, excess.getInputStream().read()); }
            send(first, "ok");
            assertArrayEquals("ok".getBytes(StandardCharsets.US_ASCII), read(first, 2));
        }
        echo.get(5, TimeUnit.SECONDS);
    }

    private Future<?> echo() {
        return executor.submit(() -> {
            try (Socket peer = target.accept()) {
                peer.setSoTimeout(3000);
                byte[] buffer = new byte[1024];
                int n;
                while ((n = peer.getInputStream().read(buffer)) >= 0) { peer.getOutputStream().write(buffer, 0, n); peer.getOutputStream().flush(); }
            } catch (IOException e) { throw new UncheckedIOException(e); }
        });
    }
    // Listener release / TIME_WAIT teardown after close() is asynchronous at the
    // OS level, so immediate rebind (or a connect that still lands in the listen
    // backlog) races. Retry briefly instead of asserting on first touch; a port
    // that never releases still fails the test after the deadline.
    private static ProxyServer newProxyWithRetry(ProxyConfig config, ProxyServer.Connector connector) throws Exception {
        long deadline = System.currentTimeMillis() + 3000;
        while (true) {
            try { return new ProxyServer(config, connector); }
            catch (BindException e) {
                if (System.currentTimeMillis() >= deadline) throw e;
                Thread.sleep(50);
            }
        }
    }
    private static ServerSocket bindWithRetry(int port) throws Exception {
        long deadline = System.currentTimeMillis() + 3000;
        while (true) {
            ServerSocket server = new ServerSocket();
            try {
                server.setReuseAddress(true);
                server.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 10);
                return server;
            } catch (BindException e) {
                server.close();
                if (System.currentTimeMillis() >= deadline) throw e;
                Thread.sleep(50);
            }
        }
    }
    private static void assertRefused(int port) throws Exception {
        long deadline = System.currentTimeMillis() + 3000;
        while (true) {
            try (Socket ignored = client(port)) {
                if (System.currentTimeMillis() >= deadline) fail("port still accepting connections: " + port);
                Thread.sleep(50);
            } catch (IOException e) {
                return;
            }
        }
    }
    private static int freePort() throws IOException { try (ServerSocket s = new ServerSocket(0, 10, InetAddress.getLoopbackAddress())) { return s.getLocalPort(); } }
    private static Socket client(int port) throws IOException { Socket s = new Socket("127.0.0.1", port); s.setSoTimeout(4000); return s; }
    private static void send(Socket s, String value) throws IOException { s.getOutputStream().write(value.getBytes(StandardCharsets.US_ASCII)); s.getOutputStream().flush(); }
    private static byte[] read(Socket s, int count) throws IOException { byte[] b = new byte[count]; new DataInputStream(s.getInputStream()).readFully(b); return b; }
    private static void socksHello(Socket s) throws IOException { s.getOutputStream().write(new byte[]{5, 1, 0}); assertArrayEquals(new byte[]{5, 0}, read(s, 2)); }
    private static String header(Socket s) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream(); int last = 0;
        while (b.size() < 32768) { int c = s.getInputStream().read(); if (c < 0) throw new EOFException(); b.write(c); last = (last << 8) | c; if (last == 0x0d0a0d0a) return b.toString(StandardCharsets.US_ASCII); }
        throw new IOException("Header too long");
    }
}
