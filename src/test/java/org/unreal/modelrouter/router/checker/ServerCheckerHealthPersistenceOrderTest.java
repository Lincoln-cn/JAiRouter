package org.unreal.modelrouter.router.checker;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.persistence.jpa.entity.ServiceInstanceEntity;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceInstanceRepository;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import java.lang.reflect.Field;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1996：健康状态先落库、再更新内存并触发 SSE 通知。
 *
 * <p>若顺序反过来，{@code ServiceStateManager.updateInstanceHealthStatus} 会在
 * {@code HealthStatusSseController.notifyHealthStatusChange} 里同步读数据库生成快照，
 * 此时数据库还是旧状态，客户端会收到一条「新事件 + 旧状态」的矛盾快照。</p>
 */
@ExtendWith(MockitoExtension.class)
class ServerCheckerHealthPersistenceOrderTest {

    private ServerChecker serverChecker;

    @Mock
    private ModelServiceRegistry modelServiceRegistry;

    @Mock
    private ServiceStateManager serviceStateManager;

    @Mock
    private ServiceInstanceRepository repository;

    @BeforeEach
    void setUp() throws Exception {
        final HealthCheckProperties properties = new HealthCheckProperties();
        properties.setTimeoutMs(300);
        properties.setMode(HealthCheckProperties.Mode.TCP);
        serverChecker = new ServerChecker(modelServiceRegistry, serviceStateManager, properties);
        final Field field = ServerChecker.class.getDeclaredField("serviceInstanceRepository");
        field.setAccessible(true);
        field.set(serverChecker, repository);
    }

    @Test
    @DisplayName("1996-001: 探活成功时先写库（HEALTHY）再通知状态变更")
    void persistsHealthyStatusBeforeNotifying() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            final String baseUrl = "http://127.0.0.1:" + socket.getLocalPort();
            final ServiceInstanceEntity entity = entity("inst-1", baseUrl, "UNHEALTHY");
            when(repository.findByInstanceId("inst-1")).thenReturn(Optional.of(entity));

            final ModelRouterProperties.ModelInstance instance = instance("qwen3:4b", baseUrl, "inst-1");
            stubRegistry(instance);

            serverChecker.runHealthCheckBatch();

            final InOrder order = inOrder(repository, serviceStateManager);
            order.verify(repository).save(same(entity));
            order.verify(serviceStateManager).updateInstanceHealthStatus(eq("chat"), same(instance), eq(true));
            org.junit.jupiter.api.Assertions.assertEquals("HEALTHY", entity.getHealthStatus());
        }
    }

    @Test
    @DisplayName("1996-002: 探活失败时先写库（UNHEALTHY）再通知状态变更")
    void persistsUnhealthyStatusBeforeNotifying() throws Exception {
        final int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        final String baseUrl = "http://127.0.0.1:" + port;
        final ServiceInstanceEntity entity = entity("inst-1", baseUrl, "HEALTHY");
        when(repository.findByInstanceId("inst-1")).thenReturn(Optional.of(entity));

        final ModelRouterProperties.ModelInstance instance = instance("qwen3:4b", baseUrl, "inst-1");
        stubRegistry(instance);

        serverChecker.runHealthCheckBatch();

        final InOrder order = inOrder(repository, serviceStateManager);
        order.verify(repository).save(same(entity));
        order.verify(serviceStateManager).updateInstanceHealthStatus(eq("chat"), same(instance), eq(false));
        org.junit.jupiter.api.Assertions.assertEquals("UNHEALTHY", entity.getHealthStatus());
    }

    private void stubRegistry(final ModelRouterProperties.ModelInstance instance) {
        final Map<ModelServiceRegistry.ServiceType, List<ModelRouterProperties.ModelInstance>> registry =
                new HashMap<>();
        registry.put(ModelServiceRegistry.ServiceType.chat, new ArrayList<>(List.of(instance)));
        when(modelServiceRegistry.getAllInstances()).thenReturn(registry);
        when(serviceStateManager.isInstanceHealthy(anyString(), any())).thenReturn(true);
    }

    private static ServiceInstanceEntity entity(final String instanceId, final String baseUrl,
                                                final String healthStatus) {
        final ServiceInstanceEntity entity = new ServiceInstanceEntity();
        entity.setInstanceName("qwen3:4b");
        entity.setInstanceId(instanceId);
        entity.setBaseUrl(baseUrl);
        entity.setHealthStatus(healthStatus);
        return entity;
    }

    private static ModelRouterProperties.ModelInstance instance(final String name, final String baseUrl,
                                                                 final String instanceId) {
        final ModelRouterProperties.ModelInstance instance = new ModelRouterProperties.ModelInstance();
        instance.setName(name);
        instance.setBaseUrl(baseUrl);
        instance.setPath("/v1/chat/completions");
        instance.setInstanceId(instanceId);
        return instance;
    }
}
