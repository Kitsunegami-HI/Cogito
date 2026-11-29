package dev.cogito.link;

import java.net.URI;
import java.util.Locale;

/**
 * Where to connect and as whom. The token is a secret: {@link #toString()} leaves it out, and nothing here logs it or
 * quotes it in a message.
 *
 * @param url        ws:// or wss://, to any address: ws:// beyond this machine is the person's choice, which the settings
 *                   screen and the overlay point out ({@link #plaintextRemote(String)}) but never refuse
 * @param certSha256 a pinned server certificate, as lowercase hex of the SHA-256 of its DER bytes; blank trusts the
 *                   runtime's usual certificate authorities instead
 */
public record LinkConfig(String url, String token, String instanceId, String userAgent, String certSha256) {

    /**
     * Why this configuration can never work as it is, or null: what only a change of the settings fixes. Quick, and
     * without the network.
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
        // No token is allowed: the request then carries no Authorization header, for a server that asks for none.
        // Never quote the token: the message goes to the log and the settings screen.
        if (token != null && !token.isBlank() && !headerSafe(token)) {
            return "the token has a character that cannot be sent in a request header (a space, an invisible or a"
                    + " full-width character); paste it again";
        }
        if (instanceId == null || instanceId.isEmpty() || !headerSafe(instanceId)) {
            return "the instance id is missing or has a character that cannot be sent in a request header";
        }
        return null;
    }

    /**
     * Whether this address is ws:// to somewhere other than this machine, so that the token and every message cross the
     * network unencrypted. Allowed all the same, as the person's choice; this only decides when to say so. Judged from
     * the address as written, without a lookup: localhost, 127.x.x.x and ::1 count as this machine.
     */
    public static boolean plaintextRemote(String url) {
        URI uri;
        try {
            uri = URI.create(url.strip());
        } catch (IllegalArgumentException | NullPointerException e) {
            return false;
        }
        if (!"ws".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null) {
            return false;
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        boolean local = host.equals("localhost") || host.endsWith(".localhost") || host.equals("::1")
                || host.equals("0:0:0:0:0:0:0:1") || host.matches("127(\\.\\d{1,3}){3}");
        return !local;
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

    @Override
    public String toString() {
        return "LinkConfig[" + url + ", instance=" + instanceId + ", pinned=" + !(certSha256 == null || certSha256.isBlank())
                + "]";
    }
}
