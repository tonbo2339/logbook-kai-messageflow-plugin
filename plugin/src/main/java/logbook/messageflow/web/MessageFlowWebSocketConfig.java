package logbook.messageflow.web;

import java.io.StringReader;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;
import org.springframework.web.socket.server.jetty.JettyRequestUpgradeStrategy;
import org.springframework.web.socket.server.support.DefaultHandshakeHandler;

import jakarta.json.Json;
import jakarta.json.stream.JsonParser;
import logbook.messageflow.config.MessageFlowConfig;
import logbook.messageflow.queue.QueueHolder;
import logbook.messageflow.util.RequestUri;

/**
 * 元 logbook-kai-messageflow の WebSocketConfig を移植したものです。
 *
 * Spring Boot の自動設定ではなく、master が使用する Jetty 9.4 上で
 * SockJS + WebSocket を動かすため、JettyRequestUpgradeStrategy を明示的に指定しています
 * (Spring 5.3 と Jetty 9.4.57 の組み合わせで動作確認済み)。
 */
@Configuration
@EnableWebSocket
public class MessageFlowWebSocketConfig implements WebSocketConfigurer {

    private static final Logger logger = LogManager.getLogger(MessageFlowWebSocketConfig.class);
    private static final Logger trafficLogger = LogManager.getLogger("logbook.traffic");
    private static org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler sharedTaskScheduler;

    /**
     * アプリケーション終了時にTaskSchedulerを明示的に破棄する。
     * (daemon指定済みのためJVM終了はブロックしないが、行儀として停止させる)
     */
    public static void shutdownScheduler() {
        if (sharedTaskScheduler != null) {
            sharedTaskScheduler.shutdown();
        }
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        // Jetty WebSocket実装のデフォルト最大メッセージサイズ(64KB)では
        // 画像・大きめのJSONデータを受信しきれず切断されてしまうため、
        // 上限を引き上げる (20MB)。
        org.eclipse.jetty.websocket.api.WebSocketPolicy policy =
                org.eclipse.jetty.websocket.api.WebSocketPolicy.newServerPolicy();
        policy.setMaxTextMessageSize(20 * 1024 * 1024);
        policy.setMaxBinaryMessageSize(20 * 1024 * 1024);
        policy.setMaxTextMessageBufferSize(20 * 1024 * 1024);
        policy.setMaxBinaryMessageBufferSize(20 * 1024 * 1024);

        DefaultHandshakeHandler handshakeHandler = new DefaultHandshakeHandler(new JettyRequestUpgradeStrategy(policy));

        // 重要: withSockJS() はデフォルトだと内部で「非デーモンスレッド」の
        // TaskScheduler (SockJS-N という名前のスレッド) を自動生成してしまい、
        // これがmasterのウィンドウを閉じてもjavaプロセスが終了しない原因になる。
        // 必ずデーモンスレッドのTaskSchedulerを明示的に渡すこと。
        org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler taskScheduler =
                new org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler();
        taskScheduler.setPoolSize(4);
        taskScheduler.setThreadNamePrefix("messageflow-sockjs-");
        taskScheduler.setDaemon(true);
        taskScheduler.initialize();
        sharedTaskScheduler = taskScheduler;

        // どの受け口も、まずペアリングの確認をして、済んだ接続のメッセージだけをキューに入れる (PairedWebSocketHandler)。
        // 設定の acceptUnpairedSenders (既定は ON) なら、ペアリングに対応していない送り手 (最初のメッセージが hello でない) も受け付ける
        java.util.function.Supplier<byte[]> key = () -> MessageFlowConfig.getInstance().getPairingKeyBytes();
        java.util.concurrent.ScheduledExecutorService timer = taskScheduler.getScheduledExecutor();
        registerChannel(registry, WebSocketStatus.API, "API", "/api", () -> QueueHolder.getInstance().getAPIQueue(),
                key, timer, handshakeHandler, taskScheduler);
        registerChannel(registry, WebSocketStatus.IMAGE, "Image", "/image", () -> QueueHolder.getInstance().getImageQueue(),
                key, timer, handshakeHandler, taskScheduler);
        registerChannel(registry, WebSocketStatus.IMAGE_JSON, "ImageJson", "/imageJson", () -> QueueHolder.getInstance().getImageJsonQueue(),
                key, timer, handshakeHandler, taskScheduler);
    }

    /** 1 つの受け口のハンドラーを作って登録する (path は、登録先と、ペアリングの証明に使う) */
    private static void registerChannel(WebSocketHandlerRegistry registry, WebSocketStatus status, String label, String path,
            java.util.function.Supplier<logbook.messageflow.queue.PayloadQueue> queue, java.util.function.Supplier<byte[]> key,
            java.util.concurrent.ScheduledExecutorService timer, DefaultHandshakeHandler handshakeHandler,
            org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler taskScheduler) {
        PairedWebSocketHandler handler = new PairedWebSocketHandler(status, label, path,
                (session, message) -> handleAndOffer(session, message, queue.get(), label), key,
                () -> MessageFlowConfig.getInstance().isAcceptUnpairedSenders(), timer, AUTH_TIMEOUT_MILLIS);
        register(registry, handler, path, handshakeHandler, taskScheduler);
    }

