package dev.dubbox.transport;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 只覆盖 unary 请求所需的最小 HPACK 解码器（RFC 7541）：
 * 静态表 + 动态表 + Huffman 解码 + 两种字面量形式 + 动态表大小更新。
 * 响应头用预生成的静态字节块（:status 200 + content-type），不做编码计算。
 */
final class Hpack {
    private static final String[][] STATIC = {
        {":authority", ""}, {":method", "GET"}, {":method", "POST"}, {":path", "/"},
        {":path", "/index.html"}, {":scheme", "http"}, {":scheme", "https"},
        {":status", "200"}, {":status", "204"}, {":status", "206"}, {":status", "304"},
        {":status", "400"}, {":status", "404"}, {":status", "500"},
        {"accept-charset", ""}, {"accept-encoding", "gzip, deflate"}, {"accept-language", ""},
        {"accept-ranges", ""}, {"accept", ""}, {"access-control-allow-origin", ""},
        {"age", ""}, {"allow", ""}, {"authorization", ""}, {"cache-control", ""},
        {"content-disposition", ""}, {"content-encoding", ""}, {"content-language", ""},
        {"content-length", ""}, {"content-location", ""}, {"content-range", ""},
        {"content-type", ""}, {"cookie", ""}, {"date", ""}, {"etag", ""}, {"expect", ""},
        {"expires", ""}, {"from", ""}, {"host", ""}, {"if-match", ""},
        {"if-modified-since", ""}, {"if-none-match", ""}, {"if-range", ""},
        {"if-unmodified-since", ""}, {"last-modified", ""}, {"link", ""}, {"location", ""},
        {"max-forwards", ""}, {"proxy-authenticate", ""}, {"proxy-authorization", ""},
        {"range", ""}, {"referer", ""}, {"refresh", ""}, {"retry-after", ""},
        {"server", ""}, {"set-cookie", ""}, {"strict-transport-security", ""},
        {"transfer-encoding", ""}, {"user-agent", ""}, {"vary", ""}, {"via", ""},
        {"www-authenticate", ""}
    };

    // 响应头：:status 200（静态索引 8）+ content-type（字面量，不索引）
    // 原生形态 application/dubbox+proto；gRPC 兼容形态 application/grpc（spec §2：请求 content-type 以 application/grpc 开头）
    static final byte[] RESPONSE_HEADERS = buildResponseHeaders("application/dubbox+proto");
    static final byte[] GRPC_RESPONSE_HEADERS = buildResponseHeaders("application/grpc");

    /** unary 响应头 + content-length（静态索引 28，字面量不索引）：客户端据此精确分配读缓冲，避免 ArrayList+join 二次拷贝。 */
    static byte[] responseHeaders(int contentLength) {
        return responseHeaders(RESPONSE_HEADERS, contentLength);
    }

    /** gRPC 兼容 unary 响应头（content-type: application/grpc）+ content-length。 */
    static byte[] grpcResponseHeaders(int contentLength) {
        return responseHeaders(GRPC_RESPONSE_HEADERS, contentLength);
    }

