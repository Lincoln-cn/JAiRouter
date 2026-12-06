package org.unreal.modelrouter.auth.filter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.ws.WsTokenSubProtocol;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.core.Authentication;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.model.ApiKeyAuthentication;
import org.unreal.modelrouter.auth.security.model.JwtAuthentication;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * WebSocket 握手鉴权：浏览器 {@code new WebSocket} 无法携带自定义头。
 *
 * <p>issue #1292：JWT 改从 {@code Sec-WebSocket-Protocol: jairrouter.v1, bearer.<jwt>}
 * 子协议提取；{@code ?token=} / {@code ?access_token=} 通道废除 —— query 里的凭据会随
 * URL 落入 access log、代理日志、浏览器历史与 Referer。API Key 的 query 回退暂予保留。</p>
 */
@DisplayName("DefaultAuthenticationConverter WebSocket 凭据提取（#1292 子协议）")
class DefaultAuthenticationConverterWsTokenTest {

    private DefaultAuthenticationConverter converter;
    private SecurityProperties securityProperties;

    @BeforeEach
    void setUp() {
        securityProperties = new SecurityProperties();
        securityProperties.getJwt().setEnabled(true);
        securityProperties.getJwt().setJwtHeader("Jairouter_Token");
        securityProperties.getApiKey().setEnabled(true);
        securityProperties.getApiKey().setHeaderName("X-API-Key");
        converter = new DefaultAuthenticationConverter(securityProperties);
    }

    @Test
    @DisplayName("JWT：从子协议 bearer.<jwt> 提取（WebSocket 握手，#1292 契约）")
    void jwt_fromSubProtocol() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/ws/routing-monitor")
                        .header(WsTokenSubProtocol.SEC_WEBSOCKET_PROTOCOL, "jairrouter.v1", "bearer.sub-tok")
                        .build());

        Authentication auth = converter.convert(exchange).block();

        assertInstanceOf(JwtAuthentication.class, auth);
        assertEquals("sub-tok", auth.getCredentials());
    }

    @Test
    @DisplayName("JWT：单头逗号分隔的子协议（浏览器实际发送形态）同样可提取")
    void jwt_fromSingleCommaSeparatedSubProtocolHeader() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/ws/circuit-breaker-monitor")
                        .header(WsTokenSubProtocol.SEC_WEBSOCKET_PROTOCOL, "jairrouter.v1, bearer.sub-tok-cb")
                        .build());

        Authentication auth = converter.convert(exchange).block();

        assertInstanceOf(JwtAuthentication.class, auth);
        assertEquals("sub-tok-cb", auth.getCredentials());
    }

    @Test
    @DisplayName("JWT：请求头优先于子协议（header 与子协议同时存在）")
    void jwt_headerWinsOverSubProtocol() {
        MockServerHttpRequest request = MockServerHttpRequest.get("/ws/routing-monitor")
                .header("Jairouter_Token", "header-tok")
                .header(WsTokenSubProtocol.SEC_WEBSOCKET_PROTOCOL, "jairrouter.v1", "bearer.sub-tok")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        Authentication auth = converter.convert(exchange).block();

        assertInstanceOf(JwtAuthentication.class, auth);
        assertEquals("header-tok", auth.getCredentials());
    }

    @Test
    @DisplayName("JWT：?token= 不再被提取（#1292 废除旧通道，否则凭据随 URL 落日志）")
    void jwt_queryTokenNoLongerExtracted() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/ws/routing-monitor?token=jwt-query-1").build());

        assertTrue(converter.convert(exchange).blockOptional().isEmpty(),
                "?token= 不再是凭据通道，不得提取为 JWT");
    }

    @Test
    @DisplayName("JWT：?access_token= 同样不再被提取")
    void jwt_queryAccessTokenNoLongerExtracted() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/ws/circuit-breaker-monitor?access_token=jwt-qs-2").build());

        assertTrue(converter.convert(exchange).blockOptional().isEmpty(),
                "?access_token= 不再是凭据通道，不得提取为 JWT");
    }

    @Test
    @DisplayName("JWT：请求头优先于 query（header 在场时 query 残留无害）")
    void jwt_headerWinsOverQuery() {
        MockServerHttpRequest request = MockServerHttpRequest.get("/ws/routing-monitor?token=query-tok")
                .header("Jairouter_Token", "header-tok")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        Authentication auth = converter.convert(exchange).block();

        assertInstanceOf(JwtAuthentication.class, auth);
        assertEquals("header-tok", auth.getCredentials());
    }

    @Test
    @DisplayName("API Key：默认不再接受 ?api_key= 回落（#1537：query 会进代理日志）")
    void apiKey_queryFallbackDisabledByDefault() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/ws/routing-monitor?api_key=sk-query-key").build());

        assertTrue(converter.convert(exchange).blockOptional().isEmpty());
    }

    @Test
    @DisplayName("API Key：显式打开 ws-query-fallback-enabled 时仍可从 ?api_key= 回落")
    void apiKey_queryFallbackWhenExplicitlyEnabled() {
        securityProperties.getApiKey().setWsQueryFallbackEnabled(true);
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/ws/routing-monitor?api_key=sk-query-key").build());

        Authentication auth = converter.convert(exchange).block();

        assertInstanceOf(ApiKeyAuthentication.class, auth);
        assertEquals("sk-query-key", auth.getCredentials());
    }

    @Test
    @DisplayName("无任何凭证时返回 empty")
    void empty_whenNoCredentials() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/ws/routing-monitor").build());

        assertTrue(converter.convert(exchange).blockOptional().isEmpty());
    }

    @Test
    @DisplayName("API Key 头仍然优先")
    void apiKey_headerStillWins() {
        MockServerHttpRequest request = MockServerHttpRequest.get("/ws/routing-monitor?api_key=sk-query")
                .header("X-API-Key", "sk-header")
                .build();
        MockServerWebExchange exchange = MockServerWebExchange.from(request);

        Authentication auth = converter.convert(exchange).block();

        assertInstanceOf(ApiKeyAuthentication.class, auth);
        assertEquals("sk-header", auth.getCredentials());
    }
}
