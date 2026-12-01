package org.unreal.modelrouter.auth.security.websocket;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.ws.WsTokenSubProtocol;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.unreal.modelrouter.auth.security.authentication.JwtTokenValidator;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.model.JwtAuthentication;
import org.unreal.modelrouter.common.exception.AuthenticationException;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * issue #1292：WebSocket 握手 JWT 校验拦截器。
 *
 * <p>契约：握手携带 {@code Sec-WebSocket-Protocol: jairrouter.v1, bearer.<jwt>}。
 * 四条硬断言：① 无子协议 / 无 token → false + 401；② 伪造 / 过期 token → false；
 * ③ 合法 token → true；④ {@code ?token=xxx} 但无子协议 → false（旧通道不再放行）。</p>
 */
@DisplayName("JwtSubProtocolHandshakeInterceptor WebSocket 握手鉴权（#1292）")
class JwtSubProtocolHandshakeInterceptorTest {

    private JwtSubProtocolHandshakeInterceptor interceptor;
    private JwtTokenValidator jwtTokenValidator;
    private WebSocketHandler handler;
    private Map<String, Object> attributes;

    @BeforeEach
    void setUp() {
        jwtTokenValidator = mock(JwtTokenValidator.class);
        // 兜底 stub 先写（Mockito 后定义的 stub 优先匹配），再覆盖三个具名 token
        when(jwtTokenValidator.validateToken(anyString()))
                .thenAnswer(invocation -> Mono.error(new RuntimeException("模拟验证器意外异常")));
        when(jwtTokenValidator.validateToken("good-token"))
                .thenReturn(Mono.just(new JwtAuthentication("admin", "good-token", List.of("ADMIN"))));
        when(jwtTokenValidator.validateToken("forged-token"))
                .thenReturn(Mono.error(new AuthenticationException("JWT令牌验证失败", "JWT_INVALID")));
        when(jwtTokenValidator.validateToken("expired-token"))
                .thenReturn(Mono.error(new AuthenticationException("JWT令牌已过期", "JWT_EXPIRED")));

        SecurityProperties securityProperties = new SecurityProperties();
        securityProperties.getJwt().setEnabled(true);
        securityProperties.getApiKey().setEnabled(true);
        securityProperties.getApiKey().setHeaderName("X-API-Key");
        interceptor = new JwtSubProtocolHandshakeInterceptor(jwtTokenValidator, securityProperties);
        handler = mock(WebSocketHandler.class);
        attributes = new HashMap<>();
    }

    private boolean handshake(MockServerWebExchange exchange) {
        Boolean allowed = interceptor.beforeHandshake(exchange, handler, attributes).block();
        return Boolean.TRUE.equals(allowed);
    }

    private static MockServerWebExchange wsGet(String uri) {
        return MockServerWebExchange.from(MockServerHttpRequest.get(uri).build());
    }

    private static MockServerWebExchange wsGetWithSubProtocols(String uri, String... subProtocols) {
        return MockServerWebExchange.from(MockServerHttpRequest.get(uri)
                .header(WsTokenSubProtocol.SEC_WEBSOCKET_PROTOCOL, subProtocols)
                .build());
    }

