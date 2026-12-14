package org.unreal.modelrouter.router.handler;

import org.junit.jupiter.api.AfterEach;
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
import org.springframework.http.ResponseEntity;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.security.core.context.ReactiveSecurityContextHolder;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import org.unreal.modelrouter.auth.security.model.ApiKeyAuthentication;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.config.core.ConfigMergeService;
import org.unreal.modelrouter.config.core.ResponseCacheProperties;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.config.core.helper.ServiceTypeResolver;
import org.unreal.modelrouter.router.adapter.AdapterRegistry;
import org.unreal.modelrouter.router.adapter.ServiceCapability;
import org.unreal.modelrouter.router.cache.CacheStore;
import org.unreal.modelrouter.router.cache.CaffeineCacheStore;
import org.unreal.modelrouter.router.cache.ResponseCacheService;
import org.unreal.modelrouter.router.checker.ServiceStateManager;
import org.unreal.modelrouter.router.circuitbreaker.CircuitBreakerManager;
import org.unreal.modelrouter.router.fallback.FallbackManager;
import org.unreal.modelrouter.router.loadbalancer.AffinityContextHolder;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancer;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancerManager;
import org.unreal.modelrouter.router.loadbalancer.SelectedInstanceHolder;
import org.unreal.modelrouter.router.loadbalancer.monitor.RoutingMonitorService;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import org.unreal.modelrouter.router.model.ServiceRuntimeConfig;
import org.unreal.modelrouter.router.model.WebClientCacheManager;
import org.unreal.modelrouter.router.ratelimit.RateLimitManager;
import org.unreal.modelrouter.router.ratelimit.ServiceRateLimitHolder;
import org.unreal.modelrouter.router.rule.RuleDecisionHolder;
import org.unreal.modelrouter.router.rule.RuleEngineService;
import org.unreal.modelrouter.router.rule.RuleStatsService;
import org.unreal.modelrouter.router.rule.model.RuleDefinition;
import reactor.core.publisher.Mono;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * issue #1285: 缓存命中早于规则引擎与配额判定 —— 规则访问控制必须在缓存命中前生效.
 *
 * <p>修复前:响应缓存命中直接 return（早于 {@code selectInstance}），而规则引擎在
 * {@code ModelServiceRegistry.selectInstance} 内部执行 ⇒ 命中缓存的请求完全绕过规则引擎:
 * 被规则限流的调用方蹭到缓存就能无限调;被规则重写目标的请求拿到原目标的缓存响应
 * （缓存键不含目标维度）。</p>
 *
 * <p>覆盖场景：</p>
 * <ul>
 *   <li>RULE-001: 缓存命中 + 规则 RATE_LIMIT 超限 → 429,不返回缓存内容、不读缓存</li>
 *   <li>RULE-002: 缓存命中 + 规则 TARGET_MODEL → 不读缓存,走正常链路(规则重写生效)</li>
 *   <li>RULE-003: 无规则命中 → 缓存命中仍然短路返回(回归,优化未被破坏)</li>
 *   <li>RULE-004: 规则命中时 recordHit 恰计一次(缓存命中路径,防双计)</li>
 *   <li>RULE-005: 规则命中时 recordHit 恰计一次(缓存未命中路径,selectInstance 不二次计数)</li>
 *   <li>RULE-006: 规则 RATE_LIMIT 放行 + 缓存命中 → 限流扣减恰一次(防双扣)</li>
 * </ul>
 *
 * <p>夹具用<b>真实</b> {@code ModelServiceRegistry} + 真实 {@code RuleEngineService}（照
 * {@code ModelServiceRegistryRuleIntegrationTest} 的构造）,只有这样 RULE-004/005 的
 * 「recordHit 恰一次」才有检测力（mock registry 证明不了内部不重复计数）。</p>
 */
