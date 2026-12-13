package logbook.messageflow.web;

import java.io.IOException;
import java.util.Set;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

/**
 * SockJS の受け口 (/api・/image・/imageJson) へは、WebSocket の接続だけを通す。
 *
 * 送り手 (拡張機能・七四式フック) は、どれも SockJS の WebSocket の形 ({@code /{受け口}/{3 桁}/{セッション}/websocket}) でつなぐ。
 * SockJS の HTTP の送り方 (xhr_send・xhr_streaming・eventsource など) は使わないうえ、
 * xhr_send は本文を丸ごとメモリーに読むので、WebSocket の 20 MB の上限が効かない。そのため、ここで 404 にする。
 * (セキュリティ監査 2026-12-13)
 */
public class SockJsTransportFilter implements Filter {

    /** SockJS の受け口のパスの最初の区切り */
    static final Set<String> SOCKJS_PATHS = Set.of("api", "image", "imageJson");

    @Override
    public void init(FilterConfig filterConfig) {
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (request instanceof HttpServletRequest req && response instanceof HttpServletResponse res
                && !allowed(req.getRequestURI())) {
            res.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        chain.doFilter(request, response);
    }

    /**
     * 通してよいパスか。SockJS の受け口の外 (/kcsapi/・/kcs2/ など) は、ここでは見ない。
     * 受け口の中は、{@code /{受け口}/{server}/{session}/websocket} と {@code /{受け口}/websocket} だけ
     */
    static boolean allowed(String path) {
        if (path == null || !path.startsWith("/")) {
            return true;
        }
        String[] s = path.substring(1).split("/", -1);
        if (!SOCKJS_PATHS.contains(s[0])) {
            return true;
        }
        if (s.length == 2) {
            return "websocket".equals(s[1]);
        }
        return s.length == 4 && !s[1].isEmpty() && !s[2].isEmpty() && "websocket".equals(s[3]);
    }

    @Override
    public void destroy() {
    }
}
