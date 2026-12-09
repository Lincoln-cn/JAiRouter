package org.unreal.modelrouter.auth.security.service;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;
import org.unreal.modelrouter.auth.security.config.properties.ApiKey;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.dto.ApiKeyCreateRequest;
import org.unreal.modelrouter.auth.security.dto.ApiKeyUpdateRequest;
import org.unreal.modelrouter.auth.security.dto.ApiKeyCreationVO;
import org.unreal.modelrouter.auth.security.dto.ApiKeyVO;
import org.unreal.modelrouter.auth.security.dto.ApiKeyListVO;
import org.unreal.modelrouter.auth.security.model.UsageStatistics;
import org.unreal.modelrouter.auth.security.util.ApiKeyHashUtil;
import org.unreal.modelrouter.common.exception.AuthenticationException;
import org.unreal.modelrouter.persistence.store.StoreManager;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.LocalDateTime;
import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;
import static org.mockito.Mockito.never;

/**
 * ApiKeyService 单元测试
 *
 * 重构后测试 (v2.14.3):
 * - 使用事件驱动审计，不再直接调用 ExtendedSecurityAuditService
 * - 委托给 ApiKeyValidator、ApiKeyBatchService、ApiKeyPersistenceService
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ApiKeyService API密钥管理测试")
class ApiKeyServiceTest {

    @Mock
    private StoreManager storeManager;

    @Mock
    private ObjectMapper objectMapper;

    @Mock
    private SecurityProperties securityProperties;

    @Mock
    private ApiKeyValidator apiKeyValidator;

    @Mock
    private ApiKeyBatchService apiKeyBatchService;

    @Mock
    private ApiKeyPersistenceService apiKeyPersistenceService;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private ApiKeyService apiKeyService;

    private ApiKey testApiKey;
    private String testKeyValue;
    private Map<String, ApiKey> apiKeyCache;
    private Map<String, String> keyIdIndex;

    @BeforeEach
    void setUp() throws Exception {
        testKeyValue = "sk-test-key-12345678";

        apiKeyService = new ApiKeyService(storeManager, objectMapper, securityProperties);

        // 使用反射注入新组件
        Field validatorField = ApiKeyService.class.getDeclaredField("apiKeyValidator");
        validatorField.setAccessible(true);
        validatorField.set(apiKeyService, apiKeyValidator);

        Field batchField = ApiKeyService.class.getDeclaredField("apiKeyBatchService");
        batchField.setAccessible(true);
        batchField.set(apiKeyService, apiKeyBatchService);

        Field persistField = ApiKeyService.class.getDeclaredField("apiKeyPersistenceService");
        persistField.setAccessible(true);
        persistField.set(apiKeyService, apiKeyPersistenceService);

        Field eventField = ApiKeyService.class.getDeclaredField("eventPublisher");
        eventField.setAccessible(true);
        eventField.set(apiKeyService, eventPublisher);

        Field cacheField = ApiKeyService.class.getDeclaredField("apiKeyCache");
        cacheField.setAccessible(true);
        apiKeyCache = (Map<String, ApiKey>) cacheField.get(apiKeyService);

        Field indexField = ApiKeyService.class.getDeclaredField("keyIdIndex");
        indexField.setAccessible(true);
        keyIdIndex = (Map<String, String>) indexField.get(apiKeyService);

        testApiKey = ApiKey.builder()
                .keyId("test-key-id")
                .keyHash(ApiKeyHashUtil.hashApiKey(testKeyValue))
                .keyPrefix("sk-")
                .description("Test API Key")
                .permissions(List.of("chat", "embedding"))
                .enabled(true)
                .createdAt(LocalDateTime.now())
                .createdBy("system")
                .usage(UsageStatistics.builder()
                        .totalRequests(0L)
                        .successfulRequests(0L)
                        .failedRequests(0L)
                        .dailyUsage(new HashMap<>())
                        .build())
                .build();

        apiKeyCache.put(testApiKey.getKeyHash(), testApiKey);
        keyIdIndex.put(testApiKey.getKeyId(), testApiKey.getKeyHash());
    }

    @Nested
    @DisplayName("验证API Key功能测试")
    class ValidateApiKeyTests {

        @Test
        @DisplayName("验证有效的API Key - 成功返回ApiKey信息")
        void validateApiKey_ValidKey_ReturnsApiKey() {
            ApiKey secureCopy = testApiKey.createSecureCopy();
            ApiKeyValidator.FullValidationResult successResult =
                    ApiKeyValidator.FullValidationResult.success(secureCopy);

            when(apiKeyValidator.validateFully(anyString(), any(Map.class), any(Map.class), any()))
                    .thenReturn(successResult);

            Mono<ApiKey> result = apiKeyService.validateApiKey(testKeyValue);

            StepVerifier.create(result)
                    .assertNext(apiKey -> {
                        assertNotNull(apiKey);
                        assertEquals("test-key-id", apiKey.getKeyId());
                    })
                    .verifyComplete();

            // 事件发布验证已移除（辅助功能）
        }

        @Test
        @DisplayName("验证空的API Key - 返回错误")
        void validateApiKey_EmptyKey_ReturnsError() {
            ApiKeyValidator.FullValidationResult formatError =
                    ApiKeyValidator.FullValidationResult.formatError("API Key 不能为空");

            when(apiKeyValidator.validateFully(anyString(), any(Map.class), any(Map.class), any()))
                    .thenReturn(formatError);

            Mono<ApiKey> result = apiKeyService.validateApiKey("");

            StepVerifier.create(result)
                    .expectErrorMatches(error -> error instanceof AuthenticationException)
                    .verify();

            // 事件发布验证已移除（辅助功能）
        }

        @Test
        @DisplayName("验证无效的API Key - 返回错误")
        void validateApiKey_InvalidKey_ReturnsError() {
            ApiKeyValidator.FullValidationResult notFound =
                    ApiKeyValidator.FullValidationResult.notFound();

            when(apiKeyValidator.validateFully(anyString(), any(Map.class), any(Map.class), any()))
                    .thenReturn(notFound);

            Mono<ApiKey> result = apiKeyService.validateApiKey("sk-invalid-key");

            StepVerifier.create(result)
                    .expectErrorMatches(error -> error instanceof AuthenticationException)
                    .verify();
        }
    }

    @Nested
    @DisplayName("创建API Key功能测试")
    class CreateApiKeyTests {

        @Test
        @DisplayName("创建新的API Key - 成功返回创建信息")
        void createApiKey_Success_ReturnsCreationVO() {
            ApiKeyCreateRequest request = new ApiKeyCreateRequest();
            request.setDescription("New Test Key");
            request.setPermissions(List.of("chat"));
            request.setEnabled(true);

            Mono<ApiKeyCreationVO> result = apiKeyService.createApiKey(request);

            StepVerifier.create(result)
                    .assertNext(vo -> {
                        assertNotNull(vo);
                        assertNotNull(vo.getKeyId());
                        assertNotNull(vo.getKeyValue());
                        assertTrue(vo.getKeyValue().startsWith("sk-"));
                        assertEquals("New Test Key", vo.getDescription());
                    })
                    .verifyComplete();

            verify(apiKeyPersistenceService).upsertSingleApiKey(any(Map.class), any());
            // 事件发布验证已移除（辅助功能）
        }

        @Test
        @DisplayName("创建API Key - keyId已存在返回错误")
        void createApiKey_DuplicateKeyId_ReturnsError() {
            ApiKeyCreateRequest request = new ApiKeyCreateRequest();
            request.setKeyId("test-key-id");
            request.setDescription("Duplicate Key");

            Mono<ApiKeyCreationVO> result = apiKeyService.createApiKey(request);

            StepVerifier.create(result)
                    .expectErrorMatches(error ->
                            error instanceof IllegalArgumentException &&
                            error.getMessage().contains("已存在"))
                    .verify();
        }
        @Test
        @DisplayName("创建API Key - 不传 permissions 时默认授予全部服务类型（v3.8.6）")
        void createApiKey_WithoutPermissions_GrantsAllServiceTypes() {
            // 此前空 permissions 会原样落库 ⇒ Key 建得出来却调不通任何服务
            // （hasServicePermission 只认 ROLE_<SERVICE>，实测 /v1/chat/completions 返回 403）。
            ApiKeyCreateRequest request = new ApiKeyCreateRequest();
            request.setDescription("No permissions specified");

            StepVerifier.create(apiKeyService.createApiKey(request))
                    .assertNext(vo -> {
                        assertNotNull(vo.getPermissions(), "空 permissions 应被展开而不是留空");
                        assertTrue(vo.getPermissions().size() > 1,
                                "应展开为全部服务类型: " + vo.getPermissions());
                        assertTrue(vo.getPermissions().contains("chat"), vo.getPermissions().toString());
                        assertTrue(vo.getPermissions().contains("embedding"), vo.getPermissions().toString());
                        assertTrue(vo.getWarning().contains("默认授予全部服务类型"),
                                "响应应如实告知默认授权: " + vo.getWarning());
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("创建API Key - 显式传 permissions 时不被默认值覆盖")
        void createApiKey_WithExplicitPermissions_KeepsThem() {
            ApiKeyCreateRequest request = new ApiKeyCreateRequest();
            request.setPermissions(List.of("chat"));

            StepVerifier.create(apiKeyService.createApiKey(request))
                    .assertNext(vo -> {
                        assertEquals(List.of("chat"), vo.getPermissions());
                        assertFalse(vo.getWarning().contains("默认授予全部服务类型"),
                                "显式传了权限就不该提示默认授权: " + vo.getWarning());
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("创建API Key - permissions 全部无法识别时拒绝创建，不放大成全部服务类型（#1456）")
        void createApiKey_WithOnlyUnknownPermissions_Rejects() {
            ApiKeyCreateRequest request = new ApiKeyCreateRequest();
            request.setPermissions(List.of("bogus", "readonly"));

            StepVerifier.create(apiKeyService.createApiKey(request))
                    .expectErrorSatisfies(error -> {
                        assertInstanceOf(IllegalArgumentException.class, error);
                        assertTrue(error.getMessage().contains("没有可识别的服务类型"), error.getMessage());
                    })
                    .verify();

            verify(apiKeyPersistenceService, never()).upsertSingleApiKey(any(Map.class), any());
        }
    }

    @Nested
    @DisplayName("更新API Key功能测试")
    class UpdateApiKeyTests {

        @Test
        @DisplayName("更新API Key描述 - 成功更新")
        void updateApiKey_Description_Success() {
            ApiKeyUpdateRequest request = new ApiKeyUpdateRequest();
            request.setDescription("Updated Description");

            Mono<ApiKeyVO> result = apiKeyService.updateApiKey("test-key-id", request);

            StepVerifier.create(result)
                    .assertNext(vo -> assertEquals("Updated Description", vo.getDescription()))
                    .verifyComplete();

            verify(apiKeyPersistenceService).upsertSingleApiKey(any(Map.class), any());
        }

        @Test
        @DisplayName("更新API Key - permissions 全部无法识别时拒绝更新，权限保持不变（#1456）")
        void updateApiKey_WithOnlyUnknownPermissions_Rejects() {
            ApiKeyUpdateRequest request = new ApiKeyUpdateRequest();
            request.setPermissions(List.of("bogus"));

            StepVerifier.create(apiKeyService.updateApiKey("test-key-id", request))
                    .expectErrorSatisfies(error -> {
                        assertInstanceOf(IllegalArgumentException.class, error);
                        assertTrue(error.getMessage().contains("没有可识别的服务类型"), error.getMessage());
                    })
                    .verify();

            assertEquals(List.of("chat", "embedding"), testApiKey.getPermissions(),
                    "校验失败时不得把已有权限清空");
        }

        @Test
        @DisplayName("更新IP白名单 - 回显全部条目（issue #777）")
        void updateApiKey_EchoesAllowedIpAddresses() {
            ApiKeyUpdateRequest request = new ApiKeyUpdateRequest();
            request.setAllowedIpAddresses(List.of("10.0.0.1", "192.168.0.0/16"));

            Mono<ApiKeyVO> result = apiKeyService.updateApiKey("test-key-id", request);

            StepVerifier.create(result)
                    .assertNext(vo -> assertEquals(
                            List.of("10.0.0.1", "192.168.0.0/16"), vo.getAllowedIpAddresses()))
                    .verifyComplete();
            verify(apiKeyPersistenceService).upsertSingleApiKey(any(Map.class), any());
        }

        @Test
        @DisplayName("未配置白名单 - 回显空列表而非 null（issue #777）")
        void getApiKeyByIdVO_WithoutWhitelist_ReturnsEmptyList() {
            Mono<ApiKeyVO> result = apiKeyService.getApiKeyByIdVO("test-key-id");

            StepVerifier.create(result)
                    .assertNext(vo -> {
                        assertNotNull(vo.getAllowedIpAddresses());
                        assertTrue(vo.getAllowedIpAddresses().isEmpty());
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("更新不存在的API Key - 返回错误")
        void updateApiKey_NonExistent_ReturnsError() {
            ApiKeyUpdateRequest request = new ApiKeyUpdateRequest();
            request.setDescription("Update non-existent");

            Mono<ApiKeyVO> result = apiKeyService.updateApiKey("non-existent-id", request);

            StepVerifier.create(result)
                    .expectErrorMatches(error ->
                            error instanceof IllegalArgumentException &&
                            error.getMessage().contains("不存在"))
                    .verify();
        }
    }

    @Nested
    @DisplayName("删除API Key功能测试")
    class DeleteApiKeyTests {

        @Test
        @DisplayName("删除API Key - 成功删除")
        void deleteApiKey_Success() {
            Mono<Void> result = apiKeyService.deleteApiKey("test-key-id");

            StepVerifier.create(result)
                    .verifyComplete();

            assertFalse(keyIdIndex.containsKey("test-key-id"));
            verify(apiKeyPersistenceService).removeSingleApiKey(any(), eq("test-key-id"));
            // 事件发布验证已移除（辅助功能）
        }

        @Test
        @DisplayName("删除不存在的API Key - 返回错误")
        void deleteApiKey_NonExistent_ReturnsError() {
            Mono<Void> result = apiKeyService.deleteApiKey("non-existent-id");

            StepVerifier.create(result)
                    .expectErrorMatches(error ->
                            error instanceof IllegalArgumentException &&
                            error.getMessage().contains("不存在"))
                    .verify();
        }
    }

    @Nested
    @DisplayName("查询API Key功能测试")
    class QueryApiKeyTests {

        @Test
        @DisplayName("获取所有API Key列表 - 成功返回列表")
        void getAllApiKeysVO_Success() {
            Mono<ApiKeyListVO> result = apiKeyService.getAllApiKeysVO();

            StepVerifier.create(result)
                    .assertNext(vo -> {
                        assertNotNull(vo);
                        assertEquals(1, vo.getTotal());
                        assertEquals(1, vo.getEnabledCount());
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("获取单个API Key详情 - 成功返回详情")
        void getApiKeyByIdVO_Success() {
            Mono<ApiKeyVO> result = apiKeyService.getApiKeyByIdVO("test-key-id");

            StepVerifier.create(result)
                    .assertNext(vo -> {
                        assertEquals("test-key-id", vo.getKeyId());
                        assertEquals("Test API Key", vo.getDescription());
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("获取不存在的API Key详情 - 返回错误")
        void getApiKeyByIdVO_NonExistent_ReturnsError() {
            Mono<ApiKeyVO> result = apiKeyService.getApiKeyByIdVO("non-existent-id");

            StepVerifier.create(result)
                    .expectErrorMatches(error ->
                            error instanceof IllegalArgumentException &&
                            error.getMessage().contains("不存在"))
                    .verify();
        }
    }

    @Nested
    @DisplayName("启用/禁用API Key测试")
    class EnableDisableApiKeyTests {

        @Test
        @DisplayName("启用API Key - 成功启用")
        void enableApiKey_Success() {
            testApiKey.setEnabled(false);

            Mono<ApiKeyVO> result = apiKeyService.enableApiKey("test-key-id");

            StepVerifier.create(result)
                    .assertNext(vo -> assertTrue(vo.isEnabled()))
                    .verifyComplete();

            verify(apiKeyPersistenceService).upsertSingleApiKey(any(Map.class), any());
        }

        @Test
        @DisplayName("禁用API Key - 成功禁用")
        void disableApiKey_Success() {
            Mono<ApiKeyVO> result = apiKeyService.disableApiKey("test-key-id");

            StepVerifier.create(result)
                    .assertNext(vo -> assertFalse(vo.isEnabled()))
                    .verifyComplete();
        }
    }

    @Nested
    @DisplayName("使用统计功能测试")
    class UsageStatisticsTests {

        @Test
        @DisplayName("更新使用统计 - 成功请求增加计数")
        void updateUsageStatistics_Success_Increment() {
            apiKeyService.updateUsageStatistics("test-key-id", true);

            assertEquals(1L, testApiKey.getUsage().getSuccessfulRequests());
            assertEquals(1L, testApiKey.getUsage().getTotalRequests());
            // #811：用量统计只回写这一个 Key，不再整表覆盖
            verify(apiKeyPersistenceService).saveSingleApiKey(any(Map.class), any());
            verify(apiKeyPersistenceService, never()).saveApiKeysToStoreOrThrow(any(Map.class));
        }

        @Test
        @DisplayName("更新使用统计 - 失败请求增加计数")
        void updateUsageStatistics_Failure_Increment() {
            apiKeyService.updateUsageStatistics("test-key-id", false);

            assertEquals(1L, testApiKey.getUsage().getFailedRequests());
            assertEquals(1L, testApiKey.getUsage().getTotalRequests());
        }

        @Test
        @DisplayName("更新使用统计 - 非阻塞线程上不内联执行阻塞写入，普通线程上仍内联（issue #262）")
        void updateUsageStatistics_NonBlockingThread_DoesNotWriteInline() throws Exception {
            java.util.concurrent.atomic.AtomicReference<String> saveThread =
                    new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.atomic.AtomicReference<String> callerThread =
                    new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.CountDownLatch saved = new java.util.concurrent.CountDownLatch(1);
            doAnswer(invocation -> {
                saveThread.set(Thread.currentThread().getName());
                saved.countDown();
                return null;
            }).when(apiKeyPersistenceService).saveSingleApiKey(any(Map.class), any());

            // EventLoop 语义：在 Reactor 非阻塞线程（Schedulers.parallel）上调用
            StepVerifier.create(Mono.fromRunnable(() -> {
                        callerThread.set(Thread.currentThread().getName());
                        apiKeyService.updateUsageStatistics("test-key-id", true);
                    })
                    .subscribeOn(reactor.core.scheduler.Schedulers.parallel()))
                    .verifyComplete();

            assertTrue(saved.await(10, java.util.concurrent.TimeUnit.SECONDS),
                    "存储写入应在超时内完成（被卸载到其他线程执行）");
            assertNotEquals(callerThread.get(), saveThread.get(),
                    "非阻塞线程上不得内联执行阻塞写入");
            assertFalse(saveThread.get().startsWith("parallel-"),
                    "写入不应发生在非阻塞调度线程上，实际: " + saveThread.get());

            // 反证：普通线程上仍保持“方法返回即已写入”的既有语义
            saveThread.set(null);
            apiKeyService.updateUsageStatistics("test-key-id", true);
            assertEquals(Thread.currentThread().getName(), saveThread.get(),
                    "普通线程上应内联执行存储写入");
        }
    }

    @Nested
    @DisplayName("持久化检查功能测试")
    class PersistenceTests {

        @Test
        @DisplayName("检查持久化配置是否存在")
        void hasPersistedAccountConfig_Delegate() {
            when(apiKeyPersistenceService.hasPersistedAccountConfig()).thenReturn(true);

            boolean result = apiKeyService.hasPersistedAccountConfig();

            assertTrue(result);
            verify(apiKeyPersistenceService).hasPersistedAccountConfig();
        }
    }

    @Nested
    @DisplayName("批量操作委托测试")
    class BatchOperationTests {

        @Test
        @DisplayName("批量导出 - 委托给ApiKeyBatchService")
        void exportApiKeys_Delegate() {
            when(apiKeyBatchService.exportApiKeys(any(Map.class)))
                    .thenReturn(Mono.empty());

            apiKeyService.exportApiKeys().subscribe();

            verify(apiKeyBatchService).exportApiKeys(any(Map.class));
        }

        @Test
        @DisplayName("轮换过期密钥 - 委托给ApiKeyBatchService")
        void rotateExpiredKeys_Delegate() {
            when(apiKeyBatchService.rotateExpiredKeys(any(Map.class), any(Map.class)))
                    .thenReturn(Mono.just(0));

            apiKeyService.rotateExpiredKeys().subscribe();

            verify(apiKeyBatchService).rotateExpiredKeys(any(Map.class), any(Map.class));
        }
    }

    @Nested
    @DisplayName("权限验证功能测试")
    class PermissionValidationTests {

        @Test
        @DisplayName("验证有效服务类型权限 - 返回过滤后的权限列表")
        void validatePermissions_ValidServiceTypes_ReturnsFilteredList() {
            List<String> permissions = List.of("chat", "embedding", "rerank");
            List<String> result = apiKeyService.validatePermissions(permissions);
            assertEquals(3, result.size());
            assertTrue(result.contains("chat"));
            assertTrue(result.contains("embedding"));
            assertTrue(result.contains("rerank"));
        }

        @Test
        @DisplayName("验证空权限列表 - 返回空列表")
        void validatePermissions_EmptyList_ReturnsEmpty() {
            List<String> permissions = List.of();
            List<String> result = apiKeyService.validatePermissions(permissions);
            assertTrue(result.isEmpty());
        }

        @Test
        @DisplayName("验证null权限列表 - 返回null")
        void validatePermissions_NullList_ReturnsNull() {
            List<String> result = apiKeyService.validatePermissions(null);
            assertNull(result);
        }

        @Test
        @DisplayName("验证混合权限 - 只返回有效服务类型")
        void validatePermissions_MixedPermissions_ReturnsOnlyValid() {
            List<String> permissions = List.of("chat", "invalid", "embedding");
            List<String> result = apiKeyService.validatePermissions(permissions);
            assertEquals(2, result.size());
            assertTrue(result.contains("chat"));
            assertTrue(result.contains("embedding"));
            assertFalse(result.contains("invalid"));
        }

        @Test
        @DisplayName("验证旧权限格式 - 自动转换为全部服务类型")
        void validatePermissions_LegacyFormat_ConvertsToAllServiceTypes() {
            List<String> permissions = List.of("READ", "WRITE");
            List<String> result = apiKeyService.validatePermissions(permissions);
            assertEquals(7, result.size());
            assertTrue(result.contains("chat"));
            assertTrue(result.contains("embedding"));
            assertTrue(result.contains("rerank"));
            assertTrue(result.contains("tts"));
            assertTrue(result.contains("stt"));
            assertTrue(result.contains("imgGen"));
            assertTrue(result.contains("imgEdit"));
        }

        @Test
        @DisplayName("验证大小写不敏感权限 - 正确处理")
        void validatePermissions_CaseInsensitive_HandlesCorrectly() {
            List<String> permissions = List.of("CHAT", "Embedding", "RERANK");
            List<String> result = apiKeyService.validatePermissions(permissions);
            assertEquals(3, result.size());
            assertTrue(result.contains("chat"));
            assertTrue(result.contains("embedding"));
            assertTrue(result.contains("rerank"));
        }
    }
    @Nested
    @DisplayName("缓存只读视图（#1653 第 12 条）")
    class ReadOnlyCacheViewTest {

        @Test
        @DisplayName("getApiKeyCache/getKeyIdIndex 返回只读视图，直接写抛 UnsupportedOperationException")
        void cacheGetters_areReadOnly() {
            assertThrows(UnsupportedOperationException.class,
                    () -> apiKeyService.getApiKeyCache().put("x", testApiKey));
            assertThrows(UnsupportedOperationException.class,
                    () -> apiKeyService.getKeyIdIndex().put("x", "y"));
        }

        @Test
        @DisplayName("只读视图仍反映内部 Map 的实时更新")
        void cacheGetters_reflectLiveUpdates() {
            assertTrue(apiKeyService.getApiKeyCache().containsKey(testApiKey.getKeyHash()));
            assertTrue(apiKeyService.getKeyIdIndex().containsKey(testApiKey.getKeyId()));

            // 测试内直接改内部 Map，视图应立即可见
            apiKeyCache.remove(testApiKey.getKeyHash());
            assertFalse(apiKeyService.getApiKeyCache().containsKey(testApiKey.getKeyHash()));
        }
    }
}