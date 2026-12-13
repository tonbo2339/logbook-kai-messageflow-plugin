package logbook.messageflow.web;

import java.io.IOException;
import java.util.regex.Pattern;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * messageflow のサーバーが受け付けるパスを、決まった形だけにする (それ以外は 404)。
 *
 * <ul>
 * <li>SockJS の受け口 (/api・/image・/imageJson) は、WebSocket の接続 ({@code /{受け口}/{3 桁}/{セッション}/websocket}
 * と {@code /{受け口}/websocket}) だけ。送り手 (拡張機能・七四式フック) は、どれも WebSocket でつなぐ。
 * SockJS の HTTP の送り方 (xhr_send など) は本文を丸ごとメモリーに読むので、WebSocket の 20 MB の上限が効かない</li>
 * <li>SockJS の {@code /{受け口}/info} (GET。小さな JSON を返すだけで、本文は読まない)。元の DevTools 拡張は SockJS のライブラリでつなぐので、
 * つなぐ前に、これを読みに来る (読めないと、WebSocket でつなぎにいかない)</li>
 * <li>互換モードで master のプロキシが折り返してくる {@code /kcsapi/...}・{@code /kcs2/...} (ServerController)</li>
 * </ul>
 *
 * 判定は、受け取ったままのパス (getRequestURI。デコードしていない) で行い、「%」「;」「//」「\」「.」の区切りを含むものは通さない。
 * Spring と Jetty は、デコードして整えた形 (「%61pi」→「api」・「;x」を外す・「//」を 1 つにする) で振り分けるので、
 * 形の違う書き方で、この判定をすり抜けられないようにするため (セキュリティ監査 2026-12-13。差分レビューで見つかった)。
 */
public class RequestPathFilter implements Filter {

    /** SockJS の WebSocket の接続 */
    private static final Pattern SOCKJS_WEBSOCKET = Pattern.compile("/(api|image|imageJson)(/[0-9A-Za-z_-]+/[0-9A-Za-z_-]+)?/websocket");
    /** SockJS の info (SockJS のライブラリが、つなぐ前に読む) */
    private static final Pattern SOCKJS_INFO = Pattern.compile("/(api|image|imageJson)/info");
    /** ServerController が答えるゲームの通信のパス */
    private static final Pattern GAME_PATH = Pattern.compile("/(kcsapi|kcs2)(/[0-9A-Za-z_.-]+)+/?");

    @Override
    public void init(FilterConfig filterConfig) {
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (request instanceof HttpServletRequest req && response instanceof HttpServletResponse res
                && !allowed(req.getMethod(), req.getRequestURI())) {
            res.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        chain.doFilter(request, response);
    }

    /** 通してよいパスか (受け取ったままの形で判定する。method は info にだけ使う) */
    static boolean allowed(String method, String rawPath) {
        if (rawPath == null) {
            return false;
        }
        if (SOCKJS_WEBSOCKET.matcher(rawPath).matches()) {
            return true;
        }
        if (SOCKJS_INFO.matcher(rawPath).matches()) {
            return "GET".equals(method) || "OPTIONS".equals(method);
        }
        if (!GAME_PATH.matcher(rawPath).matches()) {
            return false;
        }
        // 「.」「..」の区切りは通さない (正規表現は「.」を名前の文字として許しているため)
        for (String s : rawPath.split("/")) {
            if (s.equals(".") || s.equals("..")) {
                return false;
            }
        }
        return true;
    }

    @Override
    public void destroy() {
    }
}
