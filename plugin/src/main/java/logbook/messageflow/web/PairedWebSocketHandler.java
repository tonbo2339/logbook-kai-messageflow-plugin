package logbook.messageflow.web;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/**
 * 受け口 (/api・/image・/imageJson) の WebSocket のハンドラー。
 * 接続ごとに、まずペアリングの確認 ({@link PairingHandshake}) をして、済んだ接続のメッセージだけを payloadHandler へ渡す。
 *
 * <ul>
 * <li>確認が済む前に、ほかのメッセージが来た・hello の形が違う・証明が合わない → 接続を閉じる (POLICY_VIOLATION)。何もキューに入れない</li>
 * <li>接続から authTimeoutMillis (10 秒) のうちに確認が済まなければ、閉じる</li>
 * <li>接続数 ({@link WebSocketStatus}。タイトルバーの「接続中」と切断の通知に使う) は、確認が済んだ接続だけを数える</li>
 * </ul>
 * (セキュリティ監査 2026-12-13: Origin の無いローカルのプログラムが payload を送り込めた。送り手の側も、プラグインがキーを知っているかを確認する)
 */
public final class PairedWebSocketHandler extends TextWebSocketHandler {

    private static final Logger logger = LogManager.getLogger(PairedWebSocketHandler.class);

    /** 確認に失敗したときの WARN のログを、この間隔より短く続けて書かない (キーの違う送り手が、数秒ごとにつなぎ直すため) */
    private static final long REJECT_LOG_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(10);
    private static volatile long lastRejectLogNanos = System.nanoTime() - REJECT_LOG_INTERVAL_NANOS;

    /** 開いている接続 (確認の前も含む)。キーを作り直したときに、全部閉じるため */
    private static final Set<WebSocketSession> OPEN_SESSIONS = ConcurrentHashMap.newKeySet();

    /**
     * 確認が済んでいない接続の数の上限 (3 つの受け口の合計)。送り手は 1 つにつき 3 本までなので、ふだんは数本。
     * Origin の無いローカルのプログラムが、確認しないまま接続を大量に開いて、メモリーやログを使わせないため。
     */
    static final int MAX_PENDING_SESSIONS = 32;
    private static final AtomicInteger PENDING_SESSIONS = new AtomicInteger();

    /** 接続の数え方: 確認待ち (PENDING_SESSIONS に数える) → 確認済み (WebSocketStatus に数える) → 閉じた */
    private static final int PHASE_PENDING = 0;
    private static final int PHASE_COUNTED = 1;
    private static final int PHASE_CLOSED = 2;

    private static final String ATTR_HANDSHAKE = PairedWebSocketHandler.class.getName() + ".handshake";
    private static final String ATTR_TIMEOUT = PairedWebSocketHandler.class.getName() + ".timeout";
    private static final String ATTR_PHASE = PairedWebSocketHandler.class.getName() + ".phase";

    /** 確認が済んだあとのメッセージを渡す先 */
    @FunctionalInterface
    public interface PayloadHandler {
        void handle(WebSocketSession session, TextMessage message) throws Exception;
    }

    private final WebSocketStatus status;
    private final String label;
    private final PayloadHandler payloadHandler;
    private final Supplier<byte[]> keySupplier;
    private final ScheduledExecutorService scheduler;
    private final long authTimeoutMillis;

    /**
     * @param status 接続数を数える先
     * @param label ログに書く受け口の名前 (API など)
     * @param payloadHandler 確認が済んだあとのメッセージを渡す先
     * @param keySupplier 今のキー (32 バイト)
     * @param scheduler 時間切れの見張りに使う (daemon のスレッドのもの)
     * @param authTimeoutMillis 接続してから確認が済むまでの上限
     */
    public PairedWebSocketHandler(WebSocketStatus status, String label, PayloadHandler payloadHandler,
            Supplier<byte[]> keySupplier, ScheduledExecutorService scheduler, long authTimeoutMillis) {
        this.status = status;
        this.label = label;
        this.payloadHandler = payloadHandler;
        this.keySupplier = keySupplier;
        this.scheduler = scheduler;
        this.authTimeoutMillis = authTimeoutMillis;
    }

