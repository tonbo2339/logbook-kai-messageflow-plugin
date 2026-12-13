package logbook.messageflow.util;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class PairingCryptoTest {

    /** 送り手 (lib.js・EoForward.cs) のテストと同じ値。計算が 3 つの実装でそろっているかを見る */
    static final String KEY = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"; // 0x00..0x1f
    static final String CLIENT_NONCE = "AAAAAAAAAAAAAAAAAAAAAA"; // 0x00 × 16
    static final String SERVER_NONCE = "AQEBAQEBAQEBAQEBAQEBAQ"; // 0x01 × 16
    /** ポート 8890・受け口 /api のときの証明 */
    static final int PORT = 8890;
    static final String PATH = "/api";
    static final String SERVER_PROOF = "2xi61zYGS_nyY-WNu7LVQuQgtAAnPA5rj7aK0iacQOA";
    static final String CLIENT_PROOF = "0wvQJdVzXk5V-NLtBZ9x1AEGBrQyDF6xkSW0Rnh9SCA";

    @Test
    void generatedKeyIs43CharsAnd32Bytes() {
        String key = PairingCrypto.generateKey();
        assertEquals(43, key.length());
        assertNotNull(PairingCrypto.decodeKey(key));
        assertEquals(32, PairingCrypto.decodeKey(key).length);
        assertNotEquals(key, PairingCrypto.generateKey());
    }

    @Test
    void generatedNonceIs22CharsAnd16Bytes() {
        String nonce = PairingCrypto.generateNonce();
        assertEquals(22, nonce.length());
        assertEquals(16, PairingCrypto.decodeNonce(nonce).length);
    }

    @Test
    void decodeKeyRejectsOtherShapes() {
        assertNull(PairingCrypto.decodeKey(null));
        assertNull(PairingCrypto.decodeKey(""));
        assertNull(PairingCrypto.decodeKey(KEY.substring(1)), "42 文字");
        assertNull(PairingCrypto.decodeKey(KEY + "A"), "44 文字");
        assertNull(PairingCrypto.decodeKey(KEY + "="), "パディングつき");
        assertNull(PairingCrypto.decodeKey(KEY.replace('A', '+')), "base64 (url でない) の文字");
        assertNull(PairingCrypto.decodeKey(" " + KEY), "空白");
    }

    @Test
    void decodeNonceRejectsOtherShapes() {
        assertNull(PairingCrypto.decodeNonce("AAAAAAAAAAAAAAAAAAAAA"), "21 文字 (15 バイト)");
        assertNull(PairingCrypto.decodeNonce("AAAAAAAAAAAAAAAAAAAAAAAA"), "24 文字");
        assertNull(PairingCrypto.decodeNonce("AAAAAAAAAAAAAAAAAAAAAA=="), "パディングつき");
        assertNull(PairingCrypto.decodeNonce("AAAAAAAAAAAAAAAAAAAA/A"), "base64 (url でない) の文字");
    }

    @Test
    void proofsMatchTheSharedTestVector() {
        byte[] key = PairingCrypto.decodeKey(KEY);
        assertEquals(SERVER_PROOF, PairingCrypto.encode(PairingCrypto.serverProof(key, PORT, PATH, CLIENT_NONCE, SERVER_NONCE)));
        assertEquals(CLIENT_PROOF, PairingCrypto.encode(PairingCrypto.clientProof(key, PORT, PATH, SERVER_NONCE, CLIENT_NONCE)));
        // ポート・受け口が違えば、証明も違う (中継した証明が通らない)
        assertEquals("VSR8nLzpcBym8dDP_0fnWbkqiI8T-5JBuZto7OOpBAs",
                PairingCrypto.encode(PairingCrypto.serverProof(key, 8891, PATH, CLIENT_NONCE, SERVER_NONCE)));
        assertEquals("712SunwmY4F6y55xA-XezYmsCC7RWCFHqaPaJUqtAxk",
                PairingCrypto.encode(PairingCrypto.serverProof(key, PORT, "/image", CLIENT_NONCE, SERVER_NONCE)));
    }

    @Test
    void proofMatchesComparesDecodedBytes() {
        byte[] expected = PairingCrypto.decodeProof(CLIENT_PROOF);
        assertArrayEquals(expected, PairingCrypto.clientProof(PairingCrypto.decodeKey(KEY), PORT, PATH, SERVER_NONCE, CLIENT_NONCE));
        assertTrue(PairingCrypto.proofMatches(CLIENT_PROOF, expected));
        assertFalse(PairingCrypto.proofMatches(SERVER_PROOF, expected));
        assertFalse(PairingCrypto.proofMatches(null, expected));
        assertFalse(PairingCrypto.proofMatches(CLIENT_PROOF + "=", expected));
        assertFalse(PairingCrypto.proofMatches(CLIENT_PROOF.substring(1), expected));
    }
}
