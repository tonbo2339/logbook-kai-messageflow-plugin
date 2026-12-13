package logbook.messageflow.web;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.StringReader;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import jakarta.json.Json;
import jakarta.json.JsonObject;
import logbook.messageflow.util.PairingCrypto;
import logbook.messageflow.web.PairingHandshake.State;
import logbook.messageflow.web.PairingHandshake.Step;

class PairingHandshakeTest {

    private final byte[] key = PairingCrypto.decodeKey(PairingCrypto.generateKey());
    private final byte[] otherKey = PairingCrypto.decodeKey(PairingCrypto.generateKey());

    @Test
    void goodKeyAuthenticates() {
        PairingHandshake hs = new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH);
        TestClient client = new TestClient(this.key);
        Step reply = hs.accept(client.hello());
        assertEquals(Step.Kind.REPLY, reply.kind);
        assertTrue(client.verifyServer(reply.reply), "送り手から見て、プラグインの証明が合う");
        JsonObject json = Json.createReader(new StringReader(reply.reply)).readObject();
        assertEquals(22, json.getString("nonce").length());
        assertFalse(reply.reply.contains(PairingCrypto.encode(this.key)), "返事にキーそのものは入らない");
        assertEquals(State.AWAIT_AUTH, hs.state());
        assertEquals(Step.Kind.AUTHENTICATED, hs.accept(client.auth()).kind);
        assertTrue(hs.isAuthenticated());
        assertFalse(hs.expire(), "確認が済んだあとは、時間切れにならない");
    }

    @Test
    void clientWithWrongKeyIsRejected() {
        PairingHandshake hs = new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH);
        TestClient client = new TestClient(this.otherKey);
        Step reply = hs.accept(client.hello());
        // 送り手の側: プラグインの証明が自分のキーと合わない (ここで止めるのが正しい送り手)
        assertFalse(client.verifyServer(reply.reply));
        // それでも auth を送ってきた送り手は、プラグインの側で断る
        Step step = hs.accept(client.auth());
        assertEquals(Step.Kind.REJECT, step.kind);
        assertEquals("キーが一致しません", step.reason);
        assertEquals(State.FAILED, hs.state());
    }

    @Test
    void serverWithWrongKeyCannotProveIt() {
        // キーを知らないサーバー (別のプロセス) の返事は、送り手の側で合わない
        PairingHandshake impostor = new PairingHandshake(() -> this.otherKey, TestClient.PORT, TestClient.PATH);
        TestClient client = new TestClient(this.key);
        assertFalse(client.verifyServer(impostor.accept(client.hello()).reply));
    }

    @Test
    void relayedProofFromAnotherPortFails() {
        // 送り手はポート B (古いポートを先に使ったプロセス) につないだ。そのプロセスは hello を、ポート A の本物のプラグインへ中継する
        int portA = TestClient.PORT;
        int portB = TestClient.PORT + 1;
        PairingHandshake realPlugin = new PairingHandshake(() -> this.key, portA, TestClient.PATH);
        TestClient sender = new TestClient(this.key, portB, TestClient.PATH);
        Step relayed = realPlugin.accept(sender.hello());
        assertEquals(Step.Kind.REPLY, relayed.kind);
        assertFalse(sender.verifyServer(relayed.reply), "ポート A の証明は、ポート B につないだ送り手では通らない");
        // 送り手が (誤って) auth を送っても、ポート B で計算した証明は、ポート A の本物で通らない
        assertEquals(Step.Kind.REJECT, realPlugin.accept(sender.auth()).kind);
    }

    @Test
    void proofForAnotherPathFails() {
        PairingHandshake imagePlugin = new PairingHandshake(() -> this.key, TestClient.PORT, "/image");
        TestClient apiSender = new TestClient(this.key, TestClient.PORT, "/api");
        assertFalse(apiSender.verifyServer(imagePlugin.accept(apiSender.hello()).reply), "/image の証明は、/api につないだ送り手では通らない");
        assertEquals(Step.Kind.REJECT, imagePlugin.accept(apiSender.auth()).kind);
        // 同じポート・同じ受け口なら通る
        PairingHandshake same = new PairingHandshake(() -> this.key, TestClient.PORT, "/image");
        TestClient imageSender = new TestClient(this.key, TestClient.PORT, "/image");
        assertTrue(imageSender.verifyServer(same.accept(imageSender.hello()).reply));
        assertEquals(Step.Kind.AUTHENTICATED, same.accept(imageSender.auth()).kind);
    }

    @Test
    void unknownLocalPortRejects() {
        assertEquals(Step.Kind.REJECT, new PairingHandshake(() -> this.key, 0, TestClient.PATH).accept(new TestClient(this.key).hello()).kind);
    }

    @Test
    void payloadBeforeHelloIsRejected() {
        PairingHandshake hs = new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH);
        Step step = hs.accept("{\"method\":\"POST\",\"uri\":\"/kcsapi/api_port/port\",\"postData\":\"api_token=x\"}");
        assertEquals(Step.Kind.REJECT, step.kind);
        assertEquals(State.FAILED, hs.state());
        assertEquals(Step.Kind.IGNORE, hs.accept(new TestClient(this.key).hello()).kind, "失敗したあとは、hello も受け付けない");
    }

    @Test
    void legacyFirstMessageWhenUnpairedAllowed() {
        PairingHandshake hs = new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH, true);
        assertEquals(Step.Kind.LEGACY, hs.accept("{\"method\":\"POST\",\"uri\":\"/kcsapi/api_port/port\",\"postData\":\"api_token=x\"}").kind);
        assertEquals(State.LEGACY, hs.state());
        assertTrue(hs.isAuthenticated() && hs.isLegacy(), "このあとは payload を受け取る");
        assertFalse(hs.expire(), "受け付けた従来の送り手は、時間切れにしない");
        // 大きいもの・JSON でないもの・type の無い JSON も、従来の送り手の payload
        for (String text : new String[] { "x".repeat(PairingHandshake.MAX_PRE_AUTH_LENGTH + 1), "not json", "{\"type\":\"mf-auth\"}", "[]" }) {
            PairingHandshake other = new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH, true);
            assertEquals(Step.Kind.LEGACY, other.accept(text).kind, text.length() > 40 ? "large" : text);
        }
    }

    @Test
    void helloShapedFirstMessageNeverBecomesLegacy() {
        String[] badHellos = {
                "{\"type\":\"mf-hello\",\"v\":1,\"nonce\":\"AAAAAAAAAAAAAAAAAAAA\"}", // 15 バイト
                "{\"type\":\"mf-hello\",\"v\":2,\"nonce\":\"AAAAAAAAAAAAAAAAAAAAAA\"}", // バージョン違い
                "{\"type\":\"mf-hello\"}", // nonce なし
        };
        for (String text : badHellos) {
            PairingHandshake hs = new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH, true);
            assertEquals(Step.Kind.REJECT, hs.accept(text).kind, text);
            assertEquals(State.FAILED, hs.state());
        }
        // 正しい hello のあとは、受け付ける設定でも auth が必要
        PairingHandshake hs = new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH, true);
        TestClient client = new TestClient(this.key);
        assertEquals(Step.Kind.REPLY, hs.accept(client.hello()).kind);
        assertTrue(hs.isAwaitingAuth());
        assertEquals(Step.Kind.REJECT, hs.accept("{\"method\":\"POST\",\"uri\":\"/kcsapi/api_port/port\"}").kind);
        assertFalse(hs.isAuthenticated());
    }

    @Test
    void revokeUnpairedOnlyAffectsLegacySessions() {
        PairingHandshake legacy = new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH, true);
        legacy.accept("{\"uri\":\"/kcsapi/x\"}");
        assertTrue(legacy.revokeUnpaired());
        assertFalse(legacy.isAuthenticated());
        PairingHandshake idle = new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH, true);
        assertFalse(idle.revokeUnpaired(), "まだ何も来ていない接続は、そのまま (呼ぶ側が時間切れを付ける)");
        assertTrue(idle.isPending());
        PairingHandshake paired = new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH, true);
        TestClient client = new TestClient(this.key);
        client.verifyServer(paired.accept(client.hello()).reply);
        paired.accept(client.auth());
        assertFalse(paired.revokeUnpaired(), "キーで確認した接続は、そのまま");
        assertTrue(paired.isAuthenticated() && !paired.isPending());
    }

    @Test
    void settingIsReadWhenTheFirstMessageArrives() {
        // 接続したときは ON、最初のメッセージの前に OFF になった
        java.util.concurrent.atomic.AtomicBoolean setting = new java.util.concurrent.atomic.AtomicBoolean(true);
        PairingHandshake hs = new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH, setting::get);
        setting.set(false);
        assertEquals(Step.Kind.REJECT, hs.accept("{\"uri\":\"/kcsapi/x\"}").kind, "OFF になったあとは、従来の送り手として受け付けない");
        assertFalse(hs.isAuthenticated());
        // 接続したときは OFF、最初のメッセージの前に ON になった
        setting.set(false);
        PairingHandshake later = new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH, setting::get);
        setting.set(true);
        assertEquals(Step.Kind.LEGACY, later.accept("{\"uri\":\"/kcsapi/x\"}").kind);
    }

    @Test
    void payloadInsteadOfAuthIsRejected() {
        PairingHandshake hs = new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH);
        TestClient client = new TestClient(this.key);
        client.verifyServer(hs.accept(client.hello()).reply);
        assertEquals(Step.Kind.REJECT, hs.accept("{\"method\":\"POST\",\"uri\":\"/kcsapi/api_port/port\"}").kind);
        assertEquals(Step.Kind.IGNORE, hs.accept(client.auth()).kind);
        assertFalse(hs.isAuthenticated());
    }

    @Test
    void authWithoutHelloIsRejected() {
        PairingHandshake hs = new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH);
        assertEquals(Step.Kind.REJECT, hs.accept("{\"type\":\"mf-auth\",\"proof\":\"" + PairingCrypto.generateKey() + "\"}").kind);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "AAAAAAAAAAAAAAAAAAAAA", // 15 バイト
            "AAAAAAAAAAAAAAAAAAAAAAAA", // 18 バイト
            "AAAAAAAAAAAAAAAAAAAAAA==", // パディングつき
            "AAAAAAAAAAAAAAAAAAAA+A", // base64url でない文字
            "",
    })
    void malformedNonceIsRejected(String nonce) {
        PairingHandshake hs = new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH);
        Step step = hs.accept("{\"type\":\"mf-hello\",\"v\":1,\"nonce\":\"" + nonce + "\"}");
        assertEquals(Step.Kind.REJECT, step.kind);
        assertEquals(State.FAILED, hs.state());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"type\":\"mf-hello\",\"v\":2,\"nonce\":\"AAAAAAAAAAAAAAAAAAAAAA\"}", // バージョン違い
            "{\"type\":\"mf-hello\",\"v\":\"1\",\"nonce\":\"AAAAAAAAAAAAAAAAAAAAAA\"}", // バージョンが文字列
            "{\"type\":\"mf-hello\",\"nonce\":\"AAAAAAAAAAAAAAAAAAAAAA\"}", // バージョンなし
            "{\"type\":\"mf-hello\",\"v\":1,\"nonce\":16}", // nonce が数値
            "{\"type\":\"mf-hello\",\"v\":1}", // nonce なし
            "[\"mf-hello\"]", // オブジェクトでない
            "not json",
            "o",
    })
    void malformedHelloIsRejected(String text) {
        assertEquals(Step.Kind.REJECT, new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH).accept(text).kind);
    }

    @Test
    void oversizedPreAuthMessageIsRejectedWithoutParsing() {
        String big = "{\"type\":\"mf-hello\",\"v\":1,\"nonce\":\"AAAAAAAAAAAAAAAAAAAAAA\",\"pad\":\""
                + "x".repeat(PairingHandshake.MAX_PRE_AUTH_LENGTH) + "\"}";
        assertEquals(Step.Kind.REJECT, new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH).accept(big).kind);
    }

    @Test
    void missingServerKeyRejects() {
        assertEquals(Step.Kind.REJECT, new PairingHandshake(() -> null, TestClient.PORT, TestClient.PATH).accept(new TestClient(this.key).hello()).kind);
    }

    @Test
    void expireOnlyBeforeAuthentication() {
        PairingHandshake hs = new PairingHandshake(() -> this.key, TestClient.PORT, TestClient.PATH);
        assertTrue(hs.expire());
        assertFalse(hs.expire(), "2 回目は false (閉じる・ログは 1 回だけ)");
        assertEquals(Step.Kind.IGNORE, hs.accept(new TestClient(this.key).hello()).kind);
    }

    @Test
    void keyChangedAfterHelloStillUsesHelloKey() {
        byte[][] current = { this.key };
        PairingHandshake hs = new PairingHandshake(() -> current[0], TestClient.PORT, TestClient.PATH);
        TestClient client = new TestClient(this.key);
        assertTrue(client.verifyServer(hs.accept(client.hello()).reply));
        current[0] = this.otherKey; // 途中でキーを作り直した (接続は closeAll で閉じられる)
        assertEquals(Step.Kind.AUTHENTICATED, hs.accept(client.auth()).kind);
    }
}
