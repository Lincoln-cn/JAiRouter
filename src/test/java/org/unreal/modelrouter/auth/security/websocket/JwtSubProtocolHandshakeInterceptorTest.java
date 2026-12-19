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
import org.unreal.modelrouter.auth.security.config.properties.ApiKey;
import org.unreal.modelrouter.auth.security.model.JwtAuthentication;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;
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
    private ApiKeyService apiKeyService;
    private SecurityProperties securityProperties;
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
        when(jwtTokenValidator.validateToken("perm-routing"))
                .thenReturn(Mono.just(new JwtAuthentication("operator", "perm-routing",
                        List.of(), List.of("monitoring:routing:read"))));
        when(jwtTokenValidator.validateToken("perm-cb"))
                .thenReturn(Mono.just(new JwtAuthentication("operator", "perm-cb",
                        List.of(), List.of("cb:monitoring:read"))));
        when(jwtTokenValidator.validateToken("no-perm"))
                .thenReturn(Mono.just(new JwtAuthentication("operator", "no-perm", List.of(), List.of())));
        when(jwtTokenValidator.validateToken("admin-no-perm"))
                .thenReturn(Mono.just(new JwtAuthentication("admin", "admin-no-perm", List.of("ADMIN"), List.of())));
        when(jwtTokenValidator.validateToken("expired-token"))
                .thenReturn(Mono.error(new AuthenticationException("JWT令牌已过期", "JWT_EXPIRED")));

        securityProperties = new SecurityProperties();
        securityProperties.getJwt().setEnabled(true);
        securityProperties.getApiKey().setEnabled(true);
        securityProperties.getApiKey().setHeaderName("X-API-Key");

        apiKeyService = mock(ApiKeyService.class);
        // 兜底 stub 先写（Mockito 后定义的 stub 优先匹配），再覆盖两个具名 Key
        when(apiKeyService.validateApiKey(anyString())).thenReturn(Mono.empty());
        // 路由监控读权限的 Key
        when(apiKeyService.validateApiKey("sk-routing-read")).thenReturn(Mono.just(ApiKey.builder()
                .keyId("key-routing")
                .permissions(List.of("monitoring:routing:read"))
                .build()));
        // 只有熔断监控读权限的 Key
        when(apiKeyService.validateApiKey("sk-cb-read")).thenReturn(Mono.just(ApiKey.builder()
                .keyId("key-cb")
                .permissions(List.of("cb:monitoring:read"))
                .build()));

        interceptor = new JwtSubProtocolHandshakeInterceptor(jwtTokenValidator, securityProperties, apiKeyService);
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
    @DisplayName("#1455：带路由读权限的 API Key（query 形态）→ true 并写入 attributes")
    void routingReadApiKey_accepted() {
        MockServerWebExchange exchange = wsGet("/ws/routing-monitor?api_key=sk-routing-read");

        assertTrue(handshake(exchange));
        assertEquals("key-routing", attributes.get(JwtSubProtocolHandshakeInterceptor.ATTR_USERNAME));
    }

    @Test
    @DisplayName("#1455：带熔断读权限的 API Key（头形态）→ true")
    void cbReadApiKey_accepted() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/ws/circuit-breaker-monitor")
                        .header("X-API-Key", "sk-cb-read")
                        .build());

        assertTrue(handshake(exchange));
    }

    @Test
    @DisplayName("#1455：只有路由读权限的 API Key 订阅熔断分支 → false 且 403")
    void routingKeyOnCircuitBreakerBranch_forbidden() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/ws/circuit-breaker-monitor")
                        .header("X-API-Key", "sk-routing-read")
                        .build());

        assertFalse(handshake(exchange));
        assertEquals(HttpStatus.FORBIDDEN, exchange.getResponse().getStatusCode());
    }

    @Test
    @DisplayName("#1455：无效 API Key → false 且 401")
    void invalidApiKey_rejected401() {
        MockServerWebExchange exchange = wsGet("/ws/routing-monitor?api_key=sk-unknown");

        assertFalse(handshake(exchange));
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    @Test
    @DisplayName("#1455：未注册的订阅分支 → false 且 401（不保留其余放行口子）")
    void unknownBranch_rejected401() {
        MockServerWebExchange exchange = wsGet("/ws/unknown-monitor?api_key=sk-routing-read");

        assertFalse(handshake(exchange));
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    @Test
    @DisplayName("伪造 / 过期 token 不因 API Key 兼容口混入（query token 不算凭据）")
    void queryTokenNotTreatedAsApiKeyEither() {
        MockServerWebExchange exchange = wsGet("/ws/routing-monitor?token=abc&access_token=def");

        assertFalse(handshake(exchange));
        assertNull(attributes.get(JwtSubProtocolHandshakeInterceptor.ATTR_USERNAME));
    }
    @Test
    @DisplayName("#1572：带路由读权限码的 JWT 订阅路由分支 → true")
    void jwtWithRoutingPermission_accepted() {
        MockServerWebExchange exchange = wsGetWithSubProtocols("/ws/routing-monitor",
                "jairrouter.v1", "bearer.perm-routing");

        assertTrue(handshake(exchange));
        assertEquals(List.of("monitoring:routing:read"),
                attributes.get(JwtSubProtocolHandshakeInterceptor.ATTR_PERMISSIONS));
    }

    @Test
    @DisplayName("#1572：只有熔断读权限的 JWT 订阅路由分支 → false 且 403")
    void jwtWithoutMatchingPermission_rejected() {
        MockServerWebExchange exchange = wsGetWithSubProtocols("/ws/routing-monitor",
                "jairrouter.v1", "bearer.perm-cb");

        assertFalse(handshake(exchange));
        assertEquals(403, exchange.getResponse().getStatusCode().value());
    }

    @Test
    @DisplayName("#1572：无任何读权限的 JWT → false 且 403")
    void jwtWithoutPermissions_rejected() {
        MockServerWebExchange exchange = wsGetWithSubProtocols("/ws/circuit-breaker-monitor",
                "jairrouter.v1", "bearer.no-perm");

        assertFalse(handshake(exchange));
        assertEquals(403, exchange.getResponse().getStatusCode().value());
    }

    @Test
    @DisplayName("#1572：ADMIN 角色订阅任意分支 → true（与 REST 面 ADMIN 直通一致）")
    void adminRole_stillAccepted() {
        MockServerWebExchange exchange = wsGetWithSubProtocols("/ws/circuit-breaker-monitor",
                "jairrouter.v1", "bearer.admin-no-perm");

        assertTrue(handshake(exchange));
    }

    @Test
    @DisplayName("#1508：JWT 关闭（无校验器）时 bearer 子协议握手 → false 且 401，不写 attributes")
    void jwtDisabled_bearerRejected401() {
        JwtSubProtocolHandshakeInterceptor apiKeyOnly =
                new JwtSubProtocolHandshakeInterceptor(null, securityProperties, apiKeyService);
        MockServerWebExchange exchange = wsGetWithSubProtocols("/ws/routing-monitor",
                "jairrouter.v1", "bearer.good-token");
        Map<String, Object> attr = new HashMap<>();

        Boolean allowed = apiKeyOnly.beforeHandshake(exchange, handler, attr).block();

        assertFalse(Boolean.TRUE.equals(allowed));
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
        assertTrue(attr.isEmpty());
    }

    @Test
    @DisplayName("#1508：JWT 关闭（无校验器）时 API Key 仍走拦截器分支权限：有权限放行、跨分支 403、无效 401")
    void jwtDisabled_apiKeyBranchStillEnforcesPermissions() {
        JwtSubProtocolHandshakeInterceptor apiKeyOnly =
                new JwtSubProtocolHandshakeInterceptor(null, securityProperties, apiKeyService);

        Map<String, Object> allowedAttr = new HashMap<>();
        MockServerWebExchange allowedExchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/ws/routing-monitor").header("X-API-Key", "sk-routing-read").build());
        Boolean allowed = apiKeyOnly.beforeHandshake(allowedExchange, handler, allowedAttr).block();
        assertTrue(Boolean.TRUE.equals(allowed));
        assertEquals("key-routing", allowedAttr.get(JwtSubProtocolHandshakeInterceptor.ATTR_USERNAME));

        Map<String, Object> forbiddenAttr = new HashMap<>();
        MockServerWebExchange forbiddenExchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/ws/circuit-breaker-monitor").header("X-API-Key", "sk-routing-read").build());
        Boolean forbidden = apiKeyOnly.beforeHandshake(forbiddenExchange, handler, forbiddenAttr).block();
        assertFalse(Boolean.TRUE.equals(forbidden));
        assertEquals(HttpStatus.FORBIDDEN, forbiddenExchange.getResponse().getStatusCode());
        assertTrue(forbiddenAttr.isEmpty());

        Map<String, Object> invalidAttr = new HashMap<>();
        MockServerWebExchange invalidExchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/ws/routing-monitor").header("X-API-Key", "sk-unknown").build());
        Boolean invalid = apiKeyOnly.beforeHandshake(invalidExchange, handler, invalidAttr).block();
        assertFalse(Boolean.TRUE.equals(invalid));
        assertEquals(HttpStatus.UNAUTHORIZED, invalidExchange.getResponse().getStatusCode());
        assertTrue(invalidAttr.isEmpty());
    }

    @Test
    @DisplayName("#1508：拦截器不再带 jwt.enabled 类级条件（纯 API Key 部署下 Bean 仍注册）")
    void interceptorNotConditionalOnJwtEnabled() {
        assertNull(JwtSubProtocolHandshakeInterceptor.class.getAnnotation(
                org.springframework.boot.autoconfigure.condition.ConditionalOnProperty.class));
    }
}
