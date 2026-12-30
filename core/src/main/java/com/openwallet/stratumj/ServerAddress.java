package com.openwallet.stratumj;

/**
 * @author John L. Jegutanis
 */
final public class ServerAddress {
    final private String host;
    final private int port;
    final private boolean useTls;
    final private boolean selfSignedAllowed;

    public ServerAddress(String host, int port) {
        this(host, port, false);
    }

    public ServerAddress(String host, int port, boolean useTls) {
        this(host, port, useTls, false);
    }

    /**
     * A TLS server that may use a self-signed certificate: the first certificate it presents is
     * remembered and required from then on. Use the other constructors for a server whose
     * certificate comes from a certificate authority.
     */
    public static ServerAddress allowingSelfSigned(String host, int port) {
        return new ServerAddress(host, port, true, true);
    }

    private ServerAddress(String host, int port, boolean useTls, boolean selfSignedAllowed) {
        this.host = host;
        this.port = port;
        this.useTls = useTls;
        this.selfSignedAllowed = selfSignedAllowed;
    }

    public String getHost() {
        return host;
    }

    public int getPort() {
        return port;
    }

    public boolean isUseTls() {
        return useTls;
    }

    public boolean isSelfSignedAllowed() {
        return selfSignedAllowed;
    }

    @Override
    public String toString() {
        return "ServerAddress{" +
                "host='" + host + '\'' +
                ", port=" + port +
                ", useTls=" + useTls +
                '}';
    }
}
