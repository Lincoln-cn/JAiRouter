package org.unreal.modelrouter.router.model;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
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
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.server.ResponseStatusException;
import org.slf4j.LoggerFactory;
import org.unreal.modelrouter.config.core.ConfigMergeService;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.config.core.helper.ServiceTypeResolver;
import org.unreal.modelrouter.router.adapter.AdapterCapabilities;
import org.unreal.modelrouter.router.adapter.AdapterRegistry;
import org.unreal.modelrouter.router.capability.Capability;
import org.unreal.modelrouter.router.capability.CapabilityRoutingProperties;
import org.unreal.modelrouter.router.capability.CapabilityRoutingProperties.UnknownPolicy;
import org.unreal.modelrouter.router.checker.ServiceStateManager;
import org.unreal.modelrouter.router.circuitbreaker.CircuitBreakerManager;
import org.unreal.modelrouter.router.fallback.FallbackManager;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancer;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancerManager;
import org.unreal.modelrouter.router.loadbalancer.monitor.RoutingMonitorService;
import org.unreal.modelrouter.router.pool.PoolSelector;
import org.unreal.modelrouter.router.pool.model.PoolDefinition;
import org.unreal.modelrouter.router.ratelimit.RateLimitManager;
import org.unreal.modelrouter.router.rule.RuleDecision;
import org.unreal.modelrouter.router.rule.RuleEngineService;
import org.unreal.modelrouter.router.rule.model.RuleDefinition;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 3.11-A2（#2053）：选路阶段的能力过滤.
 *
 * <p>覆盖三态语义（true 支持 / false 显式不支持 / 缺省或非法 UNKNOWN）、ALLOW 与 DENY
 * 两种未知策略、开关回退、与显式标签的 AND 关系、池 / auto / 规则锁定实例的覆盖，
 * 以及 503 诊断、指标与候选集不进入负载均衡的断言。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("3.11-A2 能力感知选路过滤")
class ModelServiceRegistryCapabilityRoutingTest {

    private static final String REQ_TOTAL = "jairouter_routing_capability_requests_total";
    private static final String EXCLUDED_TOTAL = "jairouter_routing_capability_excluded_total";
    private static final String NO_CANDIDATE_TOTAL = "jairouter_routing_capability_no_candidate_total";

    @Mock
    private ModelRouterProperties properties;
    @Mock
    private ServiceStateManager serviceStateManager;
    @Mock
    private RateLimitManager rateLimitManager;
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
    private AdapterRegistry adapterRegistry;
    @Mock
    private ObjectProvider<AdapterRegistry> adapterRegistryProvider;
    @Mock
    private LoadBalancer loadBalancer;

    private SimpleMeterRegistry meterRegistry;
    private Map<String, Object> services;
    private CapabilityRoutingProperties capabilityProperties;
    private ModelServiceRegistry registry;
    private Logger registryLogger;
    private ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    void setUp() {
        capabilityProperties = new CapabilityRoutingProperties();
        meterRegistry = new SimpleMeterRegistry();

        when(serviceTypeResolver.getServiceConfigKey(any())).thenAnswer(inv -> {
            ModelServiceRegistry.ServiceType type = inv.getArgument(0);
            return type == null ? null : type.name();
        });
        when(serviceTypeResolver.parseServiceType(anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(0);
            return "chat".equalsIgnoreCase(key) ? ModelServiceRegistry.ServiceType.chat : null;
        });

        when(configConverterHelper.convertMapToInstance(any())).thenAnswer(inv -> {
            Map<String, Object> map = inv.getArgument(0);
            ModelRouterProperties.ModelInstance instance = new ModelRouterProperties.ModelInstance();
            instance.setInstanceId((String) map.get("id"));
            instance.setId((String) map.get("id"));
            instance.setName((String) map.get("name"));
            instance.setBaseUrl((String) map.get("baseUrl"));
            instance.setAdapter((String) map.get("adapter"));
            instance.setStatus("active");
            Object rawTags = map.get("tags");
            if (rawTags instanceof Map<?, ?> tags) {
                Map<String, String> converted = new LinkedHashMap<>();
                tags.forEach((k, v) -> converted.put(String.valueOf(k), String.valueOf(v)));
                instance.setTags(converted);
            }
            return instance;
        });
        when(configConverterHelper.convertMapToServiceConfig(any())).thenAnswer(inv -> {
            Map<String, Object> map = inv.getArgument(0);
            ModelRouterProperties.ServiceConfig serviceConfig = new ModelRouterProperties.ServiceConfig();
            serviceConfig.setAdapter((String) map.get("adapter"));
            return serviceConfig;
        });
        when(configConverterHelper.createDefaultLoadBalanceConfig()).thenAnswer(inv -> {
            ModelRouterProperties.LoadBalanceConfig loadBalance = new ModelRouterProperties.LoadBalanceConfig();
            loadBalance.setType("round-robin");
            return loadBalance;
        });

        services = new LinkedHashMap<>();
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("services", services);
        when(configMergeService.getPersistedConfig()).thenReturn(config);

        when(serviceStateManager.isInstanceHealthy(any(), any())).thenReturn(true);
        when(serviceStateManager.isServiceHealthy(any())).thenReturn(true);
        when(circuitBreakerManager.canExecute(any(), any())).thenReturn(true);
        when(circuitBreakerManager.isAvailable(any(), any())).thenReturn(true);
        when(rateLimitManager.tryAcquire(any())).thenReturn(true);
        when(rateLimitManager.tryAcquireInstance(any())).thenReturn(true);
        when(loadBalancerManager.getLoadBalancer(any())).thenReturn(loadBalancer);
        when(loadBalancerManager.getLoadBalancerByStrategy(any())).thenReturn(loadBalancer);
        when(loadBalancer.selectInstance(anyList(), any())).thenAnswer(inv -> firstOf(inv.getArgument(0)));
        when(loadBalancer.selectInstance(anyList(), any(), any()))
                .thenAnswer(inv -> firstOf(inv.getArgument(0)));

        when(adapterRegistry.resolveAdapterName(any(), any())).thenAnswer(inv -> {
            ModelRouterProperties.ModelInstance instance = inv.getArgument(1);
            if (instance != null && instance.getAdapter() != null && !instance.getAdapter().isBlank()) {
                return instance.getAdapter();
            }
            return "normal";
        });
        when(adapterRegistry.isAdapterSupported(anyString())).thenAnswer(inv -> {
            String name = inv.getArgument(0);
            return "normal".equals(name) || "claude".equals(name) || "ollama".equals(name);
        });
        when(adapterRegistry.getAdapterCapabilities(anyString())).thenAnswer(inv -> {
            String name = inv.getArgument(0);
            return AdapterCapabilities.builder().chat(true)
                    .visionInput("normal".equals(name) || "claude".equals(name)).build();
        });
        when(adapterRegistryProvider.getIfAvailable()).thenReturn(adapterRegistry);

        registry = newRegistry();
        registry.setAdapterRegistryProvider(adapterRegistryProvider);
        registry.setMeterRegistry(meterRegistry);
        registry.setCapabilityRoutingProperties(capabilityProperties);
        registryLogger = (Logger) LoggerFactory.getLogger(ModelServiceRegistry.class);
        logAppender = new ListAppender<>();
        logAppender.start();
        registryLogger.addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        registryLogger.detachAppender(logAppender);
        logAppender.stop();
    }

