package org.unreal.modelrouter.router.rule;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import org.unreal.modelrouter.config.core.ConfigMergeService;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.config.core.helper.ServiceTypeResolver;
import org.unreal.modelrouter.router.circuitbreaker.CircuitBreakerManager;
import org.unreal.modelrouter.router.checker.ServiceStateManager;
import org.unreal.modelrouter.router.fallback.FallbackManager;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancer;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancerManager;
import org.unreal.modelrouter.router.loadbalancer.monitor.RoutingMonitorService;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import org.unreal.modelrouter.router.model.ServiceRuntimeConfig;
import org.unreal.modelrouter.router.model.TagsHeaderProperties;
import org.unreal.modelrouter.router.model.WebClientCacheManager;
import org.unreal.modelrouter.router.ratelimit.RateLimitManager;
import org.unreal.modelrouter.router.rule.model.RuleDefinition;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * ModelServiceRegistry 标签路由集成测试(v2.9.7)
 * 验证:规则 TARGET_TAGS 圈选 / 请求 header X-JAiRouter-Tags 圈选 /
 * 无 tags 走原逻辑 / 过滤后空候选 404 / TARGET_INSTANCE 与 TARGET_TAGS 单一动作互斥
 */
@DisplayName("ModelServiceRegistry 标签路由集成测试")
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ModelServiceRegistryTagRoutingIntegrationTest {

    @Mock private ModelRouterProperties properties;
    @Mock private ServiceStateManager serviceStateManager;
    @Mock private RateLimitManager rateLimitManager;
    @Mock private LoadBalancerManager loadBalancerManager;
    @Mock private CircuitBreakerManager circuitBreakerManager;
    @Mock private FallbackManager fallbackManager;
    @Mock private ConfigMergeService configMergeService;
    @Mock private ServiceTypeResolver serviceTypeResolver;
    @Mock private ConfigConverterHelper configConverterHelper;
    @Mock private WebClientCacheManager webClientCacheManager;
    @Mock private RoutingMonitorService routingMonitorService;
    @Mock private LoadBalancer loadBalancer;

    private ModelServiceRegistry registry;
    private RuleEngineService ruleEngine;

    @BeforeEach
    void setUp() throws Exception {
        when(serviceTypeResolver.getServiceConfigKey(any())).thenReturn("chat");
        when(loadBalancerManager.getLoadBalancer(any())).thenReturn(loadBalancer);
        when(serviceStateManager.isInstanceHealthy(anyString(), any())).thenReturn(true);
        when(circuitBreakerManager.canExecute(any(), any())).thenReturn(true);
        when(circuitBreakerManager.isAvailable(any(), any())).thenReturn(true);
        when(loadBalancer.selectInstance(anyList(), any(), any())).thenAnswer(inv -> {
            List<ModelRouterProperties.ModelInstance> instances = inv.getArgument(0);
            return instances.get(0);
        });
        when(rateLimitManager.tryAcquireInstance(any())).thenReturn(true);
        when(rateLimitManager.tryAcquire(any())).thenReturn(true);

        registry = new ModelServiceRegistry(properties, serviceStateManager, rateLimitManager,
                loadBalancerManager, circuitBreakerManager, fallbackManager, configMergeService,
                serviceTypeResolver, configConverterHelper, webClientCacheManager, routingMonitorService);

        // 注入 serviceConfigCache(chat 服务, 2 个实例:gpt-4-a(gpu_type=a100,region=cn-north) / claude-3-a(region=us-west))
        ServiceRuntimeConfig runtimeConfig = new ServiceRuntimeConfig();
        runtimeConfig.setInstances(List.of(
                instance("inst-gpt", "gpt-4", "http://gpt.local",
                        Map.of("gpu_type", "a100", "region", "cn-north")),
                instance("inst-claude", "claude-3", "http://claude.local",
                        Map.of("region", "us-west"))));
        Field cacheField = ModelServiceRegistry.class.getDeclaredField("serviceConfigCache");
        cacheField.setAccessible(true);
        cacheField.set(registry, new java.util.concurrent.ConcurrentHashMap<>(Map.of("chat", runtimeConfig)));

        ruleEngine = new RuleEngineService();
        registry.setRuleEngine(ruleEngine);
    }

    private ModelRouterProperties.ModelInstance instance(final String id, final String name, final String baseUrl,
                                                         final Map<String, String> tags) {
        ModelRouterProperties.ModelInstance i = new ModelRouterProperties.ModelInstance();
        i.setInstanceId(id);
        i.setName(name);
        i.setBaseUrl(baseUrl);
        i.setStatus("active");
        i.setTags(tags);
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

    // ==================== 规则 TARGET_TAGS 圈选 ====================

    @Nested
    @DisplayName("规则 TARGET_TAGS 圈选")
    class RuleTargetTagsTests {

        @Test
        @DisplayName("TAG-INTEG-001: 规则 TARGET_TAGS 按标签圈选实例")
        void testRuleTargetTags_filtersInstances() {
            RuleDefinition r = rule("r-tags", 10,
                    cond(RuleDefinition.ConditionType.MODEL_NAME, RuleDefinition.Operator.EQUALS, "gpt-4"),
                    new RuleDefinition.Action(RuleDefinition.ActionType.TARGET_TAGS, null));
            r.getAction().setTags(Map.of("gpu_type", "a100"));
            ruleEngine.reloadRules(List.of(r));

            ModelRouterProperties.ModelInstance selected =
                    registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1");

            assertNotNull(selected);
            assertEquals("inst-gpt", selected.getInstanceId(), "TARGET_TAGS 应圈选 gpu_type=a100 的实例");
        }

        @Test
        @DisplayName("TAG-INTEG-002: 规则 TARGET_TAGS 多键 AND 圈选")
        void testRuleTargetTags_multiKeyAnd() {
            RuleDefinition r = rule("r-tags", 10,
                    cond(RuleDefinition.ConditionType.MODEL_NAME, RuleDefinition.Operator.EQUALS, "gpt-4"),
                    new RuleDefinition.Action(RuleDefinition.ActionType.TARGET_TAGS, null));
            r.getAction().setTags(Map.of("gpu_type", "a100", "region", "cn-north"));
            ruleEngine.reloadRules(List.of(r));

            ModelRouterProperties.ModelInstance selected =
                    registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1");

            assertNotNull(selected);
            assertEquals("inst-gpt", selected.getInstanceId(),
                    "AND 语义:同时满足 gpu_type=a100 与 region=cn-north 才命中");
        }

        @Test
        @DisplayName("TAG-INTEG-003: 规则 TARGET_TAGS 无匹配实例抛 404")
        void testRuleTargetTags_noMatch_throws404() {
            RuleDefinition r = rule("r-tags", 10,
                    cond(RuleDefinition.ConditionType.MODEL_NAME, RuleDefinition.Operator.EQUALS, "gpt-4"),
                    new RuleDefinition.Action(RuleDefinition.ActionType.TARGET_TAGS, null));
            r.getAction().setTags(Map.of("gpu_type", "h100"));
            ruleEngine.reloadRules(List.of(r));

            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                    () -> registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1"));

            assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode());
        }
    }

    // ==================== 请求 header 圈选 ====================

    @Nested
    @DisplayName("请求 header X-JAiRouter-Tags 圈选")
    class HeaderTagsTests {

        @Test
        @DisplayName("TAG-INTEG-004: header 单键圈选实例")
        void testHeaderTags_filtersInstances() {
            Map<String, String> headers = Map.of("X-JAiRouter-Tags", "x-gpu_type=a100");

            ModelRouterProperties.ModelInstance selected =
                    registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1", headers);

            assertNotNull(selected);
            assertEquals("inst-gpt", selected.getInstanceId(), "header 应圈选 gpu_type=a100 的实例");
        }

        @Test
        @DisplayName("TAG-INTEG-005: header 多标签、容忍空格与空项")
        void testHeaderTags_multipleWithSpaces() {
            Map<String, String> headers = Map.of("X-JAiRouter-Tags", "x-gpu_type=a100, x-region=cn-north ,,");

            ModelRouterProperties.ModelInstance selected =
                    registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1", headers);

            assertNotNull(selected);
            assertEquals("inst-gpt", selected.getInstanceId(), "多标签 AND + 容忍空格/空项");
        }

        @Test
        @DisplayName("TAG-INTEG-006: header 标签无匹配实例抛 404")
        void testHeaderTags_noMatch_throws404() {
            Map<String, String> headers = Map.of("X-JAiRouter-Tags", "x-region=eu-central");

            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                    () -> registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1", headers));

            assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode());
        }

        @Test
        @DisplayName("TAG-INTEG-007: header 为空白时不过滤")
        void testHeaderTags_blank_originalBehavior() {
            Map<String, String> headers = Map.of("X-JAiRouter-Tags", "   ");

            ModelRouterProperties.ModelInstance selected =
                    registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1", headers);

            assertNotNull(selected);
            assertEquals("inst-gpt", selected.getInstanceId(), "空 header 应走原逻辑");
        }

        @Test
        @DisplayName("TAG-INTEG-008: 未带允许前缀的标签键被忽略，不参与圈选")
        void testHeaderTags_withoutPrefixKey_ignored() {
            // issue #1734：region=eu-central 只可能筛出空集（若被误采信则 404），
            // 故该值可区分「键被忽略」与「键被采信」两种行为
            Map<String, String> headers = Map.of("X-JAiRouter-Tags", "region=eu-central");

            ModelRouterProperties.ModelInstance selected =
                    registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1", headers);

            assertNotNull(selected);
            assertEquals("inst-gpt", selected.getInstanceId(), "无前缀键应被忽略，等价于未指定标签");
        }

        @Test
        @DisplayName("TAG-INTEG-009: 允许前缀为空时不做命名空间隔离（键原样参与匹配）")
        void testHeaderTags_emptyPrefix_noNamespace() {
            TagsHeaderProperties props = new TagsHeaderProperties();
            props.setAllowedPrefix("");
            registry.setTagsHeaderProperties(props);
            // 前缀为空 ⇒ 键不剥前缀 ⇒ x-gpu_type 无人匹配 ⇒ 空候选 404
            Map<String, String> headers = Map.of("X-JAiRouter-Tags", "x-gpu_type=a100");

            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                    () -> registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1", headers));

            assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode(), "空前缀时键应原样匹配，x- 前缀不再是命名空间");
        }

        @Test
        @DisplayName("TAG-INTEG-010: 总闸关闭时忽略调用方标签")
        void testHeaderTags_disabled_ignored() {
            TagsHeaderProperties props = new TagsHeaderProperties();
            props.setEnabled(false);
            registry.setTagsHeaderProperties(props);
            // 若总闸失效而采信该标签，会筛出空集并 404
            Map<String, String> headers = Map.of("X-JAiRouter-Tags", "x-region=eu-central");

            ModelRouterProperties.ModelInstance selected =
                    registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1", headers);

            assertNotNull(selected);
            assertEquals("inst-gpt", selected.getInstanceId(), "总闸关闭时不得按调用方标签圈选");
        }

    }

    // ==================== 无 tags 走原逻辑 ====================

    @Nested
    @DisplayName("无 tags 走原逻辑")
    class NoTagsTests {

        @Test
        @DisplayName("TAG-INTEG-008: 规则非 TARGET_TAGS 且无 header 时走原逻辑")
        void testNoTags_originalBehavior() {
            RuleDefinition r = rule("r1", 10,
                    cond(RuleDefinition.ConditionType.MODEL_NAME, RuleDefinition.Operator.EQUALS, "gpt-4"),
                    new RuleDefinition.Action(RuleDefinition.ActionType.TARGET_MODEL, "claude-3"));
            ruleEngine.reloadRules(List.of(r));

            ModelRouterProperties.ModelInstance selected =
                    registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1");

            assertNotNull(selected);
            assertEquals("inst-claude", selected.getInstanceId(),
                    "无 tags 要求时行为与现状完全一致(TARGET_MODEL 重写后按模型名过滤)");
        }
    }

    // ==================== 请求级标签准入（issue #1734）====================

    @Nested
    @DisplayName("请求级标签准入")
    class TagsHeaderAdmissionTests {

        private void configure(final boolean enabled, final String prefix) {
            TagsHeaderProperties p = new TagsHeaderProperties();
            p.setEnabled(enabled);
            p.setAllowedPrefix(prefix);
            registry.setTagsHeaderProperties(p);
        }

        @Test
        @DisplayName("TAG-ADMIT-001: 带前缀的键剥前缀后匹配实例标签")
        void prefixedKeyMatchesStrippedName() {
            configure(true, "x-");
            Map<String, String> headers = Map.of("X-JAiRouter-Tags", "x-region=cn-north");

            ModelRouterProperties.ModelInstance selected =
                    registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1", headers);

            assertEquals("inst-gpt", selected.getInstanceId(), "x-region 应剥掉前缀后匹配实例标签 region");
        }

        @Test
        @DisplayName("TAG-ADMIT-002: 未带前缀的键被忽略，退化为不过滤")
        void unprefixedKeyIgnored() {
            configure(true, "x-");
            // 旧行为下该键会要求 provider=openai，而两个实例都没有该标签 → 404；
            // 准入生效后键被忽略，退回按 modelName 选路
            Map<String, String> headers = Map.of("X-JAiRouter-Tags", "provider=openai");

            ModelRouterProperties.ModelInstance selected =
                    registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1", headers);

            assertEquals("inst-gpt", selected.getInstanceId(), "无前缀键不应参与选路");
        }

        @Test
        @DisplayName("TAG-ADMIT-003: 总闸关闭时整条 header 不参与选路")
        void disabledIgnoresHeader() {
            configure(false, "x-");
            // 与 TAG-ADMIT-002 同一输入，唯一差别是总闸：开启时会按标签过滤，关闭时完全忽略
            Map<String, String> headers = Map.of("X-JAiRouter-Tags", "provider=openai");

            ModelRouterProperties.ModelInstance selected =
                    registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1", headers);

            assertEquals("inst-gpt", selected.getInstanceId(), "总闸关闭后 header 应被完全忽略");
        }

        @Test
        @DisplayName("TAG-ADMIT-004: 前缀置空表示不隔离，旧式无前缀键恢复生效")
        void blankPrefixRestoresLegacyBehavior() {
            configure(true, "");
            Map<String, String> headers = Map.of("X-JAiRouter-Tags", "provider=openai");

            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                    () -> registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1", headers));

            assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode(),
                    "不隔离时无前缀键应参与过滤，且无实例满足 provider=openai");
        }

        @Test
        @DisplayName("TAG-ADMIT-005: 剥前缀后撞上内部维度（provider/model）的键被忽略")
        void prefixedReservedKeyIgnored() {
            configure(true, "x-");
            // issue #1760：修复前 x-provider 剥成 provider 并参与选路，夹具两个实例都没有该标签 → 404；
            // 修复后该键被忽略，退回按 modelName 选路
            Map<String, String> headers = Map.of("X-JAiRouter-Tags", "x-provider=openai, x-model=gpt-4");

            ModelRouterProperties.ModelInstance selected =
                    registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1", headers);

            assertEquals("inst-gpt", selected.getInstanceId(),
                    "provider/model 属内部维度，调用方不能用带前缀的键圈选");
        }
    }

    // ==================== 触发来源优先级 ====================

    @Nested
    @DisplayName("触发来源优先级与动作互斥")
    class PriorityTests {

        @Test
        @DisplayName("TAG-INTEG-009: 规则 TARGET_TAGS 优先于请求 header")
        void testRuleTags_priorityOverHeader() {
            RuleDefinition r = rule("r-tags", 10,
                    cond(RuleDefinition.ConditionType.MODEL_NAME, RuleDefinition.Operator.EQUALS, "gpt-4"),
                    new RuleDefinition.Action(RuleDefinition.ActionType.TARGET_TAGS, null));
            r.getAction().setTags(Map.of("region", "cn-north"));
            ruleEngine.reloadRules(List.of(r));

            // header 指向 inst-claude(region=us-west),但规则要求 region=cn-north → 应选 inst-gpt
            Map<String, String> headers = Map.of("X-JAiRouter-Tags", "x-region=us-west");

            ModelRouterProperties.ModelInstance selected =
                    registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1", headers);

            assertNotNull(selected);
            assertEquals("inst-gpt", selected.getInstanceId(), "规则 TARGET_TAGS 应优先于 header");
        }

        @Test
        @DisplayName("TAG-INTEG-010: TARGET_INSTANCE 动作不产生 tags 要求(单一动作互斥)")
        void testTargetInstance_noTagsFromRule() {
            RuleDefinition r = rule("r-lock", 10,
                    cond(RuleDefinition.ConditionType.MODEL_NAME, RuleDefinition.Operator.EQUALS, "gpt-4"),
                    new RuleDefinition.Action(RuleDefinition.ActionType.TARGET_INSTANCE, "inst-claude"));
            ruleEngine.reloadRules(List.of(r));

            // 无 header;TARGET_INSTANCE 动作下 decision.getTargetTags() 为 null → 无 tags 过滤
            ModelRouterProperties.ModelInstance selected =
                    registry.selectInstance(ModelServiceRegistry.ServiceType.chat, "gpt-4", "1.1.1.1");

            assertNotNull(selected);
            assertEquals("inst-claude", selected.getInstanceId(),
                    "TARGET_INSTANCE 锁定应生效,不因实例标签产生 tags 过滤");
        }
    }
}
