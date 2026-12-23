package org.unreal.modelrouter.router.handler;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.unreal.modelrouter.auth.security.model.ApiKeyAuthentication;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.config.core.helper.ServiceTypeResolver;
import org.unreal.modelrouter.router.adapter.AdapterRegistry;
import org.unreal.modelrouter.router.adapter.ServiceCapability;
import org.unreal.modelrouter.router.checker.ServiceStateManager;
import org.unreal.modelrouter.router.factory.ComponentFactory;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import org.unreal.modelrouter.router.ratelimit.RateLimitConfig;
import org.unreal.modelrouter.router.ratelimit.RateLimitManager;
import org.unreal.modelrouter.router.ratelimit.ScopedRateLimiterWrapper;
import org.unreal.modelrouter.router.ratelimit.ServiceRateLimitHolder;
import org.unreal.modelrouter.router.ratelimit.impl.TokenBucketRateLimiter;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 全局限流接线测试（#1368）.
 *
 * <p>此前 {@code globalLimiter} 只被 {@code tryAcquireWithPriority} 引用，而该方法全仓只有
 * 测试调用：配置、启动日志与监控回显的全局桶实际从未参与判定。这里守住两件事：
 * {@code capacity=2, rate=1} 时第 3 个请求必须 429（真实令牌桶，非 mock 桶）；
 * {@code enabled=false} 时连发 5 个请求不得被误伤。</p>
 */
