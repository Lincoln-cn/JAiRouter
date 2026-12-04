/**
 * issue #1433 配套测试：配置变更审计的 operator_ip 与 reason 取自请求上下文，不再恒为 null。
 */
package org.unreal.modelrouter.config.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.unreal.modelrouter.auth.audit.ConfigChangeAuditService;
import org.unreal.modelrouter.config.core.ConfigurationService;
import org.unreal.modelrouter.config.core.ConfigurationValidator;
import org.unreal.modelrouter.config.core.ServiceConfigManager;
import org.unreal.modelrouter.config.core.dto.ServiceConfiguration;
import org.unreal.modelrouter.config.core.manager.ConfigVersionManager;
import org.unreal.modelrouter.config.dto.UpdateServiceConfigRequest;
import org.unreal.modelrouter.config.sync.converter.ServiceConfigConverter;
import org.unreal.modelrouter.config.sync.merger.ConfigMerger;
import org.unreal.modelrouter.config.sync.repository.StoreConfigRepository;
import org.unreal.modelrouter.config.sync.validator.ServiceConfigValidator;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceConfigRepository;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import java.net.InetSocketAddress;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ServiceTypeController} 的三个写入口把请求上下文逐层传给配置变更审计（issue #1433）。
 *
 * <p>operator_ip 走 {@code ClientIpResolver}（#151 口径：默认不信任 X-Forwarded-*，只有显式配置的
 * 受信代理才取转发头）；reason 取自 {@code X-Change-Reason} 头，不存在时如实记 null，不写死假值。</p>
 */
@ExtendWith(MockitoExtension.class)
class ConfigChangeAuditOperatorContextTest {

    private static final String SERVICE_TYPE = "chat";
    private static final String CHANGE_REASON = "ops-review-1433";
    private static final String CLIENT_IP = "203.0.113.9";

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
    @Mock
    private ConfigurationService configurationService;
    @Mock
    private ConfigurationValidator configurationValidator;

    private ServiceTypeController controller;

    @BeforeEach
    void setUp() {
        final ServiceConfigManager manager = new ServiceConfigManager(validator, merger, converter,
                configRepository, jpaRepository, modelServiceRegistry, configChangeAuditService,
                configVersionManager);
        controller = new ServiceTypeController(configurationService, manager, configurationValidator);
    }

    @Test
    @DisplayName("#1433: 创建写审计行时 operator_ip 取客户端地址、reason 取 X-Change-Reason 头")
    void createAuditCarriesOperatorIpAndChangeReason() {
        when(configurationValidator.isValidServiceType(SERVICE_TYPE)).thenReturn(true);

        controller.createService(SERVICE_TYPE, Map.of("adapter", "openai"), requestWithChangeReason());

        final ArgumentCaptor<String> ipCaptor = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<String> reasonCaptor = ArgumentCaptor.forClass(String.class);
        verify(configChangeAuditService).recordConfigCreation(eq(SERVICE_TYPE), eq("SERVICE_CONFIG"), any(), any(),
                ipCaptor.capture(), reasonCaptor.capture());
        assertOperatorContext(ipCaptor.getValue(), reasonCaptor.getValue());
    }

    @Test
    @DisplayName("#1433: 删除写审计行时 operator_ip 取客户端地址、reason 取 X-Change-Reason 头")
    void deleteAuditCarriesOperatorIpAndChangeReason() {
        when(configurationValidator.isValidServiceType(SERVICE_TYPE)).thenReturn(true);
        when(configRepository.findById(SERVICE_TYPE)).thenReturn(Optional.of(ServiceConfiguration.defaultConfig()));

        controller.deleteService(SERVICE_TYPE, requestWithChangeReason());

        final ArgumentCaptor<String> ipCaptor = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<String> reasonCaptor = ArgumentCaptor.forClass(String.class);
        verify(configChangeAuditService).recordConfigDeletion(eq(SERVICE_TYPE), eq("SERVICE_CONFIG"), any(), any(),
                ipCaptor.capture(), reasonCaptor.capture());
        assertOperatorContext(ipCaptor.getValue(), reasonCaptor.getValue());
    }

    @Test
    @DisplayName("#1433: 更新入口把客户端地址与 X-Change-Reason 头传给写入口")
    void updatePassesOperatorIpAndChangeReason() {
        when(configurationValidator.isValidServiceType(SERVICE_TYPE)).thenReturn(true);

        controller.updateServiceConfig(SERVICE_TYPE, new UpdateServiceConfigRequest(), requestWithChangeReason());

        verify(configurationService).updateServiceConfigDto(eq(SERVICE_TYPE), any(),
                eq(CLIENT_IP), eq(CHANGE_REASON));
    }

    @Test
    @DisplayName("#1433: 无 X-Change-Reason 头时 reason 如实记 null，operator_ip 仍来自请求")
    void missingChangeReasonFallsBackToNull() {
        when(configurationValidator.isValidServiceType(SERVICE_TYPE)).thenReturn(true);
        final ServerHttpRequest httpRequest = MockServerHttpRequest
                .post("/api/config/type/services/" + SERVICE_TYPE)
                .remoteAddress(new InetSocketAddress(CLIENT_IP, 52011))
                .build();

        controller.createService(SERVICE_TYPE, Map.of("adapter", "openai"), httpRequest);

        final ArgumentCaptor<String> ipCaptor = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<String> reasonCaptor = ArgumentCaptor.forClass(String.class);
        verify(configChangeAuditService).recordConfigCreation(eq(SERVICE_TYPE), eq("SERVICE_CONFIG"), any(), any(),
                ipCaptor.capture(), reasonCaptor.capture());
        assertEquals(CLIENT_IP, ipCaptor.getValue(), "operator_ip 必须是对端地址而非假值");
        assertNull(reasonCaptor.getValue(), "无 X-Change-Reason 头时 reason 应为 null");
    }

    private static ServerHttpRequest requestWithChangeReason() {
        return MockServerHttpRequest
                .post("/api/config/type/services/" + SERVICE_TYPE)
                .header("X-Change-Reason", CHANGE_REASON)
                .remoteAddress(new InetSocketAddress(CLIENT_IP, 52011))
                .build();
    }

    private static void assertOperatorContext(final String operatorIp, final String reason) {
        assertNotNull(operatorIp, "operator_ip 不得为 null");
        assertTrue(!operatorIp.isBlank() && !"unknown".equals(operatorIp),
                "operator_ip 必须解析出真实对端地址：" + operatorIp);
        assertEquals(CHANGE_REASON, reason, "reason 必须等于 X-Change-Reason 头的值");
    }
}
