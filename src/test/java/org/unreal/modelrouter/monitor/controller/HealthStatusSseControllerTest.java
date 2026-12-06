package org.unreal.modelrouter.monitor.controller;

import java.util.List;
import java.util.Map;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import org.unreal.modelrouter.persistence.jpa.entity.ServiceConfigEntity;
import org.unreal.modelrouter.persistence.jpa.entity.ServiceInstanceEntity;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.unreal.modelrouter.monitor.monitoring.metrics.SseConnectionMetrics;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceConfigRepository;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceInstanceRepository;
import org.unreal.modelrouter.router.checker.ServiceStateManager;

import org.junit.jupiter.api.BeforeEach;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.junit.jupiter.api.Assertions.*;

/**
 * HealthStatusSseController 单元测试
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class HealthStatusSseControllerTest {

    @Mock
    private ServiceStateManager serviceStateManager;

    @Mock
    private ServiceInstanceRepository serviceInstanceRepository;

    @Mock
    private ServiceConfigRepository serviceConfigRepository;

    @Mock
    private SseConnectionMetrics sseConnectionMetrics;

    @BeforeEach
    void setUpMetrics() {
        // track 只做计数包装，测试里让它原样透传
        when(sseConnectionMetrics.track(any(), anyString()))
                .thenAnswer(invocation -> invocation.getArgument(0));
    }

    @InjectMocks
    private HealthStatusSseController controller;

    @Nested
    @DisplayName("SSE 流测试")
    class StreamHealthStatusTests {

        @Test
        @DisplayName("SSE 流正常创建")
        void streamCreatesSuccessfully() {
            // 验证 SSE 流可以被创建
            var flux = controller.streamHealthStatus();
            assertNotNull(flux);
        }

        @Test
        @DisplayName("SSE 流非空")
        void streamIsNotNull() {
            var flux = controller.streamHealthStatus();
            assertNotNull(flux, "SSE 流不应为 null");
        }
    }

    @Nested
    @DisplayName("健康状态变化通知测试")
    class NotifyHealthStatusChangeTests {

        @Test
        @DisplayName("主动推送更新成功")
        void notifySuccess() {
            // 先触发 SSE 流初始化
            controller.streamHealthStatus();

            // 触发通知（不应抛出异常）
            assertDoesNotThrow(() -> controller.notifyHealthStatusChange());
        }

        @Test
        @DisplayName("多次通知不会抛出异常")
        void multipleNotificationsSucceed() {
            controller.streamHealthStatus();
            
            assertDoesNotThrow(() -> {
                controller.notifyHealthStatusChange();
                controller.notifyHealthStatusChange();
            });
        }
    }

    @Nested
    @DisplayName("#1534 快照查询面")
    class SnapshotQueryTests {

        @Test
        @DisplayName("#1534: 只按实例的服务配置 ID 批量取类型，不再整表扫 service_config")
        void snapshotDoesNotScanServiceConfigTable() {
            ServiceInstanceEntity instance = mock(ServiceInstanceEntity.class);
            when(instance.getServiceConfigId()).thenReturn(10L);
            when(instance.getInstanceId()).thenReturn("inst-1");
            when(instance.getInstanceName()).thenReturn("inst-1");
            when(instance.getHealthStatus()).thenReturn("HEALTHY");
            when(serviceInstanceRepository.findAll()).thenReturn(List.of(instance));

            ServiceConfigEntity config = mock(ServiceConfigEntity.class);
            when(config.getId()).thenReturn(10L);
            when(config.getServiceType()).thenReturn("chat");
            when(serviceConfigRepository.findAllById(any())).thenReturn(List.of(config));

            Map<String, Object> data = controller.generateHealthStatusData();

            assertTrue(data.containsKey("instanceHealth"));
            verify(serviceConfigRepository).findAllById(any());
            verify(serviceConfigRepository, never()).findAll();
        }
    }
}
