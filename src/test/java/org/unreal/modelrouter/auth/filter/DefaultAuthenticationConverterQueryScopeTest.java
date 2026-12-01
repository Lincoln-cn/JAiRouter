package org.unreal.modelrouter.auth.filter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.ws.WsTokenSubProtocol;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.core.Authentication;
import org.springframework.web.server.ServerWebExchange;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.model.JwtAuthentication;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * issue #695：query 取凭据只允许在 WebSocket 握手上。
 *
 * <p>背景：{@code /ws/**} 之外路径的完整 URL（含 query）会进结构化日志与 tracing span，
 * 从 query 取凭据等于把令牌明文写进日志 / APM。这里锁住「非 /ws/** 不再回退 query」。</p>
 *
 * <p>issue #1292 追加：{@code /ws/**} 上 JWT 的 query 通道（{@code ?token=} /
 * {@code ?access_token=}）也已废除 —— 浏览器改走 {@code Sec-WebSocket-Protocol} 子协议；
 * 仅 API Key 的 query 回退保留。</p>
 */
@DisplayName("DefaultAuthenticationConverter query 凭据作用域（#695 / #1292）")
class DefaultAuthenticationConverterQueryScopeTest {

    private DefaultAuthenticationConverter converter;

    @BeforeEach
    void setUp() {
        SecurityProperties securityProperties = new SecurityProperties();
        securityProperties.getJwt().setEnabled(true);
        securityProperties.getJwt().setJwtHeader("Jairouter_Token");
        securityProperties.getApiKey().setEnabled(true);
        securityProperties.getApiKey().setHeaderName("X-API-Key");
        converter = new DefaultAuthenticationConverter(securityProperties);
    }

    private ServerWebExchange get(String uri) {
        return MockServerWebExchange.from(MockServerHttpRequest.get(uri).build());
    }

    @Test
    @DisplayName("普通路径：?token= 不再被当作凭据（否则凭据会随 URL 进日志）")
    void apiPath_queryTokenIsIgnored() {
        assertTrue(converter.convert(get("/api/models?token=jwt-leaked-in-log")).blockOptional().isEmpty(),
                "非 /ws/** 路径不得从 query 取 JWT");
    }

    @Test
    @DisplayName("普通路径：?access_token= 同样被忽略")
    void apiPath_queryAccessTokenIsIgnored() {
        assertTrue(converter.convert(get("/v1/chat/completions?access_token=oauth-leaked")).blockOptional().isEmpty(),
                "非 /ws/** 路径不得从 query 取 JWT");
    }

    @Test
    @DisplayName("普通路径：?api_key= 不再被当作凭据")
    void apiPath_queryApiKeyIsIgnored() {
        assertTrue(converter.convert(get("/v1/models?api_key=sk-leaked-in-log")).blockOptional().isEmpty(),
                "非 /ws/** 路径不得从 query 取 API Key");
    }

    @Test
    @DisplayName("普通路径：请求头仍然是有效凭据（修复没有把整条头通道一起关掉）")
    void apiPath_headerStillAuthenticates() {
        ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/api/models").header("Jairouter_Token", "header-token").build());

        Authentication auth = converter.convert(exchange).block();

        assertInstanceOf(JwtAuthentication.class, auth);
        assertEquals("header-token", auth.getCredentials());
    }

    @Test
    @DisplayName("WebSocket 握手：/ws/** 的 ?token= 通道已废除（#1292，凭据不得进 URL）")
    void websocketPath_queryTokenNoLongerWorks() {
        assertTrue(converter.convert(get("/ws/routing-monitor?token=jwt-ws")).blockOptional().isEmpty(),
                "/ws/** 不再从 query 取 JWT，凭据走 Sec-WebSocket-Protocol 子协议");
    }

    @Test
    @DisplayName("WebSocket 握手：/ws/** 从子协议提取 JWT（#1292 契约）")
    void websocketPath_subProtocolJwtExtracted() {
        ServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/ws/routing-monitor")
                        .header(WsTokenSubProtocol.SEC_WEBSOCKET_PROTOCOL, "jairrouter.v1", "bearer.sub-ws-tok")
                        .build());

        Authentication auth = converter.convert(exchange).block();

        assertInstanceOf(JwtAuthentication.class, auth);
        assertEquals("sub-ws-tok", auth.getCredentials());
    }
}
