package io.github.shikharsinha7.ledgercore.webhooks;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Optional;

/**
 * Which webhook URLs LedgerCore will call. A tenant chooses the URL and LedgerCore makes the request, so without a
 * check a tenant could point it inside our own network (the database, the admin endpoints, a cloud provider's metadata
 * address 169.254.169.254) and have the server call it for them: server-side request forgery (SSRF).
 *
 * <p>Allowed: {@code http} or {@code https}, a host, no user name or password, and every address the host resolves to
 * public. Refused: loopback, private (10/8, 172.16/12, 192.168/16, fc00::/7), link-local (169.254/16, fe80::/10),
 * shared (100.64/10), "this network" (0/8), any-local and multicast; IPv4 inside IPv6 (::a.b.c.d, ::ffff:a.b.c.d,
 * 64:ff9b::a.b.c.d) is judged as the IPv4 address it carries.
 *
 * <p>The URL is checked when it's registered and again before every delivery, because what a name resolves to can
 * change. What's left: the HTTP client resolves the name once more when it connects, so a name that switches to a
 * private address in between (DNS rebinding) gets through. Closing that needs the connection pinned to the checked
 * address, or an egress proxy that refuses private addresses, which is how a production deployment would do it.
 *
 * <p>{@code allowLoopback} exists for the tests, whose receiver listens on 127.0.0.1. Never in production.
 */
public final class WebhookUrls {

    private final boolean allowLoopback;

    public WebhookUrls(boolean allowLoopback) {
        this.allowLoopback = allowLoopback;
    }

    /** Why this URL may not be called, or empty when it may. */
    public Optional<String> refusal(String url) {
        URI uri;
        try {
            uri = new URI(url);
        } catch (URISyntaxException e) {
            return Optional.of("is not a valid URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return Optional.of("must start with http:// or https://");
        }
        if (uri.getHost() == null || uri.getHost().isEmpty()) {
            return Optional.of("has no host");
        }
        if (uri.getRawUserInfo() != null) {
            return Optional.of("must not contain a user name or password");
        }
        InetAddress[] addresses;
        try {
            addresses = InetAddress.getAllByName(uri.getHost());
        } catch (UnknownHostException e) {
            return Optional.of("has a host that doesn't resolve");
        }
        for (InetAddress address : addresses) {
            if (!isPublic(address)) {
                return Optional.of("resolves to " + address.getHostAddress() + ", which is not a public address");
            }
        }
        return Optional.empty();
    }

    private boolean isPublic(InetAddress address) {
        if (address.isLoopbackAddress()) {
            return allowLoopback;
        }
        if (address.isAnyLocalAddress()) {
            return false;
        }
        if (address instanceof Inet6Address v6 && isIpv4Inside(v6)) {
            byte[] b = v6.getAddress();
            try {
                return isPublic(InetAddress.getByAddress(new byte[] {b[12], b[13], b[14], b[15]}));
            } catch (UnknownHostException impossible) {
                return false;
            }
        }
        if (address.isAnyLocalAddress() || address.isLinkLocalAddress() || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return false;
        }
        byte[] b = address.getAddress();
        if (address instanceof Inet4Address) {
            int first = b[0] & 0xff;
            int second = b[1] & 0xff;
            boolean thisNetwork = first == 0;
            boolean shared = first == 100 && second >= 64 && second <= 127;   // 100.64.0.0/10, carrier-grade NAT
            return !thisNetwork && !shared;
        }
        boolean uniqueLocal = (b[0] & 0xfe) == 0xfc;   // fc00::/7, IPv6's private range
        return !uniqueLocal;
    }

    /**
     * An IPv6 address that carries an IPv4 address in its last 4 bytes and can reach it: ::a.b.c.d (IPv4-compatible),
     * ::ffff:a.b.c.d (IPv4-mapped; Java usually hands these over as IPv4 already) and 64:ff9b::a.b.c.d (NAT64, where a
     * gateway translates it to the IPv4 address).
     */
    private static boolean isIpv4Inside(Inet6Address v6) {
        byte[] b = v6.getAddress();
        boolean nat64 = (b[0] & 0xff) == 0x00 && (b[1] & 0xff) == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b
                && allZero(b, 4, 12);
        boolean mapped = allZero(b, 0, 10) && (b[10] & 0xff) == 0xff && (b[11] & 0xff) == 0xff;
        boolean compatible = allZero(b, 0, 12);   // :: and ::1 never get here: any-local and loopback come first
        return nat64 || mapped || compatible;
    }

    private static boolean allZero(byte[] bytes, int from, int to) {
        for (int i = from; i < to; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return true;
    }
}
