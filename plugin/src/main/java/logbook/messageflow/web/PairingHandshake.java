package logbook.messageflow.web;

import java.io.StringReader;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import jakarta.json.Json;
import jakarta.json.JsonNumber;
import jakarta.json.JsonObject;
import jakarta.json.JsonReader;
import jakarta.json.JsonValue;
import logbook.messageflow.util.PairingCrypto;

/**
 * 1 つの接続 (WebSocket のセッション) の、ペアリングの確認の進み具合。プロトコルのバージョン 1。
 *
 * <ol>
 * <li>送り手 → {@code {"type":"mf-hello","v":1,"nonce":"<16 バイト>"}}</li>
 * <li>プラグイン → {@code {"type":"mf-hello","v":1,"nonce":"<16 バイト>","proof":HMAC(key,"mf1|server|"+port+"|"+path+"|"+送り手のnonce+"|"+プラグインのnonce)}}</li>
 * <li>送り手 → {@code {"type":"mf-auth","proof":HMAC(key,"mf1|client|"+port+"|"+path+"|"+プラグインのnonce+"|"+送り手のnonce)}}</li>
 * </ol>
 * port・path は、この接続を受けたポートと受け口 (/api・/image・/imageJson)。送り手は、自分がつないだポートと受け口で計算するので、
 * 別のポートで待ち受けたプロセスが hello・auth を本物のプラグインへ中継しても、証明が合わない。
 *
 * 確認が済むまでは、ほかのメッセージを 1 つでも受け取ったら失敗にする (受け取ったものは、キューに入れない)。
 * ただし acceptUnpaired (設定の acceptUnpairedSenders) のときは、最初のメッセージが hello でない接続を、
 * ペアリングに対応していない送り手 (LEGACY) として受け付ける。hello で始めた接続は、最後まで確認する。
 * 複数のスレッド (受信と、時間切れの見張り) から呼ばれるので、すべて synchronized。
 */
final class PairingHandshake {

    /** 確認が済む前に受け取るメッセージの大きさの上限 (文字数)。hello も auth も 100 文字くらい。 */
    static final int MAX_PRE_AUTH_LENGTH = 1024;

    enum State {
        /** 送り手の hello を待っている */
        AWAIT_HELLO,
        /** 送り手の auth を待っている */
        AWAIT_AUTH,
        /** 確認が済んだ */
        AUTHENTICATED,
        /** ペアリングに対応していない送り手 (acceptUnpaired のときだけ。最初のメッセージが hello でなかった) */
        LEGACY,
        /** 失敗した (接続を閉じる) */
        FAILED
    }

    /** 1 つのメッセージを処理した結果 */
    static final class Step {
        enum Kind {
            /** 送り手へ返事を送って、次を待つ */
            REPLY,
            /** 確認が済んだ */
            AUTHENTICATED,
            /** ペアリングに対応していない送り手と分かった。このメッセージは payload として渡す */
            LEGACY,
            /** 失敗した (今回で失敗になった)。接続を閉じて、ログに 1 行書く */
            REJECT,
            /** すでに失敗している。何もしない (閉じるだけ) */
            IGNORE
        }

        final Kind kind;
        /** REPLY のときの返事 */
        final String reply;
        /** REJECT のときの理由 (ログ用。キーや証明の値は入れない) */
        final String reason;

        private Step(Kind kind, String reply, String reason) {
            this.kind = kind;
            this.reply = reply;
            this.reason = reason;
        }

        static Step reply(String reply) {
            return new Step(Kind.REPLY, reply, null);
        }

        static Step reject(String reason) {
            return new Step(Kind.REJECT, null, reason);
        }
    }

    private static final Step AUTHENTICATED = new Step(Step.Kind.AUTHENTICATED, null, null);
    private static final Step LEGACY = new Step(Step.Kind.LEGACY, null, null);
    private static final Step IGNORE = new Step(Step.Kind.IGNORE, null, null);

