package de.blinkt.openvpn.proxy;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructTimeval;

import java.io.*;
import java.net.Socket;
import java.net.SocketException;

/** The packet pair carries raw IP to OpenVPN. Stream pairs carry individual proxy requests. */
final class PacketTunnel {
    static { System.loadLibrary("packet"); }
    static native int start(String local, String dns, int mtu);
    static native void stop();
    private static native int dial(String host, int port);

    static Socket connect(String host, int port) throws IOException {
        int fd = dial(host, port);
        if (fd < 0) throw new IOException("Destination unreachable through OpenVPN");
        return new Stream(ParcelFileDescriptor.adoptFd(fd));
    }

    private static final class Stream extends Socket {
        private final ParcelFileDescriptor owner;
        private final FileDescriptor fd;
        private final InputStream input;
        private final OutputStream output;

        Stream(ParcelFileDescriptor owner) {
            this.owner = owner;
            fd = owner.getFileDescriptor();
            input = new FileInputStream(fd);
            output = new FileOutputStream(fd);
        }
        @Override public InputStream getInputStream() { return input; }
        @Override public OutputStream getOutputStream() { return output; }
        @Override public void setTcpNoDelay(boolean enabled) { /* Unix stream */ }
        @Override public void setSoTimeout(int ms) throws SocketException {
            try {
                Os.setsockoptTimeval(fd, OsConstants.SOL_SOCKET, OsConstants.SO_RCVTIMEO,
                        StructTimeval.fromMillis(ms));
            } catch (ErrnoException e) { throw new SocketException(e.getMessage()); }
        }
        @Override public void shutdownOutput() throws IOException {
            try { Os.shutdown(fd, OsConstants.SHUT_WR); }
            catch (ErrnoException e) { throw new IOException(e); }
        }
        @Override public synchronized void close() throws IOException {
            if (!fd.valid()) return;
            try { Os.shutdown(fd, OsConstants.SHUT_RDWR); }
            catch (ErrnoException ignored) { /* peer already closed */ }
            finally { owner.close(); }
        }
    }
}