    private static ModelRouterProperties.ModelInstance firstOf(final List<?> candidates) {
        return candidates.isEmpty() ? null : (ModelRouterProperties.ModelInstance) candidates.get(0);
    }

    private ModelServiceRegistry newRegistry() {
        return new ModelServiceRegistry(properties, serviceStateManager, rateLimitManager,
                loadBalancerManager, circuitBreakerManager, fallbackManager, configMergeService,
                serviceTypeResolver, configConverterHelper, webClientCacheManager, routingMonitorService);
    }

    private Map<String, Object> chatService(final List<Map<String, Object>> instances) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("adapter", "normal");
        config.put("instances", new ArrayList<>(instances));
        return config;
    }

    private Map<String, Object> instance(final String id, final String name, final Map<String, String> tags) {
        return instance(id, name, tags, null);
    }

    private Map<String, Object> instance(final String id, final String name, final Map<String, String> tags,
                                         final String adapter) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", id);
        map.put("name", name);
        map.put("baseUrl", "http://" + id + ".local");
        map.put("adapter", adapter);
        if (tags != null && !tags.isEmpty()) {
            map.put("tags", tags);
        }
        return map;
    }

    private ModelRouterProperties.ModelInstance selectTools() {
        return registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "model-a", null, null,
                null, null, Set.of(Capability.TOOLS));
    }

    private ModelRouterProperties.ModelInstance selectCapabilities(final Set<Capability> capabilities) {
        return registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "model-a", null, null,
                null, null, capabilities);
    }

    private double count(final String metric, final String capability, final String... extraTags) {
        var search = meterRegistry.find(metric).tag("capability", capability);
        for (int i = 0; i + 1 < extraTags.length; i += 2) {
            search = search.tag(extraTags[i], extraTags[i + 1]);
        }
        Counter counter = search.counter();
        return counter == null ? 0.0 : counter.count();
    }

    private List<String> routingLogs(final String fragment) {
        return logAppender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.contains(fragment))
                .toList();
    }

    private static RuleDecision ruleDecision(final RuleDefinition.ActionType type, final String target,
                                             final Map<String, String> tags) {
        RuleDefinition definition = new RuleDefinition();
        definition.setId("rule-cap-1");
        definition.setName("capability-test-rule");
        RuleDefinition.Action action = new RuleDefinition.Action(type, target);
        if (tags != null) {
            action.setTags(tags);
        }
        definition.setAction(action);
        return new RuleDecision(definition);
    }

    @Test
    @DisplayName("2053-001: 默认 ALLOW 只排除显式 false，保留 true 与 UNKNOWN，并打点")
    void allowPolicyKeepsTrueAndUnknownDropsDeclaredFalse() {
        services.put("chat", chatService(List.of(
                instance("i-false", "model-a", Map.of("capability.tools", "false")),
                instance("i-true", "model-a", Map.of("capability.tools", "true")),
                instance("i-unknown", "model-a", Map.of()))));
        registry.refreshFromMergedConfig();

        ModelRouterProperties.ModelInstance selected = selectTools();

        assertEquals("i-true", selected.getId());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ModelRouterProperties.ModelInstance>> captor = ArgumentCaptor.forClass(List.class);
        verify(loadBalancer).selectInstance(captor.capture(), any(), any());
        assertEquals(List.of("i-true", "i-unknown"),
                captor.getValue().stream().map(ModelRouterProperties.ModelInstance::getId).toList(),
                "交给负载均衡的候选必须已剔除显式 false 的实例");
        assertEquals(1.0, count(REQ_TOTAL, "tools", "outcome", "applied"));
        assertEquals(1.0, count(EXCLUDED_TOTAL, "tools", "reason", "declared_false"));
        assertEquals(0.0, count(NO_CANDIDATE_TOTAL, "tools"));
    }

    @Test
    @DisplayName("2053-002: DENY 策略下 UNKNOWN 也被排除，只留显式 true")
    void denyPolicyAlsoExcludesUnknown() {
        capabilityProperties.setUnknownPolicy(UnknownPolicy.DENY);
        services.put("chat", chatService(List.of(
                instance("i-false", "model-a", Map.of("capability.tools", "false")),
                instance("i-unknown", "model-a", Map.of()),
                instance("i-true", "model-a", Map.of("capability.tools", "true")))));
        registry.refreshFromMergedConfig();

        ModelRouterProperties.ModelInstance selected = selectTools();

        assertEquals("i-true", selected.getId());
        assertEquals(1.0, count(EXCLUDED_TOTAL, "tools", "reason", "declared_false"));
        assertEquals(1.0, count(EXCLUDED_TOTAL, "tools", "reason", "unknown"));
    }

    @Test
    @DisplayName("2053-003: 无能力需求时不过滤，记录 outcome=none")
    void noRequirementDoesNotFilterAndRecordsNoneOutcome() {
        services.put("chat", chatService(List.of(
                instance("i-false", "model-a", Map.of("capability.tools", "false")),
                instance("i-good", "model-a", Map.of()))));
        registry.refreshFromMergedConfig();

        ModelRouterProperties.ModelInstance selected = registry.selectInstance(
                ModelServiceRegistry.ServiceType.chat, "model-a", null, null, null, null, Set.of());

        assertEquals("i-false", selected.getId(), "没有推断出能力需求时不得按能力排除任何实例");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ModelRouterProperties.ModelInstance>> captor = ArgumentCaptor.forClass(List.class);
        verify(loadBalancer).selectInstance(captor.capture(), any(), any());
        assertEquals(2, captor.getValue().size());
        assertEquals(1.0, count(REQ_TOTAL, "none", "outcome", "none"));
        assertEquals(0.0, count(EXCLUDED_TOTAL, "tools", "reason", "declared_false"));
    }

    @Test
    @DisplayName("2053-004: 全部被能力过滤掉时抛 503（含所需能力与排除计数），不进入负载均衡")
    void allExcludedThrowsServiceUnavailableWithDiagnostics() {
        capabilityProperties.setUnknownPolicy(UnknownPolicy.DENY);
        services.put("chat", chatService(List.of(
                instance("i-false", "model-a", Map.of("capability.tools", "false")),
                instance("i-unknown", "model-a", Map.of()))));
        registry.refreshFromMergedConfig();

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, this::selectTools);

        assertEquals(503, ex.getStatusCode().value());
        String message = String.valueOf(ex.getReason());
        assertTrue(message.contains("tools"), "消息要包含所需能力: " + message);
        assertTrue(message.contains("model-a"), "消息要包含模型名: " + message);
        assertTrue(message.contains("excluded by capability metadata: 2"), "消息要包含排除计数: " + message);
        verify(loadBalancer, never()).selectInstance(anyList(), any(), any());
        assertEquals(1.0, count(REQ_TOTAL, "tools", "outcome", "applied"));
        assertEquals(1.0, count(EXCLUDED_TOTAL, "tools", "reason", "declared_false"));
        assertEquals(1.0, count(EXCLUDED_TOTAL, "tools", "reason", "unknown"));
        assertEquals(1.0, count(NO_CANDIDATE_TOTAL, "tools"));
    }

    @Test
    @DisplayName("2053-005: enabled=false 完全回到旧行为，不打能力指标")
    void disabledSwitchSkipsCapabilityFilteringAndMetrics() {
        capabilityProperties.setEnabled(false);
        services.put("chat", chatService(List.of(
                instance("i-false", "model-a", Map.of("capability.tools", "false")),
                instance("i-true", "model-a", Map.of("capability.tools", "true")))));
        registry.refreshFromMergedConfig();

        ModelRouterProperties.ModelInstance selected = selectTools();

        assertEquals("i-false", selected.getId(), "关闭开关后不得按能力排除实例");
        assertEquals(0.0, count(REQ_TOTAL, "tools", "outcome", "applied"));
        assertEquals(0.0, count(REQ_TOTAL, "none", "outcome", "none"));
        assertEquals(0.0, count(EXCLUDED_TOTAL, "tools", "reason", "declared_false"));
        assertEquals(0.0, count(NO_CANDIDATE_TOTAL, "tools"));
    }

    @Test
    @DisplayName("2053-006: 请求头显式标签与能力过滤是 AND 关系")
    void explicitHeaderTagsAndCapabilityFilterAreConjoined() {
        services.put("chat", chatService(List.of(
                instance("i-cn-false", "model-a", Map.of("region", "cn", "capability.tools", "false")),
                instance("i-cn-true", "model-a", Map.of("region", "cn", "capability.tools", "true")),
                instance("i-us-true", "model-a", Map.of("region", "us", "capability.tools", "true")))));
        registry.refreshFromMergedConfig();

        ModelRouterProperties.ModelInstance selected = registry.selectInstance(
                ModelServiceRegistry.ServiceType.chat, "model-a", null,
                Map.of("X-JAiRouter-Tags", "x-region=cn"), null, null, Set.of(Capability.TOOLS));

        assertEquals("i-cn-true", selected.getId());
    }

    @Test
    @DisplayName("2053-007: 规则 TARGET_TAGS 与能力过滤同样 AND，不互相替代")
    void explicitRuleTagsAndCapabilityFilterAreConjoined() {
        services.put("chat", chatService(List.of(
                instance("i-cn-true", "model-a", Map.of("region", "cn", "capability.tools", "true")),
                instance("i-cn-false", "model-a", Map.of("region", "cn", "capability.tools", "false")),
                instance("i-us-true", "model-a", Map.of("region", "us", "capability.tools", "true")))));
        registry.refreshFromMergedConfig();
        RuleEngineService ruleEngine = mock(RuleEngineService.class);
        when(ruleEngine.evaluate(any(), any(), any(), any())).thenReturn(
                ruleDecision(RuleDefinition.ActionType.TARGET_TAGS, null, Map.of("region", "cn")));
        registry.setRuleEngine(ruleEngine);

        ModelRouterProperties.ModelInstance selected = selectTools();

        assertEquals("i-cn-true", selected.getId());
    }

    @Test
    @DisplayName("2053-008: 资源池路由的汇总候选同样经过能力过滤")
    void poolCandidatesAreFilteredAfterResolution() {
        services.put("chat", chatService(List.of(
                instance("i-pool-false", "m1", Map.of("capability.tools", "false")),
                instance("i-pool-true", "m2", Map.of("capability.tools", "true")))));
        registry.refreshFromMergedConfig();
        PoolSelector poolSelector = mock(PoolSelector.class);
        PoolDefinition pool = mock(PoolDefinition.class);
        when(pool.getStrategy()).thenReturn("round-robin");
        when(poolSelector.findPool(eq(ModelServiceRegistry.ServiceType.chat), eq("pool-x"))).thenReturn(pool);
        when(poolSelector.resolveCandidates(eq(pool), anyList())).thenAnswer(inv -> inv.getArgument(1));
        registry.setPoolSelector(poolSelector);

        ModelRouterProperties.ModelInstance selected = registry.selectInstance(
                ModelServiceRegistry.ServiceType.chat, "pool-x", null, null, null, null, Set.of(Capability.TOOLS));

        assertEquals("i-pool-true", selected.getId());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ModelRouterProperties.ModelInstance>> captor = ArgumentCaptor.forClass(List.class);
        verify(loadBalancer).selectInstance(captor.capture(), any(), any());
        assertEquals(List.of("i-pool-true"),
                captor.getValue().stream().map(ModelRouterProperties.ModelInstance::getId).toList());
    }

    @Test
    @DisplayName("2053-009: auto-model 回退候选同样经过能力过滤")
    void autoFallbackCandidatesAreFiltered() {
        services.put("chat", chatService(List.of(
                instance("i-auto-false", "m1", Map.of("capability.tools", "false")),
                instance("i-auto-true", "m2", Map.of("capability.tools", "true")))));
        registry.refreshFromMergedConfig();
        PoolSelector poolSelector = mock(PoolSelector.class);
        lenient().when(poolSelector.findPool(any(), anyString())).thenReturn(null);
        when(poolSelector.autoFallbackCandidates(anyList(), any())).thenAnswer(inv -> inv.getArgument(0));
        registry.setPoolSelector(poolSelector);

        ModelRouterProperties.ModelInstance selected = registry.selectInstance(
                ModelServiceRegistry.ServiceType.chat, PoolSelector.AUTO_MODEL, null, null, null, null,
                Set.of(Capability.TOOLS));

        assertEquals("i-auto-true", selected.getId());
    }

    @Test
    @DisplayName("2053-010: 规则锁定实例不具备所需能力时同样 503，不回退到其他实例")
    void ruleLockedInstanceIsStillSubjectToCapabilityFilter() {
        services.put("chat", chatService(List.of(
                instance("i-false", "model-a", Map.of("capability.tools", "false")),
                instance("i-true", "model-a", Map.of("capability.tools", "true")))));
        registry.refreshFromMergedConfig();
        RuleEngineService ruleEngine = mock(RuleEngineService.class);
        when(ruleEngine.evaluate(any(), any(), any(), any())).thenReturn(
                ruleDecision(RuleDefinition.ActionType.TARGET_INSTANCE, "i-false", null));
        registry.setRuleEngine(ruleEngine);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class, this::selectTools);

        assertEquals(503, ex.getStatusCode().value());
        assertTrue(String.valueOf(ex.getReason()).contains("excluded by capability metadata: 1"));
        verify(loadBalancer, never()).selectInstance(anyList(), any(), any());
    }

    @Test
    @DisplayName("2094-001: VISION 先按声明过滤，显式允许但 adapter 不支持传输仍排除")
    void visionFiltersByDeclarationAndAdapterTransport() {
        services.put("chat", chatService(List.of(
                instance("i-declared-false", "model-a", Map.of("capability.vision", "false")),
                instance("i-no-transport", "model-a", Map.of("capability.vision", "true"), "ollama"),
                instance("i-vision-ok", "model-a", Map.of("capability.vision", "true"), "normal"))));
        registry.refreshFromMergedConfig();

        ModelRouterProperties.ModelInstance selected = selectCapabilities(Set.of(Capability.VISION));

        assertEquals("i-vision-ok", selected.getId());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ModelRouterProperties.ModelInstance>> captor = ArgumentCaptor.forClass(List.class);
        verify(loadBalancer).selectInstance(captor.capture(), any(), any());
        assertEquals(List.of("i-vision-ok"),
                captor.getValue().stream().map(ModelRouterProperties.ModelInstance::getId).toList());
        assertEquals(1.0, count(REQ_TOTAL, "vision", "outcome", "applied"));
        assertEquals(1.0, count(EXCLUDED_TOTAL, "vision", "reason", "declared_false"));
        assertEquals(1.0, count(EXCLUDED_TOTAL, "vision", "reason", "adapter_unsupported"));
        assertEquals(0.0, count(EXCLUDED_TOTAL, "vision", "reason", "unknown"));
        assertEquals(0.0, count(NO_CANDIDATE_TOTAL, "vision"));
    }

    @Test
    @DisplayName("2094-002: VISION UNKNOWN+ALLOW 仍需传输支持；支持传输时放行未知声明")
    void visionUnknownAllowedStillRequiresTransport() {
        services.put("chat", chatService(List.of(
                instance("i-unknown-ok", "model-a", Map.of(), "normal"),
                instance("i-unknown-no-transport", "model-a", Map.of(), "ollama"))));
        registry.refreshFromMergedConfig();

        ModelRouterProperties.ModelInstance selected = selectCapabilities(Set.of(Capability.VISION));

        assertEquals("i-unknown-ok", selected.getId());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ModelRouterProperties.ModelInstance>> captor = ArgumentCaptor.forClass(List.class);
        verify(loadBalancer).selectInstance(captor.capture(), any(), any());
        assertEquals(List.of("i-unknown-ok"),
                captor.getValue().stream().map(ModelRouterProperties.ModelInstance::getId).toList());
        assertEquals(1.0, count(EXCLUDED_TOTAL, "vision", "reason", "adapter_unsupported"));
        assertEquals(0.0, count(EXCLUDED_TOTAL, "vision", "reason", "unknown"));
    }

    @Test
    @DisplayName("2094-003: DENY 下原因优先级固定为 declared_false > unknown > adapter_unsupported，消息分组计数")
    void visionReasonPriorityAndMixedDiagnosticMessage() {
        capabilityProperties.setUnknownPolicy(UnknownPolicy.DENY);
        services.put("chat", chatService(List.of(
                instance("i-false-ollama", "model-a", Map.of("capability.vision", "false"), "ollama"),
                instance("i-unknown-ollama", "model-a", Map.of(), "ollama"),
                instance("i-unknown-normal", "model-a", Map.of(), "normal"),
                instance("i-true-ollama", "model-a", Map.of("capability.vision", "true"), "ollama"))));
        registry.refreshFromMergedConfig();

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> selectCapabilities(Set.of(Capability.VISION)));

        assertEquals(503, ex.getStatusCode().value());
        String message = String.valueOf(ex.getReason());
        assertTrue(message.contains("vision"), "消息要包含所需能力: " + message);
        assertTrue(message.contains(
                        "excluded by capability metadata: 3 [declared_false=1, unknown=2]; "
                                + "excluded by adapter transport: 1"),
                "元数据原因与传输原因必须分组且不重复计数: " + message);
        verify(loadBalancer, never()).selectInstance(anyList(), any(), any());
        assertEquals(1.0, count(REQ_TOTAL, "vision", "outcome", "applied"));
        assertEquals(1.0, count(EXCLUDED_TOTAL, "vision", "reason", "declared_false"));
        assertEquals(2.0, count(EXCLUDED_TOTAL, "vision", "reason", "unknown"));
        assertEquals(1.0, count(EXCLUDED_TOTAL, "vision", "reason", "adapter_unsupported"));
        assertEquals(1.0, count(NO_CANDIDATE_TOTAL, "vision"));
    }

    @Test
    @DisplayName("2094-004: 全部 VISION 候选只因传输能力被排除时，503 只列传输计数")
    void visionTransportOnlyFailureMessageAndMetrics() {
        services.put("chat", chatService(List.of(
                instance("i-ollama-a", "model-a", Map.of("capability.vision", "true"), "ollama"),
                instance("i-ollama-b", "model-a", Map.of("capability.vision", "true"), "ollama"))));
        registry.refreshFromMergedConfig();

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> selectCapabilities(Set.of(Capability.VISION)));

        assertEquals(503, ex.getStatusCode().value());
        String message = String.valueOf(ex.getReason());
        assertTrue(message.contains("excluded by adapter transport: 2"), message);
        assertFalse(message.contains("excluded by capability metadata"), "非零传输排除时不得列出零元数据段: " + message);
        verify(loadBalancer, never()).selectInstance(anyList(), any(), any());
        assertEquals(1.0, count(REQ_TOTAL, "vision", "outcome", "applied"));
        assertEquals(2.0, count(EXCLUDED_TOTAL, "vision", "reason", "adapter_unsupported"));
        assertEquals(1.0, count(NO_CANDIDATE_TOTAL, "vision"));
    }

    @Test
    @DisplayName("2094-005: enabled=false 忽略声明层（含 tools/vision=false），含图请求的传输门槛仍生效且不打能力指标")
    void disabledSwitchStillEnforcesVisionTransportWithoutCapabilityMetrics() {
        capabilityProperties.setEnabled(false);
        services.put("chat", chatService(List.of(
                instance("i-normal-declared-false", "model-a",
                        Map.of("capability.vision", "false", "capability.tools", "false"), "normal"),
                instance("i-ollama-declared-true", "model-a",
                        Map.of("capability.vision", "true", "capability.tools", "true"), "ollama"))));
        registry.refreshFromMergedConfig();

        ModelRouterProperties.ModelInstance selected = selectCapabilities(
                Set.of(Capability.TOOLS, Capability.VISION));

        assertEquals("i-normal-declared-false", selected.getId(),
                "关闭声明过滤后只能看实际 adapter 是否具备图片传输能力，不看 capability.* 标签");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ModelRouterProperties.ModelInstance>> captor = ArgumentCaptor.forClass(List.class);
        verify(loadBalancer).selectInstance(captor.capture(), any(), any());
        assertEquals(List.of("i-normal-declared-false"),
                captor.getValue().stream().map(ModelRouterProperties.ModelInstance::getId).toList());
        assertEquals(0.0, count(REQ_TOTAL, "vision", "outcome", "applied"));
        assertEquals(0.0, count(REQ_TOTAL, "tools", "outcome", "applied"));
        assertEquals(0.0, count(EXCLUDED_TOTAL, "vision", "reason", "adapter_unsupported"));
        assertEquals(0.0, count(EXCLUDED_TOTAL, "vision", "reason", "declared_false"));
        assertEquals(0.0, count(EXCLUDED_TOTAL, "tools", "reason", "declared_false"));
        assertEquals(0.0, count(NO_CANDIDATE_TOTAL, "vision"));
    }

    @Test
    @DisplayName("2094-006: enabled=false 且只有不支持图片传输的候选时仍 503，不进入负载均衡")
    void disabledSwitchStillRejectsVisionWhenNoTransportCandidate() {
        capabilityProperties.setEnabled(false);
        services.put("chat", chatService(List.of(
                instance("i-ollama", "model-a", Map.of("capability.vision", "true"), "ollama"))));
        registry.refreshFromMergedConfig();

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> selectCapabilities(Set.of(Capability.VISION)));

        assertEquals(503, ex.getStatusCode().value());
        assertTrue(String.valueOf(ex.getReason()).contains("excluded by adapter transport: 1"));
        verify(loadBalancer, never()).selectInstance(anyList(), any(), any());
        assertEquals(0.0, count(REQ_TOTAL, "vision", "outcome", "applied"));
        assertEquals(0.0, count(REQ_TOTAL, "vision", "outcome", "none"));
        assertEquals(0.0, count(EXCLUDED_TOTAL, "vision", "reason", "adapter_unsupported"));
        assertEquals(0.0, count(NO_CANDIDATE_TOTAL, "vision"));
    }

    @Test
    @DisplayName("2094-007: TOOLS+VISION 同时约束，按实例聚合后只保留两类条件都满足的候选")
    void toolsAndVisionCombineWithAndSemantics() {
        services.put("chat", chatService(List.of(
                instance("i-both-ok", "model-a",
                        Map.of("capability.tools", "true", "capability.vision", "true"), "normal"),
                instance("i-tools-only-normal", "model-a", Map.of("capability.tools", "true"), "normal"),
                instance("i-vision-only-normal", "model-a", Map.of("capability.vision", "true"), "normal"),
                instance("i-tools-false", "model-a",
                        Map.of("capability.tools", "false", "capability.vision", "true"), "normal"),
                instance("i-vision-no-transport", "model-a",
                        Map.of("capability.tools", "true", "capability.vision", "true"), "ollama"))));
        registry.refreshFromMergedConfig();

        ModelRouterProperties.ModelInstance selected = selectCapabilities(
                Set.of(Capability.VISION, Capability.TOOLS));

        assertEquals("i-both-ok", selected.getId());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ModelRouterProperties.ModelInstance>> captor = ArgumentCaptor.forClass(List.class);
        verify(loadBalancer).selectInstance(captor.capture(), any(), any());
        assertEquals(List.of("i-both-ok", "i-tools-only-normal", "i-vision-only-normal"),
                captor.getValue().stream().map(ModelRouterProperties.ModelInstance::getId).toList());
        assertEquals(1.0, count(REQ_TOTAL, "tools", "outcome", "applied"));
        assertEquals(1.0, count(REQ_TOTAL, "vision", "outcome", "applied"));
        assertEquals(1.0, count(EXCLUDED_TOTAL, "tools", "reason", "declared_false"));
        assertEquals(1.0, count(EXCLUDED_TOTAL, "vision", "reason", "adapter_unsupported"));
    }

    @Test
    @DisplayName("2094-008: TARGET_ADAPTER 已注册时按规则目标 adapter 判断图片传输，而非实例默认 adapter")
    void ruleTargetAdapterDeterminesVisionTransport() {
        services.put("chat", chatService(List.of(
                instance("i-normal", "model-a", Map.of("capability.vision", "true"), "normal"))));
        registry.refreshFromMergedConfig();
        when(adapterRegistry.isAdapterSupported("vision-disabled-rule")).thenReturn(true);
        when(adapterRegistry.getAdapterCapabilities("vision-disabled-rule"))
                .thenReturn(AdapterCapabilities.builder().chat(true).visionInput(false).build());
        RuleEngineService ruleEngine = mock(RuleEngineService.class);
        when(ruleEngine.evaluate(any(), any(), any(), any())).thenReturn(
                ruleDecision(RuleDefinition.ActionType.TARGET_ADAPTER, "vision-disabled-rule", null));
        registry.setRuleEngine(ruleEngine);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> selectCapabilities(Set.of(Capability.VISION)));

        assertEquals(503, ex.getStatusCode().value());
        assertTrue(String.valueOf(ex.getReason()).contains("excluded by adapter transport: 1"));
        verify(loadBalancer, never()).selectInstance(anyList(), any(), any());
        verify(adapterRegistry).getAdapterCapabilities("vision-disabled-rule");
    }

    @Test
    @DisplayName("2094-009: TARGET_ADAPTER 未注册时退回实例生效 adapter（与转发阶段 fallback 同口径）")
    void unregisteredRuleTargetAdapterFallsBackToInstanceAdapter() {
        services.put("chat", chatService(List.of(
                instance("i-normal", "model-a", Map.of("capability.vision", "true"), "normal"))));
        registry.refreshFromMergedConfig();
        RuleEngineService ruleEngine = mock(RuleEngineService.class);
        when(ruleEngine.evaluate(any(), any(), any(), any())).thenReturn(
                ruleDecision(RuleDefinition.ActionType.TARGET_ADAPTER, "not-registered", null));
        registry.setRuleEngine(ruleEngine);

        ModelRouterProperties.ModelInstance selected = selectCapabilities(Set.of(Capability.VISION));

        assertEquals("i-normal", selected.getId());
        verify(adapterRegistry, never()).getAdapterCapabilities("not-registered");
    }

    @Test
    @DisplayName("2094-010: VISION 规则锁定到传输不支持的实例时仍 503，不回退其他实例")
    void visionRuleLockedInstanceStillRequiresTransport() {
        services.put("chat", chatService(List.of(
                instance("i-locked-ollama", "model-a", Map.of("capability.vision", "true"), "ollama"),
                instance("i-normal-vision", "model-a", Map.of("capability.vision", "true"), "normal"))));
        registry.refreshFromMergedConfig();
        RuleEngineService ruleEngine = mock(RuleEngineService.class);
        when(ruleEngine.evaluate(any(), any(), any(), any())).thenReturn(
                ruleDecision(RuleDefinition.ActionType.TARGET_INSTANCE, "i-locked-ollama", null));
        registry.setRuleEngine(ruleEngine);

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> selectCapabilities(Set.of(Capability.VISION)));

        assertEquals(503, ex.getStatusCode().value());
        assertTrue(String.valueOf(ex.getReason()).contains("excluded by adapter transport: 1"));
        verify(loadBalancer, never()).selectInstance(anyList(), any(), any());
        assertEquals(1.0, count(EXCLUDED_TOTAL, "vision", "reason", "adapter_unsupported"));
    }

    @Test
    @DisplayName("2094-011: auto-model 回退候选同样不能绕过 VISION 的传输门槛")
    void visionAutoFallbackCandidatesStillRequireTransport() {
        services.put("chat", chatService(List.of(
                instance("i-auto-ollama", "m1", Map.of("capability.vision", "true"), "ollama"),
                instance("i-auto-normal", "m2", Map.of("capability.vision", "true"), "normal"))));
        registry.refreshFromMergedConfig();
        PoolSelector poolSelector = mock(PoolSelector.class);
        lenient().when(poolSelector.findPool(any(), anyString())).thenReturn(null);
        when(poolSelector.autoFallbackCandidates(anyList(), any())).thenAnswer(inv -> inv.getArgument(0));
        registry.setPoolSelector(poolSelector);

        ModelRouterProperties.ModelInstance selected = registry.selectInstance(
                ModelServiceRegistry.ServiceType.chat, PoolSelector.AUTO_MODEL, null, null, null, null,
                Set.of(Capability.VISION));

        assertEquals("i-auto-normal", selected.getId());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<ModelRouterProperties.ModelInstance>> captor = ArgumentCaptor.forClass(List.class);
        verify(loadBalancer).selectInstance(captor.capture(), any(), any());
        assertEquals(List.of("i-auto-normal"),
                captor.getValue().stream().map(ModelRouterProperties.ModelInstance::getId).toList());
        assertEquals(1.0, count(EXCLUDED_TOTAL, "vision", "reason", "adapter_unsupported"));
    }

    @Test
    @DisplayName("2094-012: VISION 命中日志含诊断字段，不输出实例 URL 或图片内容")
    void visionSuccessLogIsDiagnosticWithoutSensitivePayload() {
        String secret = "data:image/png;base64,SUPERSECRET";
        services.put("chat", chatService(List.of(
                instance("i-vision-ok", "model-a",
                        Map.of("capability.vision", "true", "debug.capture", secret), "normal"))));
        registry.refreshFromMergedConfig();

        ModelRouterProperties.ModelInstance selected = selectCapabilities(Set.of(Capability.VISION));

        assertEquals("i-vision-ok", selected.getId());
        List<String> logs = routingLogs("能力感知路由命中");
        assertEquals(1, logs.size());
        String log = logs.get(0);
        assertTrue(log.contains("requiredCapabilities=[vision]"), log);
        assertTrue(log.contains("excludedByCapability=0"), log);
        assertTrue(log.contains("excludedByAdapterTransport=0"), log);
        assertTrue(log.contains("chosenInstanceId=i-vision-ok"), log);
        assertFalse(log.contains("http://"), log);
        assertFalse(log.contains("data:image"), log);
        assertFalse(log.contains("base64"), log);
        assertFalse(log.contains("SUPERSECRET"), log);
    }

    @Test
    @DisplayName("2094-013: 无候选 WARN 与 503 区分两组原因，且不输出实例 URL 或标签内容")
    void visionFailureLogAndReasonDoNotLeakInstanceDetails() {
        String secret = "data:image/jpeg;base64,PRIVATEIMAGE";
        services.put("chat", chatService(List.of(
                instance("i-false", "model-a",
                        Map.of("capability.vision", "false", "debug.capture", secret), "normal"),
                instance("i-ollama", "model-a",
                        Map.of("capability.vision", "true", "debug.capture", secret), "ollama"))));
        registry.refreshFromMergedConfig();

        ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                () -> selectCapabilities(Set.of(Capability.VISION)));

        String reason = String.valueOf(ex.getReason());
        assertTrue(reason.contains("excluded by capability metadata: 1 [declared_false=1, unknown=0]"), reason);
        assertTrue(reason.contains("excluded by adapter transport: 1"), reason);
        assertFalse(reason.contains("http://"), reason);
        assertFalse(reason.contains(secret), reason);
        List<String> logs = routingLogs("能力感知路由无可用候选");
        assertEquals(1, logs.size());
        String log = logs.get(0);
        assertTrue(log.contains("requiredCapabilities=[vision]"), log);
        assertTrue(log.contains("excludedByCapability=1"), log);
        assertTrue(log.contains("declaredFalse=1"), log);
        assertTrue(log.contains("excludedByAdapterTransport=1"), log);
        assertFalse(log.contains("http://"), log);
        assertFalse(log.contains("data:image"), log);
        assertFalse(log.contains(secret), log);
    }

    @Test
    @DisplayName("2094-014: 开关关闭时仅图片传输仍打诊断日志，不记录能力指标")
    void disabledSwitchTransportOnlyLogsWithoutCapabilityMetrics() {
        capabilityProperties.setEnabled(false);
        services.put("chat", chatService(List.of(
                instance("i-normal", "model-a", Map.of("capability.vision", "false"), "normal"),
                instance("i-ollama", "model-a", Map.of("capability.vision", "true"), "ollama"))));
        registry.refreshFromMergedConfig();

        ModelRouterProperties.ModelInstance selected = selectCapabilities(Set.of(Capability.VISION));

        assertEquals("i-normal", selected.getId(), "关闭声明层后 false 标签被忽略，只校验实际传输能力");
        List<String> logs = routingLogs("图片传输能力路由命中");
        assertEquals(1, logs.size());
        String log = logs.get(0);
        assertTrue(log.contains("requiredCapabilities=[vision]"), log);
        assertTrue(log.contains("excludedByCapability=0"), log);
        assertTrue(log.contains("excludedByAdapterTransport=1"), log);
        assertTrue(log.contains("chosenInstanceId=i-normal"), log);
        assertFalse(log.contains("http://"), log);
        assertEquals(0.0, count(REQ_TOTAL, "vision", "outcome", "applied"));
        assertEquals(0.0, count(EXCLUDED_TOTAL, "vision", "reason", "adapter_unsupported"));
    }
}
