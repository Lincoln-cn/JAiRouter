package org.unreal.modelrouter.auth.security.service;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.task.TaskRejectedException;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.auth.security.config.properties.ApiKey;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.config.core.AuditAsyncConfig;
import org.unreal.modelrouter.persistence.store.StoreManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

/**
 * 审计发布失败不得反噬认证路径（#1651）。
 *
 * <p>审计监听器走专用执行器，队列满时 {@code publishEvent} 抛 {@link TaskRejectedException}；
 * 认证结果必须照常返回，同时丢弃要计入 {@code jairouter.audit.dropped}。</p>
 */
@ExtendWith(MockitoExtension.class)
class ApiKeyServiceAuditPublishTest {

    @Mock private StoreManager storeManager;
    @Mock private ApiKeyValidator apiKeyValidator;
    @Mock private ApplicationEventPublisher eventPublisher;

    @Test
    void successfulValidationSurvivesAuditRejectionAndCountsDrop() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ApiKeyService service = new ApiKeyService(storeManager, null, new SecurityProperties());
        ReflectionTestUtils.setField(service, "apiKeyValidator", apiKeyValidator);
        ReflectionTestUtils.setField(service, "eventPublisher", eventPublisher);
        ReflectionTestUtils.setField(service, "meterRegistry", registry);

        ApiKey key = ApiKey.builder().keyId("key-1651").build();
        when(apiKeyValidator.validateFully(anyString(), any(), any(), isNull()))
                .thenReturn(ApiKeyValidator.FullValidationResult.success(key));
        doThrow(new TaskRejectedException("audit queue full")).when(eventPublisher).publishEvent(any());

        ApiKey result = service.validateApiKey("sk-test").block();

        assertThat(result).isSameAs(key);
        assertThat(registry.counter(AuditAsyncConfig.METRIC_DROPPED).count()).isEqualTo(1.0);
    }
}
