package dev.dubbox.transport;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/** 从 PEM 加载证书/私钥并构建 mTLS 所需的 SSLContext（仅 JDK API）。 */
public final class Pem {
    private static final char[] PW = "bench".toCharArray();

    private Pem() {}

public static X509Certificate[] certs(String path) throws Exception {
        String s = Files.readString(Path.of(path));
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        List<X509Certificate> out = new ArrayList<>();
        int i = 0;
        while (true) {
            int b = s.indexOf("-----BEGIN CERTIFICATE-----", i);
            if (b < 0) break;
            int e = s.indexOf("-----END CERTIFICATE-----", b);
            String body = s.substring(b + "-----BEGIN CERTIFICATE-----".length(), e).replaceAll("\\s", "");
            out.add((X509Certificate) cf.generateCertificate(new java.io.ByteArrayInputStream(Base64.getDecoder().decode(body))));
            i = e + 25;
        }
        if (out.isEmpty()) throw new IllegalArgumentException("no certificate in " + path);
        return out.toArray(new X509Certificate[0]);
    }

public static PrivateKey key(String path) throws Exception {
        String s = Files.readString(Path.of(path));
        int b = s.indexOf("-----BEGIN PRIVATE KEY-----");
        if (b < 0) throw new IllegalArgumentException("expect PKCS#8 PRIVATE KEY in " + path);
        int e = s.indexOf("-----END PRIVATE KEY-----", b);
        String body = s.substring(b + "-----BEGIN PRIVATE KEY-----".length(), e).replaceAll("\\s", "");
        byte[] der = Base64.getDecoder().decode(body);
        return KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(der));
    }

public static SSLContext context(String cert, String key, String ca) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(null, null);
        ks.setKeyEntry("key", key(key), PW, certs(cert));
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, PW);

        KeyStore ts = KeyStore.getInstance("PKCS12");
        ts.load(null, null);
        int i = 0;
        for (X509Certificate c : certs(ca)) ts.setCertificateEntry("ca" + (i++), c);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(ts);

        SSLContext ctx = SSLContext.getInstance("TLSv1.3");
        ctx.init(kmf.getKeyManagers(), tmf.getTrustManagers(), null);
        return ctx;
    }
}
