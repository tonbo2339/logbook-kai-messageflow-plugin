package logbook.messageflow.util;

/**
 * 送り手 (拡張機能・七四式フック) が送ってきた uri と queryString のチェックと、ログに書くための整形。
 *
 * uri は、そのまま master のリスナー (ImageListener は保存先のファイルの場所にも使う) と、
 * 互換モードの HTTP の送り先に使われる。そのため、ゲームの通信の形 (決まった接頭辞で始まる、
 * 正規化済みの絶対パス) だけを通し、それ以外のメッセージは捨てる。
 * (セキュリティ監査 2026-12-13: パスの「..」で resources フォルダーの外へ書ける・絶対 URL で別のホストへ送らせられる)
 */
public final class RequestUri {

    /** API (/api) の uri の接頭辞 */
    public static final String API_PREFIX = "/kcsapi/";
    /** 画像・JSON (/image・/imageJson) の uri の接頭辞 */
    public static final String RESOURCE_PREFIX = "/kcs2/";

    /** uri の長さの上限 (ゲームの通信は 200 文字ほど) */
    static final int MAX_URI_LENGTH = 1024;
    /** queryString の長さの上限 */
    static final int MAX_QUERY_LENGTH = 2048;
    /** ログに書く長さの上限 */
    static final int MAX_LOG_LENGTH = 256;

    private RequestUri() {
    }

    /**
     * uri が、prefix で始まる正規化済みの絶対パスか。
     * 「.」「..」の区切り・空の区切り (//)・バックスラッシュ・パーセントエンコード・制御文字・空白・
     * 「:」(スキーム・ドライブ名) を含むものは通さない。ゲームの通信の uri には、どれも出てこない。
     */
    public static boolean isAllowed(String uri, String prefix) {
        if (uri == null || uri.length() > MAX_URI_LENGTH || !uri.startsWith(prefix)) {
            return false;
        }
        for (int i = 0; i < uri.length(); i++) {
            char c = uri.charAt(i);
            if (c <= 0x20 || c == 0x7f || c == '\\' || c == '%' || c == ':' || c == '?' || c == '#') {
                return false;
            }
        }
        // 区切りごとに見る (先頭の「/」の前の空の区切りは飛ばす)
        String[] segments = uri.substring(1).split("/", -1);
        for (int i = 0; i < segments.length; i++) {
            String s = segments[i];
            if (s.equals(".") || s.equals("..")) {
                return false;
            }
            // 空の区切りは、末尾 (「/kcsapi/」のような) だけ許す
            if (s.isEmpty() && i != segments.length - 1) {
                return false;
            }
        }
        return true;
    }

    /** queryString が、長さの上限の中で、制御文字を含まないか (空は可) */
    public static boolean isAllowedQuery(String queryString) {
        if (queryString == null) {
            return true;
        }
        if (queryString.length() > MAX_QUERY_LENGTH) {
            return false;
        }
        for (int i = 0; i < queryString.length(); i++) {
            char c = queryString.charAt(i);
            if (c < 0x20 || c == 0x7f) {
                return false;
            }
        }
        return true;
    }

    /**
     * ログに書くための形: 制御文字 (改行など) を「?」に置き換え、長すぎる分は切り詰める。
     * 送り手の値で、偽のログの行を作ったり、ログでディスクを埋めたりできないようにする。
     */
    public static String forLog(String s) {
        if (s == null) {
            return "";
        }
        int n = Math.min(s.length(), MAX_LOG_LENGTH);
        StringBuilder b = new StringBuilder(n + 16);
        for (int i = 0; i < n; i++) {
            char c = s.charAt(i);
            b.append(c < 0x20 || c == 0x7f ? '?' : c);
        }
        if (s.length() > MAX_LOG_LENGTH) {
            b.append("...(").append(s.length()).append(" 文字)");
        }
        return b.toString();
    }
}