    /**
     * 開いている接続を、すべて閉じる (キーを作り直したとき)。送り手は、新しいキーで確認し直すまで送れない。
     */
    public static void closeAll() {
        for (WebSocketSession session : OPEN_SESSIONS) {
            PairingHandshake handshake = handshakeOf(session);
            if (handshake != null) {
                handshake.revoke(); // 閉じるのに失敗しても、古いキーで確認した接続からは受け取らない
            }
            closeQuietly(session);
        }
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        PairingHandshake handshake = new PairingHandshake(this.keySupplier);
        AtomicInteger phase = new AtomicInteger(PHASE_PENDING);
        session.getAttributes().put(ATTR_HANDSHAKE, handshake);
        session.getAttributes().put(ATTR_PHASE, phase);
        OPEN_SESSIONS.add(session);
        if (PENDING_SESSIONS.incrementAndGet() > MAX_PENDING_SESSIONS) {
            PENDING_SESSIONS.decrementAndGet();
            phase.set(PHASE_CLOSED);
            handshake.expire();
            reject(session, "確認待ちの接続が多すぎます");
            return;
        }
        // 確認が済むまでは DEBUG だけ (確認しない接続を繰り返されても、ログを増やさない)
        logger.debug("Connection established: " + session.getId());
        ScheduledFuture<?> timeout = this.scheduler.schedule(() -> {
            if (handshake.expire()) {
                reject(session, "時間内に確認が済みませんでした");
            }
        }, this.authTimeoutMillis, TimeUnit.MILLISECONDS);
        session.getAttributes().put(ATTR_TIMEOUT, timeout);
    }

    @Override
    public void handleTextMessage(WebSocketSession session, TextMessage message) throws Exception {
        PairingHandshake handshake = handshakeOf(session);
        if (handshake == null) {
            // afterConnectionEstablished より前には来ないはず。念のため、何も受け取らずに閉じる
            closeQuietly(session);
            return;
        }
        if (handshake.isAuthenticated()) {
            this.payloadHandler.handle(session, message);
            return;
        }
        PairingHandshake.Step step = handshake.accept(message.getPayload());
        switch (step.kind) {
        case REPLY:
            session.sendMessage(new TextMessage(step.reply));
            break;
        case AUTHENTICATED:
            cancelTimeout(session);
            // 別のスレッドで先に閉じていたら (closeAll・時間切れ)、数えない
            AtomicInteger phase = phaseOf(session);
            if (phase != null && phase.compareAndSet(PHASE_PENDING, PHASE_COUNTED)) {
                PENDING_SESSIONS.decrementAndGet();
                this.status.increment();
            }
            logger.info(this.label + " の送り手を確認しました: " + session.getId());
            break;
        case REJECT:
            reject(session, step.reason);
            break;
        default:
            closeQuietly(session);
            break;
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus closeStatus) throws Exception {
        OPEN_SESSIONS.remove(session);
        cancelTimeout(session);
        AtomicInteger phase = phaseOf(session);
        int before = phase != null ? phase.getAndSet(PHASE_CLOSED) : PHASE_CLOSED;
        if (before == PHASE_PENDING) {
            PENDING_SESSIONS.decrementAndGet();
            logger.debug("Connection closed: " + session.getId() + ", Status: " + closeStatus);
        } else if (before == PHASE_COUNTED) {
            this.status.decrement();
            logger.info("Connection closed: " + session.getId() + ", Status: " + closeStatus);
        }
    }

    /** 確認待ちの接続の数 (テスト用) */
    static int pendingSessions() {
        return PENDING_SESSIONS.get();
    }

    private static AtomicInteger phaseOf(WebSocketSession session) {
        Object value = session.getAttributes().get(ATTR_PHASE);
        return value instanceof AtomicInteger ? (AtomicInteger) value : null;
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) throws Exception {
        logger.error("Transport error: " + exception.getMessage());
    }

    /** 確認に失敗した接続を閉じて、ログに 1 行書く (キーや証明の値は書かない) */
    private void reject(WebSocketSession session, String reason) {
        String line = "ペアリングの確認に失敗したため、接続を閉じました (" + this.label + ": " + reason + "): " + session.getId();
        long now = System.nanoTime();
        if (now - lastRejectLogNanos >= REJECT_LOG_INTERVAL_NANOS) {
            lastRejectLogNanos = now;
            logger.warn(line);
        } else {
            logger.debug(line);
        }
        cancelTimeout(session);
        closeQuietly(session);
    }

    private static PairingHandshake handshakeOf(WebSocketSession session) {
        Object value = session.getAttributes().get(ATTR_HANDSHAKE);
        return value instanceof PairingHandshake ? (PairingHandshake) value : null;
    }

    private static void cancelTimeout(WebSocketSession session) {
        Object value = session.getAttributes().remove(ATTR_TIMEOUT);
        if (value instanceof ScheduledFuture<?> future) {
            future.cancel(false);
        }
    }

    private static void closeQuietly(WebSocketSession session) {
        try {
            if (session.isOpen()) {
                session.close(CloseStatus.POLICY_VIOLATION);
            }
        } catch (IOException | RuntimeException e) {
            logger.debug("接続を閉じられませんでした: " + session.getId() + " (" + e.getMessage() + ")");
        }
    }
}
