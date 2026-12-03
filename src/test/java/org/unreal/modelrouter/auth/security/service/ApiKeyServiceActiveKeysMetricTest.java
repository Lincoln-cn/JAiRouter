package org.unreal.modelrouter.auth.security.service;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.context.ApplicationEventPublisher;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.dto.ApiKeyCreateRequest;
import org.unreal.modelrouter.auth.security.dto.ApiKeyCreationVO;
import tools.jackson.databind.ObjectMapper;
import org.unreal.modelrouter.persistence.store.StoreManager;

import java.lang.reflect.Field;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 「当前有效 API Key 数量」埋点测试（issue #1404）。
 *
 * <p>口径 = 内存缓存 {@code apiKeyCache} 的条目数，即本副本当前能校验通过的 Key 数；
 * 值随创建 / 删除实时变化。这条 gauge 的读者是 {@code /actuator/prometheus} 抓取面
 * （Dashboard 的 {@code activeApiKeys} 读点已在 #1371 移除，见
 * {@code DashboardMetricsController#getSecurityMetrics} 的说明）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ApiKeyService 有效 API Key 数量埋点（#1404）")
class ApiKeyServiceActiveKeysMetricTest {

    private static final String METRIC = "jairouter.security.apikeys.active";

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

    private SimpleMeterRegistry meterRegistry;
    private ApiKeyService apiKeyService;

    @BeforeEach
    void setUp() throws Exception {
        meterRegistry = new SimpleMeterRegistry();
        apiKeyService = new ApiKeyService(storeManager, objectMapper, securityProperties);
        // @Autowired 字段在单测里用反射注入（与 ApiKeyServiceTest 同法）
        inject("apiKeyValidator", apiKeyValidator);
        inject("apiKeyBatchService", apiKeyBatchService);
        inject("apiKeyPersistenceService", apiKeyPersistenceService);
        inject("eventPublisher", eventPublisher);
        inject("meterRegistry", meterRegistry);
        apiKeyService.registerActiveApiKeysMetric();
    }

    @Test
    @DisplayName("gauge 按注册名注册成功，尚无 Key 时为 0")
    void gaugeIsRegisteredAndStartsAtZero() {
        Gauge gauge = meterRegistry.find(METRIC).gauge();

        assertNotNull(gauge, "注册后 find(\"" + METRIC + "\").gauge() 必须非 null");
        assertEquals(0.0, gauge.value(), 0.001, "尚无 API Key 时必须是 0");
    }

    @Test
    @DisplayName("创建两个 Key 后读到 2，删除一个后回落到 1（值随操作变化）")
    void gaugeFollowsKeyCreationAndDeletion() {
        ApiKeyCreationVO first = createKey("第一个 Key");
        createKey("第二个 Key");
        assertEquals(2.0, gaugeValue(), 0.001, "创建两个 Key 后必须读到 2");

        apiKeyService.deleteApiKey(first.getKeyId()).block();
        assertEquals(1.0, gaugeValue(), 0.001, "删除一个 Key 后必须回落到 1");
    }

    @Test
    @DisplayName("删除最后一个 Key 后回到 0（不残留）")
    void gaugeReturnsToZeroAfterLastKeyRemoved() {
        ApiKeyCreationVO only = createKey("唯一 Key");
        assertEquals(1.0, gaugeValue(), 0.001);

        apiKeyService.deleteApiKey(only.getKeyId()).block();
        assertEquals(0.0, gaugeValue(), 0.001, "全部删除后必须回到 0");
    }

    // ======== 工具方法 ========

    private ApiKeyCreationVO createKey(String description) {
        ApiKeyCreateRequest request = new ApiKeyCreateRequest();
        request.setDescription(description);
        request.setPermissions(List.of("chat"));
        request.setEnabled(true);
        return apiKeyService.createApiKey(request).block();
    }

    private double gaugeValue() {
        Gauge gauge = meterRegistry.find(METRIC).gauge();
        assertNotNull(gauge, "gauge 必须已注册");
        return gauge.value();
    }

    private void inject(String fieldName, Object value) throws Exception {
        Field field = ApiKeyService.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(apiKeyService, value);
    }
}
