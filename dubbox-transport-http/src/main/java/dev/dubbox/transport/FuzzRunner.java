package dev.dubbox.transport;

import dev.dubbox.core.DubboxException;
import dev.dubbox.core.Request;
import dev.dubbox.core.Response;
import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.net.ssl.SSLContext;

/**
 * P5 三语言差分 fuzz 的 Java runner：读 fuzz.py 生成的 TSV（id/path/body_hex/headers_json），
 * 逐条发原始 unary，输出规范化结果 JSONL（每行 {"id":...,"ok":...,...}）供 fuzz_diff.py 三方比对。
 *
 * <p>用法：java -cp ... dev.dubbox.transport.FuzzRunner &lt;cases.tsv&gt; &lt;out.jsonl&gt;
 * &lt;address https://host:port&gt; &lt;clientCert&gt; &lt;clientKey&gt; &lt;ca&gt;。</p>
 */
public final class FuzzRunner {
    private static final Pattern HEADER = Pattern.compile("\"([^\"]+)\":\"([^\"]*)\"");

    public static void main(String[] args) throws Exception {
        Path tsv = Path.of(args[0]);
        Path outPath = Path.of(args[1]);
        String address = args[2];
        String cert = args[3], key = args[4], ca = args[5];
        SSLContext ctx = Pem.context(cert, key, ca);
        HttpClientTransport client = new HttpClientTransport(address, ctx);

        try (BufferedWriter out = Files.newBufferedWriter(outPath, StandardCharsets.UTF_8)) {
            for (String line : Files.readAllLines(tsv, StandardCharsets.UTF_8)) {
                if (line.isEmpty()) continue;
                String[] f = line.split("\t", 4);
                String id = f[0], path = f[1], bodyHex = f[2], headersJson = f[3];
                Map<String, String> headers = new LinkedHashMap<>();
                Matcher m = HEADER.matcher(headersJson);
                while (m.find()) headers.put(unescapeJson(m.group(1)), unescapeJson(m.group(2)));
                byte[] body = bodyHex.isEmpty() ? new byte[0] : java.util.HexFormat.of().parseHex(bodyHex);
                String outLine;
                try {
                    Response resp = client.send(new Request(path, headers, body));
                    outLine = "{\"id\":\"" + id + "\",\"ok\":true,\"body_sha256\":\"" + sha256(resp.body()) + "\"}";
                } catch (DubboxException e) {
                    outLine = "{\"id\":\"" + id + "\",\"ok\":false,\"error_code\":\""
                            + e.code() + "\",\"grpc_code\":" + e.grpcCode() + "}";
                } catch (Exception e) {
                    outLine = "{\"id\":\"" + id + "\",\"ok\":false,\"error_code\":\"TRANSPORT_ERROR\",\"grpc_code\":-1}";
                }
                out.write(outLine);
                out.newLine();
            }
        }
    }

    /** 解析 fuzz.py 的 headers_json 字符串转义（LF / CR / TAB / u+XXXX / 引号 / 反斜杠）。 */
    private static String unescapeJson(String s) {
        if (s.indexOf('\\') < 0) return s;
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c != '\\' || ++i >= s.length()) { b.append(c); continue; }
            char e = s.charAt(i);
            switch (e) {
                case 'n' -> b.append('\n');
                case 'r' -> b.append('\r');
                case 't' -> b.append('\t');
                case 'b' -> b.append('\b');
                case 'f' -> b.append('\f');
                case 'u' -> b.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16));
                default -> b.append(e);
            }
            if (e == 'u') i += 4;
        }
        return b.toString();
    }

    private static String sha256(byte[] b) throws Exception {
        byte[] d = MessageDigest.getInstance("SHA-256").digest(b);
        StringBuilder s = new StringBuilder(d.length * 2);
        for (byte x : d) s.append(Character.forDigit((x >> 4) & 0xF, 16)).append(Character.forDigit(x & 0xF, 16));
        return s.toString();
    }
}
