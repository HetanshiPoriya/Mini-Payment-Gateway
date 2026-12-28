package com.tinypay.common.security;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Set;

/**
 * SSRF guard for merchant-supplied URLs: refuses anything that points inside our own network.
 * It runs when a URL is registered and again before every delivery, because DNS can change.
 */
public class UrlGuard {

    private final Set<String> allowedPrivateHosts;

    /** @param allowedPrivateHosts exact host names exempt from the check, for the local demo shop */
    public UrlGuard(Set<String> allowedPrivateHosts) {
        this.allowedPrivateHosts = allowedPrivateHosts;
    }

    /** @return null when the URL is safe to call, otherwise the reason it is not */
    public String problemWith(String url) {
        URI uri;
        try {
            uri = URI.create(url);
        } catch (IllegalArgumentException e) {
            return "is not a valid URL";
        }
        String host = uri.getHost();
        if (host == null || !("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))) {
            return "must be an http or https URL";
        }
        if (uri.getUserInfo() != null) {
            return "must not contain credentials";
        }
        if (uri.getPort() == 0 || uri.getPort() > 65_535) {
            return "has a port that does not exist";
        }
        if (allowedPrivateHosts.contains(host)) {
            return null;
        }
        try {
            for (InetAddress address : InetAddress.getAllByName(host)) {
                if (isInternal(address)) {
                    return "must not point to a private or internal address";
                }
            }
        } catch (UnknownHostException e) {
            return "has a host that cannot be resolved";
        }
        return null;
    }

    static boolean isInternal(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()
                || a.isSiteLocalAddress() || a.isMulticastAddress()) {
            return true;
        }
        byte[] b = a.getAddress();
        if (b.length == 4) {
            int first = b[0] & 0xff;
            int second = b[1] & 0xff;
            int third = b[2] & 0xff;
            return first == 0
                    || (first == 100 && second >= 64 && second <= 127) // carrier-grade NAT
                    || (first == 192 && second == 0 && third == 0) // protocol assignments, some cloud metadata
                    || (first == 198 && (second == 18 || second == 19)) // benchmarking
                    || first >= 240;
        }
        int first = b[0] & 0xff;
        boolean nat64 = first == 0x00 && (b[1] & 0xff) == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b;
        boolean sixToFour = first == 0x20 && (b[1] & 0xff) == 0x02;
        boolean teredo = first == 0x20 && (b[1] & 0xff) == 0x01 && b[2] == 0 && b[3] == 0;
        boolean ipv4Compatible = true; // ::a.b.c.d
        for (int i = 0; i < 12; i++) {
            ipv4Compatible &= b[i] == 0;
        }
        // fc00::/7, and forms that embed an IPv4 address
        return (first & 0xfe) == 0xfc || nat64 || sixToFour || teredo || ipv4Compatible;
    }
}
