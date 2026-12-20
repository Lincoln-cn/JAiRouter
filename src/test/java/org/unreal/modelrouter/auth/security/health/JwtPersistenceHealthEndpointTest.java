package org.unreal.modelrouter.auth.security.health;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.unreal.modelrouter.auth.security.metrics.StorageHealthMetricsService;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * JwtPersistenceHealthEndpoint 单元测试
 */
@ExtendWith(MockitoExtension.class)
class JwtPersistenceHealthEndpointTest {

    @Mock
    private StorageHealthMetricsService storageHealthService;

    @Mock
    private JwtPersistenceHealthIndicator healthIndicator;

    @InjectMocks
    private JwtPersistenceHealthEndpoint endpoint;

    @BeforeEach
    void setUp() {
        lenient().when(healthIndicator.getHealthStatus()).thenReturn(Map.of(
                "status", "UP",
                "overallStatus", "UP"
        ));
    }

    @Nested
    @DisplayName("health() 测试")
    class HealthTests {
        @Test
        @DisplayName("应返回 200 状态码")
        void shouldReturn200() {
            ResponseEntity<Map<String, Object>> response = endpoint.health();
            assertEquals(200, response.getStatusCode().value());
        }

        @Test
        @DisplayName("应包含 timestamp 字段")
        void shouldContainTimestamp() {
            ResponseEntity<Map<String, Object>> response = endpoint.health();
            assertNotNull(response.getBody().get("timestamp"));
        }

        @Test
        @DisplayName("应包含 status 字段")
        void shouldContainStatus() {
            ResponseEntity<Map<String, Object>> response = endpoint.health();
            assertNotNull(response.getBody().get("status"));
        }

        @Test
        @DisplayName("应包含 core 健康信息")
        void shouldContainCoreHealth() {
            ResponseEntity<Map<String, Object>> response = endpoint.health();
            assertNotNull(response.getBody().get("core"));
        }

        @Test
        @DisplayName("#1993 已退场：health() 不再包含 metrics 与 cleanup 两个恒零区")
        void shouldNotContainRetiredMetricsOrCleanupSections() {
            when(storageHealthService.getHealthSummary()).thenReturn(Map.of("compositeHealthy", true));

            ResponseEntity<Map<String, Object>> response = endpoint.health();

            assertNull(response.getBody().get("metrics"));
            assertNull(response.getBody().get("cleanup"));
            assertNotNull(response.getBody().get("storage"));
        }

        @Test
        @DisplayName("storageHealthService 可用时应包含 storage")
        void shouldContainStorageWhenAvailable() {
            when(storageHealthService.getHealthSummary()).thenReturn(Map.of("compositeHealthy", true));

            ResponseEntity<Map<String, Object>> response = endpoint.health();

            assertNotNull(response.getBody().get("storage"));
        }

        @Test
        @DisplayName("core 状态为 UP 时整体状态应为 UP")
        void shouldReturnUpWhenCoreHealthy() {
            ResponseEntity<Map<String, Object>> response = endpoint.health();
            assertEquals("UP", response.getBody().get("status"));
        }

        @Test
        @DisplayName("core 状态为 DOWN 时整体状态应为 DOWN")
        void shouldReturnDownWhenCoreUnhealthy() {
            when(healthIndicator.getHealthStatus()).thenReturn(Map.of(
                    "status", "DOWN",
                    "overallStatus", "DOWN"
            ));

            ResponseEntity<Map<String, Object>> response = endpoint.health();
            assertEquals("DOWN", response.getBody().get("status"));
        }

        @Test
        @DisplayName("storage 不健康时整体状态应为 DOWN")
        void shouldReturnDownWhenStorageUnhealthy() {
            when(storageHealthService.getHealthSummary()).thenReturn(Map.of("compositeHealthy", false));

            ResponseEntity<Map<String, Object>> response = endpoint.health();
            assertEquals("DOWN", response.getBody().get("status"));
        }
    }

    @Nested
    @DisplayName("healthByComponent() 测试")
    class HealthByComponentTests {
        @Test
        @DisplayName("core 组件应返回核心健康状态")
        void shouldReturnCoreHealthForCoreComponent() {
            ResponseEntity<Map<String, Object>> response = endpoint.healthByComponent("core");

            assertEquals(200, response.getStatusCode().value());
            assertEquals("core", response.getBody().get("component"));
            assertNotNull(response.getBody().get("status"));
        }

        @Test
        @DisplayName("storage 组件可用时应返回存储健康状态")
        void shouldReturnStorageWhenAvailable() {
            when(storageHealthService.getHealthSummary()).thenReturn(Map.of("status", "UP"));

            ResponseEntity<Map<String, Object>> response = endpoint.healthByComponent("storage");

            assertEquals("storage", response.getBody().get("component"));
            assertNotNull(response.getBody().get("status"));
        }

        @Test
        @DisplayName("未知组件应返回 NOT_FOUND")
        void shouldReturnNotFoundForUnknownComponent() {
            ResponseEntity<Map<String, Object>> response = endpoint.healthByComponent("unknown");

            assertEquals("NOT_FOUND", response.getBody().get("status"));
            assertNotNull(response.getBody().get("availableComponents"));
        }

        @Test
        @DisplayName("#1993 已退场的 metrics 与 cleanup 组件按未知组件处理，可用组件只剩 core/storage")
        void shouldTreatRetiredComponentsAsNotFound() {
            ResponseEntity<Map<String, Object>> metrics = endpoint.healthByComponent("metrics");
            ResponseEntity<Map<String, Object>> cleanup = endpoint.healthByComponent("cleanup");

            assertEquals("NOT_FOUND", metrics.getBody().get("status"));
            assertEquals("NOT_FOUND", cleanup.getBody().get("status"));
            assertArrayEquals(new String[]{"core", "storage"},
                    (String[]) metrics.getBody().get("availableComponents"));
            assertArrayEquals(new String[]{"core", "storage"},
                    (String[]) cleanup.getBody().get("availableComponents"));
        }

        @Test
        @DisplayName("组件名应按原样保存")
        void shouldPreserveComponentNameCase() {
            ResponseEntity<Map<String, Object>> response = endpoint.healthByComponent("CORE");

            assertEquals("CORE", response.getBody().get("component"));
        }
    }
}
