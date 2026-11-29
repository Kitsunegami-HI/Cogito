package dev.cogito.link;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.HexFormat;

/**
 * Trust for a server that uses its own certificate: exactly one certificate, named by the SHA-256 of its DER bytes, and
 * nothing else. The fingerprint is the whole check, so the host name in the certificate need not match the address:
 * self-made certificates for a home server or a Tailscale address rarely do.
 */
final class Pinning {
    private Pinning() {}

    /**
     * The server's certificate is not the pinned one. Unlike other TLS failures, trying again will not help, so the
     * link looks for this in the cause chain and stops until the settings change.
     */
    static final class Mismatch extends CertificateException {
        Mismatch(String message) {
            super(message);
        }
    }

    /**
     * @param sha256Hex 64 hex digits, colons allowed
     * @throws IllegalArgumentException when it is not a SHA-256 fingerprint
     */
    static SSLContext context(String sha256Hex) throws GeneralSecurityException {
        byte[] expected;
        try {
            expected = HexFormat.of().parseHex(sha256Hex.strip().toLowerCase().replace(":", ""));
        } catch (IllegalArgumentException e) {
            expected = null;
        }
        if (expected == null || expected.length != 32) {
            throw new IllegalArgumentException("a SHA-256 fingerprint is 64 hex digits");
        }
        byte[] pin = expected;
        // The extended interface: with the plain one, the TLS layer would add its own host name check on top.
        TrustManager pinned = new X509ExtendedTrustManager() {
            private void check(X509Certificate[] chain) throws CertificateException {
                if (chain == null || chain.length == 0) {
                    throw new CertificateException("the server sent no certificate");
                }
                byte[] actual;
                try {
                    actual = MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded());
                } catch (GeneralSecurityException e) {
                    throw new CertificateException(e);
                }
                if (!MessageDigest.isEqual(actual, pin)) {
                    throw new Mismatch("the server's certificate is not the pinned one (it has SHA-256 "
                            + HexFormat.of().formatHex(actual) + ")");
                }
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                check(chain);
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
                check(chain);
            }

            @Override
            public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
                check(chain);
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType) throws CertificateException {
                throw new CertificateException("not a server");
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
                throw new CertificateException("not a server");
            }

            @Override
            public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
                throw new CertificateException("not a server");
            }

            @Override
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, new TrustManager[] {pinned}, null);
        return context;
    }
}
