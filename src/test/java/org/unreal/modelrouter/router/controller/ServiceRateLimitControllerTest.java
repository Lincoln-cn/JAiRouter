package org.unreal.modelrouter.router.controller;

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
import org.unreal.modelrouter.config.core.ServiceConfigManager;
import org.unreal.modelrouter.config.core.helper.ServiceTypeResolver;
import org.unreal.modelrouter.config.sync.repository.StoreConfigRepository;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import org.unreal.modelrouter.router.ratelimit.RateLimitManager;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * ServiceRateLimitController RESTful 接口测试
 *
 * v2.8.8: PUT 做实 — 持久化(StoreManager)+ 热生效(RateLimitManager),GET/PUT 统一 canonical 格式
 */
@DisplayName("ServiceRateLimitController RESTful 接口测试")
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ServiceRateLimitControllerTest {

    @Mock
    private StoreConfigRepository storeConfigRepository;

    @Mock
    private RateLimitManager rateLimitManager;

    @Mock
    private ServiceTypeResolver serviceTypeResolver;

    @Mock
    private ServiceConfigManager serviceConfigManager;

    @InjectMocks
    private ServiceRateLimitController controller;

    // ==================== 获取限流配置测试 ====================

    @Nested
    @DisplayName("GET /api/services/{serviceType}/ratelimit - 获取限流配置测试")
    class GetRateLimitConfigTests {

        @Test
        @DisplayName("RL-001: 成功获取限流配置(canonical 格式)")
        void testGetRateLimitConfig_success() {
            when(storeConfigRepository.findRateLimitRaw("chat")).thenReturn(Optional.of(
                    Map.of("enabled", true, "capacity", 100L, "rate", 10L)));

            ResponseEntity<Map<String, Object>> result = controller.getRateLimitConfig("chat");

            assertEquals(HttpStatus.OK, result.getStatusCode());
            assertNotNull(result.getBody());
            assertTrue((Boolean) result.getBody().get("enabled"));
            assertEquals(100L, result.getBody().get("capacity"));
            assertEquals(10L, result.getBody().get("rate"));
        }

        @Test
        @DisplayName("RL-002: 服务不在配置存储时返回空配置")
        void testGetRateLimitConfig_notFound() {
            when(storeConfigRepository.findRateLimitRaw("unknown")).thenReturn(Optional.empty());

            ResponseEntity<Map<String, Object>> result = controller.getRateLimitConfig("unknown");

            assertEquals(HttpStatus.OK, result.getStatusCode());
            assertNotNull(result.getBody());
            assertTrue(result.getBody().isEmpty());
        }

        @Test
        @DisplayName("RL-003: 服务无限流配置时返回空配置")
        void testGetRateLimitConfig_nullConfig() {
            when(storeConfigRepository.findRateLimitRaw("chat")).thenReturn(Optional.empty());

            ResponseEntity<Map<String, Object>> result = controller.getRateLimitConfig("chat");

            assertEquals(HttpStatus.OK, result.getStatusCode());
            assertNotNull(result.getBody());
            assertTrue(result.getBody().isEmpty());
        }
    }

    // ==================== 更新限流配置测试 ====================

    @Nested
    @DisplayName("PUT /api/services/{serviceType}/ratelimit - 更新限流配置测试")
    class UpdateRateLimitConfigTests {

        @Test
        @DisplayName("RL-004: 成功更新限流配置(持久化 + 热生效)")
        void testUpdateRateLimitConfig_success() {
            when(serviceTypeResolver.parseServiceType("chat")).thenReturn(ModelServiceRegistry.ServiceType.chat);
            Map<String, Object> newConfig = Map.of(
                    "enabled", true,
                    "algorithm", "token-bucket",
                    "capacity", 100L,
                    "rate", 10L,
                    "scope", "service");

            ResponseEntity<Map<String, Object>> result = controller.updateRateLimitConfig("chat", newConfig);

            assertEquals(HttpStatus.OK, result.getStatusCode());
            assertEquals(newConfig, result.getBody());
            // issue #1365: 写路径走 ServiceConfigManager 统一保存（分配版本 + 广播 + 刷新）
            final ArgumentCaptor<UnaryOperator> updaterCaptor = ArgumentCaptor.forClass(UnaryOperator.class);
            verify(serviceConfigManager).saveServiceConfigRaw(eq("chat"), updaterCaptor.capture());
            @SuppressWarnings("unchecked")
            final Map<String, Object> updatedServiceConfig =
                    ((UnaryOperator<Map<String, Object>>) updaterCaptor.getValue()).apply(new HashMap<>());
            assertEquals(newConfig, updatedServiceConfig.get("rateLimit"),
                    "统一写路径必须把 rateLimit 写进服务配置子树");
            verify(rateLimitManager).setRateLimiter(eq(ModelServiceRegistry.ServiceType.chat), any());
        }

        @Test
        @DisplayName("RL-005: 禁用的限流配置走移除语义")
        void testUpdateRateLimitConfig_disabled() {
            when(serviceTypeResolver.parseServiceType("chat")).thenReturn(ModelServiceRegistry.ServiceType.chat);
            Map<String, Object> disabledConfig = Map.of("enabled", false);

            ResponseEntity<Map<String, Object>> result = controller.updateRateLimitConfig("chat", disabledConfig);

            assertEquals(HttpStatus.OK, result.getStatusCode());
            // issue #1365: 走统一写路径
            final ArgumentCaptor<UnaryOperator> updaterCaptor = ArgumentCaptor.forClass(UnaryOperator.class);
            verify(serviceConfigManager).saveServiceConfigRaw(eq("chat"), updaterCaptor.capture());
            @SuppressWarnings("unchecked")
            final Map<String, Object> updatedServiceConfig =
                    ((UnaryOperator<Map<String, Object>>) updaterCaptor.getValue()).apply(new HashMap<>());
            assertEquals(disabledConfig, updatedServiceConfig.get("rateLimit"));
            verify(rateLimitManager).setRateLimiter(eq(ModelServiceRegistry.ServiceType.chat), argThat(cfg -> !cfg.isEnabled()));
        }

        @Test
        @DisplayName("RL-005b: 停用的完整限流配置整块保留，参数不丢失")
        void testUpdateRateLimitConfig_disabledWithFullFields_preservesAllFields() {
            when(serviceTypeResolver.parseServiceType("chat")).thenReturn(ModelServiceRegistry.ServiceType.chat);
            Map<String, Object> disabledConfig = Map.of(
                    "enabled", false,
                    "algorithm", "token-bucket",
                    "capacity", 321L,
                    "rate", 45L,
                    "scope", "key",
                    "key", "team-a",
                    "clientIpEnable", true,
                    "warmUpPeriod", 30,
                    "keyDimension", "user");

            ResponseEntity<Map<String, Object>> result = controller.updateRateLimitConfig("chat", disabledConfig);

            assertEquals(HttpStatus.OK, result.getStatusCode());
            assertEquals(disabledConfig, result.getBody());
            final ArgumentCaptor<UnaryOperator> updaterCaptor = ArgumentCaptor.forClass(UnaryOperator.class);
            verify(serviceConfigManager).saveServiceConfigRaw(eq("chat"), updaterCaptor.capture());
            @SuppressWarnings("unchecked")
            final Map<String, Object> updatedServiceConfig =
                    ((UnaryOperator<Map<String, Object>>) updaterCaptor.getValue()).apply(new HashMap<>());
            assertEquals(disabledConfig, updatedServiceConfig.get("rateLimit"));
            verify(rateLimitManager).setRateLimiter(eq(ModelServiceRegistry.ServiceType.chat), argThat(cfg -> !cfg.isEnabled()));
        }

        @Test
        @DisplayName("RL-006: 未知服务类型返回 404")
        void testUpdateRateLimitConfig_unknownServiceType() {
            when(serviceTypeResolver.parseServiceType("unknown")).thenReturn(null);

            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                    () -> controller.updateRateLimitConfig("unknown", Map.of("enabled", true)));

            assertEquals(HttpStatus.NOT_FOUND, ex.getStatusCode());
            verify(serviceConfigManager, never()).saveServiceConfigRaw(anyString(), any());
        }

        @Test
        @DisplayName("RL-007: 启用但 capacity<=0 返回 400")
        void testUpdateRateLimitConfig_invalidCapacity() {
            when(serviceTypeResolver.parseServiceType("chat")).thenReturn(ModelServiceRegistry.ServiceType.chat);

            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                    () -> controller.updateRateLimitConfig("chat", Map.of("enabled", true, "capacity", 0L, "rate", 10L)));

            assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
            verify(serviceConfigManager, never()).saveServiceConfigRaw(anyString(), any());
        }

        @Test
        @DisplayName("RL-008: 启用但 rate<=0 返回 400")
        void testUpdateRateLimitConfig_invalidRate() {
            when(serviceTypeResolver.parseServiceType("chat")).thenReturn(ModelServiceRegistry.ServiceType.chat);

            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                    () -> controller.updateRateLimitConfig("chat", Map.of("enabled", true, "capacity", 100L, "rate", 0L)));

            assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
            verify(serviceConfigManager, never()).saveServiceConfigRaw(anyString(), any());
        }

        // ==================== #2022: 启用配置的 algorithm/scope 白名单校验 ====================

        private void assertRejectedBeforePersistence(final Map<String, Object> config, final String expectedField) {
            when(serviceTypeResolver.parseServiceType("chat")).thenReturn(ModelServiceRegistry.ServiceType.chat);

            ResponseStatusException ex = assertThrows(ResponseStatusException.class,
                    () -> controller.updateRateLimitConfig("chat", config));

            assertEquals(HttpStatus.BAD_REQUEST, ex.getStatusCode());
            assertNotNull(ex.getReason());
            assertTrue(ex.getReason().contains(expectedField), ex.getReason());
            verify(serviceConfigManager, never()).saveServiceConfigRaw(anyString(), any());
            verify(rateLimitManager, never()).setRateLimiter(any(), any());
        }

        @Test
        @DisplayName("RL-009: 启用但缺少 algorithm 返回 400 且不落库、不热应用")
        void testUpdateRateLimitConfig_missingAlgorithm() {
            assertRejectedBeforePersistence(Map.of(
                    "enabled", true, "capacity", 100L, "rate", 10L, "scope", "service"), "algorithm");
        }

        @Test
        @DisplayName("RL-010: 启用但 algorithm 不在工厂白名单返回 400 且不落库")
        void testUpdateRateLimitConfig_unknownAlgorithm() {
            assertRejectedBeforePersistence(Map.of(
                    "enabled", true, "algorithm", "fixed-window",
                    "capacity", 100L, "rate", 10L, "scope", "service"), "algorithm");
        }

        @Test
        @DisplayName("RL-011: 启用但缺少 scope 返回 400 且不落库、不热应用")
        void testUpdateRateLimitConfig_missingScope() {
            assertRejectedBeforePersistence(Map.of(
                    "enabled", true, "algorithm", "token-bucket", "capacity", 100L, "rate", 10L), "scope");
        }

        @Test
        @DisplayName("RL-012: 启用但 scope 不在白名单返回 400 且不落库")
        void testUpdateRateLimitConfig_unknownScope() {
            assertRejectedBeforePersistence(Map.of(
                    "enabled", true, "algorithm", "token-bucket",
                    "capacity", 100L, "rate", 10L, "scope", "cluster"), "scope");
        }

        @Test
        @DisplayName("RL-013: warm-up 预热期 <= 0 返回 400 且不落库")
        void testUpdateRateLimitConfig_invalidWarmUpPeriod() {
            assertRejectedBeforePersistence(Map.of(
                    "enabled", true, "algorithm", "warm-up",
                    "capacity", 100L, "rate", 10L, "scope", "service", "warmUpPeriod", 0L), "warmUpPeriod");
        }

        @Test
        @DisplayName("RL-014: 非规范大小写 scope 返回 400（运行时限流器按小写字面量分桶）")
        void testUpdateRateLimitConfig_nonCanonicalScope() {
            assertRejectedBeforePersistence(Map.of(
                    "enabled", true, "algorithm", "token-bucket",
                    "capacity", 100L, "rate", 10L, "scope", "SERVICE"), "scope");
        }
    }
}
