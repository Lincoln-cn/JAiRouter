package org.unreal.modelrouter.auth.security.websocket;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.ws.WsTokenSubProtocol;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.server.WebSocketService;
import org.unreal.modelrouter.auth.security.authentication.JwtTokenValidator;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.model.JwtAuthentication;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * issue #1292：握手层 JWT 校验的服务装饰器 —— 校验不通过绝不委派握手服务。
 */
@DisplayName("JwtAuthenticatingWebSocketService 握手前校验（#1292）")
class JwtAuthenticatingWebSocketServiceTest {

    private WebSocketService delegate;
    private JwtAuthenticatingWebSocketService service;

    @BeforeEach
    void setUp() {
        JwtTokenValidator jwtTokenValidator = mock(JwtTokenValidator.class);
        when(jwtTokenValidator.validateToken("good-token"))
                .thenReturn(Mono.just(new JwtAuthentication("admin", "good-token", List.of("ADMIN"))));
        SecurityProperties securityProperties = new SecurityProperties();
        securityProperties.getJwt().setEnabled(true);
        securityProperties.getApiKey().setEnabled(false);
        JwtSubProtocolHandshakeInterceptor interceptor = new JwtSubProtocolHandshakeInterceptor(
                jwtTokenValidator, securityProperties, mock(org.unreal.modelrouter.auth.security.service.ApiKeyService.class));
        delegate = mock(WebSocketService.class);
        when(delegate.handleRequest(any(), any())).thenReturn(Mono.empty());
        service = new JwtAuthenticatingWebSocketService(delegate, interceptor);
    }

    @Test
    @DisplayName("校验通过 → 委派被装饰的握手服务")
    void allowed_delegates() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/ws/routing-monitor")
                        .header(WsTokenSubProtocol.SEC_WEBSOCKET_PROTOCOL, "jairrouter.v1", "bearer.good-token")
                        .build());

        service.handleRequest(exchange, mock(WebSocketHandler.class)).block();

        verify(delegate, times(1)).handleRequest(any(), any());
    }

    @Test
    @DisplayName("校验不通过 → 不委派握手服务，响应 401 且会话不建立")
    void rejected_skipsDelegate() {
        MockServerWebExchange exchange = MockServerWebExchange.from(
                MockServerHttpRequest.get("/ws/routing-monitor?token=leaked-in-url").build());

        service.handleRequest(exchange, mock(WebSocketHandler.class)).block();

        verify(delegate, never()).handleRequest(any(), any());
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }
}
