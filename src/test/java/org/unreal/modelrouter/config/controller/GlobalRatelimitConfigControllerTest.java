package org.unreal.modelrouter.config.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.config.core.manager.ConfigVersionManager;
import org.unreal.modelrouter.config.sync.repository.StoreConfigRepository;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

/**
 * #1368：全局限流配置的热更新接口。
 *
 * <p>锁住三件事：写进主配置顶层 {@code rateLimit} 段、分配版本并广播、触发本机刷新；
 * 以及非法输入不落库、部分更新不丢字段。</p>
 */
@ExtendWith(MockitoExtension.class)
class GlobalRatelimitConfigControllerTest {

    @Mock private StoreConfigRepository storeConfigRepository;
    @Mock private ConfigVersionManager configVersionManager;
    @Mock private ModelServiceRegistry modelServiceRegistry;

    private ModelRouterProperties properties;
    private GlobalRatelimitConfigController controller;

    @BeforeEach
    void setUp() {
        properties = new ModelRouterProperties();
        properties.getRateLimit().setEnabled(true);
        properties.getRateLimit().setAlgorithm("token-bucket");
        properties.getRateLimit().setCapacity(1000L);
        properties.getRateLimit().setRate(100L);
        properties.getRateLimit().setScope("service");
        controller = new GlobalRatelimitConfigController(
                properties, storeConfigRepository, configVersionManager, modelServiceRegistry);
    }

    @Test
    @DisplayName("GGL-001 查询返回当前生效值")
    void getReturnsCurrentValues() {
        final ResponseEntity<RouterResponse<Map<String, Object>>> response = controller.getConfig();
        assertEquals(200, response.getStatusCode().value());
        assertNotNull(response.getBody());
        final Map<String, Object> data = dataOf(response);
        final Map<?, ?> global = (Map<?, ?>) data.get("global");
        assertEquals(Boolean.TRUE, global.get("enabled"));
        assertEquals(1000L, global.get("capacity"));
        assertEquals(100L, global.get("rate"));
        assertTrue(((java.util.List<?>) data.get("hotEditable")).contains("capacity"));
    }

    @Test
    @DisplayName("GGL-002 更新写入主配置顶层 rateLimit 段并刷新")
    void updateWritesTopLevelRateLimitAndRefreshes() {
        when(storeConfigRepository.getConfigAsMap()).thenReturn(new LinkedHashMap<>(Map.of(
                "services", Map.of("chat", Map.of("instances", java.util.List.of())))));

        final Map<String, Object> request = new LinkedHashMap<>();
        request.put("capacity", 2000);
        request.put("rate", 500);
        final ResponseEntity<RouterResponse<Map<String, Object>>> response = controller.updateConfig(request);
        assertEquals(200, response.getStatusCode().value());

        final ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(storeConfigRepository).saveConfigMap(captor.capture());
        final Map<String, Object> saved = captor.getValue();
        final Map<?, ?> rateLimit = (Map<?, ?>) saved.get("rateLimit");
        assertNotNull(rateLimit, "必须写入顶层 rateLimit 段");
        assertEquals(2000L, ((Number) rateLimit.get("capacity")).longValue());
        assertEquals(500L, ((Number) rateLimit.get("rate")).longValue());
        // 未给出的键沿用原值
        assertEquals(Boolean.TRUE, rateLimit.get("enabled"));
        assertEquals("token-bucket", rateLimit.get("algorithm"));
        assertTrue(saved.containsKey("services"), "不得丢掉既有 services 段");

        verify(configVersionManager).saveAsNewVersion(anyMap(), any(String.class), any(String.class));
        verify(modelServiceRegistry).refreshFromMergedConfig();
    }

    @Test
    @DisplayName("GGL-003 capacity 非正数时拒绝且不落库")
    void nonPositiveCapacityIsRejected() {
        final Map<String, Object> request = new LinkedHashMap<>();
        request.put("capacity", 0);
        final ResponseEntity<RouterResponse<Map<String, Object>>> response = controller.updateConfig(request);
        assertEquals(400, response.getStatusCode().value());
        verify(storeConfigRepository, never()).saveConfigMap(anyMap());
        verify(modelServiceRegistry, never()).refreshFromMergedConfig();
    }

    @Test
    @DisplayName("GGL-004 只给 rate 时其余字段保留")
    void partialUpdateKeepsOtherFields() {
        when(storeConfigRepository.getConfigAsMap()).thenReturn(new LinkedHashMap<>(Map.of(
                "rateLimit", Map.of("enabled", true, "algorithm", "token-bucket", "capacity", 1000))));

        final Map<String, Object> request = new LinkedHashMap<>();
        request.put("rate", 300);
        controller.updateConfig(request);

        final ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(storeConfigRepository).saveConfigMap(captor.capture());
        final Map<?, ?> rateLimit = (Map<?, ?>) captor.getValue().get("rateLimit");
        assertEquals(300L, ((Number) rateLimit.get("rate")).longValue());
        assertEquals(1000L, ((Number) rateLimit.get("capacity")).longValue());
        assertEquals(Boolean.TRUE, rateLimit.get("enabled"));
    }

    @Test
    @DisplayName("GGL-005 只带需重启字段时拒绝")
    void restartRequiredFieldIsRejected() {
        final Map<String, Object> request = new LinkedHashMap<>();
        request.put("keyDimension", "api-key");
        assertEquals(400, controller.updateConfig(request).getStatusCode().value());
        verify(storeConfigRepository, never()).saveConfigMap(anyMap());
    }

