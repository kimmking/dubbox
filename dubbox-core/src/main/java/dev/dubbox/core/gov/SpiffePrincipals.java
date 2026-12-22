package dev.dubbox.core.gov;

import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.Collection;
import java.util.List;
import javax.net.ssl.SSLSession;

/**
 * SPIFFE 身份提取：只读 mTLS 对端证书的 SAN URI（type 6，{@code spiffe://…}）。
 * 服务端不接受应用层 header 里的 principal（校验器已拒绝客户端自设），只信这里的结果。
 */
public final class SpiffePrincipals {
    private SpiffePrincipals() {}

    public static String principal(X509Certificate cert) {
        if (cert == null) return null;
        try {
            Collection<List<?>> sans = cert.getSubjectAlternativeNames();
            if (sans == null) return null;
            for (List<?> san : sans) {
                if (san.size() >= 2 && san.get(0) instanceof Integer type && type == 6
                        && san.get(1) instanceof String uri && uri.startsWith("spiffe://")) {
                    return uri;
                }
            }
        } catch (Exception ignored) {
            // 证书无 SAN 或格式异常：返回 null（按匿名连接处理）
        }
        return null;
    }

    public static String peerPrincipal(SSLSession session) {
        if (session == null) return null;
        try {
            Certificate[] chain = session.getPeerCertificates();
            if (chain != null && chain.length > 0 && chain[0] instanceof X509Certificate x) {
                return principal(x);
            }
        } catch (Exception ignored) {
            // 非 mTLS 或无对端证书
        }
        return null;
    }
}
