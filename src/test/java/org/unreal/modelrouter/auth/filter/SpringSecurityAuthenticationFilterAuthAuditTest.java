package org.unreal.modelrouter.auth.filter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.server.authentication.ServerAuthenticationConverter;
import org.springframework.web.server.WebFilterChain;
import org.unreal.modelrouter.auth.security.config.properties.ApiKeyConfig;
import org.unreal.modelrouter.auth.security.config.properties.JwtConfig;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.model.SecurityAuditEvent;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.common.dto.AuditEventType;
import org.unreal.modelrouter.common.exception.AuthenticationException;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * issue #1394：过滤器层认证失败的审计事件 + 热路径节流 + 审计异常不影响 401。
 *
 * <p>认证失败（缺令牌 / 令牌无效）此前只有 {@code log.warn}，没有审计事件；本测试守护
 * ① 缺令牌发 {@code AUTH_FAILED_MISSING_TOKEN}、② 令牌无效发 {@code AUTH_FAILED_INVALID_TOKEN}、
 * ③ 同一 IP 每分钟最多一条（连发 100 次只产生 1 条）、④ 审计写入失败/异常不得阻断 401 返回。
 * 事件类型复用 {@link AuditEventType#SUSPICIOUS_ACTIVITY}，不新增枚举值。</p>
 */
@DisplayName("SpringSecurityAuthenticationFilter 认证失败审计测试（#1394）")
class SpringSecurityAuthenticationFilterAuthAuditTest {

    private static final long TIMEOUT = 3000L;

    private SecurityProperties securityProperties;
    private ApiKeyConfig apiKeyConfig;
    private JwtConfig jwtConfig;
    private ServerAuthenticationConverter authenticationConverter;
    private ReactiveAuthenticationManager authenticationManager;
    private SecurityAuditService auditService;
    private WebFilterChain chain;

    @BeforeEach
    void setUp() {
        securityProperties = mock(SecurityProperties.class);
        apiKeyConfig = mock(ApiKeyConfig.class);
        jwtConfig = mock(JwtConfig.class);
        authenticationConverter = mock(ServerAuthenticationConverter.class);
        authenticationManager = mock(ReactiveAuthenticationManager.class);
        auditService = mock(SecurityAuditService.class);
        chain = mock(WebFilterChain.class);

        when(securityProperties.getApiKey()).thenReturn(apiKeyConfig);
        when(securityProperties.getJwt()).thenReturn(jwtConfig);
        when(apiKeyConfig.isEnabled()).thenReturn(true);
        when(jwtConfig.isEnabled()).thenReturn(true);
        when(chain.filter(any())).thenReturn(Mono.empty());
        when(auditService.recordEvent(any(SecurityAuditEvent.class))).thenReturn(Mono.empty());
    }

    private SpringSecurityAuthenticationFilter filterWithAudit() {
        return new SpringSecurityAuthenticationFilter(
                securityProperties, authenticationConverter, authenticationManager, auditService);
    }

    private MockServerWebExchange exchangeWithIp(final String ip) {
        final MockServerHttpRequest request = MockServerHttpRequest
                .get("/api/test")
                .remoteAddress(new InetSocketAddress(ip, 12345))
                .build();
        return MockServerWebExchange.from(request);
    }

    @Test
    @DisplayName("#1394: 缺少令牌触发一次 AUTH_FAILED_MISSING_TOKEN 审计事件")
    void missingTokenEmitsAuditEvent() {
        when(authenticationConverter.convert(any())).thenReturn(Mono.empty());
        final MockServerWebExchange exchange = exchangeWithIp("10.0.0.1");

        filterWithAudit().filter(exchange, chain).block(Duration.ofMillis(TIMEOUT));

        final ArgumentCaptor<SecurityAuditEvent> captor = ArgumentCaptor.forClass(SecurityAuditEvent.class);
        verify(auditService, times(1)).recordEvent(captor.capture());
        final SecurityAuditEvent event = captor.getValue();
        assertEquals(AuditEventType.SUSPICIOUS_ACTIVITY.name(), event.getEventType(),
                "事件类型应复用 SUSPICIOUS_ACTIVITY，不新增枚举");
        assertEquals("AUTH_FAILED_MISSING_TOKEN", event.getAction());
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode(),
                "审计不得改变 401 返回");
    }

    @Test
    @DisplayName("#1394: 令牌无效触发 AUTH_FAILED_INVALID_TOKEN 审计事件")
    void invalidTokenEmitsAuditEvent() {
        final Authentication auth = new UsernamePasswordAuthenticationToken("user", "bad");
        when(authenticationConverter.convert(any())).thenReturn(Mono.just(auth));
        when(authenticationManager.authenticate(any()))
                .thenReturn(Mono.error(new AuthenticationException("token invalid or expired", "AUTH_FAILED")));
        final MockServerWebExchange exchange = exchangeWithIp("10.0.0.2");

        filterWithAudit().filter(exchange, chain).block(Duration.ofMillis(TIMEOUT));

        final ArgumentCaptor<SecurityAuditEvent> captor = ArgumentCaptor.forClass(SecurityAuditEvent.class);
        verify(auditService, times(1)).recordEvent(captor.capture());
        assertEquals("AUTH_FAILED_INVALID_TOKEN", captor.getValue().getAction());
    }

    @Test
    @DisplayName("#1394: 同一 IP 连续 100 次认证失败只产生 1 条审计（热路径节流）")
    void throttledToOncePerIpPerWindow() {
        when(authenticationConverter.convert(any())).thenReturn(Mono.empty());
        // 同一 filter 实例共享节流状态；不同实例各记各的，因此必须复用同一实例验证节流
        final SpringSecurityAuthenticationFilter filter = filterWithAudit();

        for (int i = 0; i < 100; i++) {
            filter.filter(exchangeWithIp("10.0.0.3"), chain).block(Duration.ofMillis(TIMEOUT));
        }

        verify(auditService, times(1)).recordEvent(any(SecurityAuditEvent.class));
    }

    @Test
    @DisplayName("#1394: 审计写入失败不影响 401 返回")
    void auditWriteFailureDoesNotBreak401() {
        when(auditService.recordEvent(any(SecurityAuditEvent.class)))
                .thenReturn(Mono.error(new RuntimeException("audit store down")));
        when(authenticationConverter.convert(any())).thenReturn(Mono.empty());
        final MockServerWebExchange exchange = exchangeWithIp("10.0.0.4");

        assertDoesNotThrow(() -> filterWithAudit().filter(exchange, chain).block(Duration.ofMillis(TIMEOUT)),
                "审计写入失败不得阻断主流程");
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    @Test
    @DisplayName("#1394: 审计同步抛异常不影响 401 返回")
    void auditThrowDoesNotBreak401() {
        when(auditService.recordEvent(any(SecurityAuditEvent.class)))
                .thenThrow(new RuntimeException("audit sync boom"));
        when(authenticationConverter.convert(any())).thenReturn(Mono.empty());
        final MockServerWebExchange exchange = exchangeWithIp("10.0.0.5");

        assertDoesNotThrow(() -> filterWithAudit().filter(exchange, chain).block(Duration.ofMillis(TIMEOUT)),
                "审计异常不得阻断主流程");
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }
}