    @Test
    @DisplayName("GGL-006 不支持的算法被拒绝")
    void unsupportedAlgorithmIsRejected() {
        final Map<String, Object> request = new LinkedHashMap<>();
        request.put("algorithm", "magic");
        assertEquals(400, controller.updateConfig(request).getStatusCode().value());
        verify(storeConfigRepository, never()).saveConfigMap(anyMap());
    }

    @Test
    @DisplayName("GGL-007 未登记字段被拒绝且不落库不分配版本")
    void unknownFieldIsRejected() {
        final Map<String, Object> request = new LinkedHashMap<>();
        request.put("bogus", 1);
        final ResponseEntity<RouterResponse<Map<String, Object>>> response = controller.updateConfig(request);
        assertEquals(400, response.getStatusCode().value());
        verify(storeConfigRepository, never()).saveConfigMap(anyMap());
        verify(configVersionManager, never()).saveAsNewVersion(anyMap(), any(String.class), any(String.class));
        verify(modelServiceRegistry, never()).refreshFromMergedConfig();
    }

    @Test
    @DisplayName("GGL-008 字段类型错误被拒绝且不落库")
    void invalidFieldTypesAreRejected() {
        final Map<String, Object> invalidTypes = new LinkedHashMap<>();
        invalidTypes.put("enabled", "yes");
        invalidTypes.put("scope", 123);
        invalidTypes.put("key", 1);
        invalidTypes.put("clientIpEnable", "true");
        invalidTypes.put("capacity", 1.5);
        invalidTypes.put("rate", 0.5);
        for (final Map.Entry<String, Object> entry : invalidTypes.entrySet()) {
            final Map<String, Object> request = new LinkedHashMap<>();
            request.put(entry.getKey(), entry.getValue());
            final ResponseEntity<RouterResponse<Map<String, Object>>> response = controller.updateConfig(request);
            assertEquals(400, response.getStatusCode().value(), "字段 " + entry.getKey() + " 应被拒绝");
        }
        verify(storeConfigRepository, never()).saveConfigMap(anyMap());
        verify(configVersionManager, never()).saveAsNewVersion(anyMap(), any(String.class), any(String.class));
        verify(modelServiceRegistry, never()).refreshFromMergedConfig();
    }

    @Test
    @DisplayName("GGL-010 不支持的作用域被拒绝且不落库")
    void unsupportedScopeIsRejected() {
        for (final String scope : java.util.List.of("global", "tenant", "SERVICE+", "")) {
            final Map<String, Object> request = new LinkedHashMap<>();
            request.put("scope", scope);
            final ResponseEntity<RouterResponse<Map<String, Object>>> response = controller.updateConfig(request);
            assertEquals(400, response.getStatusCode().value(), "scope " + scope + " 应被拒绝");
        }
        verify(storeConfigRepository, never()).saveConfigMap(anyMap());
        verify(configVersionManager, never()).saveAsNewVersion(anyMap(), any(String.class), any(String.class));
        verify(modelServiceRegistry, never()).refreshFromMergedConfig();
    }

    @Test
    @DisplayName("GGL-011 全局限流配置为空时快照默认 scope 为 service")
    void snapshotDefaultsScopeToServiceWhenConfigMissing() {
        properties.setRateLimit(null);
        final ResponseEntity<RouterResponse<Map<String, Object>>> response = controller.getConfig();
        assertEquals(200, response.getStatusCode().value());
        final Map<?, ?> global = (Map<?, ?>) dataOf(response).get("global");
        assertEquals("service", global.get("scope"));
    }

    @Test
    @DisplayName("GGL-009 全部合法热改字段可写入")
    void allHotEditableFieldsAreAccepted() {
        when(storeConfigRepository.getConfigAsMap()).thenReturn(new LinkedHashMap<>());
        final Map<String, Object> request = new LinkedHashMap<>();
        request.put("enabled", false);
        request.put("algorithm", "sliding-window");
        request.put("capacity", 2000);
        request.put("rate", 500);
        request.put("scope", "client-ip");
        request.put("key", "tenant-a");
        request.put("clientIpEnable", true);
        final ResponseEntity<RouterResponse<Map<String, Object>>> response = controller.updateConfig(request);
        assertEquals(200, response.getStatusCode().value());

        final ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(storeConfigRepository).saveConfigMap(captor.capture());
        final Map<?, ?> rateLimit = (Map<?, ?>) captor.getValue().get("rateLimit");
        assertEquals(Boolean.FALSE, rateLimit.get("enabled"));
        assertEquals("sliding-window", rateLimit.get("algorithm"));
        assertEquals(2000L, ((Number) rateLimit.get("capacity")).longValue());
        assertEquals(500L, ((Number) rateLimit.get("rate")).longValue());
        assertEquals("client-ip", rateLimit.get("scope"));
        assertEquals("tenant-a", rateLimit.get("key"));
        assertEquals(Boolean.TRUE, rateLimit.get("clientIpEnable"));
        verify(configVersionManager).saveAsNewVersion(anyMap(), any(String.class), any(String.class));
        verify(modelServiceRegistry).refreshFromMergedConfig();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dataOf(final ResponseEntity<RouterResponse<Map<String, Object>>> response) {
        return response.getBody().getData();
    }
}
