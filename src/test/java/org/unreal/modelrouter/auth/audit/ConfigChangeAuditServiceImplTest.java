/**
 * issue #1343 配套测试：配置变更审计的落库内容与失败隔离。
 */
package org.unreal.modelrouter.auth.audit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.MDC;
import org.unreal.modelrouter.common.util.JacksonHelper;
import org.unreal.modelrouter.common.filter.RequestIdWebFilter;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ConfigChangeAuditServiceImpl} 的落库契约（issue #1343）。
 *
 * <p>三条底线：改动前后值都落库、敏感值不落原文、审计失败只 warn 不外抛。</p>
 */
@ExtendWith(MockitoExtension.class)
class ConfigChangeAuditServiceImplTest {

    @Mock
    private ConfigChangeAuditRepository auditRepository;

    private ConfigChangeAuditServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new ConfigChangeAuditServiceImpl(auditRepository, JacksonHelper.getObjectMapper());
    }

    @AfterEach
    void clearMdc() {
        MDC.remove(RequestIdWebFilter.MDC_TRACE_ID_KEY);
    }

    private ConfigChangeAuditEntity captured() {
        final ArgumentCaptor<ConfigChangeAuditEntity> captor = ArgumentCaptor.forClass(ConfigChangeAuditEntity.class);
        verify(auditRepository).save(captor.capture());
        return captor.getValue();
    }

    // ==================== 前后值落库 ====================

    @Test
    @DisplayName("#1343: 更新同时落库改动前值与改动后值")
    void updatePersistsBothOldAndNewValues() {
        final Map<String, Object> oldConfig = new LinkedHashMap<>();
        oldConfig.put("adapter", "openai");
        final Map<String, Object> newConfig = new LinkedHashMap<>();
        newConfig.put("adapter", "anthropic");

        service.recordConfigUpdate("chat", "SERVICE_CONFIG", oldConfig, newConfig, "admin", null, null);

        final ConfigChangeAuditEntity entity = captured();
        assertEquals("UPDATE", entity.getOperation());
        assertEquals("chat", entity.getConfigKey());
        assertEquals("SERVICE_CONFIG", entity.getConfigType());
        assertEquals("admin", entity.getOperator());
        assertNotNull(entity.getOldValueJson(), "旧值必须落库，否则无法回答「改了什么」");
        assertNotNull(entity.getNewValueJson(), "新值必须落库");
        assertTrue(entity.getOldValueJson().contains("openai"), "旧值内容缺失：" + entity.getOldValueJson());
        assertTrue(entity.getNewValueJson().contains("anthropic"), "新值内容缺失：" + entity.getNewValueJson());
    }

    @Test
    @DisplayName("#1343: 创建落库新值")
    void creationPersistsNewValue() {
        service.recordConfigCreation("chat", "SERVICE_CONFIG", Map.of("adapter", "openai"), "admin", null, null);

        final ConfigChangeAuditEntity created = captured();
        assertEquals("CREATE", created.getOperation());
        assertTrue(created.getNewValueJson().contains("openai"));
        assertNull(created.getOldValueJson(), "创建没有旧值，不该凭空造一条");
    }

    @Test
    @DisplayName("#1343: 删除落库旧值")
    void deletionPersistsOldValue() {
        service.recordConfigDeletion("chat", "SERVICE_CONFIG", Map.of("adapter", "openai"), "admin", null, null);

        final ConfigChangeAuditEntity deleted = captured();
        assertEquals("DELETE", deleted.getOperation());
        assertTrue(deleted.getOldValueJson().contains("openai"), "删除必须留旧值");
        assertNull(deleted.getNewValueJson());
    }

    // ==================== 敏感值脱敏 ====================

    @Test
    @DisplayName("#1343: 敏感键的值不以原文落库")
    void sensitiveValuesAreMaskedBeforePersist() {
        final Map<String, Object> oldConfig = new LinkedHashMap<>();
        oldConfig.put("password", "SuperSecret123");
        final Map<String, Object> newConfig = new LinkedHashMap<>();
        newConfig.put("password", "AnotherSecret456");

        service.recordConfigUpdate("chat", "SERVICE_CONFIG", oldConfig, newConfig, "admin", null, null);

        final ConfigChangeAuditEntity entity = captured();
        assertFalse(entity.getOldValueJson().contains("SuperSecret123"), "旧口令原文落库：" + entity.getOldValueJson());
        assertFalse(entity.getNewValueJson().contains("AnotherSecret456"), "新口令原文落库：" + entity.getNewValueJson());
        assertTrue(entity.getOldValueJson().contains("***"), "打码痕迹应可见：" + entity.getOldValueJson());
        assertTrue(entity.getNewValueJson().contains("adapter") || entity.getNewValueJson().contains("password"),
                "脱敏后仍要保留配置结构可读");
    }

    // ==================== traceId ====================

    @Test
    @DisplayName("#1343: traceId 取自 MDC")
    void traceIdComesFromMdcWhenPresent() {
        MDC.put(RequestIdWebFilter.MDC_TRACE_ID_KEY, "trace-abc-123");

        service.recordConfigCreation("chat", "SERVICE_CONFIG", Map.of("adapter", "openai"), "admin", null, null);

        assertEquals("trace-abc-123", captured().getTraceId());
    }

    @Test
    @DisplayName("#1343: 无 traceId 时留空，不臆造")
    void traceIdStaysNullWithoutContext() {
        MDC.remove(RequestIdWebFilter.MDC_TRACE_ID_KEY);

        service.recordConfigCreation("chat", "SERVICE_CONFIG", Map.of("adapter", "openai"), "admin", null, null);

        assertNull(captured().getTraceId(), "没有链路上下文时不得凭空生成 traceId");
    }

    // ==================== 失败隔离 ====================

    @Test
    @DisplayName("#1343: 审计写库失败只记 warn，不影响主流程")
    void repositoryFailureDoesNotPropagate() {
        when(auditRepository.save(any())).thenThrow(new RuntimeException("数据库连接已断开"));

        assertDoesNotThrow(() -> service.recordConfigUpdate("chat", "SERVICE_CONFIG",
                Map.of("adapter", "openai"), Map.of("adapter", "anthropic"), "admin", null, null),
                "审计写入失败绝不能把配置写操作拖失败");
    }
}
