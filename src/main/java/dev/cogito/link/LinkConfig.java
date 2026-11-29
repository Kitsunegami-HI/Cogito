package dev.cogito.link;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;

/**
 * Where to connect and as whom. The token is a secret: {@link #toString()} leaves it out, and nothing here logs it or
 * quotes it in a message.
 *
 * @param url              ws:// or wss://
 * @param certSha256       a pinned server certificate, as lowercase hex of the SHA-256 of its DER bytes; blank trusts
 *                         the runtime's usual certificate authorities instead
 * @param allowInsecureLan lets ws:// reach private and Tailscale addresses, not only this machine
 */
public record LinkConfig(String url, String token, String instanceId, String userAgent, String certSha256,
                         boolean allowInsecureLan) {

    /**
     * Why this configuration can never work as it is, or null: what only a change of the settings fixes. Quick, and
     * without the network; for ws://, {@link #addressProblem()} checks where the name leads, before every attempt.
     */
    public String problem() {
        URI uri;
        try {
            uri = URI.create(url.strip());
        } catch (IllegalArgumentException | NullPointerException e) {
            return "the address is not a valid URL";
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase();
        if (!scheme.equals("ws") && !scheme.equals("wss")) {
            return "the address must start with ws:// or wss://";
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            return "the address has no host";
        }
        if (uri.getHost().endsWith(".")) {
            return "the address's host must not end with a dot";
        }
        if (uri.getPort() != -1 && (uri.getPort() < 1 || uri.getPort() > 65535)) {
            return "the address's port must be from 1 to 65535";
        }
        if (uri.getRawFragment() != null) {
            return "the address must not have a # part";
        }
        if (token == null || token.isBlank()) {
            return "no token is set";
        }
        // Never quote the token: the message goes to the log and the settings screen.
        if (!headerSafe(token)) {
            return "the token has a character that cannot be sent in a request header (a space, an invisible or a"
                    + " full-width character); paste it again";
        }
        if (instanceId == null || instanceId.isEmpty() || !headerSafe(instanceId)) {
            return "the instance id is missing or has a character that cannot be sent in a request header";
        }
        return null;
    }

    /**
     * For ws://, which carries the token and every frame in the clear: why the addresses the host name leads to may not
     * be used, or null. Only this machine is allowed, or with allowInsecureLan a private network as well; wss:// is
     * never refused here. Looks the name up, so call it off the client thread, and again before every attempt.
     *
     * @throws UnknownHostException when the name cannot be resolved now, which may pass (the network is not up yet)
     */
    public String addressProblem() throws UnknownHostException {
        URI uri = uri();
        if (!"ws".equalsIgnoreCase(uri.getScheme())) {
            return null;
        }
        for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
            if (address.isLoopbackAddress()) {
                continue;
            }
            if (!allowInsecureLan || !isPrivate(address)) {
                return allowInsecureLan ? "ws:// is only allowed to this machine and private networks; use wss://"
                        : "ws:// is only allowed to this machine; use wss://, or allow insecure LAN in the settings";
            }
        }
        return null;
    }

    public URI uri() {
        return URI.create(url.strip());
    }

    /** The host alone, for showing where the link goes. */
    public String host() {
        try {
            String host = uri().getHost();
            return host == null ? "" : host;
        } catch (IllegalArgumentException | NullPointerException e) {
            return "";
        }
    }

    /** Visible ASCII only, 0x21 to 0x7E: what a Bearer token (RFC 6750) and the instance id may hold. */
    static boolean headerSafe(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x21 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    /**
     * The ranges ws:// may reach with allowInsecureLan, besides loopback (127.0.0.0/8, ::1): IPv4 private
     * 10.0.0.0/8, 172.16.0.0/12 and 192.168.0.0/16, the Tailscale range 100.64.0.0/10, link-local 169.254.0.0/16 and
     * fe80::/10, IPv6 unique-local fc00::/7, and the old IPv6 site-local fec0::/10.
     */
    static boolean isPrivate(InetAddress address) {
        if (address.isSiteLocalAddress() || address.isLinkLocalAddress()) {
            return true;
        }
        byte[] b = address.getAddress();
        if (b.length == 4) {
            int first = b[0] & 0xFF;
            int second = b[1] & 0xFF;
            return first == 100 && second >= 64 && second <= 127;
        }
        return b.length == 16 && (b[0] & 0xFE) == 0xFC;
    }

    @Override
    public String toString() {
        return "LinkConfig[" + url + ", instance=" + instanceId + ", pinned=" + !(certSha256 == null || certSha256.isBlank())
                + ", insecureLan=" + allowInsecureLan + "]";
    }
}
