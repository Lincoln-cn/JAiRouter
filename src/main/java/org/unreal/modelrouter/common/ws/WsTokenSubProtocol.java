package org.unreal.modelrouter.common.ws;

import org.springframework.web.server.ServerWebExchange;

import java.util.ArrayList;
import java.util.List;

/**
 * WebSocket 子协议令牌契约（issue #1292）。
 *
 * <p>浏览器 {@code new WebSocket()} 无法设置自定义请求头，JWT 若拼进 URL query
 * （{@code ?token=...}）会随 URL 落入 access log、代理日志、浏览器历史与 Referer。
 * {@code Sec-WebSocket-Protocol} 是唯一既能携带自定义数据、又不进 URL 的握手通道。</p>
 *
 * <p>契约（前端 {@code new WebSocket(url, ['jairrouter.v1', 'bearer.' + token])}）：</p>
 * <ul>
 *   <li>{@value #SUPPORTED_PROTOCOL} —— 协议标识，必须随行（契约版本）；</li>
 *   <li>{@value #BEARER_PREFIX} + JWT —— 凭据子协议，值 = {@code bearer.} + 原始 JWT 字符串。</li>
 * </ul>
 *
 * <p>浏览器会把两个值发成单个 {@code Sec-WebSocket-Protocol: jairrouter.v1, bearer.<jwt>} 头
 * （逗号分隔），但手写客户端也可能发多个同名头；解析同时兼容两种形态。</p>
 *
 * <p>服务端不回显 {@code bearer.*} 子协议（Spring 默认只回显显式声明支持的协议），
 * 凭据不会出现在响应头。</p>
 */
public final class WsTokenSubProtocol {

    /** 子协议标识：握手必须携带，用作契约版本号。 */
    public static final String SUPPORTED_PROTOCOL = "jairrouter.v1";

    /** 凭据子协议前缀：{@code bearer.<jwt>}。 */
    public static final String BEARER_PREFIX = "bearer.";

    /**
     * 子协议头名（{@code HttpHeaders} 无此常量，servlet 侧的 {@code WebSocketHttpHeaders}
     * 本项目不可用；此处为契约单点定义）。
     */
    public static final String SEC_WEBSOCKET_PROTOCOL = "Sec-WebSocket-Protocol";

    private WsTokenSubProtocol() {
    }

    /**
     * 解析请求携带的全部子协议。
     *
     * <p>兼容两种形态：单个逗号分隔的 {@code Sec-WebSocket-Protocol} 头（浏览器形态），
     * 与多个同名头（手写客户端形态）。返回值已去空、去首尾空白。</p>
     */
    public static List<String> parseSubProtocols(final ServerWebExchange exchange) {
        final List<String> values = exchange.getRequest().getHeaders().get(SEC_WEBSOCKET_PROTOCOL);
        final List<String> protocols = new ArrayList<>();
        if (values == null) {
            return protocols;
        }
        for (String value : values) {
            if (value == null) {
                continue;
            }
            for (String part : value.split(",")) {
                final String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    protocols.add(trimmed);
                }
            }
        }
        return protocols;
    }

    /** 是否声明了 {@value #SUPPORTED_PROTOCOL}。 */
    public static boolean declaresSupportedProtocol(final ServerWebExchange exchange) {
        return parseSubProtocols(exchange).contains(SUPPORTED_PROTOCOL);
    }

    /**
     * 从凭据子协议提取 JWT；无凭据子协议返回 {@code null}。
     *
     * <p>取第一个 {@value #BEARER_PREFIX} 形态的非空值。刻意不读 query ——
     * {@code ?token=} / {@code ?access_token=} 通道已废除（issue #1292）。</p>
     */
    public static String extractJwt(final ServerWebExchange exchange) {
        for (String protocol : parseSubProtocols(exchange)) {
            if (protocol.startsWith(BEARER_PREFIX)) {
                final String token = protocol.substring(BEARER_PREFIX.length()).trim();
                if (!token.isEmpty()) {
                    return token;
                }
            }
        }
        return null;
    }
}
