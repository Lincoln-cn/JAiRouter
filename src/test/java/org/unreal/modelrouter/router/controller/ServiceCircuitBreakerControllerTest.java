package org.unreal.modelrouter.router.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import org.unreal.modelrouter.config.core.dto.CircuitBreakerConfiguration;
import org.unreal.modelrouter.config.core.ServiceConfigManager;
import org.unreal.modelrouter.config.core.dto.ServiceConfiguration;
import org.unreal.modelrouter.config.core.manager.ConfigVersionManager;
import org.unreal.modelrouter.config.sync.repository.StoreConfigRepository;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * ServiceCircuitBreakerController RESTful 接口测试
 *
 * 测试范围：
 * - GET /api/services/{serviceType}/circuitbreaker - 获取熔断配置
 * - PUT /api/services/{serviceType}/circuitbreaker - 更新熔断配置
 *
 * v2.7.6: 使用 Mockito 单元测试方式
 *
 * issue #1363: PUT 必须真持久化（写库→版本广播→刷新），CB-006~008 是行为断言，
 * 把修复点改回「直接返回请求体」时必须变红（A/B 反证）。
 */
@DisplayName("ServiceCircuitBreakerController RESTful 接口测试")
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ServiceCircuitBreakerControllerTest {

    @Mock
    private ServiceConfigManager serviceConfigManager;

    @Mock
    private StoreConfigRepository storeConfigRepository;

    @Mock
    private ConfigVersionManager configVersionManager;

    @Mock
    private ModelServiceRegistry modelServiceRegistry;

    @InjectMocks
    private ServiceCircuitBreakerController controller;

    @BeforeEach
    void setUp() {
        // 配置模拟熔断配置
        CircuitBreakerConfiguration cbConfig = mock(CircuitBreakerConfiguration.class);
        when(cbConfig.toMap()).thenReturn(Map.of(
                "enabled", true,
                "failureThreshold", 5,
                "successThreshold", 3,
                "timeout", 30000
        ));

        ServiceConfiguration serviceConfig = mock(ServiceConfiguration.class);
        when(serviceConfig.circuitBreaker()).thenReturn(cbConfig);

        lenient().when(serviceConfigManager.getServiceConfiguration(anyString())).thenReturn(serviceConfig);
    }

    // ==================== 获取熔断配置测试 ====================

    @Nested
    @DisplayName("GET /api/services/{serviceType}/circuitbreaker - 获取熔断配置测试")
    class GetCircuitBreakerConfigTests {

        @Test
        @DisplayName("CB-001: 成功获取熔断配置")
        void testGetCircuitBreakerConfig_success() {
            // When
            ResponseEntity<Map<String, Object>> result = controller.getCircuitBreakerConfig("chat");

            // Then
            assertEquals(HttpStatus.OK, result.getStatusCode());
            assertNotNull(result.getBody());
            assertTrue((Boolean) result.getBody().get("enabled"));
        }

        @Test
        @DisplayName("CB-002: 服务配置不存在返回空配置")
        void testGetCircuitBreakerConfig_notFound() {
            // Given
            when(serviceConfigManager.getServiceConfiguration(anyString())).thenReturn(null);

            // When
            ResponseEntity<Map<String, Object>> result = controller.getCircuitBreakerConfig("unknown");

            // Then
            assertEquals(HttpStatus.OK, result.getStatusCode());
            assertNotNull(result.getBody());
            assertTrue(result.getBody().isEmpty());
        }

        @Test
        @DisplayName("CB-003: 熔断配置为空返回空配置")
        void testGetCircuitBreakerConfig_nullConfig() {
            // Given
            ServiceConfiguration serviceConfig = mock(ServiceConfiguration.class);
            when(serviceConfig.circuitBreaker()).thenReturn(null);
            when(serviceConfigManager.getServiceConfiguration(anyString())).thenReturn(serviceConfig);

            // When
            ResponseEntity<Map<String, Object>> result = controller.getCircuitBreakerConfig("chat");

            // Then
            assertEquals(HttpStatus.OK, result.getStatusCode());
            assertNotNull(result.getBody());
            assertTrue(result.getBody().isEmpty());
        }
    }

    // ==================== 更新熔断配置测试 ====================

    @Nested
    @DisplayName("PUT /api/services/{serviceType}/circuitbreaker - 更新熔断配置测试")
    class UpdateCircuitBreakerConfigTests {

        @Test
        @DisplayName("CB-004: 成功更新熔断配置")
        void testUpdateCircuitBreakerConfig_success() {
            // Given
            Map<String, Object> newConfig = Map.of(
                    "enabled", true,
                    "failureThreshold", 10,
                    "successThreshold", 5,
                    "timeout", 60000
            );

            // When
            ResponseEntity<Map<String, Object>> result = controller.updateCircuitBreakerConfig("chat", newConfig);

            // Then
            assertEquals(HttpStatus.OK, result.getStatusCode());
            assertNotNull(result.getBody());
            assertEquals(newConfig, result.getBody());
        }

        @Test
        @DisplayName("CB-005: 更新部分配置")
        void testUpdateCircuitBreakerConfig_partial() {
            // Given
            Map<String, Object> partialConfig = Map.of(
                    "enabled", false
            );

            // When
            ResponseEntity<Map<String, Object>> result = controller.updateCircuitBreakerConfig("embedding", partialConfig);

            // Then
            assertEquals(HttpStatus.OK, result.getStatusCode());
            assertEquals(false, result.getBody().get("enabled"));
        }

        @Test
        @DisplayName("CB-006: PUT 明显不同阈值后 GET 返回新值（issue #1363 行为断言）")
        void testUpdate_persistsAndReadBackNewValues() {
            // Given: 用可变状态模拟持久层——GET 读的就是 PUT 写进去的（旧行为只回显，GET 仍是旧值）
            AtomicReference<CircuitBreakerConfiguration> persisted =
                    new AtomicReference<>(new CircuitBreakerConfiguration(5, 30000L, 3, true));
            ServiceConfiguration stored = mock(ServiceConfiguration.class);
            when(stored.circuitBreaker()).thenAnswer(invocation -> persisted.get());
            when(serviceConfigManager.getServiceConfiguration("chat")).thenReturn(stored);
            when(serviceConfigManager.updateServiceConfig(eq("chat"), any(ServiceConfiguration.class)))
                    .thenAnswer(invocation -> {
                        ServiceConfiguration updates = invocation.getArgument(1);
                        if (updates.circuitBreaker() != null) {
                            persisted.set(updates.circuitBreaker());
                        }
                        return stored;
                    });

            // When: 明显不同的阈值
            Map<String, Object> newConfig = Map.of(
                    "enabled", true,
                    "failureThreshold", 10,
                    "successThreshold", 5,
                    "timeout", 60000
            );
            controller.updateCircuitBreakerConfig("chat", newConfig);

            // Then: GET 必须读到新值（重启/其他副本读的也是这份持久数据）
            ResponseEntity<Map<String, Object>> result = controller.getCircuitBreakerConfig("chat");
            assertEquals(10, result.getBody().get("failureThreshold"));
            assertEquals(5, result.getBody().get("successThreshold"));
            assertEquals(60000L, result.getBody().get("timeout"));
        }

        @Test
        @DisplayName("CB-007: PUT 走真写链路——落库→版本广播→刷新（issue #1363 行为断言）")
        void testUpdate_persistsBroadcastsAndRefreshes() {
            // Given
            Map<String, Object> newConfig = Map.of("failureThreshold", 10);

            // When
            controller.updateCircuitBreakerConfig("chat", newConfig);

            // Then
            // ① 真写：ServiceConfigManager.updateServiceConfig（内部写 configRepository + 刷本机单服务运行时）
            ArgumentCaptor<ServiceConfiguration> captor = ArgumentCaptor.forClass(ServiceConfiguration.class);
            verify(serviceConfigManager).updateServiceConfig(eq("chat"), captor.capture());
            assertNotNull(captor.getValue().circuitBreaker());
            assertEquals(10, captor.getValue().circuitBreaker().failureThreshold());
            // ② 版本分配 + clusterEventBus 广播
            verify(configVersionManager).saveAsNewVersion(any(), eq("更新熔断配置: chat"), any());
            // ③ 全量刷新本机运行时缓存，熔断配置立即生效
            verify(modelServiceRegistry).refreshFromMergedConfig();
        }

        @Test
        @DisplayName("CB-008: 非正阈值拒绝写入（issue #1363 参数校验）")
        void testUpdate_rejectsNonPositiveThreshold() {
            // When / Then
            ResponseStatusException exception = assertThrows(ResponseStatusException.class,
                    () -> controller.updateCircuitBreakerConfig("chat", Map.of("failureThreshold", 0)));
            assertEquals(HttpStatus.BAD_REQUEST, exception.getStatusCode());
            // 校验失败不得触碰持久化链路
            verify(serviceConfigManager, never()).updateServiceConfig(anyString(), any(ServiceConfiguration.class));
            verify(configVersionManager, never()).saveAsNewVersion(any(), any(), any());
            verify(modelServiceRegistry, never()).refreshFromMergedConfig();
        }
    }
}
