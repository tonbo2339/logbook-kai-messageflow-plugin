package logbook.messageflow.web;

import java.io.StringReader;

import jakarta.json.Json;
import jakarta.json.JsonObject;
import logbook.messageflow.util.PairingCrypto;

/** テスト用の送り手。lib.js・EoForward.cs と同じ手順で、ペアリングの確認をする (証明には、自分がつないだポートと受け口を入れる)。 */
final class TestClient {

    /** テストのプラグインが受けるポートと受け口 (PairedWebSocketHandlerTest の FakeSession と同じ) */
    static final int PORT = 18890;
    static final String PATH = "/api";

    final byte[] key;
    final int port;
    final String path;
    final String clientNonce = PairingCrypto.generateNonce();
    String serverNonce;

    TestClient(byte[] key) {
        this(key, PORT, PATH);
    }

    /** port・path: この送り手がつないだ (つもりの) ポートと受け口 */
    TestClient(byte[] key, int port, String path) {
        this.key = key;
        this.port = port;
        this.path = path;
    }

    String hello() {
        return Json.createObjectBuilder().add("type", "mf-hello").add("v", 1).add("nonce", this.clientNonce).build().toString();
    }

    /** プラグインの hello の返事を読み、プラグインがキーを知っているかを確認する (送り手の側のチェック)。 */
    boolean verifyServer(String reply) {
        JsonObject json = Json.createReader(new StringReader(reply)).readObject();
        if (!"mf-hello".equals(json.getString("type")) || json.getInt("v") != 1) {
            return false;
        }
        this.serverNonce = json.getString("nonce");
        if (PairingCrypto.decodeNonce(this.serverNonce) == null) {
            return false;
        }
        return PairingCrypto.proofMatches(json.getString("proof"),
                PairingCrypto.serverProof(this.key, this.port, this.path, this.clientNonce, this.serverNonce));
    }

    String auth() {
        return Json.createObjectBuilder()
                .add("type", "mf-auth")
                .add("proof", PairingCrypto.encode(
                        PairingCrypto.clientProof(this.key, this.port, this.path, this.serverNonce, this.clientNonce)))
                .build()
                .toString();
    }
}