@DisplayName("全局限流接线测试（#1368）")
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ServiceRequestHandlerGlobalRateLimitTest {

    private static final String BEARER = "Bearer downstream-token";
    private static final String KEY_ID = "key-global";

    @Mock
    private AdapterRegistry adapterRegistry;

    @Mock
    private ModelServiceRegistry registry;

    @Mock
    private ServiceStateManager serviceStateManager;

    @Mock
    private ServiceCapability adapter;

    private ServiceRequestHandler handler;

    @BeforeEach
    void setUp() {
        when(serviceStateManager.isServiceHealthy(anyString())).thenReturn(true);

        ModelRouterProperties.ModelInstance instance = new ModelRouterProperties.ModelInstance();
        instance.setInstanceId("inst-global");
        instance.setName("gpt-4");
        instance.setBaseUrl("http://downstream.local");
        instance.setAdapter("openai-compat");
        when(registry.selectInstance(any(), anyString(), anyString(), any())).thenReturn(instance);
        when(adapterRegistry.getAdapter(any(ServiceType.class), any())).thenReturn(adapter);

        handler = new ServiceRequestHandler(adapterRegistry, registry, serviceStateManager, null, null);
    }

    @AfterEach
    void tearDown() {
        ServiceRateLimitHolder.clear();
    }

    @Test
    @DisplayName("全局桶 capacity=2 rate=1 - 第 3 个请求 429，且不触达下游")
    void globalBucketFull_thirdRequestRejected() throws Exception {
        inject("rateLimitManager", realManager(globalConfig(true, 2L, 1L)));

        ServiceRequestExecutor executor = mock(ServiceRequestExecutor.class);
        when(executor.execute(any(), any(), any())).thenReturn(Mono.just(ResponseEntity.ok("ok")));

        // 初始突发 2 个令牌：前两个请求放行
        for (int i = 0; i < 2; i++) {
            StepVerifier.create(invoke(exchange(), executor))
                    .expectNextMatches(response -> "ok".equals(response.getBody()))
                    .verifyComplete();
        }

        // 第 3 个请求必须被全局桶拦下
        ServerWebExchange third = exchange();
        StepVerifier.create(invoke(third, executor))
                .expectErrorSatisfies(error -> {
                    assertEquals(ResponseStatusException.class, error.getClass());
                    assertEquals(HttpStatus.TOO_MANY_REQUESTS,
                            ((ResponseStatusException) error).getStatusCode());
                })
                .verify();

        // 与既有服务级限流拒绝同形：带 Retry-After，且不触达下游
        assertEquals("1", third.getResponse().getHeaders().getFirst(HttpHeaders.RETRY_AFTER));
        verify(executor, times(2)).execute(any(), any(), any());
    }

    @Test
    @DisplayName("全局限流 enabled=false - 连续 5 个请求均不 429")
    void globalDisabled_neverRejects() throws Exception {
        inject("rateLimitManager", realManager(globalConfig(false, 2L, 1L)));

        ServiceRequestExecutor executor = mock(ServiceRequestExecutor.class);
        when(executor.execute(any(), any(), any())).thenReturn(Mono.just(ResponseEntity.ok("ok")));

        // 即使 capacity 只有 2，全局桶未启用时也不得拦截任何请求
        for (int i = 0; i < 5; i++) {
            StepVerifier.create(invoke(exchange(), executor))
                    .expectNextMatches(response -> "ok".equals(response.getBody()))
                    .verifyComplete();
        }
        verify(executor, times(5)).execute(any(), any(), any());
    }

    @Test
    @DisplayName("未装配 RateLimitManager - 不做全局判定，零行为变更")
    void noRateLimitManager_skipsGlobalCheck() throws Exception {
        ServiceRequestExecutor executor = mock(ServiceRequestExecutor.class);
        when(executor.execute(any(), any(), any())).thenReturn(Mono.just(ResponseEntity.ok("ok")));

        StepVerifier.create(invoke(exchange(), executor))
                .expectNextMatches(response -> "ok".equals(response.getBody()))
                .verifyComplete();
        verify(executor, times(1)).execute(any(), any(), any());
    }

    @Test
    @DisplayName("#1886: 首次选路成功后把服务级限流已获取写入请求属性（供异步重选跨线程读取）")
    void marksServiceRateLimitAcquiredOnRequestAfterSelection() throws Exception {
        AtomicBoolean marked = new AtomicBoolean(false);
        ServiceRequestExecutor executor = mock(ServiceRequestExecutor.class);
        when(executor.execute(any(), any(), any())).thenAnswer(invocation -> {
            ServerHttpRequest request = invocation.getArgument(2);
            marked.set(Boolean.TRUE.equals(request.getAttributes()
                    .get(ServiceRateLimitHolder.REQUEST_ATTRIBUTE)));
            return Mono.just(ResponseEntity.ok("ok"));
        });

        StepVerifier.create(callHandler(exchange(), executor))
                .expectNextCount(1)
                .verifyComplete();

        assertTrue(marked.get(), "选路成功后请求属性应标记服务级限流已获取");
    }

    /* ---------------- 测试基建 ---------------- */

    /**
     * 真实 {@link RateLimitManager} + 真实令牌桶（token-bucket 算法）：
     * 只把「分桶包装 + 桶工厂」换成真实现，限流判定链与生产完全一致。
     */
    private RateLimitManager realManager(final ModelRouterProperties.RateLimitConfig globalCfg) {
        ComponentFactory componentFactory = mock(ComponentFactory.class);
        when(componentFactory.createScopedRateLimiter(any(RateLimitConfig.class)))
                .thenAnswer(invocation -> new ScopedRateLimiterWrapper(
                        invocation.getArgument(0), TokenBucketRateLimiter::new));

        ServiceTypeResolver serviceTypeResolver = mock(ServiceTypeResolver.class);
        when(serviceTypeResolver.parseServiceType("chat")).thenReturn(ServiceType.chat);

        ConfigConverterHelper configConverterHelper = mock(ConfigConverterHelper.class);
        when(configConverterHelper.convertRateLimitConfig(any())).thenAnswer(invocation -> {
            ModelRouterProperties.RateLimitConfig src = invocation.getArgument(0);
            return new RateLimitConfig("token-bucket", src.getCapacity(), src.getRate(), src.getScope());
        });

        ModelRouterProperties properties = new ModelRouterProperties();
        properties.setRateLimit(globalCfg);
        // services 必须非空，否则 initializeRateLimiters() 直接返回，全局桶也不会创建
        ModelRouterProperties.ServiceConfig svc = new ModelRouterProperties.ServiceConfig();
        properties.setServices(Map.of("chat", svc));

        return new RateLimitManager(componentFactory, serviceTypeResolver, configConverterHelper, properties);
    }

    private ModelRouterProperties.RateLimitConfig globalConfig(final boolean enabled,
                                                               final long capacity,
                                                               final long rate) {
        ModelRouterProperties.RateLimitConfig cfg = new ModelRouterProperties.RateLimitConfig();
        cfg.setEnabled(enabled);
        cfg.setAlgorithm("token-bucket");
        cfg.setCapacity(capacity);
        cfg.setRate(rate);
        // 与生产默认配置一致：本地模式 scope=service，按服务类型分桶（#2023）
        cfg.setScope("service");
        return cfg;
    }

    private Mono<ResponseEntity<?>> invoke(final ServerWebExchange exchange,
                                           final ServiceRequestExecutor executor) throws Exception {
        lenient().when(executor.execute(any(), any(), any()))
                .thenReturn(Mono.just(ResponseEntity.ok("ok")));
        return callHandler(exchange, executor);
    }

    /**
     * 不重设 executor 存根，供需要自定义 executor 行为的用例使用。
     */
    private Mono<ResponseEntity<?>> callHandler(final ServerWebExchange exchange,
                                                final ServiceRequestExecutor executor) throws Exception {
        ChatDTO.Request dto = new ChatDTO.Request(
                "gpt-4",
                List.of(new ChatDTO.Message("user", "hello", null)),
                false, 64, 0.0, null, null, null, null, null, null, null);
        exchange.getAttributes().put(ServiceRequestHandler.REQUEST_DTO_ATTRIBUTE, dto);
        return handler.handleRequest(ServiceEndpoint.CHAT, "gpt-4", BEARER, exchange, executor)
                .contextWrite(ReactiveSecurityContextHolder.withSecurityContext(
                        Mono.just(securityContext())));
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