    /** ペアリングの確認が済むまでの上限 (接続から。ペアリングに対応していない送り手も受け付けるときは、hello から) */
    static final long AUTH_TIMEOUT_MILLIS = 3_000;

    /**
     * つないでよい送り手の Origin。拡張機能 (Chrome・Firefox) のバックグラウンドからの接続だけ。
     * 七四式フック (C# の ClientWebSocket) は Origin を付けないので、Spring の決まりで通る (Origin の無い要求は同じオリジンとみなす)。
     * Web ページ (http・https の Origin) からは、つながせない。
     * (セキュリティ監査 2026-12-13: 元は "*" で、どの Web ページからでも API や画像を送り込めた)
     * Origin の無い接続は、ブラウザ以外のどのローカルのプログラムからでも作れるので、つないだあとのペアリングの確認
     * (PairedWebSocketHandler) で、キーを知っている送り手だけを受け付ける。
     */
    static final String[] ALLOWED_ORIGIN_PATTERNS = { "chrome-extension://*", "moz-extension://*" };

    /**
     * 1 つの受け口を登録する。
     * SockJS の HTTP の送り方 (xhr_send など。本文の大きさの上限が効かない) は、RequestPathFilter で止める
     * (setTransportHandlers で WebSocket だけにすると、ServletContext が WebSocket の部品に渡らなくなるため、使わない)。
     */
    private static void register(WebSocketHandlerRegistry registry, org.springframework.web.socket.WebSocketHandler handler,
            String path, DefaultHandshakeHandler handshakeHandler,
            org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler taskScheduler) {
        registry.addHandler(handler, path)
                .setHandshakeHandler(handshakeHandler)
                .setAllowedOriginPatterns(ALLOWED_ORIGIN_PATTERNS)
                .withSockJS()
                .setTaskScheduler(taskScheduler)
                .setHeartbeatTime(20000)
                .setWebSocketEnabled(true)
                .setStreamBytesLimit(32 * 1024 * 1024);
    }

    private static void handleAndOffer(WebSocketSession session, TextMessage message,
            logbook.messageflow.queue.PayloadQueue queue, String label) throws Exception {
        String payload = message.getPayload();
        if (logger.isDebugEnabled()) {
            logger.debug(label + " received message size : " + payload.length());
        }

        if (QueueHolder.getInstance().isShuttingDown()) {
            logger.warn(label + " queue is shutting down. Skipping message processing.");
            session.sendMessage(new TextMessage("shutdown"));
            return;
        }

        payload = addReceivedTime(payload);

        String uri = RequestUri.forLog(extractUri(payload));

        // ためる上限を超えるときは受け取らない (航海日誌改が止まっている・送られすぎ。PayloadQueue)
        if (!queue.offer(payload)) {
            logger.warn(label + " のキューがいっぱいのため、受け取りませんでした: " + uri);
            session.sendMessage(new TextMessage("busy"));
            return;
        }

        trafficLogger.info("WebSocket受信(" + label + "): " + uri + " 受信バイト数 : " + payload.length());
        session.sendMessage(new TextMessage("ok"));
    }

    /**
     * ログ出力用に、payload のトップレベルの "uri" の値だけを取り出す。
     * 画像やマスターデータは数MBになるため、全体を解析せずストリーミングで読み、
     * 見つかった時点で打ち切る (Chrome拡張は uri をボディより前に送ってくる)。
     */
    private static String extractUri(String payload) {
        try (JsonParser parser = Json.createParser(new StringReader(payload))) {
            int depth = 0;
            while (parser.hasNext()) {
                JsonParser.Event event = parser.next();
                switch (event) {
                case START_OBJECT:
                case START_ARRAY:
                    depth++;
                    break;
                case END_OBJECT:
                case END_ARRAY:
                    depth--;
                    break;
                case KEY_NAME:
                    if (depth == 1 && "uri".equals(parser.getString())) {
                        if (parser.next() == JsonParser.Event.VALUE_STRING) {
                            return parser.getString();
                        }
                        return "unknown";
                    }
                    break;
                default:
                    break;
                }
            }
        } catch (Exception e) {
            // ログ用のため無視
        }
        return "unknown";
    }

    /**
     * payloadに受信時間を追加する
     */
    private static String addReceivedTime(String payload) {
        if (payload == null) {
            return null;
        }
        String trimmed = payload.trim();
        if (trimmed.endsWith("}")) {
            return trimmed.substring(0, trimmed.length() - 1) + ",\"receivedTime\":" + System.currentTimeMillis() + "}";
        }
        return payload;
    }
}
