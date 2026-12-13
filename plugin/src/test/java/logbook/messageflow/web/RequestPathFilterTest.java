package logbook.messageflow.web;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RequestPathFilterTest {

    @ParameterizedTest
    @ValueSource(strings = { "/api/000/abcd1234/websocket", "/image/websocket", "/imageJson/123/x_y-z/websocket",
            "/kcsapi/api_port/port", "/kcs2/resources/ship/card/001.png" })
    void allowsSockJsWebSocketAndGamePaths(String path) {
        assertTrue(RequestPathFilter.allowed("GET", path));
    }

    @ParameterizedTest
    @ValueSource(strings = { "/api/info", "/image/info", "/imageJson/info" })
    void allowsSockJsInfoForGetOnly(String path) {
        // 元の DevTools 拡張 (SockJS のライブラリ) が、つなぐ前に読む
        assertTrue(RequestPathFilter.allowed("GET", path));
        assertTrue(RequestPathFilter.allowed("OPTIONS", path));
        assertFalse(RequestPathFilter.allowed("POST", path));
    }

    @ParameterizedTest
    @ValueSource(strings = { "/api/000/abcd1234/xhr_send", "/api/000/abcd1234/xhr_streaming", "/api/000/abcd1234/xhr",
            "/api/info/x", "/api/iframe.html", "/%61pi/info", "/api;x/info", "//api/info", "/other/info", "/" })
    void rejectsOtherSockJsPaths(String path) {
        assertFalse(RequestPathFilter.allowed("GET", path));
        assertFalse(RequestPathFilter.allowed("POST", path));
    }
}
