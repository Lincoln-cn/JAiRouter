/**
 * issue #1343 配套测试：配置创建/删除写操作必须带改动前后值写审计。
 */
package org.unreal.modelrouter.config.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.auth.audit.ConfigChangeAuditService;
import org.unreal.modelrouter.config.core.manager.ConfigVersionManager;
import org.unreal.modelrouter.config.core.dto.ServiceConfiguration;
import org.unreal.modelrouter.config.sync.converter.ServiceConfigConverter;
import org.unreal.modelrouter.config.sync.merger.ConfigMerger;
import org.unreal.modelrouter.config.sync.repository.StoreConfigRepository;
import org.unreal.modelrouter.config.sync.validator.ServiceConfigValidator;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceConfigRepository;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ServiceConfigManager} 的审计接线（issue #1343）。
 *
 * <p>创建必须带改动后值、删除必须带改动前值（删除后配置不可恢复，旧值是唯一凭据）；
 * 审计自身失败时配置写入必须照常完成。</p>
 */
@ExtendWith(MockitoExtension.class)
class ServiceConfigManagerConfigAuditTest {

    private static final String SERVICE_TYPE = "chat";

    @Mock
    private ServiceConfigValidator validator;
    @Mock
    private ConfigMerger merger;
    @Mock
    private ServiceConfigConverter converter;
    @Mock
    private StoreConfigRepository configRepository;
    @Mock
    private ServiceConfigRepository jpaRepository;
    @Mock
    private ModelServiceRegistry modelServiceRegistry;
    @Mock
    private ConfigChangeAuditService configChangeAuditService;
    @Mock
    private ConfigVersionManager configVersionManager;

    private ServiceConfigManager manager;

    @BeforeEach
    void setUp() {
        manager = new ServiceConfigManager(validator, merger, converter, configRepository, jpaRepository,
                modelServiceRegistry, configChangeAuditService, configVersionManager);
    }

    @Test
    @DisplayName("#1343: 创建配置记录改动后值")
    void createServiceRecordsNewValue() {
        final ServiceConfiguration config = ServiceConfiguration.defaultConfig();

        manager.createService(SERVICE_TYPE, config, null, null);

        final ArgumentCaptor<Map<String, Object>> valueCaptor = ArgumentCaptor.forClass(Map.class);
        verify(configChangeAuditService).recordConfigCreation(eq(SERVICE_TYPE), eq("SERVICE_CONFIG"),
                valueCaptor.capture(), anyString(), any(), any());
        assertNotNull(valueCaptor.getValue(), "创建必须把改动后值交给审计");
        assertTrue(valueCaptor.getValue().containsKey("adapter"),
                "改动后值应是配置快照而非请求体：" + valueCaptor.getValue());
    }

    @Test
    @DisplayName("#1343: 删除配置记录改动前值")
    void deleteServiceRecordsOldValue() {
        final ServiceConfiguration existing = ServiceConfiguration.defaultConfig();
        when(configRepository.findById(SERVICE_TYPE)).thenReturn(Optional.of(existing));

        manager.deleteService(SERVICE_TYPE, null, null);

        final ArgumentCaptor<Map<String, Object>> valueCaptor = ArgumentCaptor.forClass(Map.class);
        verify(configChangeAuditService).recordConfigDeletion(eq(SERVICE_TYPE), eq("SERVICE_CONFIG"),
                valueCaptor.capture(), anyString(), any(), any());
        assertNotNull(valueCaptor.getValue(), "删除必须把改动前值交给审计，否则旧配置无从追溯");
        assertTrue(valueCaptor.getValue().containsKey("adapter"), "改动前值应是被删配置的快照");
    }

    @Test
    @DisplayName("#1343: 审计抛异常不影响创建配置")
    void auditFailureDoesNotBreakCreate() {
        doThrow(new RuntimeException("审计存储不可用"))
                .when(configChangeAuditService).recordConfigCreation(anyString(), anyString(), any(), any(), any(), any());

        assertDoesNotThrow(() -> manager.createService(SERVICE_TYPE, ServiceConfiguration.defaultConfig(), null, null),
                "审计失败不得拖垮配置写入");
        verify(configRepository).save(eq(SERVICE_TYPE), any());
    }

    @Test
    @DisplayName("#1343: 审计抛异常不影响删除配置")
    void auditFailureDoesNotBreakDelete() {
        when(configRepository.findById(SERVICE_TYPE)).thenReturn(Optional.of(ServiceConfiguration.defaultConfig()));
        doThrow(new RuntimeException("审计存储不可用"))
                .when(configChangeAuditService).recordConfigDeletion(anyString(), anyString(), any(), any(), any(), any());

        assertDoesNotThrow(() -> manager.deleteService(SERVICE_TYPE, null, null));
        verify(configRepository).delete(SERVICE_TYPE);
    }
}
