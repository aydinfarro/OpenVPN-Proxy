package io.github.aydinfarro.openvpnproxy;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Bounded, loopback-only TCP proxy. The caller supplies the ONLY outbound route
 * and DNS resolver. There is deliberately no default-network fallback.
 * TLS is relayed as opaque bytes; certificates and encryption are never changed.
 */
public final class ProxyServer implements AutoCloseable {
    public interface Connector { Socket connect(String host, int port) throws IOException; }
    private final ProxyConfig config;
    private final Connector connector;
    private final List<ServerSocket> listeners = new ArrayList<>();
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicInteger active = new AtomicInteger();
    private final AtomicLong uploaded = new AtomicLong(), downloaded = new AtomicLong();
    private final AtomicLong completed = new AtomicLong(), failed = new AtomicLong();
    private final Semaphore permits;
    private final ExecutorService workers;

    public ProxyServer(ProxyConfig config, Connector connector) throws IOException {
        this.config = Objects.requireNonNull(config);
        this.connector = Objects.requireNonNull(connector);
        permits = new Semaphore(config.maxConnections);
        workers = Executors.newFixedThreadPool(config.maxConnections * 2, task -> {
            Thread t = new Thread(task, "local-proxy-session");
            t.setDaemon(true);
            return t;
        });
        try {
            if (config.socksPort != 0) listeners.add(bind(config.socksPort));
            if (config.httpPort != 0) listeners.add(bind(config.httpPort));
        } catch (IOException e) {
            close();
            throw e;
        }
        for (ServerSocket listener : listeners) {
            Thread t = new Thread(() -> accept(listener, listener.getLocalPort() == config.socksPort), "local-proxy-listener");
            t.setDaemon(true);
            t.start();
        }
    }