    /** 幂等重放命中（spec 0.6 §6.1）：unary 响应头追加 `dubbox-idempotent-replay: true`（字面量不索引，新名）。 */
    static byte[] responseHeadersWithReplay(int contentLength, boolean grpc) {
        byte[] base = grpc ? grpcResponseHeaders(contentLength) : responseHeaders(contentLength);
        byte[] name = "dubbox-idempotent-replay".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] value = "true".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] out = java.util.Arrays.copyOf(base, base.length + 2 + name.length + 1 + value.length);
        int p = base.length;
        out[p++] = 0x00; // literal without indexing, new name
        out[p++] = (byte) name.length;
        System.arraycopy(name, 0, out, p, name.length);
        p += name.length;
        out[p++] = (byte) value.length;
        System.arraycopy(value, 0, out, p, value.length);
        return out;
    }

    private static byte[] responseHeaders(byte[] base, int contentLength) {
        byte[] cl = Integer.toString(contentLength).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] out = new byte[base.length + 3 + cl.length];
        System.arraycopy(base, 0, out, 0, base.length);
        int p = base.length;
        out[p++] = 0x0F; // literal without indexing, indexed name (4-bit prefix)
        out[p++] = 28 - 15; // continuation for name index 28 (content-length)
        out[p++] = (byte) cl.length;
        System.arraycopy(cl, 0, out, p, cl.length);
        return out;
    }

    private static byte[] buildResponseHeaders(String contentType) {
        byte[] ct = contentType.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] out = new byte[1 + 2 + 1 + ct.length];
        int p = 0;
        out[p++] = (byte) 0x88; // indexed :status 200
        out[p++] = 0x0F;        // literal without indexing, indexed name (4-bit prefix) -> 31
        out[p++] = 31 - 15;     // continuation for name index 31 (content-type)
        out[p++] = (byte) ct.length;
        System.arraycopy(ct, 0, out, p, ct.length);
        return out;
    }

    // ---- Huffman trie + 12-bit 快查表（单符号码长 ≤ 12 的字符一步出符号） ----
    private static final int[] LEFT = new int[6000];
    private static final int[] RIGHT = new int[6000];
    private static final int[] SYM = new int[6000];
    private static int nodes = 1;
    private static final int FAST_BITS = 12;
    private static final int FAST_MASK = (1 << FAST_BITS) - 1;
    private static final int[] FAST_SYM = new int[1 << FAST_BITS];
    private static final int[] FAST_LEN = new int[1 << FAST_BITS];

    static {
        java.util.Arrays.fill(SYM, -1);
        for (int s = 0; s < 257; s++) {
            int code = Huffman.CODES[s];
            int len = Huffman.LENS[s];
            int node = 0;
            for (int i = len - 1; i >= 0; i--) {
                int bit = (code >>> i) & 1;
                int next = bit == 0 ? LEFT[node] : RIGHT[node];
                if (next == 0) {
                    next = nodes++;
                    if (bit == 0) LEFT[node] = next; else RIGHT[node] = next;
                }
                node = next;
            }
            SYM[node] = s;
        }
        // 快查表：长度 ≤ 12 的码把 [code << (12-len), +2^(12-len)) 全部填成该符号
        java.util.Arrays.fill(FAST_SYM, -1);
        for (int s = 0; s < 257; s++) {
            int len = Huffman.LENS[s];
            if (len > FAST_BITS) continue;
            int base = Huffman.CODES[s] << (FAST_BITS - len);
            int span = 1 << (FAST_BITS - len);
            for (int k = 0; k < span; k++) {
                FAST_SYM[base | k] = s;
                FAST_LEN[base | k] = len;
            }
        }
    }

    // 解码输出缓冲（每个 Hpack 仅在其连接线程内使用，可复用）：避免 ByteArrayOutputStream 逐字节同步写。
    private byte[] outBuf = new byte[512];

    private String huffman(byte[] b, int off, int len) {
        byte[] out = outBuf;
        int n = 0;
        long bitbuf = 0;
        int bits = 0;
        int end = off + len;
        for (int i = off; i < end; i++) {
            bitbuf = (bitbuf << 8) | (b[i] & 0xFF);
            bits += 8;
            while (bits >= FAST_BITS) {
                int idx = (int) ((bitbuf >>> (bits - FAST_BITS)) & FAST_MASK);
                int s = FAST_SYM[idx];
                if (s >= 0) {
                    if (s == 256) throw new IllegalArgumentException("EOS in huffman string");
                    if (n == out.length) { outBuf = out = java.util.Arrays.copyOf(out, out.length * 2); }
                    out[n++] = (byte) s;
                    bits -= FAST_LEN[idx];
                } else {
                    // 码长 > 12 的少数字符：逐位走树
                    int node = 0;
                    while (true) {
                        if (bits == 0) throw new IllegalArgumentException("invalid huffman code");
                        int bit = (int) ((bitbuf >>> (--bits)) & 1);
                        node = bit == 0 ? LEFT[node] : RIGHT[node];
                        if (node == 0) throw new IllegalArgumentException("invalid huffman code");
                        int sym = SYM[node];
                        if (sym >= 0) {
                            if (sym == 256) throw new IllegalArgumentException("EOS in huffman string");
                            if (n == out.length) { outBuf = out = java.util.Arrays.copyOf(out, out.length * 2); }
                            out[n++] = (byte) sym;
                            break;
                        }
                    }
                }
                bitbuf &= (1L << bits) - 1;
            }
        }
        // 尾部剩余位：可能是若干短码 + ≤7 位全 1 填充
        while (bits > 0) {
            if (bits <= 7 && (bitbuf & ((1L << bits) - 1)) == ((1L << bits) - 1)) break; // padding 前缀
            int node = 0;
            while (true) {
                if (bits == 0) throw new IllegalArgumentException("invalid huffman code");
                int bit = (int) ((bitbuf >>> (--bits)) & 1);
                node = bit == 0 ? LEFT[node] : RIGHT[node];
                if (node == 0) throw new IllegalArgumentException("invalid huffman code");
                int sym = SYM[node];
                if (sym >= 0) {
                    if (sym == 256) throw new IllegalArgumentException("EOS in huffman string");
                    if (n == out.length) { outBuf = out = java.util.Arrays.copyOf(out, out.length * 2); }
                    out[n++] = (byte) sym;
                    break;
                }
            }
            bitbuf &= (1L << bits) - 1;
        }
        return new String(out, 0, n, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    // ---- dynamic table（F6 / RFC 9113 §6.5.2：动态表上限受本端 SETTINGS_HEADER_TABLE_SIZE 约束） ----
    private static final int DEFAULT_MAX_TABLE_SIZE = 4096;
    private final ArrayDeque<String[]> table = new ArrayDeque<>();
    private int size = 0;
    private int maxSize;
    private final int declaredMax;

    Hpack() {
        this(DEFAULT_MAX_TABLE_SIZE);
    }

    /** @param advertisedMax 本端在 SETTINGS_HEADER_TABLE_SIZE 中宣告的上限（0 = 禁用动态表） */
    Hpack(int advertisedMax) {
        if (advertisedMax < 0 || advertisedMax > (1 << 24)) {
            throw new IllegalArgumentException("invalid SETTINGS_HEADER_TABLE_SIZE: " + advertisedMax);
        }
        this.declaredMax = advertisedMax;
        this.maxSize = advertisedMax;
    }

    /**
     * 处理对端发来的动态表大小更新（RFC 7541 §4.2）。更新值超过本端宣告的
     * {@code SETTINGS_HEADER_TABLE_SIZE} 时必须报 COMPRESSION_ERROR，不得静默接受。
     */
    void setMaxSize(int max) {
        if (max < 0 || max > declaredMax) {
            throw new IllegalArgumentException("dynamic table size update exceeds SETTINGS_HEADER_TABLE_SIZE: " + max);
        }
        this.maxSize = max;
        evict();
    }

    private void add(String name, String value) {
        int entry = name.length() + value.length() + 32;
        if (entry > maxSize) {
            table.clear();
            size = 0;
            return;
        }
        table.addFirst(new String[]{name, value});
        size += entry;
        evict();
    }

    private void evict() {
        while (size > maxSize && !table.isEmpty()) {
            String[] e = table.removeLast();
            size -= e[0].length() + e[1].length() + 32;
        }
    }

    private String[] lookup(int idx) {
        if (idx <= 0) throw new IllegalArgumentException("index 0");
        if (idx <= STATIC.length) return STATIC[idx - 1];
        int dyn = idx - STATIC.length - 1;
        if (dyn >= table.size()) throw new IllegalArgumentException("index out of range " + idx);
        int i = 0;
        for (String[] e : table) {
            if (i++ == dyn) return e;
        }
        throw new IllegalArgumentException("index out of range");
    }

    // 解码游标（每个 Hpack 仅在其连接线程内使用）：避免为每次 readInt/readString 分配 int[] 游标。
    private byte[] block;
    private int pos;
    private int end;

    /** 解码一个完整的 header block，返回 name → value（保持原始顺序，重复头以 ", " 连接）。 */
    Map<String, String> decode(byte[] block, int off, int len) {
        Map<String, String> out = new java.util.LinkedHashMap<>(16);
        this.block = block;
        this.pos = off;
        this.end = off + len;
        while (pos < end) {
            int b = block[pos++] & 0xFF;
            if ((b & 0x80) != 0) {
                int idx = readInt(b & 0x7F, 7);
                String[] e = lookup(idx);
                put(out, e[0], e[1]);
            } else if ((b & 0xC0) == 0x40) {
                int nameIdx = readInt(b & 0x3F, 6);
                String name = nameIdx == 0 ? readString() : lookup(nameIdx)[0];
                String value = readString();
                add(name, value);
                put(out, name, value);
            } else if ((b & 0xE0) == 0x20) {
                int newMax = readInt(b & 0x1F, 5);
                setMaxSize(newMax);
            } else {
                int nameIdx = readInt(b & 0x0F, 4);
                String name = nameIdx == 0 ? readString() : lookup(nameIdx)[0];
                String value = readString();
                put(out, name, value);
            }
        }
        return out;
    }

    /**
     * RFC 9113 §8.2 / §8.2.1 请求头全量合法性校验（F6 残余收口）：
     * 伪头白名单/唯一性/顺序、字段名 token 小写、字段值无 CR/LF/NUL、禁连接专用头、te 仅 trailers。
     * 违例抛 {@link IllegalArgumentException}，由 H2Server 映射为 GOAWAY(PROTOCOL_ERROR)。
     */
    static void validateRequestHeaders(Map<String, String> headers) {
        boolean regularSeen = false;
        int pseudoCount = 0;
        for (Map.Entry<String, String> e : headers.entrySet()) {
            String name = e.getKey();
            String value = e.getValue();
            if (name.isEmpty()) throw new IllegalArgumentException("empty header name");
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '\r' || c == '\n' || c == '\0') {
                    throw new IllegalArgumentException("invalid control char in header value: " + name);
                }
            }
            if (name.charAt(0) == ':') {
                if (regularSeen) throw new IllegalArgumentException("pseudo-header after regular header: " + name);
                if (!name.equals(":method") && !name.equals(":scheme")
                        && !name.equals(":authority") && !name.equals(":path")) {
                    throw new IllegalArgumentException("unknown or forbidden pseudo-header: " + name);
                }
                pseudoCount++;
                continue;
            }
            regularSeen = true;
            for (int i = 0; i < name.length(); i++) {
                char c = name.charAt(i);
                if (!isTokenChar(c) || (c >= 'A' && c <= 'Z')) {
                    throw new IllegalArgumentException("invalid lowercase HTTP token header name: " + name);
                }
            }
            switch (name) {
                case "connection", "keep-alive", "proxy-connection", "transfer-encoding", "upgrade" ->
                        throw new IllegalArgumentException("connection-specific header forbidden: " + name);
                case "te" -> {
                    if (!"trailers".equals(value)) {
                        throw new IllegalArgumentException("te header only permits trailers");
                    }
                }
                default -> { }
            }
        }
        if (pseudoCount != 4) {
            throw new IllegalArgumentException("missing required pseudo-headers (method/scheme/authority/path)");
        }
    }

    private static boolean isTokenChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                || "!#$%&'*+-.^_`|~".indexOf(c) >= 0;
    }

    private static void put(Map<String, String> m, String k, String v) {
        String prev = m.get(k);
        if (prev == null) m.put(k, v);
        else m.put(k, prev + (prev.isEmpty() ? "" : ", ") + v);
    }

    private int readInt(int first, int prefixBits) {
        byte[] block = this.block;
        int mask = (1 << prefixBits) - 1;
        int val = first & mask;
        if (val < mask) return val;
        int shift = 0;
        while (true) {
            if (pos >= end) throw new IllegalArgumentException("truncated integer"); // 主题 11：不得越界读 payload 残留字节
            int b = block[pos++] & 0xFF;
            val += (b & 0x7F) << shift;
            if ((b & 0x80) == 0) return val;
            shift += 7;
            if (shift > 28) throw new IllegalArgumentException("integer overflow");
        }
    }

    private String readString() {
        byte[] block = this.block;
        if (pos >= end) throw new IllegalArgumentException("truncated string");
        int b = block[pos++] & 0xFF;
        boolean huff = (b & 0x80) != 0;
        int len = readInt(b & 0x7F, 7);
        int start = pos;
        if (len < 0 || start + len > end) throw new IllegalArgumentException("truncated string data");
        pos += len;
        if (huff) return huffman(block, start, len);
        return new String(block, start, len, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    /** 测试/调试用：列出静态表大小。 */
    static int staticTableSize() {
        return STATIC.length;
    }

    int maxSizeForTest() {
        return maxSize;
    }

    int dynamicSizeForTest() {
        return size;
    }

    static List<String> debugKeys(Map<String, String> m) {
        return new ArrayList<>(m.keySet());
    }
}
