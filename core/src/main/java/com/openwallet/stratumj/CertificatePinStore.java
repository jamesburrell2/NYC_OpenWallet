package com.openwallet.stratumj;

/** Remembers how a server that may use a self-signed certificate identified itself. Must be thread safe. */
public interface CertificatePinStore {
    /** Returns the stored value for the server, or null if it was never seen. */
    String get(String hostPort);

    void put(String hostPort, String value);
}
