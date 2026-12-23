package com.musenative.noise;

import java.io.IOException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * The one TLS client configuration for HTTPS and WSS: the platform trust
 * store, with hostname verification. Counterpart of linux/src/musegadget/tls.py.
 *
 * tls.py refuses to connect at all while the system store still trusts a
 * COMPROMISED root, because on Linux the user can remove it. An Android app
 * cannot edit the system store (and Android 11's still ships "AAA Certificate
 * Services"), so here the compromised roots are instead left out of the trust
 * anchors this client uses: a chain that only validates through one of them is
 * rejected, everything else behaves as the platform store does. RETIRED roots
 * stay trusted and are only reported, as in tls.py.
 */
public final class Tls {
    private Tls() {}

    /** {name, certificate SHA-256, SubjectPublicKeyInfo SHA-256}; from tls.py. */
    static final String[][] COMPROMISED_ROOTS = {
        {"emSign ECC Root CA - G3",
            "86a1ecba089c4a8d3bbe2734c612ba341d813e043cf9e8a862cd5c57a36bbe6b",
            "8d417db2dd8bf5e3084d1e3f196d583849d81bdd4c00c70b9d39369e96b8c782"},
        {"Comodo AAA Services root",
            "d7a7a0fb5d7e2731d771e9484ebcdef71d5f0c3e0a2948782bc83ee0ea699ef4",
            "bd153ed7b0434f6886b17bce8bbe84ed340c7132d702a8f4fa318f756ecbd6f3"},
    };
    static final String[][] RETIRED_ROOTS = {
        {"emSign Root CA - C1",
            "125609aa301da0a249b97a8239cb6a34216f44dcac9f3954b14292f2e8c8608f",
            "b7408b4d2be0238ba37004dd34e276c6019bd2f24c9db7d4980f5f6c359a4bcc"},
        {"emSign ECC Root CA - C3",
            "bc4d809b15189d78db3e1d8cf4f9726a795da1643ca5f1358e1ddb0edc0d7eb3",
            "eabc185c4e82d942b1a5978ba3c0181487d6b3b9974e5c49f72f6d0bd9637150"},
    };

    public static final class TrustStoreException extends IOException {
        public TrustStoreException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private static SSLContext context;
    private static List<String> excluded = new ArrayList<String>();
    private static List<String> retired = new ArrayList<String>();

    static String sha256Hex(byte[] data) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder();
            for (byte b : d) sb.append(Character.forDigit((b >> 4) & 15, 16)).append(Character.forDigit(b & 15, 16));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String match(String[][] table, X509Certificate cert) {
        try {
            String certHash = sha256Hex(cert.getEncoded());
            String spkiHash = sha256Hex(cert.getPublicKey().getEncoded());
            for (String[] row : table) {
                if (row[1].equals(certHash) || row[2].equals(spkiHash)) return row[0];
            }
        } catch (java.security.cert.CertificateEncodingException e) {
            // A root that can't be encoded can't match a hash.
        }
        return null;
    }

    /** The compromised root this certificate is (by certificate or key hash), or null. */
    public static String compromisedName(X509Certificate cert) {
        return match(COMPROMISED_ROOTS, cert);
    }

    /** The retired root this certificate is, or null. */
    public static String retiredName(X509Certificate cert) {
        return match(RETIRED_ROOTS, cert);
    }

    static X509Certificate[] platformAnchors() throws Exception {
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init((KeyStore) null);
        List<X509Certificate> all = new ArrayList<X509Certificate>();
        for (TrustManager tm : tmf.getTrustManagers()) {
            if (tm instanceof X509TrustManager) {
                for (X509Certificate c : ((X509TrustManager) tm).getAcceptedIssuers()) all.add(c);
            }
        }
        return all.toArray(new X509Certificate[0]);
    }

    /** Trust anchors with the compromised roots left out; names of those left out go to {@code dropped}. */
    static KeyStore filteredAnchors(X509Certificate[] anchors, List<String> dropped, List<String> retiredFound)
        throws Exception {
        KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        int kept = 0;
        for (X509Certificate cert : anchors) {
            String bad = compromisedName(cert);
            if (bad != null) {
                if (!dropped.contains(bad)) dropped.add(bad);
                continue;
            }
            String old = retiredName(cert);
            if (old != null && !retiredFound.contains(old)) retiredFound.add(old);
            store.setCertificateEntry("anchor-" + kept++, cert);
        }
        if (kept == 0) throw new IllegalStateException("no trust anchors");
        return store;
    }

    private static synchronized SSLContext context() throws TrustStoreException {
        if (context == null) {
            try {
                List<String> dropped = new ArrayList<String>();
                List<String> retiredFound = new ArrayList<String>();
                KeyStore store = filteredAnchors(platformAnchors(), dropped, retiredFound);
                TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                tmf.init(store);
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(null, tmf.getTrustManagers(), null);
                excluded = dropped;
                retired = retiredFound;
                context = ctx;
            } catch (Exception e) {
                throw new TrustStoreException("can't read the system trust store", e);
            }
        }
        return context;
    }

    /** Socket factory over the filtered platform trust store. Use {@link #secure} on sockets made with it. */
    public static SSLSocketFactory socketFactory() throws TrustStoreException {
        return context().getSocketFactory();
    }

    /** Compromised roots found in the platform store and not used as anchors. */
    public static synchronized List<String> excludedRoots() throws TrustStoreException {
        context();
        return new ArrayList<String>(excluded);
    }

    /** Retired roots the platform store still trusts (a warning only). */
    public static synchronized List<String> retiredRootsTrusted() throws TrustStoreException {
        context();
        return new ArrayList<String>(retired);
    }

    /** Turns on hostname verification (SSLSocket does none by default). Call before the handshake. */
    public static void secure(SSLSocket socket) {
        SSLParameters params = socket.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");
        socket.setSSLParameters(params);
    }
}
