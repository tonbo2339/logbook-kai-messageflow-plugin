package logbook.messageflow.web;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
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
 * <li>接続から authTimeoutMillis (3 秒) のうちに確認が済まなければ、閉じる</li>
 * <li>設定の acceptUnpairedSenders (既定は ON) のときは、最初のメッセージが hello でない接続を、ペアリングに対応していない送り手
 * (元の DevTools 拡張など) として受け付ける。この送り手は、最初のメッセージまで長く黙っていることがあるので、接続からの時間切れは無し
 * (hello を受け取ってから authTimeoutMillis のうちに確認が済まなければ閉じる)。hello で始めた接続は、最後まで確認する</li>
 * <li>確認待ちの接続は MAX_PENDING_SESSIONS 本まで。超えたら、いちばん古い確認待ちが 1 秒より古ければ、それを閉じて新しい接続を受け付ける
 * (キーの無いプログラムが確認待ちで埋めても、送り手は入れるように)。どれも 1 秒より新しければ、新しい接続のほうを断る
 * (確認待ちを素早く回し続けても、確認の途中の送り手を追い出せないように)</li>
 * <li>ペアリングなしで受け付けた接続は MAX_LEGACY_SESSIONS 本まで。超えたら、60 秒より長く黙っている接続を閉じて受け付け、
 * そういう接続が無ければ、新しい接続のほうを断る</li>
 * <li>証明は、接続を受けたポートと受け口 (path) に結びつける ({@link PairingHandshake})</li>
 * <li>接続数 ({@link WebSocketStatus}。タイトルバーの「接続中」と切断の通知に使う) は、確認が済んだ接続と、
 * ペアリングに対応していない送り手として受け付けた接続 (最初のメッセージのあと) を数える</li>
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
    /**
     * 上限に達したとき、追い出してよい確認待ちの古さ。これより新しいものしかなければ、新しい接続のほうを断る。
     * 本物の送り手は数ミリ秒で確認を済ませるので、最初の 1 秒は守る (確認しない接続を素早く開き続けても、
     * 確認の途中の送り手を追い出せないように。差分レビュー 2026-12-13)。
     */
    static final long MIN_EVICT_AGE_NANOS = TimeUnit.SECONDS.toNanos(1);
    /**
     * ペアリングなしで受け付けた接続の数の上限 (3 つの受け口の合計)。送り手は 1 つにつき 3 本なので、4 つ分。
     * 受け付けたあとは確認待ちから外れるので、別に数える (キーの無いプログラムが、受け付けられた接続を大量に持ち続けないように。
     * 差分レビュー 2026-12-13)。上限に達したら、LEGACY_IDLE_EVICT_NANOS より長く何も送っていない接続を閉じて受け付ける
     * (キーの無いプログラムが黙った接続で埋めても、本物の送り手が入れるように)。そういう接続が無ければ、新しい接続のほうを断る。
     * キーの無いプログラムが、送り続ける接続で埋めれば、ペアリングなしの送り手は入れない (割り切り。そのプログラムは、
     * acceptUnpairedSenders が ON のあいだ、どのみち偽の通信を送れる。確実につなぐには、ペアリングキーを使う。キーで確認した接続は、この上限に数えない)
     */
    static final int MAX_LEGACY_SESSIONS = 12;
    /** 上限に達したとき、閉じてよいペアリングなしの接続の、何も送っていない時間 */
    static final long LEGACY_IDLE_EVICT_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final AtomicInteger LEGACY_SESSIONS = new AtomicInteger();
    /** ペアリングなしの接続を受け付けるとき (上限の確認と、閉じる接続の選択) に同期する */
    private static final Object LEGACY_LOCK = new Object();
    /** 確認待ちの接続と、できた時刻 (System.nanoTime。古い順)。PENDING_SESSIONS で同期する */
    private static final Map<WebSocketSession, Long> PENDING_SESSIONS = new LinkedHashMap<>();

    /** 接続の数え方: 確認待ち (PENDING_SESSIONS に入れる) → 確認済み (WebSocketStatus に数える) → 閉じた */
    private static final int PHASE_PENDING = 0;
    private static final int PHASE_COUNTED = 1;
    private static final int PHASE_CLOSED = 2;

    private static final String ATTR_HANDSHAKE = PairedWebSocketHandler.class.getName() + ".handshake";
    private static final String ATTR_TIMEOUT = PairedWebSocketHandler.class.getName() + ".timeout";
    private static final String ATTR_PHASE = PairedWebSocketHandler.class.getName() + ".phase";
    private static final String ATTR_LABEL = PairedWebSocketHandler.class.getName() + ".label";
    /** この接続を受け持つハンドラー (closeUnpaired が、そのハンドラーの時間切れを付けるため) */
    private static final String ATTR_HANDLER = PairedWebSocketHandler.class.getName() + ".handler";
    /** ペアリングなしで受け付けた接続 (LEGACY_SESSIONS に数えた) の印。閉じたときに数を戻す */
    private static final String ATTR_LEGACY = PairedWebSocketHandler.class.getName() + ".legacy";
    /** ペアリングなしの接続が、最後にメッセージを送ってきた時刻 (clock) */
    private static final String ATTR_LAST_ACTIVITY = PairedWebSocketHandler.class.getName() + ".lastActivity";

    /** 確認が済んだあとのメッセージを渡す先 */
    @FunctionalInterface
    public interface PayloadHandler {
        void handle(WebSocketSession session, TextMessage message) throws Exception;
    }

    private final WebSocketStatus status;
    private final String label;
    private final String path;
    private final PayloadHandler payloadHandler;
    private final Supplier<byte[]> keySupplier;
    private final BooleanSupplier acceptUnpaired;
    private final ScheduledExecutorService scheduler;
    private final long authTimeoutMillis;
    private final LongSupplier clock;

    /**
     * @param status 接続数を数える先
     * @param label ログに書く受け口の名前 (API など)
     * @param path 受け口のパス (/api・/image・/imageJson)。証明に入れる
     * @param payloadHandler 確認が済んだあとのメッセージを渡す先
     * @param keySupplier 今のキー (32 バイト)
     * @param acceptUnpaired ペアリングに対応していない送り手からも受け付けるか (接続したときと、従来の送り手として受け付けるときに読む)
     * @param scheduler 時間切れの見張りに使う (daemon のスレッドのもの)
     * @param authTimeoutMillis 確認が済むまでの上限 (受け付けないときは接続から、受け付けるときは hello から)
     */
    public PairedWebSocketHandler(WebSocketStatus status, String label, String path, PayloadHandler payloadHandler,
            Supplier<byte[]> keySupplier, BooleanSupplier acceptUnpaired, ScheduledExecutorService scheduler,
            long authTimeoutMillis) {
        this(status, label, path, payloadHandler, keySupplier, acceptUnpaired, scheduler, authTimeoutMillis, System::nanoTime);
    }

    /** clock: 確認待ちの古さを測る時計 (System.nanoTime と同じ単位。テストでずらす) */
    PairedWebSocketHandler(WebSocketStatus status, String label, String path, PayloadHandler payloadHandler,
            Supplier<byte[]> keySupplier, BooleanSupplier acceptUnpaired, ScheduledExecutorService scheduler,
            long authTimeoutMillis, LongSupplier clock) {
        this.status = status;
        this.label = label;
        this.path = path;
        this.payloadHandler = payloadHandler;
        this.keySupplier = keySupplier;
        this.acceptUnpaired = acceptUnpaired;
        this.scheduler = scheduler;
        this.authTimeoutMillis = authTimeoutMillis;
        this.clock = clock;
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

    /**
     * acceptUnpairedSenders を OFF にしたとき (設定を OFF にしてから呼ぶ): 従来の送り手として受け付けた接続を閉じ、
     * 時間切れの付いていない確認待ち (ON のあいだに開いた接続) に、今から authTimeoutMillis の時間切れを付ける。
     * キーで確認した接続は、そのまま。確認待ちが、このあと hello でないメッセージを送っても、そのときの設定 (OFF) を読んで断る。
     */
    public static void closeUnpaired() {
        for (WebSocketSession session : OPEN_SESSIONS) {
            PairingHandshake handshake = handshakeOf(session);
            if (handshake == null) {
                continue;
            }
            if (handshake.revokeUnpaired()) {
                closeQuietly(session);
            } else if (handshake.isPending() && session.getAttributes().get(ATTR_HANDLER) instanceof PairedWebSocketHandler owner) {
                owner.scheduleTimeoutIfAbsent(session, handshake);
            }
        }
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        // 設定は、従来の送り手として受け付けるときに、もう一度読む (PairingHandshake)。ここでは時間切れを付けるかだけに使う
        PairingHandshake handshake = new PairingHandshake(this.keySupplier, localPort(session), this.path, this.acceptUnpaired);
        AtomicInteger phase = new AtomicInteger(PHASE_PENDING);
        session.getAttributes().put(ATTR_HANDSHAKE, handshake);
        session.getAttributes().put(ATTR_PHASE, phase);
        session.getAttributes().put(ATTR_LABEL, this.label);
        session.getAttributes().put(ATTR_HANDLER, this);
        // 設定を読む前に OPEN_SESSIONS へ入れる (このあいだに OFF にされても、closeUnpaired がこの接続に時間切れを付けられるように)
        OPEN_SESSIONS.add(session);
        boolean legacyAllowed = this.acceptUnpaired.getAsBoolean();
        WebSocketSession oldest = null;
        boolean refuse = false;
        long now = this.clock.getAsLong();
        synchronized (PENDING_SESSIONS) {
            if (PENDING_SESSIONS.size() >= MAX_PENDING_SESSIONS) {
                Map.Entry<WebSocketSession, Long> first = PENDING_SESSIONS.entrySet().iterator().next();
                if (now - first.getValue() >= MIN_EVICT_AGE_NANOS) {
                    oldest = first.getKey();
                    PENDING_SESSIONS.remove(oldest);
                } else {
                    // どれもできたばかり: 確認の途中の送り手を追い出さないように、新しい接続のほうを断る
                    refuse = true;
                }
            }
            if (!refuse) {
                PENDING_SESSIONS.put(session, now);
            }
        }
        if (refuse) {
            phase.set(PHASE_CLOSED);
            handshake.expire();
            reject(session, "確認待ちの接続が多すぎます");
            return;
        }
        if (oldest != null) {
            // 上限を超えたら、1 秒より古い、いちばん古い確認待ちを閉じる (確認が済みかけていたら、そのまま)
            PairingHandshake old = handshakeOf(oldest);
            if (old == null || old.expire()) {
                reject(oldest, "確認待ちの接続が多すぎるため、古いものを閉じました");
            }
        }
        // 確認が済むまでは DEBUG だけ (確認しない接続を繰り返されても、ログを増やさない)
        logger.debug("Connection established: " + session.getId());
        if (!legacyAllowed) {
            scheduleTimeoutIfAbsent(session, handshake);
        }
        // 受け付けるときは、ペアリングに対応していない送り手が最初のメッセージまで黙っていてよいように、ここでは時間切れを付けない
        // (hello を受け取ったとき・設定を OFF にしたときに付ける。黙ったままの接続は、確認待ちの上限と追い出しで抑える)
    }

    /** まだ時間切れが付いていなければ、今から authTimeoutMillis のうちに確認が済まなければ閉じる、を付ける */
    private void scheduleTimeoutIfAbsent(WebSocketSession session, PairingHandshake handshake) {
        synchronized (handshake) { // 接続・hello・closeUnpaired から同時に呼ばれても、1 つだけ付ける
            if (session.getAttributes().containsKey(ATTR_TIMEOUT)) {
                return;
            }
            ScheduledFuture<?> timeout = this.scheduler.schedule(() -> {
                if (handshake.expire()) {
                    reject(session, "時間内に確認が済みませんでした");
                }
            }, this.authTimeoutMillis, TimeUnit.MILLISECONDS);
            session.getAttributes().put(ATTR_TIMEOUT, timeout);
        }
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
            if (session.getAttributes().containsKey(ATTR_LEGACY)) {
                session.getAttributes().put(ATTR_LAST_ACTIVITY, this.clock.getAsLong());
            }
            this.payloadHandler.handle(session, message);
            return;
        }
        PairingHandshake.Step step = handshake.accept(message.getPayload());
        switch (step.kind) {
        case REPLY:
            // 接続からの時間切れが無い (ペアリングに対応していない送り手も受け付ける) とき: hello から数える
            scheduleTimeoutIfAbsent(session, handshake);
            session.sendMessage(new TextMessage(step.reply));
            break;
        case AUTHENTICATED:
            cancelTimeout(session);
            countSession(session);
            logger.info(this.label + " の送り手を確認しました: " + session.getId());
            break;
        case LEGACY:
            if (!admitLegacy(session)) {
                reject(session, "ペアリングなしの接続が多すぎます");
                break;
            }
            countSession(session);
            logger.info(this.label + " の送り手を、ペアリングなしで受け付けました (ペアリングに対応していない送り手): " + session.getId());
            this.payloadHandler.handle(session, message);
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
        // 閉じた印 (PHASE_CLOSED) を付けてから、数を戻す (admitLegacy は、印を付けてから閉じたかを見るので、どちらかが必ず戻す)
        releaseLegacy(session);
        if (before == PHASE_PENDING) {
            removePending(session);
            logger.debug("Connection closed: " + session.getId() + ", Status: " + closeStatus);
        } else if (before == PHASE_COUNTED) {
            this.status.decrement();
            logger.info("Connection closed: " + session.getId() + ", Status: " + closeStatus);
        }
    }

    /** 確認待ちから外して、接続数に数える。別のスレッドで先に閉じていたら (closeAll・時間切れ)、数えない */
    private void countSession(WebSocketSession session) {
        AtomicInteger phase = phaseOf(session);
        if (phase != null && phase.compareAndSet(PHASE_PENDING, PHASE_COUNTED)) {
            removePending(session);
            this.status.increment();
        }
    }

    /**
     * ペアリングなしの接続として数えて、印を付ける。上限に達していたら、長く黙っている接続を閉じて受け付ける。
     * そういう接続が無いとき・この接続がもう閉じていたときは false (数えない)
     */
    private boolean admitLegacy(WebSocketSession session) {
        WebSocketSession idle = null;
        // 上限の確認・閉じる接続の選択・数え直しを、まとめて行う (同時に受け付ける接続が、同じ接続を選んで上限を超えないように)
        synchronized (LEGACY_LOCK) {
            if (LEGACY_SESSIONS.get() >= MAX_LEGACY_SESSIONS) {
                idle = oldestIdleLegacy();
                if (idle == null) {
                    return false;
                }
                releaseLegacy(idle); // 閉じる接続の分は、ここで戻す (ほかの接続が選ばないように、印も外す)
            }
            session.getAttributes().put(ATTR_LAST_ACTIVITY, this.clock.getAsLong());
            session.getAttributes().put(ATTR_LEGACY, Boolean.TRUE);
            LEGACY_SESSIONS.incrementAndGet();
        }
        if (idle != null) {
            PairingHandshake idleHandshake = handshakeOf(idle);
            if (idleHandshake != null) {
                idleHandshake.revoke(); // 閉じるのに失敗しても、この接続からは受け取らない
            }
            logger.info("長く使われていない、ペアリングなしの接続を閉じました (" + idle.getAttributes().getOrDefault(ATTR_LABEL, this.label)
                    + "): " + idle.getId());
            closeQuietly(idle);
        }
        // 別のスレッドで同時に閉じていたら、afterConnectionClosed が印を見落としているので、ここで戻す
        AtomicInteger phase = phaseOf(session);
        if ((phase != null && phase.get() == PHASE_CLOSED) || !session.isOpen()) {
            releaseLegacy(session);
            return false;
        }
        return true;
    }

    /** ペアリングなしの接続の印を外して、数を戻す (印が残っているときだけ。2 度は戻さない) */
    private static void releaseLegacy(WebSocketSession session) {
        if (session.getAttributes().remove(ATTR_LEGACY) != null) {
            LEGACY_SESSIONS.decrementAndGet();
        }
    }

    /** ペアリングなしの接続のうち、LEGACY_IDLE_EVICT_NANOS より長く黙っている、いちばん古いもの。無ければ null */
    private WebSocketSession oldestIdleLegacy() {
        long now = this.clock.getAsLong();
        WebSocketSession oldest = null;
        long oldestAt = Long.MAX_VALUE;
        for (WebSocketSession s : OPEN_SESSIONS) {
            if (!s.getAttributes().containsKey(ATTR_LEGACY)) {
                continue;
            }
            Object at = s.getAttributes().get(ATTR_LAST_ACTIVITY);
            if (at instanceof Long && now - (Long) at > LEGACY_IDLE_EVICT_NANOS && (Long) at < oldestAt) {
                oldest = s;
                oldestAt = (Long) at;
            }
        }
        return oldest;
    }

    /** ペアリングなしで受け付けた接続の数 (テスト用) */
    static int legacySessions() {
        return LEGACY_SESSIONS.get();
    }

    /** 確認待ちの接続の数 (テスト用) */
    static int pendingSessions() {
        synchronized (PENDING_SESSIONS) {
            return PENDING_SESSIONS.size();
        }
    }

    private static void removePending(WebSocketSession session) {
        synchronized (PENDING_SESSIONS) {
            PENDING_SESSIONS.remove(session);
        }
    }

    /** 接続を受けたポート。分からなければ 0 (そのときは確認できないので、hello で断る) */
    private static int localPort(WebSocketSession session) {
        try {
            InetSocketAddress local = session.getLocalAddress();
            return local != null ? local.getPort() : 0;
        } catch (RuntimeException e) {
            return 0;
        }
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
        Object label = session.getAttributes().getOrDefault(ATTR_LABEL, this.label); // 追い出した古い接続は、別の受け口のことがある
        String line = "ペアリングの確認に失敗したため、接続を閉じました (" + label + ": " + reason + "): " + session.getId();
        long now = System.nanoTime();
        if (now - lastRejectLogNanos >= REJECT_LOG_INTERVAL_NANOS) {
            lastRejectLogNanos = now;
            logger.warn(line);
        } else {
            logger.debug(line);
        }
        cancelTimeout(session);
        PairingHandshake handshake = handshakeOf(session);
        if (handshake != null) {
            handshake.revoke(); // 閉じるのに失敗しても、この接続からは受け取らない (ペアリングなしで受け付けたあとに断る場合もある)
        }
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
