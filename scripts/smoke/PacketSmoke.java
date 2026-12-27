package de.blinkt.openvpn.proxy;

import android.os.ParcelFileDescriptor;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

/** Run on a test emulator via scripts/smoke/packet.sh. No external connection. */
public final class PacketSmoke {
    public static void main(String[] args) throws Exception {
        int fd = PacketTunnel.start("10.33.0.2", "10.33.0.1", 1500);
        if (fd < 0) throw new AssertionError("packet socket");
        try (ParcelFileDescriptor packets = ParcelFileDescriptor.adoptFd(fd)) {
            if (!PacketTunnel.listen(30980, 30981, true)) throw new AssertionError("bind");
            try (Socket blocked = new Socket("127.0.0.1", 30981)) {
                blocked.setSoTimeout(5000);
                blocked.getOutputStream().write("CONNECT ads.doubleclick.net:443 HTTP/1.1\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                String reply = new java.io.BufferedReader(new java.io.InputStreamReader(
                        blocked.getInputStream(), StandardCharsets.US_ASCII)).readLine();
                if (reply == null || !reply.startsWith("HTTP/1.1 403") || PacketTunnel.stat(3) != 1)
                    throw new AssertionError("Local blocking or counter");
            }
            try (Socket socks = new Socket("127.0.0.1", 30980);
                 Socket http = new Socket("127.0.0.1", 30981)) {
                socks.setSoTimeout(5000);
                socks.getOutputStream().write(new byte[]{5, 1, 0});
                if (socks.getInputStream().read() != 5 || socks.getInputStream().read() != 0)
                    throw new AssertionError("SOCKS negotiation");
                http.getOutputStream().write("CONNECT example.org:443 HTTP/1.1\r\n\r\n"
                        .getBytes(StandardCharsets.US_ASCII));
                byte[] packet = new byte[1500];
                boolean dns = false;
                for (int i = 0; i < 100; i++) {
                    try {
                        int n = Os.read(packets.getFileDescriptor(), packet, 0, packet.length);
                        if (n > 28 && packet[9] == 17 && packet[16] == 10 && packet[17] == 33 &&
                                packet[18] == 0 && packet[19] == 1 && packet[23] == 53) {
                            dns = true;
                            break;
                        }
                    } catch (ErrnoException e) {
                        if (e.errno != OsConstants.EAGAIN) throw e;
                    }
                    Thread.sleep(100);
                }
                if (!dns || PacketTunnel.stat(0) != 2) throw new AssertionError("DNS or session count");
                PacketTunnel.stop(false);
                if (socks.getInputStream().read() != -1) throw new AssertionError("session survived stop");
                if (!PacketTunnel.listen(30980, 30981, true)) throw new AssertionError("restart");
            }
        } finally {
            PacketTunnel.stop(true);
        }
        System.out.println("PASS: Rust JNI, local ad blocking, SOCKS, HTTP, tunnel DNS, counters, stop and restart");
    }
}
