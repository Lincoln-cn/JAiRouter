package org.unreal.modelrouter.auth.security.websocket;

import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.server.ServerWebExchange;
import org.unreal.modelrouter.auth.security.authentication.JwtTokenValidator;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.common.ws.WsTokenSubProtocol;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

/**
 * WebSocket 握手 JWT 校验拦截器（issue #1292）。
 *
 * <p>契约见 {@link WsTokenSubProtocol}：握手携带
 * {@code Sec-WebSocket-Protocol: jairrouter.v1, bearer.<jwt>}。本拦截器在握手阶段用
 * {@link JwtTokenValidator} 校验令牌，失败一律 401 且不建立会话（fail-closed）；
 * 校验通过把用户名 / 角色 / 权限写入握手 attributes 供 handler 使用。</p>
 *
 * <p>兼容口：不带 JWT、但带 API Key 凭据（{@code X-API-Key} 等头或 {@code api_key}/
 * {@code apiKey} query）的握手直接放行，认证与授权交给外层 Security 过滤链
 * （{@code /ws/**} 仍为 {@code authenticated()}，由 {@code DefaultAuthenticationConverter}
 * 提取 API Key 并校验）。其余一律拒绝 —— 包括已废除的 {@code ?token=} /
 * {@code ?access_token=} 通道（#1292 起 query 里的凭据不再是凭据：它会随 URL 落入
 * 日志与浏览器历史，且从不被服务端信任）。</p>
 */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "jairouter.security.jwt.enabled", havingValue = "true")
public class JwtSubProtocolHandshakeInterceptor {

    private static final Logger log = LoggerFactory.getLogger(JwtSubProtocolHandshakeInterceptor.class);

    /** 握手 attributes 键：认证用户名。 */
    public static final String ATTR_USERNAME = "jairrouter.ws.auth.username";
    /** 握手 attributes 键：角色列表（含 {@code ROLE_} 前缀）。 */
    public static final String ATTR_ROLES = "jairrouter.ws.auth.roles";
    /** 握手 attributes 键：权限码列表（无前缀）。 */
    public static final String ATTR_PERMISSIONS = "jairrouter.ws.auth.permissions";

    private final JwtTokenValidator jwtTokenValidator;
    private final SecurityProperties securityProperties;

    /**
     * 握手前置校验。
     *
     * @param exchange   当前握手交换
     * @param handler    目标 WebSocket handler（仅透传，未使用）
     * @param attributes 握手 attributes，校验成功后写入 {@code ATTR_*} 键
     * @return {@code true} 放行握手；{@code false} 已把响应置 401，握手终止
     */
    public Mono<Boolean> beforeHandshake(final ServerWebExchange exchange,
                                         final WebSocketHandler handler,
                                         final Map<String, Object> attributes) {
        final String token = WsTokenSubProtocol.extractJwt(exchange);
        if (token != null) {
            if (!WsTokenSubProtocol.declaresSupportedProtocol(exchange)) {
                // 有凭据子协议却缺契约标识 ⇒ 不是按 #1292 契约构造的握手，拒绝
                return reject(exchange);
            }
            return validateJwt(exchange, token, attributes);
        }
        if (hasApiKeyCredentials(exchange)) {
            // API Key 凭据由外层 Security 过滤链提取并校验，这里只做放行（见类 javadoc 兼容口）
            return Mono.just(true);
        }
        return reject(exchange);
    }

    private Mono<Boolean> validateJwt(final ServerWebExchange exchange,
                                      final String token,
                                      final Map<String, Object> attributes) {
        return jwtTokenValidator.validateToken(token)
                .flatMap(authentication -> {
                    populateAttributes(authentication, attributes);
                    return Mono.just(true);
                })
                .switchIfEmpty(Mono.defer(() -> {
                    log.warn("WebSocket 握手令牌校验失败：验证器返回空结果");
                    return reject(exchange);
                }))
                .onErrorResume(error -> {
                    log.warn("WebSocket 握手令牌校验失败: {}", error.getMessage());
                    return reject(exchange);
                });
    }

    private static void populateAttributes(final Authentication authentication,
                                           final Map<String, Object> attributes) {
        attributes.put(ATTR_USERNAME, authentication.getName());
        final List<String> authorities = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .toList();
        attributes.put(ATTR_ROLES, authorities.stream()
                .filter(authority -> authority.startsWith("ROLE_"))
                .toList());
        attributes.put(ATTR_PERMISSIONS, authorities.stream()
                .filter(authority -> !authority.startsWith("ROLE_"))
                .toList());
    }

    /**
     * 是否携带 API Key 凭据（头或 query，按 {@code SecurityProperties} 配置判定）。
     * 只判定「带没带」，有效性由外层 Security 过滤链负责。
     */
    private boolean hasApiKeyCredentials(final ServerWebExchange exchange) {
        if (!securityProperties.getApiKey().isEnabled()) {
            return false;
        }
        final String headerName = securityProperties.getApiKey().getHeaderName();
        final List<String> headerValues = exchange.getRequest().getHeaders().get(headerName);
        if (headerValues != null && headerValues.stream().anyMatch(value -> value != null && !value.isBlank())) {
            return true;
        }
        for (String queryName : new String[]{"api_key", "apiKey"}) {
            final String queryValue = exchange.getRequest().getQueryParams().getFirst(queryName);
            if (queryValue != null && !queryValue.isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static Mono<Boolean> reject(final ServerWebExchange exchange) {
        exchange.getResponse().setStatusCode(HttpStatus.UNAUTHORIZED);
        return Mono.just(false);
    }
}