    @Test
    @DisplayName("① 无子协议 / 无 token → false 且 401")
    void noSubProtocol_noToken_rejected401() {
        MockServerWebExchange exchange = wsGet("/ws/routing-monitor");

        assertFalse(handshake(exchange));
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    @Test
    @DisplayName("④ 只有 ?token=xxx、无子协议 → false 且 401（旧通道不再放行）")
    void queryTokenOnly_rejected401() {
        MockServerWebExchange exchange = wsGet("/ws/routing-monitor?token=leaked-in-url");

        assertFalse(handshake(exchange));
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    @Test
    @DisplayName("④ 只有 ?access_token=xxx、无子协议 → false（旧 OAuth 查询参数同样废除）")
    void queryAccessTokenOnly_rejected401() {
        MockServerWebExchange exchange = wsGet("/ws/circuit-breaker-monitor?access_token=leaked");

        assertFalse(handshake(exchange));
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    @Test
    @DisplayName("② 伪造 token → false 且 401")
    void forgedToken_rejected401() {
        MockServerWebExchange exchange = wsGetWithSubProtocols("/ws/routing-monitor",
                "jairrouter.v1", "bearer.forged-token");

        assertFalse(handshake(exchange));
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    @Test
    @DisplayName("② 过期 token → false 且 401")
    void expiredToken_rejected401() {
        MockServerWebExchange exchange = wsGetWithSubProtocols("/ws/routing-monitor",
                "jairrouter.v1", "bearer.expired-token");

        assertFalse(handshake(exchange));
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    @Test
    @DisplayName("③ 合法 token → true")
    void validToken_accepted() {
        MockServerWebExchange exchange = wsGetWithSubProtocols("/ws/routing-monitor",
                "jairrouter.v1", "bearer.good-token");

        assertTrue(handshake(exchange));
    }

    @Test
    @DisplayName("③ 合法 token 且单头逗号分隔形态（浏览器实际发送形态）→ true")
    void singleCommaSeparatedHeader_accepted() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/ws/circuit-breaker-monitor")
                        .header(WsTokenSubProtocol.SEC_WEBSOCKET_PROTOCOL, "jairrouter.v1, bearer.good-token")
                        .build());

        assertTrue(handshake(exchange));
    }

    @Test
    @DisplayName("有 bearer 子协议但缺 jairrouter.v1 契约标识 → false（按契约构造的握手才放行）")
    void validToken_withoutProtocolIdentifier_rejected() {
        MockServerWebExchange exchange = wsGetWithSubProtocols("/ws/routing-monitor", "bearer.good-token");

        assertFalse(handshake(exchange));
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    @Test
    @DisplayName("③ 合法 token 校验通过后写入 attributes（用户名 / 角色 / 权限）")
    void validToken_populatesAttributes() {
        MockServerWebExchange exchange = wsGetWithSubProtocols("/ws/routing-monitor",
                "jairrouter.v1", "bearer.good-token");

        assertTrue(handshake(exchange));
        assertEquals("admin", attributes.get(JwtSubProtocolHandshakeInterceptor.ATTR_USERNAME));
        assertEquals(List.of("ROLE_ADMIN"), attributes.get(JwtSubProtocolHandshakeInterceptor.ATTR_ROLES));
        assertEquals(List.of(), attributes.get(JwtSubProtocolHandshakeInterceptor.ATTR_PERMISSIONS));
    }

    @Test
    @DisplayName("② 验证器意外异常 → fail-closed：false 且 401")
    void validatorUnexpectedError_failClosed() {
        MockServerWebExchange exchange = wsGetWithSubProtocols("/ws/routing-monitor",
                "jairrouter.v1", "bearer.unknown-token");

        assertFalse(handshake(exchange));
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    @Test
    @DisplayName("兼容口：API Key query 凭据放行给外层 Security 链（#1292 只覆盖 JWT）")
    void apiKeyQuery_passesToOuterSecurityChain() {
        MockServerWebExchange exchange = wsGet("/ws/routing-monitor?api_key=sk-live-1");

        assertTrue(handshake(exchange));
    }

    @Test
    @DisplayName("兼容口：API Key 头凭据放行给外层 Security 链")
    void apiKeyHeader_passesToOuterSecurityChain() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/ws/routing-monitor")
                        .header("X-API-Key", "sk-live-2")
                        .build());

        assertTrue(handshake(exchange));
    }

    @Test
    @DisplayName("伪造 / 过期 token 不因 API Key 兼容口混入（query token 不算凭据）")
    void queryTokenNotTreatedAsApiKeyEither() {
        MockServerWebExchange exchange = wsGet("/ws/routing-monitor?token=abc&access_token=def");

        assertFalse(handshake(exchange));
        assertNull(attributes.get(JwtSubProtocolHandshakeInterceptor.ATTR_USERNAME));
    }
}
