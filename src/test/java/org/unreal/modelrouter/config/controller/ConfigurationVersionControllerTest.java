package org.unreal.modelrouter.config.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.unreal.modelrouter.config.core.ConfigurationService;
import org.unreal.modelrouter.config.core.manager.ConfigVersionManager;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.config.dto.VersionInfoResponse;
import org.unreal.modelrouter.persistence.store.StoreManager;
import org.unreal.modelrouter.config.version.diff.ConfigDiff;
import org.unreal.modelrouter.config.version.diff.VersionDiffService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import reactor.test.StepVerifier;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

/**
 * ConfigurationVersionController 单元测试
 * 
 * <p>测试覆盖版本管理、配置回滚等核心功能</p>
 *
 * @version v2.7.6
 * @since 2025-01-17
 */
@DisplayName("ConfigurationVersionController RESTful 接口测试")
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ConfigurationVersionControllerTest {

    @Mock
    private ConfigurationService configurationService;

    @Mock
    private ConfigVersionManager configVersionManager;

    @Mock
    private StoreManager storeManager;

    @Mock
    private VersionDiffService versionDiffService;

    @InjectMocks
    private ConfigurationVersionController controller;

    // ==================== 获取版本列表测试 ====================

    @Nested
    @DisplayName("GET /api/config/version - 获取版本列表测试")
    class GetConfigVersionsTests {

        @Test
        @DisplayName("VERSION-001: 成功获取版本列表")
        void testGetConfigVersions_success() {
            // Given
            List<Integer> versions = List.of(1, 2, 3);
            when(configVersionManager.getAllVersions()).thenReturn(versions);

            // When
            var result = controller.getConfigVersions();

            // Then
            StepVerifier.create(result)
                    .assertNext(response -> {
                        assertTrue(response.isSuccess());
                        assertEquals(3, response.getData().size());
                        assertTrue(response.getData().contains(1));
                        assertTrue(response.getData().contains(2));
                        assertTrue(response.getData().contains(3));
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("VERSION-002: 空版本列表")
        void testGetConfigVersions_empty() {
            // Given
            when(configVersionManager.getAllVersions()).thenReturn(new ArrayList<>());

            // When
            var result = controller.getConfigVersions();

            // Then
            StepVerifier.create(result)
                    .assertNext(response -> {
                        assertTrue(response.getData().isEmpty());
                    })
                    .verifyComplete();
        }
    }

    // ==================== 获取版本详情测试 ====================

    @Nested
    @DisplayName("GET /api/config/version/{version} - 获取版本详情测试")
    class GetConfigByVersionTests {

        @Test
        @DisplayName("VERSION-003: 成功获取版本详情")
        void testGetConfigByVersion_success() {
            // Given
            Map<String, Object> config = new HashMap<>();
            config.put("key", "value");
            when(configVersionManager.getVersionConfig(1)).thenReturn(config);

            // When
            var result = controller.getConfigByVersion(1);

            // Then
            StepVerifier.create(result)
                    .assertNext(response -> {
                        assertTrue(response.isSuccess());
                        assertNotNull(response.getData());
                        assertEquals("value", response.getData().get("key"));
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("VERSION-004: 版本不存在返回错误")
        void testGetConfigByVersion_notFound() {
            // Given
            when(configVersionManager.getVersionConfig(999)).thenReturn(null);

            // When
            var result = controller.getConfigByVersion(999);

            // Then
            StepVerifier.create(result)
                    .assertNext(response -> {
                        assertFalse(response.isSuccess());
                        assertTrue(response.getMessage().contains("不存在"));
                    })
                    .verifyComplete();
        }
    }

    // ==================== 删除版本测试 ====================

    @Nested
    @DisplayName("DELETE /api/config/version/{version} - 删除版本测试")
    class DeleteConfigVersionTests {

        @Test
        @DisplayName("VERSION-005: 成功删除非当前版本")
        void testDeleteConfigVersion_success() {
            // Given
            when(configVersionManager.getCurrentVersion()).thenReturn(3);
            doNothing().when(configVersionManager).deleteConfigVersion(1);

            // When
            var result = controller.deleteConfigVersion(1);

            // Then
            StepVerifier.create(result)
                    .assertNext(response -> {
                        assertTrue(response.isSuccess());
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("VERSION-006: 不能删除当前版本")
        void testDeleteConfigVersion_currentVersion() {
            // Given
            when(configVersionManager.getCurrentVersion()).thenReturn(3);

            // When
            var result = controller.deleteConfigVersion(3);

            // Then
            // issue #94：删除当前版本属客户端输入违规，按本方法 @ApiResponse 契约以 400 结束链路
            StepVerifier.create(result)
                    .expectErrorSatisfies(ex -> {
                        assertInstanceOf(ApiException.class, ex);
                        ApiException apiEx = (ApiException) ex;
                        assertEquals("INVALID_REQUEST", apiEx.getErrorCode());
                        assertEquals(HttpStatus.BAD_REQUEST, apiEx.getStatus());
                        assertTrue(apiEx.getMessage().contains("不能删除当前版本"));
                    })
                    .verify();
        }
    }

    // ==================== 获取当前版本测试 ====================

    @Nested
    @DisplayName("GET /api/config/version/current - 获取当前版本测试")
    class GetCurrentVersionTests {

        @Test
        @DisplayName("VERSION-007: 成功获取当前版本")
        void testGetCurrentVersion_success() {
            // Given
            when(configVersionManager.getCurrentVersion()).thenReturn(5);

            // When
            var result = controller.getCurrentVersion();

            // Then
            StepVerifier.create(result)
                    .assertNext(response -> {
                        assertTrue(response.isSuccess());
                        assertEquals(5, response.getData());
                    })
                    .verifyComplete();
        }
    }

    // ==================== 应用版本测试 ====================

    @Nested
    @DisplayName("POST /api/config/version/apply/{version} - 应用版本测试")
    class ApplyVersionTests {

        @Test
        @DisplayName("VERSION-008: 成功应用版本")
        void testApplyVersion_success() {
            // Given
            doNothing().when(configVersionManager).applyVersion(2);

            // When
            var result = controller.applyVersion(2);

            // Then
            StepVerifier.create(result)
                    .assertNext(response -> {
                        assertTrue(response.isSuccess());
                    })
                    .verifyComplete();
        }
    }

    // ==================== 比较版本测试 ====================

    @Nested
    @DisplayName("GET /api/config/version/compare - 比较版本测试")
    class CompareVersionsTests {

        @Test
        @DisplayName("VERSION-009: 成功比较两个版本")
        void testCompareVersions_success() {
            // Given
            ConfigDiff diff = mock(ConfigDiff.class);
            when(diff.getTotalChanges()).thenReturn(5);
            when(versionDiffService.compareVersions(1, 2)).thenReturn(diff);

            // When
            var result = controller.compareVersions(1, 2);

            // Then
            StepVerifier.create(result)
                    .assertNext(response -> {
                        assertTrue(response.isSuccess());
                        assertNotNull(response.getData());
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("VERSION-010: 相同版本返回错误")
        void testCompareVersions_sameVersion() {
            // When
            var result = controller.compareVersions(2, 2);

            // Then
            // issue #94：源/目标版本相同属客户端输入违规，按 @ApiResponse 契约以 400 结束链路
            StepVerifier.create(result)
                    .expectErrorSatisfies(ex -> {
                        assertInstanceOf(ApiException.class, ex);
                        ApiException apiEx = (ApiException) ex;
                        assertEquals("INVALID_REQUEST", apiEx.getErrorCode());
                        assertEquals(HttpStatus.BAD_REQUEST, apiEx.getStatus());
                        assertTrue(apiEx.getMessage().contains("不能相同"));
                    })
                    .verify();
        }

        @Test
        @DisplayName("VERSION-011: 负数版本号返回错误")
        void testCompareVersions_negativeVersion() {
            // When
            var result = controller.compareVersions(-1, 2);

            // Then
            // issue #94：负数版本号属客户端输入违规，按 @ApiResponse 契约以 400 结束链路
            StepVerifier.create(result)
                    .expectErrorSatisfies(ex -> {
                        assertInstanceOf(ApiException.class, ex);
                        ApiException apiEx = (ApiException) ex;
                        assertEquals("INVALID_REQUEST", apiEx.getErrorCode());
                        assertEquals(HttpStatus.BAD_REQUEST, apiEx.getStatus());
                        assertTrue(apiEx.getMessage().contains("非负数"));
                    })
                    .verify();
        }
    }

    // ==================== 获取版本变更测试 ====================

    @Nested
    @DisplayName("GET /api/config/version/compare/{version} - 获取版本变更测试")
    class GetVersionChangesTests {

        @Test
        @DisplayName("VERSION-012: 成功获取版本变更")
        void testGetVersionChanges_success() {
            // Given
            List<Integer> versions = List.of(1, 2, 3);
            when(configVersionManager.getAllVersions()).thenReturn(versions);
            ConfigDiff diff = mock(ConfigDiff.class);
            when(diff.getTotalChanges()).thenReturn(3);
            when(versionDiffService.compareVersions(1, 2)).thenReturn(diff);

            // When
            var result = controller.getVersionChanges(2);

            // Then
            StepVerifier.create(result)
                    .assertNext(response -> {
                        assertTrue(response.isSuccess());
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("VERSION-013: 版本不存在返回错误")
        void testGetVersionChanges_versionNotFound() {
            // Given
            when(configVersionManager.getAllVersions()).thenReturn(List.of(1, 2));

            // When
            var result = controller.getVersionChanges(999);

            // Then
            // issue #94：版本不存在按 @ApiResponse 契约以 404 结束链路
            StepVerifier.create(result)
                    .expectErrorSatisfies(ex -> {
                        assertInstanceOf(ApiException.class, ex);
                        ApiException apiEx = (ApiException) ex;
                        assertEquals("NOT_FOUND", apiEx.getErrorCode());
                        assertEquals(HttpStatus.NOT_FOUND, apiEx.getStatus());
                        assertTrue(apiEx.getMessage().contains("不存在"));
                    })
                    .verify();
        }

        @Test
        @DisplayName("VERSION-014: 版本号必须为正整数")
        void testGetVersionChanges_invalidVersion() {
            // When
            var result = controller.getVersionChanges(0);

            // Then
            // issue #94：非正整数版本号属客户端输入违规，按 @ApiResponse 契约以 400 结束链路
            StepVerifier.create(result)
                    .expectErrorSatisfies(ex -> {
                        assertInstanceOf(ApiException.class, ex);
                        ApiException apiEx = (ApiException) ex;
                        assertEquals("INVALID_REQUEST", apiEx.getErrorCode());
                        assertEquals(HttpStatus.BAD_REQUEST, apiEx.getStatus());
                        assertTrue(apiEx.getMessage().contains("正整数"));
                    })
                    .verify();
        }
    }

    // ==================== 获取全部版本详细信息测试 ====================

    @Nested
    @DisplayName("GET /api/config/version/info - 获取全部版本详细信息测试")
    class GetAllVersionInfoTests {

        @Test
        @DisplayName("VERSION-015: 所有版本的实例敏感请求头脱敏且保留元数据")
        void testGetAllVersionInfo_masksSensitiveHeadersInEveryVersion() {
            // Given：版本 3（当前）与版本 2 都带有上游鉴权头
            String auth3 = "Bearer sk-live-version-secret-1234567890";
            String apiKey3 = "xai-version-key-0123456789";
            Map<String, Object> headers3 = new LinkedHashMap<>();
            headers3.put("Authorization", auth3);
            headers3.put("x-api-key", apiKey3);
            headers3.put("Content-Type", "application/json");
            Map<String, Object> instance3 = new LinkedHashMap<>();
            instance3.put("name", "probe-instance-3");
            instance3.put("baseUrl", "https://upstream.example");
            instance3.put("headers", headers3);
            Map<String, Object> chat3 = new LinkedHashMap<>();
            chat3.put("instances", List.of(instance3));
            Map<String, Object> services3 = new LinkedHashMap<>();
            services3.put("chat", chat3);
            Map<String, Object> metadata3 = new LinkedHashMap<>();
            metadata3.put("operation", "更新配置");
            metadata3.put("operationDetail", "update by test");
            metadata3.put("timestamp", 1700000000000L);
            Map<String, Object> config3 = new LinkedHashMap<>();
            config3.put("adapter", "normal");
            config3.put("services", services3);
            config3.put("_metadata", metadata3);

            String auth2 = "Bearer sk-second-secret-abcdefghijklmn";
            Map<String, Object> headers2 = new LinkedHashMap<>();
            headers2.put("Authorization", auth2);
            Map<String, Object> instance2 = new LinkedHashMap<>();
            instance2.put("name", "probe-instance-2");
            instance2.put("headers", headers2);
            Map<String, Object> embedding2 = new LinkedHashMap<>();
            embedding2.put("instances", List.of(instance2));
            Map<String, Object> services2 = new LinkedHashMap<>();
            services2.put("embedding", embedding2);
            Map<String, Object> config2 = new LinkedHashMap<>();
            config2.put("services", services2);

            when(configVersionManager.getAllVersions()).thenReturn(List.of(2, 3));
            when(configVersionManager.getActualCurrentVersion()).thenReturn(3);
            when(configVersionManager.getVersionConfig(3)).thenReturn(config3);
            when(configVersionManager.getVersionConfig(2)).thenReturn(config2);

            // When
            var result = controller.getAllVersionInfo();

            // Then
            StepVerifier.create(result)
                    .assertNext(response -> {
                        assertTrue(response.isSuccess());
                        assertEquals(2, response.getData().size());
                        assertEquals(3, response.getData().get(0).getVersion());
                        assertTrue(response.getData().get(0).getCurrent());
                        assertEquals(2, response.getData().get(1).getVersion());
                        assertFalse(response.getData().get(1).getCurrent());

                        VersionInfoResponse latest = response.getData().get(0);
                        assertEquals("更新配置", latest.getOperation());
                        assertEquals("update by test", latest.getOperationDetail());
                        assertEquals(1700000000000L, latest.getTimestamp());

                        Map<String, String> typedHeaders = latest.getConfig()
                                .getServiceConfig("chat").instances().get(0).headers();
                        assertEquals("***7890", typedHeaders.get("Authorization"));
                        assertEquals("***6789", typedHeaders.get("x-api-key"));
                        assertEquals("application/json", typedHeaders.get("Content-Type"));

                        // config 与 configAsMap 都会进入响应序列化，两处都不能残留原值
                        Map<String, Object> asMap = latest.getConfigAsMap();
                        @SuppressWarnings("unchecked")
                        Map<String, Object> chat = (Map<String, Object>)
                                ((Map<String, Object>) asMap.get("services")).get("chat");
                        @SuppressWarnings("unchecked")
                        Map<String, String> mapHeaders = (Map<String, String>)
                                ((Map<String, Object>) ((List<?>) chat.get("instances")).get(0))
                                        .get("headers");
                        assertEquals(typedHeaders, mapHeaders);
                        assertFalse(latest.getConfig().toMap().toString().contains("sk-live-version-secret"));
                        assertFalse(asMap.toString().contains("sk-live-version-secret"));

                        // 其他版本同样脱敏
                        Map<String, String> olderHeaders = response.getData().get(1).getConfig()
                                .getServiceConfig("embedding").instances().get(0).headers();
                        assertEquals("***klmn", olderHeaders.get("Authorization"));
                        assertFalse(response.getData().get(1).getConfigAsMap().toString().contains("sk-second-secret"));

                        // 脱敏只作用于返回副本，存储/原始配置不能被改写
                        assertEquals(auth3, headers3.get("Authorization"));
                        assertEquals(apiKey3, headers3.get("x-api-key"));
                        assertEquals(auth2, headers2.get("Authorization"));
                    })
                    .verifyComplete();
        }
    }
}
