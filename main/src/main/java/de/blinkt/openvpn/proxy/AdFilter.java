package de.blinkt.openvpn.proxy;

import java.util.ArrayList;
import java.util.List;

/** Stable names are stored in the service preferences and passed over Binder. */
public enum AdFilter {
    OFF, LOCAL, STANDARD, FAMILY;

    public boolean usesDns() { return this == STANDARD || this == FAMILY; }

    /** Public AdGuard DNS, https://adguard-dns.io/en/public-dns.html */
    public List<String> servers(boolean ipv4, boolean ipv6) {
        List<String> result = new ArrayList<>();
        if (!usesDns()) return result;
        if (ipv4) result.add(this == FAMILY ? "94.140.14.15" : "94.140.14.14");
        if (ipv6) result.add(this == FAMILY ? "2a10:50c0::bad1:ff" : "2a10:50c0::ad1:ff");
        if (ipv4) result.add(this == FAMILY ? "94.140.15.16" : "94.140.15.15");
        if (ipv6) result.add(this == FAMILY ? "2a10:50c0::bad2:ff" : "2a10:50c0::ad2:ff");
        return result;
    }
}
