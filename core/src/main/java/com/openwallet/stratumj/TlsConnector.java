package com.openwallet.stratumj;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.concurrent.ConcurrentHashMap;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * Opens authenticated TLS connections to Electrum servers.
 *
 * Every server is first checked the way a browser does it: the certificate must chain to a
 * certificate authority the device trusts and must match the host name. The wallet does not verify
 * merkle proofs, so the server's identity is what protects balances and history from being forged.
 *
 * Many public Electrum servers use self-signed certificates. For addresses that explicitly allow it
 * ({@link ServerAddress#isSelfSignedAllowed()}), the certificate seen on the first connection is
 * remembered and every later connection must present the same one. A server that has once passed the
 * certificate authority check can't fall back to a self-signed certificate.
 */
final class TlsConnector {
    private static final Logger log = LoggerFactory.getLogger(TlsConnector.class);

    /** Stored instead of a fingerprint once a server passed the certificate authority check. */
    static final String CA_VERIFIED = "ca";

    private static volatile CertificatePinStore defaultPinStore = new InMemoryPinStore();

    private final SSLSocketFactory verifyingFactory;
    private final CertificatePinStore pins;

    TlsConnector(SSLSocketFactory verifyingFactory, CertificatePinStore pins) {
        this.verifyingFactory = verifyingFactory;
        this.pins = pins;
    }

    static TlsConnector createDefault() throws GeneralSecurityException {
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, null, null); // null trust managers: the device's own trust store
        return new TlsConnector(context.getSocketFactory(), defaultPinStore);
    }

    static void setDefaultPinStore(CertificatePinStore store) {
        if (store == null) throw new IllegalArgumentException("store is null");
        defaultPinStore = store;
    }

    SSLSocket connect(ServerAddress address) throws IOException {
        String key = address.getHost() + ":" + address.getPort();
        try {
            SSLSocket socket = handshake(verifyingFactory, address, true);
            if (address.isSelfSignedAllowed()) pins.put(key, CA_VERIFIED);
            return socket;
        } catch (SSLException e) {
            if (!address.isSelfSignedAllowed()) {
                log.warn("Rejected the TLS certificate of {}: {}", key, e.getMessage());
                throw e;
            }
        }

        String pinned = pins.get(key);
        if (CA_VERIFIED.equals(pinned)) {
            log.warn("Rejected {}: it used to have a verifiable certificate and no longer does", key);
            throw new SSLException("Server certificate can no longer be verified: " + key);
        }

        PinningTrustManager trustManager = new PinningTrustManager(pinned);
        SSLSocket socket;
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[]{trustManager}, new SecureRandom());
            socket = handshake(context.getSocketFactory(), address, false);
        } catch (GeneralSecurityException e) {
            throw new IOException("Failed to create TLS socket", e);
        } catch (SSLException e) {
            log.warn("Rejected the self-signed TLS certificate of {}: {}", key, e.getMessage());
            throw e;
        }
        if (pinned == null) {
            // Only after the handshake, which proves the server holds the certificate's key.
            pins.put(key, trustManager.seen);
            log.info("Remembering the self-signed TLS certificate of {}: {}", key, trustManager.seen);
        }
        return socket;
    }

    private static SSLSocket handshake(SSLSocketFactory factory, ServerAddress address,
                                       boolean verifyHostname) throws IOException {
        SSLSocket socket = (SSLSocket) factory.createSocket(address.getHost(), address.getPort());
        try {
            socket.setEnabledProtocols(new String[]{"TLSv1.2", "TLSv1.3"});
            if (verifyHostname) {
                SSLParameters parameters = socket.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                socket.setSSLParameters(parameters);
            }
            socket.startHandshake();
            return socket;
        } catch (IOException | RuntimeException e) {
            try { socket.close(); } catch (IOException ignored) { }
            throw e;
        }
    }

    static String fingerprint(X509Certificate certificate) throws CertificateException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format("%02x", b & 0xff));
            return hex.toString();
        } catch (GeneralSecurityException e) {
            throw new CertificateException(e);
        }
    }

    /** Accepts exactly the pinned certificate, or records the certificate if none is pinned yet. */
    private static final class PinningTrustManager implements X509TrustManager {
        private final String pinned;
        private volatile String seen;

        PinningTrustManager(String pinned) { this.pinned = pinned; }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            throw new CertificateException("Client certificates are not supported");
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType)
                throws CertificateException {
            if (chain == null || chain.length == 0) throw new CertificateException("No certificate");
            String actual = fingerprint(chain[0]);
            if (pinned != null && !pinned.equals(actual)) {
                throw new CertificateException("The server's certificate changed");
            }
            seen = actual;
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
    }

    static final class InMemoryPinStore implements CertificatePinStore {
        private final ConcurrentHashMap<String, String> values = new ConcurrentHashMap<>();
        @Override public String get(String hostPort) { return values.get(hostPort); }
        @Override public void put(String hostPort, String value) { values.put(hostPort, value); }
    }
}
