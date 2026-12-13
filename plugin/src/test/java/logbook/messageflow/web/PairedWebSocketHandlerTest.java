package logbook.messageflow.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.security.Principal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketExtension;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import logbook.messageflow.util.PairingCrypto;

class PairedWebSocketHandlerTest {

    private static final String PAYLOAD = "{\"method\":\"POST\",\"uri\":\"/kcsapi/api_port/port\",\"postData\":\"api_token=x\"}";

    private final byte[] key = PairingCrypto.decodeKey(PairingCrypto.generateKey());
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "test-pairing-timeout");
        t.setDaemon(true);
        return t;
    });
    /** payloadHandler に届いたもの (= キューに入れたもの) */
    private final List<String> delivered = new CopyOnWriteArrayList<>();

    @AfterEach
    void tearDown() {
        this.scheduler.shutdownNow();
    }

    private PairedWebSocketHandler handler(long timeoutMillis) {
        return new PairedWebSocketHandler(WebSocketStatus.API, "API",
                (session, message) -> {
                    this.delivered.add(message.getPayload());
                    session.sendMessage(new TextMessage("ok"));
                },
                () -> this.key, this.scheduler, timeoutMillis);
    }

    @Test
    void goodKeyDeliversPayloadsAfterAuth() throws Exception {
        int before = WebSocketStatus.API.getCount();
        PairedWebSocketHandler handler = handler(10_000);
        FakeSession session = new FakeSession(handler);
        handler.afterConnectionEstablished(session);
        assertEquals(before, WebSocketStatus.API.getCount(), "確認の前は、接続数に数えない");

        TestClient client = new TestClient(this.key);
        handler.handleTextMessage(session, new TextMessage(client.hello()));
        assertEquals(1, session.sent.size());
        assertTrue(client.verifyServer(session.sent.get(0)));
        handler.handleTextMessage(session, new TextMessage(client.auth()));
        assertEquals(before + 1, WebSocketStatus.API.getCount(), "確認が済んだら、接続数に数える");

        handler.handleTextMessage(session, new TextMessage(PAYLOAD));
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"mf-hello\"}")); // 確認のあとは、ただの payload
        assertEquals(List.of(PAYLOAD, "{\"type\":\"mf-hello\"}"), this.delivered);
        assertTrue(session.isOpen());

        session.close(CloseStatus.NORMAL);
        assertEquals(before, WebSocketStatus.API.getCount());
    }

    @Test
    void wrongKeyClosesWithoutDelivering() throws Exception {
        PairedWebSocketHandler handler = handler(10_000);
        FakeSession session = new FakeSession(handler);
        handler.afterConnectionEstablished(session);
        TestClient client = new TestClient(PairingCrypto.decodeKey(PairingCrypto.generateKey()));
        handler.handleTextMessage(session, new TextMessage(client.hello()));
        assertFalse(client.verifyServer(session.sent.get(0)), "送り手の側でも、合わないと分かる");
        handler.handleTextMessage(session, new TextMessage(client.auth()));
        assertEquals(CloseStatus.POLICY_VIOLATION, session.closeStatus);
        handler.handleTextMessage(session, new TextMessage(PAYLOAD)); // 閉じる前に届いていた分
        assertTrue(this.delivered.isEmpty());
    }

    @Test
    void payloadBeforeAuthClosesWithoutDelivering() throws Exception {
        int before = WebSocketStatus.API.getCount();
        PairedWebSocketHandler handler = handler(10_000);
        FakeSession session = new FakeSession(handler);
        handler.afterConnectionEstablished(session);
        handler.handleTextMessage(session, new TextMessage(PAYLOAD));
        assertEquals(CloseStatus.POLICY_VIOLATION, session.closeStatus);
        assertTrue(session.sent.isEmpty(), "返事もしない");
        assertTrue(this.delivered.isEmpty());
        assertEquals(before, WebSocketStatus.API.getCount());
    }

    @Test
    void malformedNonceClosesWithoutDelivering() throws Exception {
        PairedWebSocketHandler handler = handler(10_000);
        FakeSession session = new FakeSession(handler);
        handler.afterConnectionEstablished(session);
        handler.handleTextMessage(session, new TextMessage("{\"type\":\"mf-hello\",\"v\":1,\"nonce\":\"AAAA\"}"));
        assertEquals(CloseStatus.POLICY_VIOLATION, session.closeStatus);
        assertTrue(session.sent.isEmpty());
    }

    @Test
    void helloTimeoutCloses() throws Exception {
        PairedWebSocketHandler handler = handler(200);
        FakeSession session = new FakeSession(handler);
        handler.afterConnectionEstablished(session);
        for (int i = 0; i < 50 && session.isOpen(); i++) {
            Thread.sleep(50);
        }
        assertEquals(CloseStatus.POLICY_VIOLATION, session.closeStatus);
    }

    @Test
    void authenticatedSessionIsNotClosedByTimeout() throws Exception {
        PairedWebSocketHandler handler = handler(200);
        FakeSession session = new FakeSession(handler);
        handler.afterConnectionEstablished(session);
        TestClient client = new TestClient(this.key);
        handler.handleTextMessage(session, new TextMessage(client.hello()));
        client.verifyServer(session.sent.get(0));
        handler.handleTextMessage(session, new TextMessage(client.auth()));
        Thread.sleep(500);
        assertTrue(session.isOpen());
        session.close(CloseStatus.NORMAL);
    }

    @Test
    void closeAllClosesOpenSessions() throws Exception {
        PairedWebSocketHandler handler = handler(10_000);
        FakeSession authed = new FakeSession(handler);
        handler.afterConnectionEstablished(authed);
        TestClient client = new TestClient(this.key);
        handler.handleTextMessage(authed, new TextMessage(client.hello()));
        client.verifyServer(authed.sent.get(0));
        handler.handleTextMessage(authed, new TextMessage(client.auth()));
        FakeSession waiting = new FakeSession(handler);
        handler.afterConnectionEstablished(waiting);

        PairedWebSocketHandler.closeAll();
        assertFalse(authed.isOpen());
        assertFalse(waiting.isOpen());
        handler.handleTextMessage(waiting, new TextMessage(new TestClient(this.key).hello()));
        assertTrue(waiting.sent.isEmpty(), "閉じたあとの hello には答えない");
    }

    @Test
    void closeAllRevokesEvenIfCloseFails() throws Exception {
        PairedWebSocketHandler handler = handler(10_000);
        FakeSession session = authenticated(handler);
        session.failClose = true; // 閉じるのに失敗する (送信中だった、など)
        PairedWebSocketHandler.closeAll();
        assertTrue(session.isOpen());
        handler.handleTextMessage(session, new TextMessage(PAYLOAD));
        assertTrue(this.delivered.isEmpty(), "古いキーで確認した接続からは、受け取らない");
        session.failClose = false;
        session.close(CloseStatus.NORMAL);
    }

    @Test
    void closedBeforeAuthIsNotCounted() throws Exception {
        int before = WebSocketStatus.API.getCount();
        PairedWebSocketHandler handler = handler(10_000);
        FakeSession session = new FakeSession(handler);
        handler.afterConnectionEstablished(session);
        TestClient client = new TestClient(this.key);
        handler.handleTextMessage(session, new TextMessage(client.hello()));
        client.verifyServer(session.sent.get(0));
        // 送り手が切れた (閉じた知らせが、auth より先に処理された)
        handler.afterConnectionClosed(session, CloseStatus.NO_STATUS_CODE);
        handler.handleTextMessage(session, new TextMessage(client.auth()));
        assertEquals(before, WebSocketStatus.API.getCount(), "閉じたあとに確認が済んでも、接続数を増やさない");
    }

    @Test
    void tooManyPendingSessionsAreRefused() throws Exception {
        int baseline = PairedWebSocketHandler.pendingSessions();
        PairedWebSocketHandler handler = handler(10_000);
        List<FakeSession> waiting = new ArrayList<>();
        for (int i = baseline; i < PairedWebSocketHandler.MAX_PENDING_SESSIONS; i++) {
            FakeSession s = new FakeSession(handler);
            handler.afterConnectionEstablished(s);
            waiting.add(s);
        }
        assertTrue(waiting.stream().allMatch(FakeSession::isOpen));
        FakeSession extra = new FakeSession(handler);
        handler.afterConnectionEstablished(extra);
        assertEquals(CloseStatus.POLICY_VIOLATION, extra.closeStatus, "確認待ちが上限を超えたら、断る");
        for (FakeSession s : waiting) {
            s.close(CloseStatus.NORMAL);
        }
        assertEquals(baseline, PairedWebSocketHandler.pendingSessions(), "閉じたら、確認待ちの数が戻る");
        // 上限が空いたら、また受け付ける
        FakeSession again = authenticated(handler);
        assertTrue(again.isOpen());
        again.close(CloseStatus.NORMAL);
    }

    private FakeSession authenticated(PairedWebSocketHandler handler) throws Exception {
        FakeSession session = new FakeSession(handler);
        handler.afterConnectionEstablished(session);
        TestClient client = new TestClient(this.key);
        handler.handleTextMessage(session, new TextMessage(client.hello()));
        assertTrue(client.verifyServer(session.sent.get(0)));
        handler.handleTextMessage(session, new TextMessage(client.auth()));
        return session;
    }

    /** WebSocketSession の、テストに要るところだけの偽物。close すると、ハンドラーの afterConnectionClosed を呼ぶ。 */
    static final class FakeSession implements WebSocketSession {
        private static int counter;
        final String id = "fake-" + (++counter);
        final Map<String, Object> attributes = new ConcurrentHashMap<>();
        final List<String> sent = new ArrayList<>();
        final PairedWebSocketHandler handler;
        volatile CloseStatus closeStatus;
        /** true なら、close が失敗する (閉じない) */
        volatile boolean failClose;

        FakeSession(PairedWebSocketHandler handler) {
            this.handler = handler;
        }

        @Override
        public String getId() {
            return this.id;
        }

        @Override
        public URI getUri() {
            return URI.create("ws://127.0.0.1/api/000/" + this.id + "/websocket");
        }

        @Override
        public HttpHeaders getHandshakeHeaders() {
            return new HttpHeaders();
        }

        @Override
        public Map<String, Object> getAttributes() {
            return this.attributes;
        }

        @Override
        public Principal getPrincipal() {
            return null;
        }

        @Override
        public InetSocketAddress getLocalAddress() {
            return null;
        }

        @Override
        public InetSocketAddress getRemoteAddress() {
            return null;
        }

        @Override
        public String getAcceptedProtocol() {
            return null;
        }

        @Override
        public void setTextMessageSizeLimit(int messageSizeLimit) {
        }

        @Override
        public int getTextMessageSizeLimit() {
            return 0;
        }

        @Override
        public void setBinaryMessageSizeLimit(int messageSizeLimit) {
        }

        @Override
        public int getBinaryMessageSizeLimit() {
            return 0;
        }

        @Override
        public List<WebSocketExtension> getExtensions() {
            return Collections.emptyList();
        }

        @Override
        public synchronized void sendMessage(WebSocketMessage<?> message) throws IOException {
            if (this.closeStatus != null) {
                throw new IOException("closed");
            }
            this.sent.add(String.valueOf(message.getPayload()));
        }

        @Override
        public boolean isOpen() {
            return this.closeStatus == null;
        }

        @Override
        public void close() throws IOException {
            close(CloseStatus.NORMAL);
        }

        @Override
        public void close(CloseStatus status) throws IOException {
            if (this.failClose) {
                throw new IOException("close failed (test)");
            }
            synchronized (this) {
                if (this.closeStatus != null) {
                    return;
                }
                this.closeStatus = status;
            }
            try {
                this.handler.afterConnectionClosed(this, status);
            } catch (Exception e) {
                throw new IOException(e);
            }
        }
    }
}
