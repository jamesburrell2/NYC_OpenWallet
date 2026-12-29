package com.openwallet.stratumj;

import org.junit.After;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.List;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

import static org.junit.Assert.*;

/** Runs real TLS handshakes on localhost, with throwaway keys generated for each run. */
public class TlsConnectorTest {
    private static final char[] PASS = "throwaway".toCharArray();

    @ClassRule public static TemporaryFolder folder = new TemporaryFolder();
    private static KeyStore localhostA, localhostB, otherHost;

    private final List<SSLServerSocket> servers = new ArrayList<>();
    private final CertificatePinStore pins = new TlsConnector.InMemoryPinStore();

    @BeforeClass
    public static void createKeys() throws Exception {
        localhostA = generate("a", "localhost");
        localhostB = generate("b", "localhost");
        otherHost = generate("c", "other.example");
    }

    @After
    public void stopServers() throws IOException {
        for (SSLServerSocket s : servers) s.close();
    }

    @Test
    public void acceptsTrustedCertificate() throws Exception {
        connector(localhostA).connect(strict(serve(localhostA))).close();
    }

    @Test(expected = SSLException.class)
    public void strictServerRejectsUntrustedCertificate() throws Exception {
        connector(localhostB).connect(strict(serve(localhostA)));
    }

    @Test(expected = SSLException.class)
    public void strictServerRejectsTrustedCertificateForAnotherHost() throws Exception {
        connector(otherHost).connect(strict(serve(otherHost)));
    }

    @Test(expected = SSLException.class)
    public void defaultConnectorRejectsSelfSignedCertificate() throws Exception {
        TlsConnector.createDefault().connect(strict(serve(localhostA)));
    }

    @Test
    public void selfSignedServerIsRememberedAndAcceptedAgain() throws Exception {
        int port = serve(localhostA);
        connector(localhostB).connect(selfSigned(port)).close();
        String pinned = pins.get("localhost:" + port);
        assertNotNull(pinned);
        connector(localhostB).connect(selfSigned(port)).close();
        assertEquals(pinned, pins.get("localhost:" + port));
    }

    @Test
    public void selfSignedServerWithChangedCertificateIsRejected() throws Exception {
        int port = serve(localhostA);
        connector(otherHost).connect(selfSigned(port)).close();
        String pinned = pins.get("localhost:" + port);
        servers.get(0).close();
        serve(localhostB, port);
        try {
            connector(otherHost).connect(selfSigned(port));
            fail("a different certificate must be rejected");
        } catch (SSLException expected) { }
        assertEquals("the rejected certificate must not replace the pin",
                pinned, pins.get("localhost:" + port));
    }

    @Test
    public void verifiedServerCannotFallBackToSelfSigned() throws Exception {
        int port = serve(localhostA);
        connector(localhostA).connect(selfSigned(port)).close();
        assertEquals(TlsConnector.CA_VERIFIED, pins.get("localhost:" + port));
        servers.get(0).close();
        serve(localhostB, port);
        try {
            connector(localhostA).connect(selfSigned(port));
            fail("must not accept a self-signed certificate any more");
        } catch (SSLException expected) { }
    }

    private static ServerAddress strict(int port) { return new ServerAddress("localhost", port, true); }

    private static ServerAddress selfSigned(int port) {
        return ServerAddress.allowingSelfSigned("localhost", port);
    }

    private TlsConnector connector(KeyStore trusted) throws Exception {
        KeyStore trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("ca", trusted.getCertificate("k"));
        TrustManagerFactory tmf =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, tmf.getTrustManagers(), null);
        SSLSocketFactory factory = context.getSocketFactory();
        return new TlsConnector(factory, pins);
    }

    private int serve(KeyStore keys) throws Exception { return serve(keys, 0); }

    private int serve(KeyStore keys, int port) throws Exception {
        KeyManagerFactory kmf =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keys, PASS);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(kmf.getKeyManagers(), null, null);
        final SSLServerSocket server =
                (SSLServerSocket) context.getServerSocketFactory().createServerSocket(port);
        servers.add(server);
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                while (!server.isClosed()) {
                    try (SSLSocket socket = (SSLSocket) server.accept()) {
                        socket.startHandshake();
                        socket.getInputStream().read();
                    } catch (IOException ignored) { } // rejected handshakes are expected
                }
            }
        });
        thread.setDaemon(true);
        thread.start();
        return server.getLocalPort();
    }

    private static KeyStore generate(String name, String host) throws Exception {
        File file = new File(folder.getRoot(), name + ".p12");
        String keytool = System.getProperty("java.home") + File.separator + "bin"
                + File.separator + "keytool";
        Process process = new ProcessBuilder(keytool, "-genkeypair", "-alias", "k",
                "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "2",
                "-dname", "CN=" + host, "-ext", "san=dns:" + host, "-storetype", "PKCS12",
                "-keystore", file.getPath(), "-storepass", new String(PASS))
                .inheritIO().start();
        assertEquals("keytool failed", 0, process.waitFor());
        KeyStore keys = KeyStore.getInstance("PKCS12");
        try (InputStream in = new FileInputStream(file)) { keys.load(in, PASS); }
        return keys;
    }
}
