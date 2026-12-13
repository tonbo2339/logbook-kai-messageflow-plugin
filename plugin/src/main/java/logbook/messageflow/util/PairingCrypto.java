package logbook.messageflow.util;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * ペアリング (プラグインと送り手が、お互いに同じキーを知っていることを確認する) の計算の部品。
 *
 * キーは 32 バイトの乱数、nonce は 16 バイトの乱数で、どちらも base64url (パディングなし) の文字列でやり取りする。
 * 証明 (proof) は HMAC-SHA256 で、キーそのものは送らない。
 * 送り手の側 (chrome-extension・firefox-extension の lib.js、74-hook の EoForward.cs) も、同じ計算をする。
 * (セキュリティ監査 2026-12-13: 送り手が、ポートを先に使った別のプロセスへ api_token を送っていた)
 */
public final class PairingCrypto {

    /** プロトコルのバージョン */
    public static final int VERSION = 1;
    /** キーのバイト数 */
    public static final int KEY_BYTES = 32;
    /** nonce のバイト数 */
    public static final int NONCE_BYTES = 16;

    /** 32 バイトの base64url (パディングなし) = 43 文字 */
    private static final Pattern KEY_TEXT = Pattern.compile("[A-Za-z0-9_-]{43}");
    /** 16 バイトの base64url (パディングなし) = 22 文字 */
    private static final Pattern NONCE_TEXT = Pattern.compile("[A-Za-z0-9_-]{22}");

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER = Base64.getUrlDecoder();

    private PairingCrypto() {
    }

    /** 新しいキーを作る (base64url・43 文字)。 */
    public static String generateKey() {
        return randomText(KEY_BYTES);
    }

    /** 新しい nonce を作る (base64url・22 文字)。 */
    public static String generateNonce() {
        return randomText(NONCE_BYTES);
    }

    /** キーの文字列を 32 バイトにする。形が違えば null。 */
    public static byte[] decodeKey(String text) {
        return decode(text, KEY_TEXT, KEY_BYTES);
    }

    /** nonce の文字列を 16 バイトにする。形が違えば null。 */
    public static byte[] decodeNonce(String text) {
        return decode(text, NONCE_TEXT, NONCE_BYTES);
    }

    /** 証明 (HMAC-SHA256 の base64url・43 文字) を 32 バイトにする。形が違えば null。 */
    public static byte[] decodeProof(String text) {
        return decode(text, KEY_TEXT, 32);
    }

    /**
     * サーバー (プラグイン) が送る証明: HMAC-SHA256(key, "mf1|server|" + port + "|" + path + "|" + clientNonce + "|" + serverNonce)。
     * port と path は、接続を受けたポートと受け口 (/api・/image・/imageJson)。送り手は、自分がつないだポートと受け口で確認する。
     * 証明を接続先に結びつけるため (別のポートで、送り手の hello を本物のプラグインへ中継しても、その証明は通らない。差分レビュー 2026-12-13)。
     */
    public static byte[] serverProof(byte[] key, int port, String path, String clientNonce, String serverNonce) {
        return hmac(key, "mf1|server|" + port + "|" + path + "|" + clientNonce + "|" + serverNonce);
    }

    /** 送り手が送る証明: HMAC-SHA256(key, "mf1|client|" + port + "|" + path + "|" + serverNonce + "|" + clientNonce) */
    public static byte[] clientProof(byte[] key, int port, String path, String serverNonce, String clientNonce) {
        return hmac(key, "mf1|client|" + port + "|" + path + "|" + serverNonce + "|" + clientNonce);
    }

    /** 受け取った証明が、期待する値と同じか (かかる時間が、中身によらない比べ方)。形が違えば false。 */
    public static boolean proofMatches(String received, byte[] expected) {
        byte[] got = decodeProof(received);
        return got != null && MessageDigest.isEqual(got, expected);
    }

    public static String encode(byte[] bytes) {
        return ENCODER.encodeToString(bytes);
    }

    private static String randomText(int bytes) {
        byte[] b = new byte[bytes];
        RANDOM.nextBytes(b);
        return encode(b);
    }

    private static byte[] decode(String text, Pattern pattern, int bytes) {
        if (text == null || !pattern.matcher(text).matches()) {
            return null;
        }
        try {
            byte[] decoded = DECODER.decode(text);
            return decoded.length == bytes ? decoded : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static byte[] hmac(byte[] key, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            // HmacSHA256 は、どの Java にも必ずある
            throw new IllegalStateException(e);
        }
    }
}
