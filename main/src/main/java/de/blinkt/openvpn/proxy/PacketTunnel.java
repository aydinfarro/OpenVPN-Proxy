package de.blinkt.openvpn.proxy;

/** Calls are serialized by the service controller. The raw packet FD belongs to OpenVPN. */
final class PacketTunnel {
    static { System.loadLibrary("packet"); }
    static native int start(String local, String dns, int mtu);
    static native boolean listen(int socksPort, int httpPort, boolean filter);
    static native void stop(boolean closeTunnel);
    static native long stat(int counter);
}
