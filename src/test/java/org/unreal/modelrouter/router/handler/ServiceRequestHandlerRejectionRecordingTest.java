package org.unreal.modelrouter.router.handler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.unreal.modelrouter.auth.security.model.ApiKeyAuthentication;
import org.unreal.modelrouter.auth.security.quota.QuotaEnforcementService;
import org.unreal.modelrouter.auth.security.quota.QuotaLimitViolation;
import org.unreal.modelrouter.auth.security.quota.QuotaWindow;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.monitor.rejection.RejectionEventRecorder;
import org.unreal.modelrouter.monitor.rejection.RejectionReason;
import org.unreal.modelrouter.router.adapter.AdapterRegistry;
import org.unreal.modelrouter.router.checker.ServiceStateManager;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import org.unreal.modelrouter.router.ratelimit.RateLimitManager;
import org.unreal.modelrouter.router.ratelimit.apikey.ApiKeyMinuteRateLimitService;
import org.unreal.modelrouter.router.ratelimit.enduser.EndUserRateLimitCounter;
import org.unreal.modelrouter.router.ratelimit.enduser.EndUserRateLimitService;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * v3.13.1 R (#2180): ServiceRequestHandler 侧限流/配额拒绝事件记录测试.
 *
 * <p>两层守护：</p>
 * <ul>
 *   <li>记录规则本身：API Key 主体记 apiKeyId、JWT 主体记去前缀的 userId、配额事件带
 *       metric 与小写 window、选路内部 429 按消息前缀归类、记录器缺失/抛错绝不影响响应；</li>
 *   <li>真实接线：走 handleRequest 主链把各类拒绝真的走到，断言 recorder 收到对应事件。</li>
 * </ul>
 */
@DisplayName("ServiceRequestHandler 拒绝事件记录测试（#2180）")
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ServiceRequestHandlerRejectionRecordingTest {

    private static final String BEARER = "Bearer downstream-token";
    private static final String KEY_ID = "key-rec";
    private static final String MODEL = "gpt-4";

    @Mock
    private AdapterRegistry adapterRegistry;

    @Mock
    private ModelServiceRegistry registry;

    @Mock
    private ServiceStateManager serviceStateManager;

    @Mock
    private RejectionEventRecorder recorder;

    private ServiceRequestHandler handler;

    @BeforeEach
    void setUp() throws Exception {
        when(serviceStateManager.isServiceHealthy(anyString())).thenReturn(true);
        handler = new ServiceRequestHandler(adapterRegistry, registry, serviceStateManager, null, null);
        inject("rejectionEventRecorder", recorder);
    }

    /* ---------------- 记录规则（私有辅助方法） ---------------- */

    @Test
    @DisplayName("API Key 主体：callerId 记为 apiKeyId，userId 为空")
    void apiKeyCaller_recordedAsApiKeyId() throws Exception {
        invokeRecord(RejectionReason.GLOBAL_LIMIT, KEY_ID);
        verify(recorder).record(RejectionReason.GLOBAL_LIMIT, "chat", MODEL, KEY_ID, null, null, null);
    }

    @Test
    @DisplayName("JWT 主体：callerId 去掉 jwt: 前缀记为 userId，apiKeyId 为空")
    void jwtCaller_recordedAsUserIdWithoutPrefix() throws Exception {
        invokeRecord(RejectionReason.SERVICE_LIMIT, "jwt:alice");
        verify(recorder).record(RejectionReason.SERVICE_LIMIT, "chat", MODEL, null, "alice", null, null);
    }

    @Test
    @DisplayName("空白 callerId：两个主体维度都为空")
    void blankCaller_bothIdentityColumnsNull() throws Exception {
        invokeRecord(RejectionReason.INSTANCE_LIMIT, "  ");
        verify(recorder).record(RejectionReason.INSTANCE_LIMIT, "chat", MODEL, null, null, null, null);
    }

    @Test
    @DisplayName("配额拒绝：metric 原样、window 转小写，且每次拒绝各记一次")
    void quotaRejection_carriesMetricAndLowercaseWindow() throws Exception {
        QuotaLimitViolation violation = new QuotaLimitViolation(
                QuotaLimitViolation.METRIC_DAILY_REQUESTS, QuotaWindow.DAY, 10L, 10L, 5L);
        Method method = ServiceRequestHandler.class.getDeclaredMethod("recordQuotaRejection",
                QuotaLimitViolation.class, String.class, ServiceType.class, String.class);
        method.setAccessible(true);
        method.invoke(handler, violation, KEY_ID, ServiceType.chat, MODEL);

        verify(recorder).record(RejectionReason.QUOTA_LIMIT, "chat", MODEL, KEY_ID, null,
                QuotaLimitViolation.METRIC_DAILY_REQUESTS, "day");
    }

    @Test
    @DisplayName("选路内部 429/503 按消息前缀归类为规则/服务/实例")
    void registryRateLimit_classifiedByMessagePrefix() throws Exception {
        Method method = ServiceRequestHandler.class.getDeclaredMethod("recordRegistryRateLimit",
                ResponseStatusException.class, String.class, ServiceType.class, String.class);
        method.setAccessible(true);

        method.invoke(handler, new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                "Rate limit rule exceeded: x"), KEY_ID, ServiceType.chat, MODEL);
        method.invoke(handler, new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                "Service rate limit exceeded for service type 'chat'"), KEY_ID, ServiceType.chat, MODEL);
        method.invoke(handler, new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                "All instances rate limited for model 'gpt-4'"), KEY_ID, ServiceType.chat, MODEL);
        method.invoke(handler, new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS,
                "something else"), KEY_ID, ServiceType.chat, MODEL);

        verify(recorder).record(RejectionReason.RULE_LIMIT, "chat", MODEL, KEY_ID, null, null, null);
        verify(recorder).record(RejectionReason.SERVICE_LIMIT, "chat", MODEL, KEY_ID, null, null, null);
        verify(recorder).record(RejectionReason.INSTANCE_LIMIT, "chat", MODEL, KEY_ID, null, null, null);
    }

    @Test
    @DisplayName("记录器抛错被吞掉——不影响 429 响应路径")
    void recorderFailure_isSwallowed() throws Exception {
        doThrow(new RuntimeException("recorder boom")).when(recorder)
                .record(any(), any(), any(), any(), any(), any(), any());

        assertDoesNotThrow(() -> invokeRecord(RejectionReason.CONCURRENCY_LIMIT, KEY_ID));
    }

    @Test
    @DisplayName("未注入记录器时静默跳过")
    void missingRecorder_isNoOp() throws Exception {
        inject("rejectionEventRecorder", null);
        assertDoesNotThrow(() -> invokeRecord(RejectionReason.GLOBAL_LIMIT, KEY_ID));
        verifyNoInteractions(recorder);
    }

    /* ---------------- 真实接线（handleRequest 主链） ---------------- */

    @Test
    @DisplayName("全局限流拒绝：记录 GLOBAL_LIMIT 且仍返回 429")
    void globalRateLimit_recordsEvent() throws Exception {
        RateLimitManager rateLimitManager = mock(RateLimitManager.class);
        when(rateLimitManager.isGlobalLimiterEnabled()).thenReturn(true);
        when(rateLimitManager.tryAcquireGlobal(any())).thenReturn(false);
        when(rateLimitManager.tryAcquireClientIp(any())).thenReturn(true);
        inject("rateLimitManager", rateLimitManager);

        StepVerifier.create(invoke(exchange()))
                .expectErrorMatches(error -> error instanceof ResponseStatusException statusError
                        && statusError.getStatusCode() == HttpStatus.TOO_MANY_REQUESTS)
                .verify(Duration.ofSeconds(10));

        verify(recorder).record(RejectionReason.GLOBAL_LIMIT, "chat", MODEL, KEY_ID, null, null, null);
    }

    @Test
    @DisplayName("API Key 每分钟限流拒绝：记录 API_KEY_MINUTE_LIMIT")
    void apiKeyMinuteLimit_recordsEvent() throws Exception {
        ApiKeyMinuteRateLimitService minuteService = mock(ApiKeyMinuteRateLimitService.class);
        when(minuteService.evaluate(anyString(), any(), anyBoolean()))
                .thenReturn(Optional.of(new EndUserRateLimitCounter.Decision(false, 2L, 2L, 30L, false)));
        inject("apiKeyMinuteRateLimitService", minuteService);

        StepVerifier.create(invoke(exchange()))
                .expectError()
                .verify(Duration.ofSeconds(10));

        verify(recorder).record(RejectionReason.API_KEY_MINUTE_LIMIT, "chat", MODEL, KEY_ID, null, null, null);
    }

    @Test
    @DisplayName("终端用户限流拒绝：记录 END_USER_LIMIT")
    void endUserLimit_recordsEvent() throws Exception {
        EndUserRateLimitService endUserService = mock(EndUserRateLimitService.class);
        when(endUserService.evaluate(anyString(), any(), any(), any(), anyBoolean()))
                .thenReturn(Optional.of(new EndUserRateLimitCounter.Decision(false, 2L, 2L, 30L, false)));
        inject("endUserRateLimitService", endUserService);

        StepVerifier.create(invoke(exchange()))
                .expectErrorMatches(error -> error instanceof ResponseStatusException statusError
                        && statusError.getStatusCode() == HttpStatus.TOO_MANY_REQUESTS)
                .verify(Duration.ofSeconds(10));

        verify(recorder).record(RejectionReason.END_USER_LIMIT, "chat", MODEL, KEY_ID, null, null, null);
    }

    @Test
    @DisplayName("客户端维度限流拒绝：记录 CLIENT_IP_LIMIT")
    void clientIpLimit_recordsEvent() throws Exception {
        RateLimitManager rateLimitManager = mock(RateLimitManager.class);
        when(rateLimitManager.tryAcquireClientIp(any())).thenReturn(false);
        inject("rateLimitManager", rateLimitManager);

        StepVerifier.create(invoke(exchange()))
                .expectError(ResponseStatusException.class)
                .verify(Duration.ofSeconds(10));

        verify(recorder).record(RejectionReason.CLIENT_IP_LIMIT, "chat", MODEL, KEY_ID, null, null, null);
    }

    @Test
    @DisplayName("规则限流前置拒绝：记录 RULE_LIMIT 且不重复")
    void ruleLimit_recordsOnce() throws Exception {
        RateLimitManager rateLimitManager = mock(RateLimitManager.class);
        when(rateLimitManager.tryAcquireClientIp(any())).thenReturn(true);
        inject("rateLimitManager", rateLimitManager);
        doThrow(new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Rate limit rule exceeded: r1"))
                .when(registry).enforceRuleRateLimit(any(), any(), any(), any());

        StepVerifier.create(invoke(exchange()))
                .expectError(ResponseStatusException.class)
                .verify(Duration.ofSeconds(10));

        verify(recorder).record(RejectionReason.RULE_LIMIT, "chat", MODEL, KEY_ID, null, null, null);
    }

    @Test
    @DisplayName("缓存路径服务级限流拒绝：记录 SERVICE_LIMIT")
    void serviceLimit_recordsEvent() throws Exception {
        RateLimitManager rateLimitManager = mock(RateLimitManager.class);
        when(rateLimitManager.tryAcquireClientIp(any())).thenReturn(true);
        when(rateLimitManager.tryAcquireService(any(), anyString(), anyString())).thenReturn(false);
        inject("rateLimitManager", rateLimitManager);
        ServerWebExchange exchange = exchange();
        exchange.getRequest().getAttributes().put(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE, "precomputed-cache-key");

        StepVerifier.create(invoke(exchange))
                .expectError(ResponseStatusException.class)
                .verify(Duration.ofSeconds(10));

        verify(recorder).record(RejectionReason.SERVICE_LIMIT, "chat", MODEL, KEY_ID, null, null, null);
    }

    @Test
    @DisplayName("配额超限拒绝：记录 QUOTA_LIMIT 且带 metric 与小写 window")
    void quotaLimit_recordsEventWithMetricAndWindow() throws Exception {
        QuotaEnforcementService quotaService = mock(QuotaEnforcementService.class);
        when(quotaService.isEnabled()).thenReturn(true);
        when(quotaService.tryReserve(any(), anyString(), anyLong()))
                .thenReturn(Optional.of(new QuotaLimitViolation(
                        QuotaLimitViolation.METRIC_DAILY_TOKENS, QuotaWindow.DAY, 100L, 100L, 60L)));
        inject("quotaEnforcementService", quotaService);

        StepVerifier.create(invoke(exchange()))
                .expectError(ResponseStatusException.class)
                .verify(Duration.ofSeconds(10));

        verify(recorder).record(RejectionReason.QUOTA_LIMIT, "chat", MODEL, KEY_ID, null,
                QuotaLimitViolation.METRIC_DAILY_TOKENS, "day");
    }

    @Test
    @DisplayName("选路实例全被限流（503）：记录 INSTANCE_LIMIT")
    void instanceLimit_recordsEvent() throws Exception {
        RateLimitManager rateLimitManager = mock(RateLimitManager.class);
        when(rateLimitManager.tryAcquireClientIp(any())).thenReturn(true);
        inject("rateLimitManager", rateLimitManager);
        when(registry.selectInstance(any(), anyString(), anyString(), any()))
                .thenThrow(new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                        "All instances rate limited for model 'gpt-4'"));

        StepVerifier.create(invoke(exchange()))
                .expectError(ResponseStatusException.class)
                .verify(Duration.ofSeconds(10));

        verify(recorder).record(RejectionReason.INSTANCE_LIMIT, "chat", MODEL, KEY_ID, null, null, null);
    }

    /* ---------------- 测试基建 ---------------- */

    private void invokeRecord(final RejectionReason reason, final String callerId) throws Exception {
        Method method = ServiceRequestHandler.class.getDeclaredMethod("recordRejection",
                RejectionReason.class, String.class, ServiceType.class, String.class, String.class, String.class);
        method.setAccessible(true);
        method.invoke(handler, reason, callerId, ServiceType.chat, MODEL, null, null);
    }

    private Mono<ResponseEntity<?>> invoke(final ServerWebExchange exchange) throws Exception {
        ChatDTO.Request dto = new ChatDTO.Request(
                MODEL,
                List.of(new ChatDTO.Message("user", "hello", null)),
                false, 64, 0.0, null, null, null, null, null, null, null);
        exchange.getAttributes().put(ServiceRequestHandler.REQUEST_DTO_ATTRIBUTE, dto);
        ServiceRequestExecutor executor = mock(ServiceRequestExecutor.class);
        when(executor.execute(any(), any(), any())).thenReturn(Mono.just(ResponseEntity.ok("downstream-ok")));
        return handler.handleRequest(ServiceEndpoint.CHAT, MODEL, BEARER, exchange, executor)
                .contextWrite(ReactiveSecurityContextHolder.withSecurityContext(Mono.just(securityContext())));
    }

    private ServerWebExchange exchange() {
        return MockServerWebExchange.from(MockServerHttpRequest
                .post("/api/v1/chat/completions")
                .header("X-Forwarded-For", "203.0.113.7")
                .build());
    }

    private SecurityContextImpl securityContext() {
        ApiKeyAuthentication authentication =
                new ApiKeyAuthentication(KEY_ID, "sk-" + KEY_ID, List.of("chat"));
        authentication.setAuthenticated(true);
        SecurityContextImpl context = new SecurityContextImpl();
        context.setAuthentication(authentication);
        return context;
    }

    private void inject(final String fieldName, final Object value) throws Exception {
        Field field = ServiceRequestHandler.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(handler, value);
    }
}