    private final Supplier<byte[]> keySupplier;
    private final int port;
    private final String path;
    /**
     * ペアリングに対応していない送り手からも受け付けるか (今の設定)。従来の送り手として受け付ける、その時点で読む
     * (接続したあとに設定を OFF にしても、そのあとで従来の送り手として受け付けないため。差分レビュー 2026-12-13)
     */
    private final BooleanSupplier acceptUnpaired;
    private State state = State.AWAIT_HELLO;
    /** hello を受け取ったときのキー (途中でキーを作り直しても、この接続はこのキーで確認する) */
    private byte[] key;
    private String clientNonce;
    private String serverNonce;

    /**
     * @param keySupplier 今のキー (32 バイト)。無ければ null
     * @param port この接続を受けたポート (分からなければ 0。そのときは確認しない)
     * @param path この接続の受け口 (/api・/image・/imageJson)
     */
    PairingHandshake(Supplier<byte[]> keySupplier, int port, String path) {
        this(keySupplier, port, path, () -> false);
    }

    /** acceptUnpaired を固定するとき (テスト用) */
    PairingHandshake(Supplier<byte[]> keySupplier, int port, String path, boolean acceptUnpaired) {
        this(keySupplier, port, path, () -> acceptUnpaired);
    }

    /**
     * @param acceptUnpaired 今の設定。true なら、最初のメッセージが hello でない接続を、ペアリングに対応していない送り手として受け付ける。
     *            hello で始めた接続は、true でも最後まで確認する (失敗したら閉じる。従来の送り手の扱いには戻さない)
     */
    PairingHandshake(Supplier<byte[]> keySupplier, int port, String path, BooleanSupplier acceptUnpaired) {
        this.keySupplier = keySupplier;
        this.port = port;
        this.path = path;
        this.acceptUnpaired = acceptUnpaired;
    }

    synchronized State state() {
        return this.state;
    }

    /** payload を受け取ってよいか (確認が済んだ、またはペアリングに対応していない送り手として受け付けた) */
    synchronized boolean isAuthenticated() {
        return this.state == State.AUTHENTICATED || this.state == State.LEGACY;
    }

    /** ペアリングに対応していない送り手として受け付けた接続か */
    synchronized boolean isLegacy() {
        return this.state == State.LEGACY;
    }

    /** hello を受け取って、auth を待っているか */
    synchronized boolean isAwaitingAuth() {
        return this.state == State.AWAIT_AUTH;
    }

    /**
     * 時間切れにする。まだ確認が済んでいなければ失敗にして true (接続を閉じる)。
     * 確認が済んでいる・すでに失敗しているなら false。
     */
    synchronized boolean expire() {
        if (this.state == State.AUTHENTICATED || this.state == State.LEGACY || this.state == State.FAILED) {
            return false;
        }
        this.state = State.FAILED;
        return true;
    }

    /**
     * この接続を使えなくする (キーを作り直したとき)。確認が済んでいても失敗にする。
     * このあとのメッセージは、payload も含めて受け取らない (handleTextMessage が isAuthenticated で分ける)。
     */
    synchronized void revoke() {
        this.state = State.FAILED;
        this.key = null;
    }

    /**
     * 従来の送り手として受け付けた接続を使えなくする (設定を OFF にしたとき)。使えなくしたら true。
     * まだ何も来ていない接続・確認の途中は、そのまま (false。呼ぶ側が時間切れを付ける。最初のメッセージが hello でなければ、
     * そのときの設定を読んで断る)。
     */
    synchronized boolean revokeUnpaired() {
        if (this.state != State.LEGACY) {
            return false;
        }
        this.state = State.FAILED;
        this.key = null;
        return true;
    }

    /** まだ確認が済んでいない (何も来ていない・確認の途中) か */
    synchronized boolean isPending() {
        return this.state == State.AWAIT_HELLO || this.state == State.AWAIT_AUTH;
    }

