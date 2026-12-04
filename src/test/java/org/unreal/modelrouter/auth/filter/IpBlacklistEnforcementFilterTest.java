package org.unreal.modelrouter.auth.filter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.web.server.WebFilterChain;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.model.SecurityAuditEvent;
import org.unreal.modelrouter.auth.security.service.SecurityBlacklistService;
import org.unreal.modelrouter.common.dto.AuditEventType;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link IpBlacklistEnforcementFilter} 的行为测试（issue #1342）。
 *
 * <p>覆盖：① 开关关闭时黑名单 IP 请求放行（不回归）；② 开关开启时黑名单 IP 被 403 拒绝
 * 且审计事件落地（事件类型走 {@link AuditEventType} 枚举名）；③ 非黑名单 IP 放行；
 * ④ 未认证请求不触发黑名单查询（「不放在认证之前」约束）；⑤ 审计失败不阻断拒绝响应；
 * ⑥ {@code /v1/**} 协议路径的 403 错误体。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("IP 黑名单拦截过滤器测试（issue #1342）")
class IpBlacklistEnforcementFilterTest {

    private static final String BLACKLISTED_IP = "203.0.113.10";
    private static final String NORMAL_IP = "203.0.113.20";

    @Mock
    private SecurityBlacklistService blacklistService;

    @Mock
    private SecurityAuditService auditService;

    @Mock
    private WebFilterChain chain;

    private SecurityProperties securityProperties;
    private IpBlacklistEnforcementFilter filter;

    @BeforeEach
    void setUp() {
        securityProperties = new SecurityProperties();
        securityProperties.getBlacklist().setIpEnforcementEnabled(true);
        filter = new IpBlacklistEnforcementFilter(securityProperties, blacklistService, auditService);
        when(auditService.recordEvent(any())).thenReturn(Mono.empty());
        when(chain.filter(any())).thenReturn(Mono.empty());
    }

    @Test
    @DisplayName("开关关闭时黑名单 IP 请求正常通过（不回归）")
    void blacklistIpPassesWhenEnforcementDisabled() {
        securityProperties.getBlacklist().setIpEnforcementEnabled(false);
        final MockServerWebExchange exchange = exchangeAt(BLACKLISTED_IP, "/api/v1/models");

        runAsAuthenticatedUser(exchange);

        verify(chain).filter(exchange);
        verify(blacklistService, never()).isIpInBlacklist(any());
        verifyNoInteractions(auditService);
        assertNotEquals(HttpStatus.FORBIDDEN, exchange.getResponse().getStatusCode());
    }

    @Test
    @DisplayName("开关开启时黑名单 IP 被 403 拒绝并记审计事件")
    void blacklistIpRejectedWithAuditWhenEnforcementEnabled() {
        when(blacklistService.isIpInBlacklist(BLACKLISTED_IP)).thenReturn(true);
        final MockServerWebExchange exchange = exchangeAt(BLACKLISTED_IP, "/api/v1/models");

        runAsAuthenticatedUser(exchange);

        assertEquals(HttpStatus.FORBIDDEN, exchange.getResponse().getStatusCode());
        verify(chain, never()).filter(any());

        final String body = exchange.getResponse().getBodyAsString().block();
        assertNotNull(body);
        assertTrue(body.contains("FORBIDDEN"), "错误体应含错误码，实际: " + body);
        assertTrue(body.contains("安全黑名单"), "错误体应含拒绝原因，实际: " + body);

        final ArgumentCaptor<SecurityAuditEvent> captor = ArgumentCaptor.forClass(SecurityAuditEvent.class);
        verify(auditService, times(1)).recordEvent(captor.capture());
        final SecurityAuditEvent event = captor.getValue();
        // 事件类型必须落在 AuditEventType 枚举内（#301 判据：用 valueOf 防字面量漂移）；
        // #1396：拦截改用独立类型 IP_BLACKLIST_BLOCKED，不再与 SUSPICIOUS_ACTIVITY 混在一起
        assertEquals(AuditEventType.IP_BLACKLIST_BLOCKED, AuditEventType.valueOf(event.getEventType()));
        assertEquals(BLACKLISTED_IP, event.getClientIp());
        assertEquals("IP_BLACKLIST_BLOCKED", event.getAction());
        assertFalse(event.isSuccess());
        assertEquals("test-user", event.getUserId());
    }

    @Test
    @DisplayName("开关开启时非黑名单 IP 正常通过")
    void normalIpPassesWhenEnforcementEnabled() {
        when(blacklistService.isIpInBlacklist(NORMAL_IP)).thenReturn(false);
        final MockServerWebExchange exchange = exchangeAt(NORMAL_IP, "/api/v1/models");

        runAsAuthenticatedUser(exchange);

        verify(chain).filter(exchange);
        verify(auditService, never()).recordEvent(any());
    }

    @Test
    @DisplayName("未认证请求不触发黑名单查询（不放在认证之前）")
    void unauthenticatedRequestNeverQueriesBlacklist() {
        final MockServerWebExchange exchange = exchangeAt(BLACKLISTED_IP, "/api/v1/models");

        filter.filter(exchange, chain).block();

        verify(blacklistService, never()).isIpInBlacklist(any());
        verify(chain).filter(exchange);
    }

    @Test
    @DisplayName("审计写入失败不阻断 403 拒绝响应")
    void auditFailureDoesNotBlockRejection() {
        when(blacklistService.isIpInBlacklist(BLACKLISTED_IP)).thenReturn(true);
        when(auditService.recordEvent(any())).thenReturn(Mono.error(new RuntimeException("audit storage down")));
        final MockServerWebExchange exchange = exchangeAt(BLACKLISTED_IP, "/api/v1/models");

        runAsAuthenticatedUser(exchange);

        assertEquals(HttpStatus.FORBIDDEN, exchange.getResponse().getStatusCode());
    }

    @Test
    @DisplayName("V1 协议路径的 403 错误体同样包含拒绝原因")
    void v1ProtocolPathReturnsForbiddenWithReason() {
        when(blacklistService.isIpInBlacklist(BLACKLISTED_IP)).thenReturn(true);
        final MockServerWebExchange exchange = exchangeAt(BLACKLISTED_IP, "/v1/models");

        runAsAuthenticatedUser(exchange);

        assertEquals(HttpStatus.FORBIDDEN, exchange.getResponse().getStatusCode());
        final String body = exchange.getResponse().getBodyAsString().block();
        assertNotNull(body);
        assertTrue(body.contains("安全黑名单"), "V1 错误体应含拒绝原因，实际: " + body);
    }

    /** 构造直连对端为指定 IP 的测试请求。 */
    private MockServerWebExchange exchangeAt(final String ip, final String path) {
        return MockServerWebExchange.from(MockServerHttpRequest.get(path)
                .remoteAddress(new InetSocketAddress(ip, 55555))
                .build());
    }

    /** 以已认证用户身份执行过滤器（WebFlux 下认证主体经 Reactor Context 传播）。 */
    private void runAsAuthenticatedUser(final MockServerWebExchange exchange) {
        final Authentication auth = new TestingAuthenticationToken("test-user", "n/a", "ROLE_USER");
        filter.filter(exchange, chain)
                .contextWrite(ReactiveSecurityContextHolder.withAuthentication(auth))
                .block();
    }
}