@DisplayName("issue #1285 缓存命中与规则引擎时序集成测试")
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ServiceRequestHandlerCacheRuleOrderTest {

    private static final String BEARER = "Bearer downstream-token";
    private static final String CALLER = "key-1";

    @Mock
    private AdapterRegistry adapterRegistry;
    @Mock
    private ServiceStateManager serviceStateManager;
    @Mock
    private ServiceCapability adapter;
    @Mock
    private RateLimitManager rateLimitManager;
    @Mock
    private ModelRouterProperties properties;
    @Mock
    private LoadBalancerManager loadBalancerManager;
    @Mock
    private CircuitBreakerManager circuitBreakerManager;
    @Mock
    private FallbackManager fallbackManager;
    @Mock
    private ConfigMergeService configMergeService;
    @Mock
    private ServiceTypeResolver serviceTypeResolver;
    @Mock
    private ConfigConverterHelper configConverterHelper;
    @Mock
    private WebClientCacheManager webClientCacheManager;
    @Mock
    private RoutingMonitorService routingMonitorService;
    @Mock
    private LoadBalancer loadBalancer;
    @Mock
    private RuleStatsService ruleStatsService;

    private ModelServiceRegistry registry;
    private RuleEngineService ruleEngine;
    private ServiceRequestHandler handler;
    private ResponseCacheService cacheService;
    private CountingCacheStore countingStore;

    @BeforeEach
    void setUp() throws Exception {
        // ---- 真实 registry（照 ModelServiceRegistryRuleIntegrationTest 的构造与 stub 面） ----
        when(serviceTypeResolver.getServiceConfigKey(any())).thenReturn("chat");
        when(loadBalancerManager.getLoadBalancer(any())).thenReturn(loadBalancer);
        when(serviceStateManager.isServiceHealthy(anyString())).thenReturn(true);
        when(serviceStateManager.isInstanceHealthy(anyString(), any())).thenReturn(true);
        when(circuitBreakerManager.canExecute(any(), any())).thenReturn(true);
        when(circuitBreakerManager.isAvailable(any(), any())).thenReturn(true);
        when(loadBalancer.selectInstance(anyList(), any(), any())).thenAnswer(inv -> {
            List<ModelRouterProperties.ModelInstance> instances = inv.getArgument(0);
            return instances.get(0);
        });
        // 4 参重载是 interface default 方法，Mockito mock 不执行默认委托（返回 null），
        // 而 handler 会无条件 AffinityContextHolder.set ⇒ 亲和性分支调 4 参版本，必须一并 stub
        when(loadBalancer.selectInstance(anyList(), any(), any(), any())).thenAnswer(inv -> {
            List<ModelRouterProperties.ModelInstance> instances = inv.getArgument(0);
            return instances.get(0);
        });
        when(rateLimitManager.tryAcquireInstance(any())).thenReturn(true);
        when(rateLimitManager.tryAcquire(any())).thenReturn(true);
        when(rateLimitManager.tryAcquireClientIp(any())).thenReturn(true);
        when(rateLimitManager.tryAcquireService(any(), any(), any())).thenReturn(true);
        when(rateLimitManager.tryAcquireRule(anyString(), any(), any())).thenReturn(true);

        registry = new ModelServiceRegistry(properties, serviceStateManager, rateLimitManager,
                loadBalancerManager, circuitBreakerManager, fallbackManager, configMergeService,
                serviceTypeResolver, configConverterHelper, webClientCacheManager, routingMonitorService);

        ServiceRuntimeConfig runtimeConfig = new ServiceRuntimeConfig();
        runtimeConfig.setInstances(List.of(
                instance("inst-gpt", "gpt-4", "http://gpt.local"),
                instance("inst-claude", "claude-3", "http://claude.local")));
        Field cacheField = ModelServiceRegistry.class.getDeclaredField("serviceConfigCache");
        cacheField.setAccessible(true);
        cacheField.set(registry,
                new java.util.concurrent.ConcurrentHashMap<>(Map.of("chat", runtimeConfig)));

        ruleEngine = new RuleEngineService();
        registry.setRuleEngine(ruleEngine);
        registry.setRuleStatsService(ruleStatsService);

        // ---- handler + 真实缓存（带 get 计数，观测 readCached 是否发生） ----
        ResponseCacheProperties cacheProperties = new ResponseCacheProperties();
        cacheProperties.setEnabled(true);
        cacheProperties.setTtl(Duration.ofMinutes(5));
        countingStore = new CountingCacheStore(new CaffeineCacheStore(cacheProperties));
        cacheService = new ResponseCacheService(countingStore, cacheProperties, null);

        handler = new ServiceRequestHandler(adapterRegistry, registry, serviceStateManager, null, null);
        inject(handler, "responseCacheService", cacheService);
        inject(handler, "rateLimitManager", rateLimitManager);

        when(adapterRegistry.getAdapter(any(ServiceType.class), any())).thenReturn(adapter);
    }

    @AfterEach
    void tearDown() {
        ServiceRateLimitHolder.clear();
        SelectedInstanceHolder.clear();
        AffinityContextHolder.clear();
        RuleDecisionHolder.clear();
    }

    // ==================== RULE-001: 限流超限优先于缓存 ====================

    @Test
    @DisplayName("RULE-001: 缓存命中 + 规则 RATE_LIMIT 超限 → 429,不返回缓存内容、不读缓存")
    void cacheHitRateLimited_returns429WithoutCache() throws Exception {
        ruleEngine.reloadRules(List.of(
                rule("rule-rl", 10,
                        cond(RuleDefinition.ConditionType.MODEL_NAME, RuleDefinition.Operator.EQUALS, "gpt-4"),
                        new RuleDefinition.Action(RuleDefinition.ActionType.RATE_LIMIT, null))));
        when(rateLimitManager.tryAcquireRule(anyString(), any(), any())).thenReturn(false);

        ChatDTO.Request dto = deterministicChat("hello");
        Map<String, Object> payload = chatResponsePayload("chatcmpl-cached");
        seed(ServiceType.chat, dto, payload);
        ServiceRequestExecutor executor = downstreamExecutor();

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> run(ServiceEndpoint.CHAT, "gpt-4", dto, executor),
                "规则限流超限必须 429,不得放行到缓存");

        assertEquals(HttpStatus.TOO_MANY_REQUESTS, ex.getStatusCode());
        assertTrue(ex.getReason() != null && ex.getReason().contains("Rate limit rule exceeded"),
                "429 必须来自规则限流判定而非其它路径,实际原因: " + ex.getReason());
        verify(rateLimitManager, times(1)).tryAcquireRule(anyString(), any(), any());
        assertEquals(0, countingStore.getCount(),
                "超限请求不得读缓存（读缓存即绕过限流）");
        verify(executor, never()).execute(any(), any(), any());
    }

    // ==================== RULE-002: 目标重写跳过缓存 ====================

    @Test
    @DisplayName("RULE-002: 缓存命中 + 规则 TARGET_MODEL → 不读缓存,走正常链路且重写生效")
    void cacheHitTargetRule_skipsCacheAndRewritesTarget() throws Exception {
        ruleEngine.reloadRules(List.of(
                rule("rule-tm", 10,
                        cond(RuleDefinition.ConditionType.MODEL_NAME, RuleDefinition.Operator.EQUALS, "gpt-4"),
                        new RuleDefinition.Action(RuleDefinition.ActionType.TARGET_MODEL, "claude-3"))));

        ChatDTO.Request dto = deterministicChat("hello");
        Map<String, Object> payload = chatResponsePayload("chatcmpl-cached");
        seed(ServiceType.chat, dto, payload);
        ServiceRequestExecutor executor = downstreamExecutor();

        ResponseEntity<?> response = run(ServiceEndpoint.CHAT, "gpt-4", dto, executor);

        assertNotNull(response);
        assertEquals(0, countingStore.getCount(),
                "目标被规则重写时不得读缓存（缓存键不含目标维度,命中会串目标）");
        verify(executor, times(1)).execute(any(), any(), any());
        assertNotEquals(payload, response.getBody(), "响应必须来自上游而非缓存");

        // 规则重写确实生效:选路候选是 claude-3 实例（而不是缓存键里的 gpt-4）
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ModelRouterProperties.ModelInstance>> candidates =
                ArgumentCaptor.forClass(List.class);
        // handler 无条件设置亲和上下文 ⇒ 选路走 4 参亲和分支
        verify(loadBalancer).selectInstance(candidates.capture(), any(), any(), any());
        assertEquals("inst-claude", candidates.getValue().get(0).getInstanceId(),
                "TARGET_MODEL 重写后必须选 claude-3 的实例");
    }

    // ==================== RULE-003: 无规则命中,缓存短路回归 ====================

    @Test
    @DisplayName("RULE-003: 无规则命中 → 缓存命中仍然短路返回（回归）")
    void noRule_cacheHitStillShortCircuits() throws Exception {
        ruleEngine.reloadRules(List.of());

        ChatDTO.Request dto = deterministicChat("hello");
        Map<String, Object> payload = chatResponsePayload("chatcmpl-cached");
        seed(ServiceType.chat, dto, payload);
        ServiceRequestExecutor executor = downstreamExecutor();

        ResponseEntity<?> response = run(ServiceEndpoint.CHAT, "gpt-4", dto, executor);

        assertNotNull(response);
        assertTrue(countingStore.getCount() >= 1, "无规则命中时应照常读缓存");
        assertCachedBody(response, payload);
        verify(executor, never()).execute(any(), any(), any());
        verifyNoInteractions(loadBalancer);
    }

    // ==================== RULE-004/005: recordHit 防双计 ====================

    @Test
    @DisplayName("RULE-004: 规则命中 + 缓存命中 → recordHit 恰计一次（防双计）")
    void ruleHit_recordedOnce_whenCacheHit() throws Exception {
        ruleEngine.reloadRules(List.of(
                rule("rule-tm", 10,
                        cond(RuleDefinition.ConditionType.MODEL_NAME, RuleDefinition.Operator.EQUALS, "gpt-4"),
                        new RuleDefinition.Action(RuleDefinition.ActionType.TARGET_MODEL, "claude-3"))));

        ChatDTO.Request dto = deterministicChat("hello");
        seed(ServiceType.chat, dto, chatResponsePayload("chatcmpl-cached"));
        ServiceRequestExecutor executor = downstreamExecutor();

        run(ServiceEndpoint.CHAT, "gpt-4", dto, executor);

        verify(ruleStatsService, times(1))
                .recordHit("rule-tm", "TARGET_MODEL");
    }

    @Test
    @DisplayName("RULE-005: 规则命中 + 缓存未命中 → recordHit 仍恰计一次（selectInstance 不二次计数）")
    void ruleHit_recordedOnce_whenCacheMiss() throws Exception {
        ruleEngine.reloadRules(List.of(
                rule("rule-tm", 10,
                        cond(RuleDefinition.ConditionType.MODEL_NAME, RuleDefinition.Operator.EQUALS, "gpt-4"),
                        new RuleDefinition.Action(RuleDefinition.ActionType.TARGET_MODEL, "claude-3"))));

        ChatDTO.Request dto = deterministicChat("hello");
        ServiceRequestExecutor executor = downstreamExecutor();

        ResponseEntity<?> response = run(ServiceEndpoint.CHAT, "gpt-4", dto, executor);

        assertNotNull(response);
        verify(ruleStatsService, times(1))
                .recordHit("rule-tm", "TARGET_MODEL");
    }

    // ==================== RULE-007/008: 写侧同样跳过缓存（防串目标污染） ====================

    @Test
    @DisplayName("RULE-007: 目标重写规则命中 → 摘除缓存键与语义 scope,并打跳过写缓存标记")
    void targetRule_marksRequestToSkipCacheWrite() throws Exception {
        ruleEngine.reloadRules(List.of(
                rule("rule-tm", 10,
                        cond(RuleDefinition.ConditionType.MODEL_NAME, RuleDefinition.Operator.EQUALS, "gpt-4"),
                        new RuleDefinition.Action(RuleDefinition.ActionType.TARGET_MODEL, "claude-3"))));

        ChatDTO.Request dto = deterministicChat("hello");
        MockServerHttpRequest request = MockServerHttpRequest
                .post("/api/v1/chat/completions")
                .build();
        ServerWebExchange exchange = MockServerWebExchange.from(request);
        exchange.getAttributes().put(ServiceRequestHandler.REQUEST_DTO_ATTRIBUTE, dto);

        ResponseEntity<?> response = handler
                .handleRequest(ServiceEndpoint.CHAT, "gpt-4", BEARER, exchange, downstreamExecutor())
                .contextWrite(ReactiveSecurityContextHolder
                        .withSecurityContext(Mono.just(securityContext(CALLER))))
                .block();

        assertNotNull(response);
        assertEquals(Boolean.TRUE,
                exchange.getAttributes().get(ServiceRequestHandler.RULE_SKIPS_CACHE_ATTRIBUTE),
                "规则命中必须打标记,否则非流式处理器会把重写目标的响应写进缓存");
        assertNull(exchange.getAttributes().get(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE),
                "精确缓存键必须被摘除(处理器在请求入口读取,写侧据此跳过)");
        assertNull(exchange.getAttributes().get(ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE),
                "语义缓存 scope 必须被摘除");
        assertNull(exchange.getAttributes().get(ServiceRequestHandler.SEMANTIC_TEXT_ATTRIBUTE),
                "语义缓存比对文本必须被摘除");
    }

    @Test
    @DisplayName("RULE-008: 无规则命中 → 缓存属性保留（防误删回归）")
    void noRule_keepsCacheAttributes() throws Exception {
        ruleEngine.reloadRules(List.of());

        ChatDTO.Request dto = deterministicChat("hello");
        MockServerHttpRequest request = MockServerHttpRequest
                .post("/api/v1/chat/completions")
                .build();
        ServerWebExchange exchange = MockServerWebExchange.from(request);
        exchange.getAttributes().put(ServiceRequestHandler.REQUEST_DTO_ATTRIBUTE, dto);

        ResponseEntity<?> response = handler
                .handleRequest(ServiceEndpoint.CHAT, "gpt-4", BEARER, exchange, downstreamExecutor())
                .contextWrite(ReactiveSecurityContextHolder
                        .withSecurityContext(Mono.just(securityContext(CALLER))))
                .block();

        assertNotNull(response);
        assertNotNull(exchange.getAttributes().get(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE),
                "无规则命中时缓存键必须保留");
        assertNull(exchange.getAttributes().get(ServiceRequestHandler.RULE_SKIPS_CACHE_ATTRIBUTE),
                "无规则命中时不得打跳过标记");
    }

    // ==================== RULE-006: 规则限流防双扣 ====================

    @Test
    @DisplayName("RULE-006: 规则 RATE_LIMIT 放行 + 缓存命中 → 限流扣减恰一次（防双扣）")
    void rateLimitRule_pass_cacheHit_doesNotDoubleAcquire() throws Exception {
        ruleEngine.reloadRules(List.of(
                rule("rule-rl", 10,
                        cond(RuleDefinition.ConditionType.MODEL_NAME, RuleDefinition.Operator.EQUALS, "gpt-4"),
                        new RuleDefinition.Action(RuleDefinition.ActionType.RATE_LIMIT, null))));

        ChatDTO.Request dto = deterministicChat("hello");
        Map<String, Object> payload = chatResponsePayload("chatcmpl-cached");
        seed(ServiceType.chat, dto, payload);
        ServiceRequestExecutor executor = downstreamExecutor();

        ResponseEntity<?> response = run(ServiceEndpoint.CHAT, "gpt-4", dto, executor);

        assertNotNull(response);
        assertCachedBody(response, payload);
        verify(rateLimitManager, times(1))
                .tryAcquireRule(anyString(), any(), any());
    }

    // ==================== 夹具与辅助 ====================

    private ResponseEntity<?> run(final ServiceEndpoint endpoint, final String modelName,
                                  final Object dto, final ServiceRequestExecutor executor) {
        MockServerHttpRequest request = MockServerHttpRequest
                .post("/api/v1/chat/completions")
                .build();
        ServerWebExchange exchange = MockServerWebExchange.from(request);
        if (dto != null) {
            exchange.getAttributes().put(ServiceRequestHandler.REQUEST_DTO_ATTRIBUTE, dto);
        }
        return handler
                .handleRequest(endpoint, modelName, BEARER, exchange, executor)
                .contextWrite(ReactiveSecurityContextHolder
                        .withSecurityContext(Mono.just(securityContext(CALLER))))
                .block();
    }

    private String seed(final ServiceType serviceType, final Object dto, final Object payload) {
        String key = cacheService.buildKey(CALLER, serviceType, dto);
        assertNotNull(key, "确定性请求应生成缓存键");
        cacheService.store(key, payload);
        return key;
    }

    private SecurityContextImpl securityContext(final String keyId) {
        ApiKeyAuthentication auth = new ApiKeyAuthentication(keyId, "sk-" + keyId, List.of("chat"));
        auth.setAuthenticated(true);
        SecurityContextImpl securityContext = new SecurityContextImpl();
        securityContext.setAuthentication(auth);
        return securityContext;
    }

    private ServiceRequestExecutor downstreamExecutor() throws Exception {
        ServiceRequestExecutor executor = mock(ServiceRequestExecutor.class);
        when(executor.execute(any(), any(), any()))
                .thenReturn(Mono.just(ResponseEntity.ok("downstream-ok")));
        return executor;
    }

    private void assertCachedBody(final ResponseEntity<?> response, final Object payload) {
        assertTrue(response.getBody()
                instanceof org.unreal.modelrouter.common.controller.response.RouterResponse);
        org.unreal.modelrouter.common.controller.response.RouterResponse<?> body =
                (org.unreal.modelrouter.common.controller.response.RouterResponse<?>) response.getBody();
        assertTrue(body.isSuccess());
        assertEquals(payload, body.getData());
    }

    private ModelRouterProperties.ModelInstance instance(final String id, final String name,
                                                         final String baseUrl) {
        ModelRouterProperties.ModelInstance i = new ModelRouterProperties.ModelInstance();
        i.setInstanceId(id);
        i.setName(name);
        i.setBaseUrl(baseUrl);
        i.setStatus("active");
        return i;
    }

    private RuleDefinition rule(final String id, final int priority,
                                final RuleDefinition.Condition condition,
                                final RuleDefinition.Action action) {
        RuleDefinition r = new RuleDefinition();
        r.setId(id);
        r.setName(id);
        r.setPriority(priority);
        r.setEnabled(true);
        if (condition != null) {
            r.setConditions(List.of(condition));
        }
        r.setAction(action);
        return r;
    }

    private RuleDefinition.Condition cond(final RuleDefinition.ConditionType type,
                                          final RuleDefinition.Operator op, final String value) {
        return new RuleDefinition.Condition(type, op, value);
    }

    private ChatDTO.Request deterministicChat(final String content) {
        return new ChatDTO.Request("gpt-4",
                List.of(new ChatDTO.Message("user", content, null)),
                false, 256, 0.0, null, null, null, null, null, null, null);
    }

    private Map<String, Object> chatResponsePayload(final String id) {
        return Map.of(
                "id", id,
                "object", "chat.completion",
                "created", 1700000000L,
                "model", "gpt-4",
                "choices", List.of(Map.of(
                        "index", 0,
                        "message", Map.of("role", "assistant", "content", "你好，我是 AI"),
                        "finish_reason", "stop")));
    }

    private static void inject(final Object target, final String fieldName, final Object value)
            throws Exception {
        Field field = target.getClass().getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }

    /**
     * 计数代理 CacheStore:额外统计 {@code get} 调用次数 —— 用于断言「readCached 未被调用」
     * （{@code readCached} 内部经 {@code ResponseCacheService.lookup} 走 {@code CacheStore.get}）。
     */
    private static final class CountingCacheStore implements CacheStore {
        private final CaffeineCacheStore delegate;
        private final AtomicInteger getCount = new AtomicInteger(0);

        private CountingCacheStore(final CaffeineCacheStore delegate) {
            this.delegate = delegate;
        }

        @Override
        public Optional<Object> get(final String key) {
            getCount.incrementAndGet();
            return delegate.get(key);
        }

        @Override
        public void put(final String key, final Object data, final Duration ttl) {
            delegate.put(key, data, ttl);
        }

        @Override
        public long size() {
            return delegate.size();
        }

        @Override
        public void delete(final String key) {
            delegate.delete(key);
        }

        @Override
        public void deleteByPrefix(final String prefix) {
            delegate.deleteByPrefix(prefix);
        }

        @Override
        public void clear() {
            delegate.clear();
        }

        int getCount() {
            return getCount.get();
        }
    }
}