    private ServerSocket bind(int port) throws IOException {
        ServerSocket server = new ServerSocket();
        try {
            server.setReuseAddress(true);
            server.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 32);
            return server;
        } catch (IOException e) {
            server.close();
            throw e;
        }
    }

    private void accept(ServerSocket listener, boolean socks) {
        while (!closed.get()) {
            try {
                Socket client = listener.accept();
                if (!permits.tryAcquire()) { client.close(); continue; }
                try {
                    track(client);
                    workers.execute(() -> serve(client, socks));
                } catch (IOException | RejectedExecutionException e) {
                    forget(client);
                    permits.release();
                }
            } catch (IOException e) {
                if (!closed.get()) close();
            }
        }
    }

    private void serve(Socket client, boolean socks) {
        active.incrementAndGet();
        try {
            client.setSoTimeout(15000);
            client.setTcpNoDelay(true);
            if (socks) socks(client); else http(client);
            completed.incrementAndGet();
        } catch (IOException | RuntimeException e) {
            // Never log destinations, request headers, payloads, or credentials.
            failed.incrementAndGet();
        } finally {
            forget(client);
            active.decrementAndGet();
            permits.release();
        }
    }

    private void track(Socket socket) throws IOException {
        sockets.add(socket);
        if (closed.get()) {
            forget(socket);
            throw new SocketException("Proxy stopped");
        }
    }

    private void forget(Socket socket) {
        sockets.remove(socket);
        try { socket.close(); } catch (IOException ignored) { }
    }

    private Socket connect(String host, int port) throws IOException {
        if (closed.get()) throw new SocketException("Proxy stopped");
        if (host.isEmpty() || port < 1 || port > 65535) throw new IOException("Invalid destination");
        Socket upstream = connector.connect(host, port);
        try {
            track(upstream);
            upstream.setTcpNoDelay(true);
            upstream.setSoTimeout(config.idleTimeoutMillis);
            return upstream;
        } catch (IOException e) { forget(upstream); throw e; }
    }

    private void socks(Socket client) throws IOException {
        DataInputStream in = new DataInputStream(client.getInputStream());
        OutputStream out = client.getOutputStream();
        if (in.readUnsignedByte() != 5) return;
        int methods = in.readUnsignedByte();
        boolean noAuth = false;
        for (int i = 0; i < methods; i++) noAuth |= in.readUnsignedByte() == 0;
        out.write(new byte[]{5, (byte) (noAuth ? 0 : 255)});
        out.flush();
        if (!noAuth) return;
        int version = in.readUnsignedByte(), command = in.readUnsignedByte(), reserved = in.readUnsignedByte();
        int type = in.readUnsignedByte();
        if (version != 5 || reserved != 0) { socksReply(out, 1); return; }
        if (command != 1) { socksReply(out, 7); return; } // TCP CONNECT only, no UDP/BIND.
        String host;
        if (type == 1 || type == 4) {
            byte[] address = new byte[type == 1 ? 4 : 16];
            in.readFully(address);
            host = InetAddress.getByAddress(address).getHostAddress();
        } else if (type == 3) {
            int length = in.readUnsignedByte();
            if (length == 0) { socksReply(out, 8); return; }
            byte[] address = new byte[length];
            in.readFully(address);
            for (byte b : address) if ((b & 255) < 33 || (b & 255) > 126) { socksReply(out, 8); return; }
            host = new String(address, StandardCharsets.US_ASCII);
        } else { socksReply(out, 8); return; }
        int port = in.readUnsignedShort();
        Socket upstream;
        try { upstream = connect(host, port); }
        catch (IOException e) { socksReply(out, 4); throw e; }
        try {
            socksReply(out, 0);
            tunnel(client, upstream);
        } finally { forget(upstream); }
    }

    private static void socksReply(OutputStream out, int code) throws IOException {
        out.write(new byte[]{5, (byte) code, 0, 1, 0, 0, 0, 0, 0, 0});
        out.flush();
    }

    private void http(Socket client) throws IOException {
        InputStream in = client.getInputStream();
        OutputStream out = client.getOutputStream();
        String[] lines;
        try { lines = readHeader(in).split("\r\n"); }
        catch (IOException e) { httpError(out, 400, "Bad Request"); throw e; }
        String[] request = lines[0].split(" ", -1);
        if (request.length != 3 || !(request[2].equals("HTTP/1.1") || request[2].equals("HTTP/1.0"))) {
            httpError(out, 400, "Bad Request"); return;
        }
        Map<String, String> headers = new LinkedHashMap<>();
        try {
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon < 1) throw new IOException();
                String name = lines[i].substring(0, colon).toLowerCase(Locale.ROOT);
                if (!name.matches("[!#$%&'*+.^_`|~0-9a-z-]+")) throw new IOException();
                String value = lines[i].substring(colon + 1).trim();
                if (headers.containsKey(name) && (name.equals("content-length") || name.equals("host") || name.equals("transfer-encoding"))) throw new IOException();
                headers.merge(name, value, (a, b) -> a + ", " + b);
            }
        } catch (IOException e) { httpError(out, 400, "Bad Request"); return; }
        if (headers.containsKey("transfer-encoding")) { httpError(out, 501, "Transfer Encoding Not Supported"); return; }
        if (headers.containsKey("expect")) { httpError(out, 417, "Expectation Failed"); return; }
        long length;
        try {
            String value = headers.getOrDefault("content-length", "0");
            if (!value.matches("[0-9]+")) throw new NumberFormatException();
            length = Long.parseLong(value);
        } catch (NumberFormatException e) { httpError(out, 400, "Bad Request"); return; }
        boolean isConnect = request[0].equals("CONNECT");
        URI uri;
        try {
            uri = new URI(isConnect ? "http://" + request[1] : request[1]);
            if (!"http".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null) throw new URISyntaxException("", "Invalid target");
            if (isConnect && (uri.getPort() < 1 || (uri.getRawPath() != null && !uri.getRawPath().isEmpty()) || uri.getRawQuery() != null || length != 0)) throw new URISyntaxException("", "Invalid CONNECT");
            if (!isConnect && !request[0].matches("GET|HEAD|POST|PUT|DELETE|OPTIONS|PATCH")) { httpError(out, 405, "Method Not Allowed"); return; }
            if (uri.getPort() > 65535) throw new URISyntaxException("", "Invalid port");
        } catch (URISyntaxException e) { httpError(out, 400, "Bad Request"); return; }
        Socket upstream;
        try { upstream = connect(uri.getHost(), uri.getPort() < 0 ? 80 : uri.getPort()); }
        catch (IOException e) { httpError(out, 502, "Bad Gateway"); throw e; }
        try {
            if (isConnect) {
                out.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
                tunnel(client, upstream);
            } else {
                String path = uri.getRawPath();
                if (path == null || path.isEmpty()) path = "/";
                if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
                Set<String> remove = new HashSet<>(Arrays.asList("host", "connection", "proxy-connection", "proxy-authorization", "keep-alive", "upgrade", "te", "trailer"));
                for (String token : headers.getOrDefault("connection", "").split(",")) remove.add(token.trim().toLowerCase(Locale.ROOT));
                StringBuilder head = new StringBuilder(request[0] + " " + path + " HTTP/1.1\r\nHost: " + uri.getRawAuthority() + "\r\nConnection: close\r\n");
                for (Map.Entry<String, String> header : headers.entrySet()) {
                    if (!remove.contains(header.getKey())) head.append(header.getKey()).append(": ").append(header.getValue()).append("\r\n");
                }
                // Content-Length is framing, even if an invalid Connection header named it.
                if (remove.contains("content-length") && headers.containsKey("content-length")) head.append("Content-Length: ").append(length).append("\r\n");
                head.append("\r\n");
                upstream.getOutputStream().write(head.toString().getBytes(StandardCharsets.ISO_8859_1));
                upstream.getOutputStream().flush();
                client.setSoTimeout(config.idleTimeoutMillis);
                final long bodyLength = length;
                Future<?> body = workers.submit(() -> {
                    try { copy(in, upstream.getOutputStream(), bodyLength, uploaded); upstream.shutdownOutput(); }
                    catch (IOException e) { forget(upstream); }
                });
                try { copy(upstream.getInputStream(), out, Long.MAX_VALUE, downloaded); }
                finally { forget(client); forget(upstream); body.cancel(true); }
            }
        } finally { forget(upstream); }
    }

    private static String readHeader(InputStream in) throws IOException {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        int last = 0;
        while (data.size() < 32768) {
            int b = in.read();
            if (b < 0 || (b < 32 && b != 9 && b != 10 && b != 13) || b == 127) throw new IOException("Invalid HTTP header");
            data.write(b);
            last = (last << 8) | b;
            if (last == 0x0d0a0d0a) {
                String result = data.toString(StandardCharsets.ISO_8859_1.name());
                if (result.replace("\r\n", "").contains("\n") || result.replace("\r\n", "").contains("\r")) throw new IOException("Invalid newlines");
                return result.substring(0, result.length() - 4);
            }
        }
        throw new IOException("Header too large");
    }

    private static void httpError(OutputStream out, int status, String reason) throws IOException {
        out.write(("HTTP/1.1 " + status + " " + reason + "\r\nConnection: close\r\nContent-Length: 0\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.flush();
    }

    private void tunnel(Socket client, Socket upstream) throws IOException {
        client.setSoTimeout(config.idleTimeoutMillis);
        Future<?> upload = workers.submit(() -> {
            try { copy(client.getInputStream(), upstream.getOutputStream(), Long.MAX_VALUE, uploaded); upstream.shutdownOutput(); }
            catch (IOException e) { forget(upstream); }
        });
        try { copy(upstream.getInputStream(), client.getOutputStream(), Long.MAX_VALUE, downloaded); }
        finally { forget(client); forget(upstream); upload.cancel(true); }
    }

    private static void copy(InputStream in, OutputStream out, long limit, AtomicLong count) throws IOException {
        byte[] buffer = new byte[16384];
        long remaining = limit;
        while (remaining > 0) {
            int n = in.read(buffer, 0, (int) Math.min(buffer.length, remaining));
            if (n < 0) {
                if (limit != Long.MAX_VALUE) throw new EOFException("Incomplete request body");
                break;
            }
            out.write(buffer, 0, n);
            out.flush();
            count.addAndGet(n);
            remaining -= n;
        }
    }

    public int activeConnections() { return active.get(); }
    public long uploadedBytes() { return uploaded.get(); }
    public long downloadedBytes() { return downloaded.get(); }
    public long completedConnections() { return completed.get(); }
    public long failedConnections() { return failed.get(); }
    public boolean isRunning() { return !closed.get(); }

    @Override public void close() {
        if (!closed.compareAndSet(false, true)) return;
        for (ServerSocket listener : listeners) try { listener.close(); } catch (IOException ignored) { }
        for (Socket socket : sockets) forget(socket);
        workers.shutdownNow();
    }
}
