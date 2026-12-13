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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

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

    /** 時計のずれ (ナノ秒)。確認待ちの古さのテストで進める */
    private final AtomicLong clockOffset = new AtomicLong();

    /** キーで確認できた送り手だけを受け付けるハンドラー (acceptUnpairedSenders = OFF) */
    private PairedWebSocketHandler handler(long timeoutMillis) {
        return handler(timeoutMillis, false);
    }

    /** acceptUnpaired: ペアリングに対応していない送り手からも受け付けるか (acceptUnpairedSenders) */
    private PairedWebSocketHandler handler(long timeoutMillis, boolean acceptUnpaired) {
        return handler(timeoutMillis, () -> acceptUnpaired);
    }

    /** acceptUnpaired: 今の設定 (テストで途中から変える) */
    private PairedWebSocketHandler handler(long timeoutMillis, BooleanSupplier acceptUnpaired) {
        return new PairedWebSocketHandler(WebSocketStatus.API, "API", TestClient.PATH,
                (session, message) -> {
                    this.delivered.add(message.getPayload());
                    session.sendMessage(new TextMessage("ok"));
                },
                () -> this.key, acceptUnpaired, this.scheduler, timeoutMillis,
                () -> System.nanoTime() + this.clockOffset.get());
    }

    @Test
    void sessionOpenedWhileOnCannotBecomeLegacyAfterTurnedOff() throws Exception {
        // ON のあいだに開いた接続。closeUnpaired より前 (または、closeUnpaired が見落とした) のあいだに、設定が OFF になった
        AtomicBoolean setting = new AtomicBoolean(true);
        PairedWebSocketHandler handler = handler(10_000, setting::get);
        FakeSession session = new FakeSession(handler);
        handler.afterConnectionEstablished(session);
        setting.set(false); // closeUnpaired は呼ばない (呼び損ねた場合)
        handler.handleTextMessage(session, new TextMessage(PAYLOAD));
        assertEquals(CloseStatus.POLICY_VIOLATION, session.closeStatus, "OFF になったあとは、従来の送り手として受け付けない");
        assertTrue(this.delivered.isEmpty());
        // ON に戻せば、また受け付ける
        setting.set(true);
        FakeSession again = new FakeSession(handler);
        handler.afterConnectionEstablished(again);
        handler.handleTextMessage(again, new TextMessage(PAYLOAD));
        assertEquals(List.of(PAYLOAD), this.delivered);
        again.close(CloseStatus.NORMAL);
    }

    @Test
    void turningOffAddsTimeoutToIdleSessionsOpenedWhileOn() throws Exception {
        AtomicBoolean setting = new AtomicBoolean(true);
        PairedWebSocketHandler handler = handler(200, setting::get);
        FakeSession idle = new FakeSession(handler);
        handler.afterConnectionEstablished(idle);
        Thread.sleep(400);
        assertTrue(idle.isOpen(), "ON のあいだは、黙っていても閉じない");
        setting.set(false);
        PairedWebSocketHandler.closeUnpaired();
        assertTrue(idle.isOpen(), "OFF にしても、確認待ちはすぐには閉じない (今から時間切れを数える)");
        Thread.sleep(500);
        assertEquals(CloseStatus.POLICY_VIOLATION, idle.closeStatus, "OFF にしたあと、時間内に確認が済まなければ閉じる");
        assertEquals(0, PairedWebSocketHandler.pendingSessions());
    }

    @Test
    void turningOffStillLetsPendingPairedSenderFinish() throws Exception {
        AtomicBoolean setting = new AtomicBoolean(true);
        PairedWebSocketHandler handler = handler(10_000, setting::get);
        FakeSession session = new FakeSession(handler);
        handler.afterConnectionEstablished(session);
        setting.set(false);
        PairedWebSocketHandler.closeUnpaired();
        TestClient client = new TestClient(this.key);
        handler.handleTextMessage(session, new TextMessage(client.hello()));
        assertTrue(client.verifyServer(session.sent.get(0)));
        handler.handleTextMessage(session, new TextMessage(client.auth()));
        handler.handleTextMessage(session, new TextMessage(PAYLOAD));
        assertTrue(session.isOpen(), "キーで確認する送り手は、OFF にしても確認を済ませて送れる");
        assertEquals(List.of(PAYLOAD), this.delivered);
        session.close(CloseStatus.NORMAL);
    }

    @Test
    void legacyPayloadAcceptedWhenUnpairedSendersAllowed() throws Exception {
        int before = WebSocketStatus.API.getCount();
        PairedWebSocketHandler handler = handler(10_000, true);
        FakeSession session = new FakeSession(handler);
        handler.afterConnectionEstablished(session);
        assertEquals(before, WebSocketStatus.API.getCount(), "最初のメッセージの前は、接続数に数えない");
        handler.handleTextMessage(session, new TextMessage(PAYLOAD));
        handler.handleTextMessage(session, new TextMessage(PAYLOAD));
        assertEquals(List.of(PAYLOAD, PAYLOAD), this.delivered, "最初のメッセージから payload として受け取る");
        assertTrue(session.isOpen());
        assertEquals(List.of("ok", "ok"), session.sent, "hello の返事は送らない (payload の返事だけ)");
        assertEquals(before + 1, WebSocketStatus.API.getCount(), "従来の送り手も、接続数に数える");
        assertEquals(0, PairedWebSocketHandler.pendingSessions(), "確認待ちから外す");
        session.close(CloseStatus.NORMAL);
        assertEquals(before, WebSocketStatus.API.getCount());
    }

    @Test
    void legacyPayloadRejectedWhenUnpairedSendersNotAllowed() throws Exception {
        PairedWebSocketHandler handler = handler(10_000, false);
        FakeSession session = new FakeSession(handler);
        handler.afterConnectionEstablished(session);
        handler.handleTextMessage(session, new TextMessage(PAYLOAD));
        assertEquals(CloseStatus.POLICY_VIOLATION, session.closeStatus);
        assertTrue(this.delivered.isEmpty());
    }

    @Test
    void legacySessionsAreCapped() throws Exception {
        PairedWebSocketHandler handler = handler(10_000, true);
        int before = PairedWebSocketHandler.legacySessions();
        List<FakeSession> admitted = new java.util.ArrayList<>();
        for (int i = before; i < PairedWebSocketHandler.MAX_LEGACY_SESSIONS; i++) {
            FakeSession s = new FakeSession(handler);
            handler.afterConnectionEstablished(s);
            handler.handleTextMessage(s, new TextMessage(PAYLOAD));
            assertTrue(s.isOpen(), "上限までは受け付ける");
            admitted.add(s);
        }
        this.delivered.clear();
        FakeSession over = new FakeSession(handler);
        handler.afterConnectionEstablished(over);
        handler.handleTextMessage(over, new TextMessage(PAYLOAD));
        assertEquals(CloseStatus.POLICY_VIOLATION, over.closeStatus, "上限を超えた新しい接続は断る");
        assertTrue(this.delivered.isEmpty(), "断った接続の payload は受け取らない");
        assertEquals(PairedWebSocketHandler.MAX_LEGACY_SESSIONS, PairedWebSocketHandler.legacySessions());

        admitted.get(0).close(CloseStatus.NORMAL);
        FakeSession next = new FakeSession(handler);
        handler.afterConnectionEstablished(next);
        handler.handleTextMessage(next, new TextMessage(PAYLOAD));
        assertTrue(next.isOpen(), "1 本閉じたら、また受け付ける");
        next.close(CloseStatus.NORMAL);
        for (FakeSession s : admitted) {
            if (s.isOpen()) {
                s.close(CloseStatus.NORMAL);
            }
        }
        assertEquals(before, PairedWebSocketHandler.legacySessions(), "閉じたら数を戻す");
    }

    @Test
    void idleLegacySessionIsEvictedWhenCapIsReached() throws Exception {
        PairedWebSocketHandler handler = handler(10_000, true);
        int before = PairedWebSocketHandler.legacySessions();
        List<FakeSession> admitted = new java.util.ArrayList<>();
        for (int i = before; i < PairedWebSocketHandler.MAX_LEGACY_SESSIONS; i++) {
            FakeSession s = new FakeSession(handler);
            handler.afterConnectionEstablished(s);
            handler.handleTextMessage(s, new TextMessage(PAYLOAD));
            admitted.add(s);
        }
        // 1 本だけ、最近も送っている (黙っていない)
        this.clockOffset.addAndGet(PairedWebSocketHandler.LEGACY_IDLE_EVICT_NANOS + 1_000_000L);
        FakeSession active = admitted.get(admitted.size() - 1);
        handler.handleTextMessage(active, new TextMessage(PAYLOAD));

        FakeSession next = new FakeSession(handler);
        handler.afterConnectionEstablished(next);
        handler.handleTextMessage(next, new TextMessage(PAYLOAD));
        assertTrue(next.isOpen(), "長く黙っている接続を閉じて、新しい送り手を受け付ける");
        assertEquals(CloseStatus.POLICY_VIOLATION, admitted.get(0).closeStatus, "いちばん古い、黙っている接続を閉じる");
        assertTrue(active.isOpen(), "送っている接続は閉じない");
        assertEquals(PairedWebSocketHandler.MAX_LEGACY_SESSIONS, PairedWebSocketHandler.legacySessions());

        next.close(CloseStatus.NORMAL);
        for (FakeSession s : admitted) {
            if (s.isOpen()) {
                s.close(CloseStatus.NORMAL);
            }
        }
        assertEquals(before, PairedWebSocketHandler.legacySessions());
    }

    @Test
    void refusedLegacySessionDeliversNothingEvenIfCloseFails() throws Exception {
        PairedWebSocketHandler handler = handler(10_000, true);
        int before = PairedWebSocketHandler.legacySessions();
        List<FakeSession> admitted = new java.util.ArrayList<>();
        for (int i = before; i < PairedWebSocketHandler.MAX_LEGACY_SESSIONS; i++) {
            FakeSession s = new FakeSession(handler);
            handler.afterConnectionEstablished(s);
            handler.handleTextMessage(s, new TextMessage(PAYLOAD));
            admitted.add(s);
        }
        this.delivered.clear();
        FakeSession over = new FakeSession(handler);
        over.failClose = true;
        handler.afterConnectionEstablished(over);
        handler.handleTextMessage(over, new TextMessage(PAYLOAD));
        handler.handleTextMessage(over, new TextMessage(PAYLOAD));
        assertTrue(this.delivered.isEmpty(), "断った接続は、閉じるのに失敗しても受け取らない");
        over.failClose = false;
        over.close(CloseStatus.NORMAL);
        for (FakeSession s : admitted) {
            s.close(CloseStatus.NORMAL);
        }
        assertEquals(before, PairedWebSocketHandler.legacySessions());
    }

    @Test
    void legacyCountIsNotLeakedWhenTheSessionClosedConcurrently() throws Exception {
        int before = PairedWebSocketHandler.legacySessions();
        PairedWebSocketHandler handler = handler(10_000, true);
        FakeSession session = new FakeSession(handler);
        handler.afterConnectionEstablished(session);
        // 最初のメッセージを処理している間に、別のスレッドが閉じた (afterConnectionClosed は、まだ印が無いので戻さない)
        session.close(CloseStatus.NORMAL);
        handler.handleTextMessage(session, new TextMessage(PAYLOAD));
        assertEquals(before, PairedWebSocketHandler.legacySessions(), "閉じた接続は数えない (数がずれたままにならない)");
    }

    @Test
    void failedHelloNeverFallsBackToLegacy() throws Exception {
        PairedWebSocketHandler handler = handler(10_000, true);
        // 形の違う hello (nonce が 15 バイト)
        FakeSession malformed = new FakeSession(handler);
        handler.afterConnectionEstablished(malformed);
        handler.handleTextMessage(malformed, new TextMessage("{\"type\":\"mf-hello\",\"v\":1,\"nonce\":\"AAAAAAAAAAAAAAAAAAAA\"}"));
        assertEquals(CloseStatus.POLICY_VIOLATION, malformed.closeStatus, "形の違う hello は閉じる");
        handler.handleTextMessage(malformed, new TextMessage(PAYLOAD));
        // キーの違う送り手 (hello のあとの auth が合わない)
        FakeSession wrongKey = new FakeSession(handler);
        handler.afterConnectionEstablished(wrongKey);
        TestClient client = new TestClient(PairingCrypto.decodeKey(PairingCrypto.generateKey()));
        handler.handleTextMessage(wrongKey, new TextMessage(client.hello()));
        handler.handleTextMessage(wrongKey, new TextMessage(client.auth()));
        assertEquals(CloseStatus.POLICY_VIOLATION, wrongKey.closeStatus, "証明が合わなければ閉じる");
        handler.handleTextMessage(wrongKey, new TextMessage(PAYLOAD));
        // hello のあと、auth の代わりに payload
        FakeSession payloadInsteadOfAuth = new FakeSession(handler);
        handler.afterConnectionEstablished(payloadInsteadOfAuth);
        handler.handleTextMessage(payloadInsteadOfAuth, new TextMessage(new TestClient(this.key).hello()));
        handler.handleTextMessage(payloadInsteadOfAuth, new TextMessage(PAYLOAD));
        assertEquals(CloseStatus.POLICY_VIOLATION, payloadInsteadOfAuth.closeStatus, "hello で始めたら、最後まで確認する");
        assertTrue(this.delivered.isEmpty(), "hello で始めて失敗した接続からは、何も受け取らない");
    }

    @Test
    void idlePreAuthSessionNotClosedWhenUnpairedSendersAllowed() throws Exception {
        PairedWebSocketHandler handler = handler(200, true);
        FakeSession idle = new FakeSession(handler);
        handler.afterConnectionEstablished(idle);
        Thread.sleep(600);
        assertTrue(idle.isOpen(), "最初のメッセージまで黙っていても、閉じない");
        handler.handleTextMessage(idle, new TextMessage(PAYLOAD));
        assertEquals(List.of(PAYLOAD), this.delivered);
        idle.close(CloseStatus.NORMAL);

        // hello を送ったあとは、時間切れがある
        FakeSession stalled = new FakeSession(handler);
        handler.afterConnectionEstablished(stalled);
        handler.handleTextMessage(stalled, new TextMessage(new TestClient(this.key).hello()));
        Thread.sleep(600);
        assertEquals(CloseStatus.POLICY_VIOLATION, stalled.closeStatus, "hello のあと時間内に auth が来なければ閉じる");
    }

    @Test
    void goodKeyStillWorksWhenUnpairedSendersAllowed() throws Exception {
        PairedWebSocketHandler handler = handler(10_000, true);
        FakeSession session = authenticated(handler);
        assertTrue(session.isOpen());
        handler.handleTextMessage(session, new TextMessage(PAYLOAD));
        assertEquals(List.of(PAYLOAD), this.delivered);
        session.close(CloseStatus.NORMAL);
    }

    @Test
    void closeUnpairedClosesLegacyAndTimesOutIdleButKeepsPaired() throws Exception {
        int before = WebSocketStatus.API.getCount();
        AtomicBoolean setting = new AtomicBoolean(true);
        PairedWebSocketHandler handler = handler(300, setting::get);
        FakeSession legacy = new FakeSession(handler);
        handler.afterConnectionEstablished(legacy);
        handler.handleTextMessage(legacy, new TextMessage(PAYLOAD));
        FakeSession idle = new FakeSession(handler);
        handler.afterConnectionEstablished(idle);
        FakeSession paired = authenticated(handler);
        PairedWebSocketHandler offHandler = handler(10_000, false);
        FakeSession pairedOff = authenticated(offHandler);

        setting.set(false);
        PairedWebSocketHandler.closeUnpaired();
        assertEquals(CloseStatus.POLICY_VIOLATION, legacy.closeStatus, "従来の送り手は閉じる");
        assertTrue(paired.isOpen() && pairedOff.isOpen(), "キーで確認した接続は、そのまま");
        handler.handleTextMessage(legacy, new TextMessage(PAYLOAD)); // 閉じる前に届いていた分
        assertEquals(List.of(PAYLOAD), this.delivered, "閉じたあとの従来の送り手のものは受け取らない");
        Thread.sleep(600);
        assertEquals(CloseStatus.POLICY_VIOLATION, idle.closeStatus, "まだ何も来ていない接続は、時間切れで閉じる");
        assertTrue(paired.isOpen(), "確認の済んだ接続は、時間切れで閉じない");
        paired.close(CloseStatus.NORMAL);
        pairedOff.close(CloseStatus.NORMAL);
        assertEquals(before, WebSocketStatus.API.getCount());
        assertEquals(0, PairedWebSocketHandler.pendingSessions());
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

    /** 確認待ちを上限まで埋める (ほかのテストは、確認待ちを残さない) */
    private List<FakeSession> fillPending(PairedWebSocketHandler handler) throws Exception {
        assertEquals(0, PairedWebSocketHandler.pendingSessions(), "前のテストの確認待ちが残っていない");
        List<FakeSession> waiting = new ArrayList<>();
        for (int i = 0; i < PairedWebSocketHandler.MAX_PENDING_SESSIONS; i++) {
            FakeSession s = new FakeSession(handler);
            handler.afterConnectionEstablished(s);
            waiting.add(s);
        }
        assertTrue(waiting.stream().allMatch(FakeSession::isOpen));
        assertEquals(PairedWebSocketHandler.MAX_PENDING_SESSIONS, PairedWebSocketHandler.pendingSessions());
        return waiting;
    }

    @Test
    void tooManyYoungPendingSessionsRefuseTheNewOne() throws Exception {
        PairedWebSocketHandler handler = handler(10_000);
        List<FakeSession> waiting = fillPending(handler);
        // どれもできたばかり (1 秒より新しい): 新しい接続のほうを断り、確認の途中の接続は追い出さない
        this.clockOffset.addAndGet(PairedWebSocketHandler.MIN_EVICT_AGE_NANOS / 2);
        FakeSession extra = new FakeSession(handler);
        handler.afterConnectionEstablished(extra);
        assertEquals(CloseStatus.POLICY_VIOLATION, extra.closeStatus, "新しい接続を断る");
        assertTrue(waiting.stream().allMatch(FakeSession::isOpen), "確認待ちは、どれも追い出さない");
        assertEquals(PairedWebSocketHandler.MAX_PENDING_SESSIONS, PairedWebSocketHandler.pendingSessions());
        handler.handleTextMessage(extra, new TextMessage(PAYLOAD));
        // 確認の途中だった送り手 (いちばん古い接続) は、そのまま確認を済ませて送れる
        FakeSession sender = waiting.get(0);
        TestClient client = new TestClient(this.key);
        handler.handleTextMessage(sender, new TextMessage(client.hello()));
        assertTrue(client.verifyServer(sender.sent.get(0)));
        handler.handleTextMessage(sender, new TextMessage(client.auth()));
        handler.handleTextMessage(sender, new TextMessage(PAYLOAD));
        assertTrue(sender.isOpen());
        assertEquals(List.of(PAYLOAD), this.delivered, "断った接続のものは受け取らず、確認の済んだ送り手のものだけ受け取る");
        for (FakeSession s : waiting) {
            s.close(CloseStatus.NORMAL);
        }
        assertEquals(0, PairedWebSocketHandler.pendingSessions(), "閉じたら、確認待ちの数が戻る");
    }

    @Test
    void tooManyPendingSessionsEvictTheOldest() throws Exception {
        PairedWebSocketHandler handler = handler(10_000);
        List<FakeSession> waiting = fillPending(handler);
        // 1 秒たった: 確認待ちで埋まっていても、新しい送り手は入れて、確認を済ませられる (いちばん古い確認待ちを閉じる)
        this.clockOffset.addAndGet(PairedWebSocketHandler.MIN_EVICT_AGE_NANOS);
        FakeSession sender = authenticated(handler);
        assertTrue(sender.isOpen(), "新しい接続は受け付ける");
        assertEquals(CloseStatus.POLICY_VIOLATION, waiting.get(0).closeStatus, "いちばん古い確認待ちを閉じる");
        assertTrue(waiting.subList(1, waiting.size()).stream().allMatch(FakeSession::isOpen), "ほかの確認待ちは、そのまま");
        handler.handleTextMessage(sender, new TextMessage(PAYLOAD));
        assertEquals(List.of(PAYLOAD), this.delivered);
        for (FakeSession s : waiting) {
            s.close(CloseStatus.NORMAL);
        }
        assertEquals(0, PairedWebSocketHandler.pendingSessions(), "閉じたら、確認待ちの数が戻る");
        sender.close(CloseStatus.NORMAL);
    }

    @Test
    void relayedHelloFromAnotherPortCannotAuthenticate() throws Exception {
        // 本物のプラグインはポート A で受けた。送り手は (中継するプロセスの) ポート B につないだつもりで計算する
        PairedWebSocketHandler handler = handler(10_000);
        FakeSession session = new FakeSession(handler);
        session.localPort = TestClient.PORT;
        handler.afterConnectionEstablished(session);
        TestClient sender = new TestClient(this.key, TestClient.PORT + 1, TestClient.PATH);
        handler.handleTextMessage(session, new TextMessage(sender.hello()));
        assertFalse(sender.verifyServer(session.sent.get(0)), "送り手の側で、中継された証明が合わない");
        handler.handleTextMessage(session, new TextMessage(sender.auth()));
        assertEquals(CloseStatus.POLICY_VIOLATION, session.closeStatus, "ポート B の証明は、ポート A で通らない");
        handler.handleTextMessage(session, new TextMessage(PAYLOAD));
        assertTrue(this.delivered.isEmpty());
    }

    @Test
    void wrongPathCannotAuthenticate() throws Exception {
        PairedWebSocketHandler handler = handler(10_000); // /api の受け口
        FakeSession session = new FakeSession(handler);
        handler.afterConnectionEstablished(session);
        TestClient sender = new TestClient(this.key, TestClient.PORT, "/image");
        handler.handleTextMessage(session, new TextMessage(sender.hello()));
        assertFalse(sender.verifyServer(session.sent.get(0)));
        handler.handleTextMessage(session, new TextMessage(sender.auth()));
        assertEquals(CloseStatus.POLICY_VIOLATION, session.closeStatus);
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

        /** 接続を受けたポート (プラグインの証明に入る)。既定は TestClient.PORT */
        volatile int localPort = TestClient.PORT;

        @Override
        public InetSocketAddress getLocalAddress() {
            return new InetSocketAddress("127.0.0.1", this.localPort);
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
