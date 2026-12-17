package org.unreal.modelrouter.persistence.jpa;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;
import org.unreal.modelrouter.config.core.helper.ConfigConverterHelper;
import org.unreal.modelrouter.persistence.jpa.entity.ServiceConfigEntity;
import org.unreal.modelrouter.persistence.jpa.entity.ServiceInstanceEntity;
import org.unreal.modelrouter.persistence.jpa.repository.ConfigRepository;
import org.unreal.modelrouter.persistence.jpa.repository.JwtAccountRepository;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceConfigRepository;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceInstanceRepository;
import org.unreal.modelrouter.router.model.ModelRouterProperties;

/**
 * #1951：多副本同时首次启动时，config_data / service_config 的初始化需要并发收敛。
 */
@DisplayName("#1951 首启配置初始化的并发收敛")
class JpaDatabaseInitializerConcurrentBootstrapTest {

    private static final String MODEL_ROUTER_CONFIG_KEY = "model-router-config";

    private ConfigRepository configRepository;
    private ServiceConfigRepository serviceConfigRepository;
    private ServiceInstanceRepository serviceInstanceRepository;
    private JpaDatabaseInitializer initializer;

    @BeforeEach
    void setUp() {
        configRepository = mock(ConfigRepository.class);
        serviceConfigRepository = mock(ServiceConfigRepository.class);
        serviceInstanceRepository = mock(ServiceInstanceRepository.class);
        final ConfigConverterHelper configConverterHelper = mock(ConfigConverterHelper.class);
        final ModelRouterProperties properties = new ModelRouterProperties();
        properties.setServices(Map.of("chat", serviceConfigWithOneInstance()));
        when(configConverterHelper.convertModelRouterPropertiesToMap(any()))
                .thenReturn(new HashMap<>(Map.of("services", Map.of())));
        initializer = new JpaDatabaseInitializer(
                configRepository,
                serviceConfigRepository,
                serviceInstanceRepository,
                mock(JwtAccountRepository.class),
                properties,
                configConverterHelper,
                mock(ApiKeyService.class),
                new SecurityProperties(),
                mock(PasswordEncoder.class),
                new tools.jackson.databind.ObjectMapper(),
                mock(Environment.class));
    }

    @Test
    @DisplayName("1951-001 另一副本已提交 config_data 时，唯一键冲突视为并发已初始化，锁后重查不再重复补写服务配置")
    void concurrentConfigInsertIsConverged() {
        when(configRepository.count()).thenReturn(0L);
        // 首次判空时为 0（胜者还没提交完）；进入行锁后再读时胜者已提交，变为 1。
        when(serviceConfigRepository.count()).thenReturn(0L, 1L);
        when(configRepository.save(any())).thenThrow(new DataIntegrityViolationException("uk_config_data_key_version"));
        when(configRepository.existsByConfigKeyAndVersion(MODEL_ROUTER_CONFIG_KEY, 1)).thenReturn(true);
        final PlatformTransactionManager transactionManager = enableTransactions();

        invokeInitializeModelConfig();

        verify(configRepository).existsByConfigKeyAndVersion(MODEL_ROUTER_CONFIG_KEY, 1);
        verify(configRepository).findLatestForUpdate(MODEL_ROUTER_CONFIG_KEY);
        verify(serviceConfigRepository, times(2)).count();
        verify(serviceConfigRepository, never()).save(any(ServiceConfigEntity.class));
        verify(serviceInstanceRepository, never()).save(any(ServiceInstanceEntity.class));
        verify(transactionManager).commit(any(TransactionStatus.class));
    }

    @Test
    @DisplayName("1951-002 唯一键冲突但记录并不存在时，异常仍然冒泡")
    void nonConcurrentIntegrityFailureStillPropagates() {
        when(configRepository.count()).thenReturn(0L);
        when(serviceConfigRepository.count()).thenReturn(1L);
        when(configRepository.save(any())).thenThrow(new DataIntegrityViolationException("uk_config_data_key_version"));
        when(configRepository.existsByConfigKeyAndVersion(MODEL_ROUTER_CONFIG_KEY, 1)).thenReturn(false);

        assertThrows(DataIntegrityViolationException.class, this::invokeInitializeModelConfig);
    }

    @Test
    @DisplayName("1951-003 配置已存在但服务配置为空时，在事务内加锁、重查后仍补写服务配置")
    void partialBootstrapWritesServiceConfigsInsideLockedTransaction() {
        when(configRepository.count()).thenReturn(1L);
        when(serviceConfigRepository.count()).thenReturn(0L);
        when(serviceConfigRepository.save(any(ServiceConfigEntity.class))).thenAnswer(invocation -> {
            final ServiceConfigEntity entity = invocation.getArgument(0);
            return ServiceConfigEntity.builder()
                    .id(31L)
                    .configKey(entity.getConfigKey())
                    .serviceType(entity.getServiceType())
                    .adapter(entity.getAdapter())
                    .loadBalanceType(entity.getLoadBalanceType())
                    .version(1)
                    .isLatest(true)
                    .build();
        });
        final PlatformTransactionManager transactionManager = enableTransactions();

        invokeInitializeModelConfig();

        verify(configRepository).findLatestForUpdate(MODEL_ROUTER_CONFIG_KEY);
        verify(serviceConfigRepository, times(2)).count();
        verify(serviceConfigRepository, times(1)).save(any(ServiceConfigEntity.class));
        verify(serviceInstanceRepository, times(1)).save(any(ServiceInstanceEntity.class));
        verify(transactionManager).commit(any(TransactionStatus.class));
    }

    private PlatformTransactionManager enableTransactions() {
        final PlatformTransactionManager transactionManager = mock(PlatformTransactionManager.class);
        when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(mock(TransactionStatus.class));
        initializer.setTransactionManager(transactionManager);
        return transactionManager;
    }

    private void invokeInitializeModelConfig() {
        try {
            final Method method = JpaDatabaseInitializer.class.getDeclaredMethod("initializeModelConfig");
            method.setAccessible(true);
            method.invoke(initializer);
        } catch (ReflectiveOperationException e) {
            if (e.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new IllegalStateException("调用 initializeModelConfig 失败", e);
        }
    }

    private static ModelRouterProperties.ServiceConfig serviceConfigWithOneInstance() {
        final ModelRouterProperties.ModelInstance instance = new ModelRouterProperties.ModelInstance();
        instance.setName("qwen3:4b");
        instance.setBaseUrl("http://localhost:11434");
        instance.setPath("/v1/chat/completions");
        final ModelRouterProperties.ServiceConfig serviceConfig = new ModelRouterProperties.ServiceConfig();
        serviceConfig.setInstances(List.of(instance));
        return serviceConfig;
    }
}
