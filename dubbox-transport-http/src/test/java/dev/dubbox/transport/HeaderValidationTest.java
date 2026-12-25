package dev.dubbox.transport;

import static org.junit.jupiter.api.Assertions.*;
import dev.dubbox.core.Request;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** P5 fuzz 发现的真实边界缺陷回归：HTTP/2 头值不得含 CR/LF/NUL（RFC 9113 §8.2.1）。 */
class HeaderValidationTest {
    @Test
    void rejectsControlCharsInHeaderValues() {
        for (String bad : new String[]{"a\nb", "a\rb", "a\0b", "中文意图-fz"}) {
            Map<String, String> h = new LinkedHashMap<>();
            h.put("dubbox-version", "1");
            h.put("x-fz-ctrl", bad);
            assertThrows(IllegalArgumentException.class,
                    () -> HttpClientTransport.validateHeaderValues(h), "expected reject for " + bad.replace('\0', '0'));
        }
        assertDoesNotThrow(() -> HttpClientTransport.validateHeaderValues(
                Map.of("dubbox-version", "1", "dubbox-intent", "checkout%2Dfz")));
    }

    @Test
    void sendRejectsIllegalHeaderBeforeNetwork() {
        HttpClientTransport client = new HttpClientTransport("https://127.0.0.1:1");
        Map<String, String> h = new LinkedHashMap<>();
        h.put("dubbox-version", "1");
        h.put("x-fz-ctrl", "a\nb");
        assertThrows(IllegalArgumentException.class,
                () -> client.send(new Request("/Echo/Echo", h, new byte[]{1})));
    }
}