    /** 確認が済む前のメッセージを 1 つ処理する。確認が済んだあとに呼んではいけない (payload は、ここを通さない)。 */
    synchronized Step accept(String text) {
        switch (this.state) {
        case AWAIT_HELLO:
            if (!startsHello(text) && this.acceptUnpaired.getAsBoolean()) {
                // ペアリングに対応していない送り手 (元の DevTools 拡張など)。このメッセージから payload として受け取る
                // (設定は今の値を読む。OFF なら onHello が「最初のメッセージが hello ではありません」で断る)
                this.state = State.LEGACY;
                return LEGACY;
            }
            return fail(onHello(text));
        case AWAIT_AUTH:
            return fail(onAuth(text));
        case FAILED:
            return IGNORE;
        default:
            throw new IllegalStateException("already authenticated");
        }
    }

    /** 失敗なら、状態を FAILED にする */
    private Step fail(Step step) {
        if (step.kind == Step.Kind.REJECT) {
            this.state = State.FAILED;
            this.key = null;
        }
        return step;
    }

    /**
     * hello を始めようとしているメッセージか ({"type":"mf-hello", ...} の形。中身の形が正しいかは onHello で見る)。
     * これが true なら、形が違っても従来の送り手の扱いにはしない (確認に失敗したものを、payload として受け取らないため)。
     */
    private static boolean startsHello(String text) {
        JsonObject json = parse(text);
        return json != null && "mf-hello".equals(stringOf(json, "type"));
    }

    private Step onHello(String text) {
        JsonObject json = parse(text);
        if (json == null || !"mf-hello".equals(stringOf(json, "type"))) {
            return Step.reject("最初のメッセージが hello ではありません");
        }
        if (!isVersion(json.get("v"))) {
            return Step.reject("hello のバージョンが違います");
        }
        String nonce = stringOf(json, "nonce");
        if (PairingCrypto.decodeNonce(nonce) == null) {
            return Step.reject("hello の nonce の形が違います");
        }
        byte[] currentKey = this.keySupplier.get();
        if (currentKey == null || currentKey.length != PairingCrypto.KEY_BYTES) {
            return Step.reject("プラグインのキーがありません");
        }
        if (this.port <= 0 || this.path == null) {
            return Step.reject("接続を受けたポートが分かりません");
        }
        this.key = currentKey.clone();
        this.clientNonce = nonce;
        this.serverNonce = PairingCrypto.generateNonce();
        this.state = State.AWAIT_AUTH;
        String reply = Json.createObjectBuilder()
                .add("type", "mf-hello")
                .add("v", PairingCrypto.VERSION)
                .add("nonce", this.serverNonce)
                .add("proof", PairingCrypto.encode(
                        PairingCrypto.serverProof(this.key, this.port, this.path, this.clientNonce, this.serverNonce)))
                .build()
                .toString();
        return Step.reply(reply);
    }

    private Step onAuth(String text) {
        JsonObject json = parse(text);
        if (json == null || !"mf-auth".equals(stringOf(json, "type"))) {
            return Step.reject("hello の次のメッセージが auth ではありません");
        }
        byte[] expected = PairingCrypto.clientProof(this.key, this.port, this.path, this.serverNonce, this.clientNonce);
        if (!PairingCrypto.proofMatches(stringOf(json, "proof"), expected)) {
            return Step.reject("キーが一致しません");
        }
        this.state = State.AUTHENTICATED;
        this.key = null;
        return AUTHENTICATED;
    }

    /** JSON のオブジェクトとして読む。大きすぎる・JSON でない・オブジェクトでないなら null。 */
    private static JsonObject parse(String text) {
        if (text == null || text.length() > MAX_PRE_AUTH_LENGTH) {
            return null;
        }
        try (JsonReader reader = Json.createReader(new StringReader(text))) {
            return reader.readObject();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 文字列の値。無い・文字列でないなら null。 */
    private static String stringOf(JsonObject json, String name) {
        JsonValue value = json.get(name);
        return value != null && value.getValueType() == JsonValue.ValueType.STRING ? json.getString(name) : null;
    }

    private static boolean isVersion(JsonValue value) {
        if (value == null || value.getValueType() != JsonValue.ValueType.NUMBER) {
            return false;
        }
        JsonNumber number = (JsonNumber) value;
        return number.isIntegral() && number.intValue() == PairingCrypto.VERSION;
    }
}
