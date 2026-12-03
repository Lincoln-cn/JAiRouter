/*
 * Copyright (c) 2024-2026 JAI Router
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.unreal.modelrouter.config.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.unreal.modelrouter.common.dto.InstanceCircuitBreakerDTO;
import org.unreal.modelrouter.common.dto.InstanceRateLimitDTO;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.config.core.manager.ConfigVersionManager;
import org.unreal.modelrouter.persistence.jpa.entity.InstanceCircuitBreakerEntity;
import org.unreal.modelrouter.persistence.jpa.entity.InstanceRateLimitEntity;
import org.unreal.modelrouter.persistence.jpa.entity.ServiceConfigEntity;
import org.unreal.modelrouter.persistence.jpa.entity.ServiceInstanceEntity;
import org.unreal.modelrouter.persistence.jpa.repository.InstanceCircuitBreakerRepository;
import org.unreal.modelrouter.persistence.jpa.repository.InstanceRateLimitRepository;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceConfigRepository;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceInstanceRepository;
import org.unreal.modelrouter.router.circuitbreaker.CircuitBreakerManager;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * issue #1364：实例级限流/熔断配置单独保存时必须进入版本流程。
 *
 * <p>原实现的 saveRateLimitConfig / saveCircuitBreakerConfig / deleteRateLimitConfig /
 * deleteCircuitBreakerConfig 只 repository.save + log，不调 saveVersion，
 * 于是热改当下不生效（运行时读 model-router-config 的 instances[].rateLimit/circuitBreaker），
 * 要等下一次实例增删改才被捎带进新版本。</p>
 *
 * <p>行为断言：保存后必须调用 configVersionManager.saveAsNewVersion（分配版本号 + 广播）、
 * 且版本配置里包含新保存的值、并刷新本机运行时；A/B 反证：注释掉 saveVersion 调用后断言必须变红。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ServiceInstanceManager 实例级配置保存进入版本流程（issue #1364）")
class ServiceInstanceManagerVersionWriteTest {

    private static final long INSTANCE_ID = 100L;
    private static final String INSTANCE_UUID = "11111111-2222-3333-4444-555555555555";

    @Mock
    private ServiceInstanceRepository serviceInstanceRepository;

    @Mock
    private InstanceRateLimitRepository rateLimitRepository;

    @Mock
    private InstanceCircuitBreakerRepository circuitBreakerRepository;

    @Mock
    private ServiceConfigRepository serviceConfigRepository;

    @Mock
    private ConfigurationService configurationService;

    @Mock
    private ConfigVersionManager configVersionManager;

    @Mock
    private ModelServiceRegistry modelServiceRegistry;

    @Mock
    private CircuitBreakerManager circuitBreakerManager;

    private ServiceInstanceManager manager;

    @BeforeEach
    void setUp() {
        manager = new ServiceInstanceManager(
                serviceInstanceRepository, rateLimitRepository, circuitBreakerRepository,
                serviceConfigRepository, configurationService, configVersionManager,
                modelServiceRegistry, circuitBreakerManager);

        // buildFullConfigFromDatabase 的最小 mock 链：chat 服务下 1 个实例
        when(configurationService.getAllConfigurations()).thenReturn(new HashMap<>());
        ServiceConfigEntity serviceConfig = ServiceConfigEntity.builder()
                .id(1L)
                .serviceType("chat")
                .adapter("openai")
                .loadBalanceType("round-robin")
                .build();
        when(serviceConfigRepository.findAllByIsLatestTrue()).thenReturn(List.of(serviceConfig));
        ServiceInstanceEntity instance = ServiceInstanceEntity.builder()
                .id(INSTANCE_ID)
                .instanceId(INSTANCE_UUID)
                .instanceName("inst-1")
                .baseUrl("https://api.example.com")
                .path("/v1/chat/completions")
                .adapter("openai")
                .build();
        when(serviceInstanceRepository.findByServiceConfigId(1L)).thenReturn(List.of(instance));
        when(serviceInstanceRepository.findById(INSTANCE_ID)).thenReturn(Optional.of(instance));
        when(serviceInstanceRepository.existsById(INSTANCE_ID)).thenReturn(true);
        when(rateLimitRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(circuitBreakerRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> instanceConfigOf(Map<String, Object> versionConfig) {
        Map<String, Object> services = (Map<String, Object>) versionConfig.get("services");
        Map<String, Object> chat = (Map<String, Object>) services.get("chat");
        List<Map<String, Object>> instances = (List<Map<String, Object>>) chat.get("instances");
        return instances.get(0);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private ArgumentCaptor<Map<String, Object>> versionCaptor() {
        return (ArgumentCaptor<Map<String, Object>>) (ArgumentCaptor<?>) ArgumentCaptor.forClass(Map.class);
    }

    @Test
    @DisplayName("A-1 保存实例限流配置后分配新版本，且版本配置包含新值")
    void saveRateLimitConfig_writesNewVersionWithFreshValue() {
        InstanceRateLimitEntity existing = InstanceRateLimitEntity.builder()
                .instanceId(INSTANCE_ID)
                .enabled(false)
                .algorithm("token-bucket")
                .capacity(100)
                .rate(10)
                .scope("instance")
                .clientIpEnable(false)
                .build();
        when(rateLimitRepository.findByInstanceId(INSTANCE_ID)).thenReturn(Optional.of(existing));

        InstanceRateLimitDTO dto = new InstanceRateLimitDTO();
        dto.setEnabled(true);
        dto.setCapacity(300);
        dto.setRate(30);
        manager.saveRateLimitConfig(INSTANCE_ID, dto);

        ArgumentCaptor<Map<String, Object>> captor = versionCaptor();
        verify(configVersionManager).saveAsNewVersion(captor.capture(), any(), any());
        Map<String, Object> rateLimit = (Map<String, Object>) instanceConfigOf(captor.getValue()).get("rateLimit");
        assertEquals(300, rateLimit.get("capacity"), "版本配置必须包含新保存的 capacity");
        assertEquals(30, rateLimit.get("rate"), "版本配置必须包含新保存的 rate");
        verify(modelServiceRegistry).refreshFromMergedConfig();
    }

    @Test
    @DisplayName("A-3 保存实例熔断配置后分配新版本且不再重置熔断状态")
    void saveCircuitBreakerConfig_writesNewVersionWithoutReset() {
        InstanceCircuitBreakerEntity existing = InstanceCircuitBreakerEntity.builder()
                .instanceId(INSTANCE_ID)
                .enabled(false)
                .failureThreshold(5)
                .timeoutMs(60000)
                .successThreshold(2)
                .build();
        when(circuitBreakerRepository.findByInstanceId(INSTANCE_ID)).thenReturn(Optional.of(existing));
        when(rateLimitRepository.findByInstanceId(INSTANCE_ID)).thenReturn(Optional.empty());

        InstanceCircuitBreakerDTO dto = new InstanceCircuitBreakerDTO();
        dto.setEnabled(true);
        dto.setFailureThreshold(8);
        dto.setTimeout(30000);
        dto.setSuccessThreshold(3);
        manager.saveCircuitBreakerConfig(INSTANCE_ID, dto);

        ArgumentCaptor<Map<String, Object>> captor = versionCaptor();
        verify(configVersionManager).saveAsNewVersion(captor.capture(), any(), any());
        Map<String, Object> cb = (Map<String, Object>) instanceConfigOf(captor.getValue()).get("circuitBreaker");
        assertEquals(8, cb.get("failureThreshold"), "版本配置必须包含新保存的 failureThreshold");
        assertEquals(30000, cb.get("timeout"), "版本配置必须包含新保存的 timeout");
        assertEquals(3, cb.get("successThreshold"), "版本配置必须包含新保存的 successThreshold");
        verify(modelServiceRegistry).refreshFromMergedConfig();
        // issue #1364 建议修法：保存配置≠故障恢复，不得清熔断状态
        verify(circuitBreakerManager, never()).resetCircuitBreaker(any(), any());
    }

    @Test
    @DisplayName("A-5 capacity/rate 非法被拒且不推进版本")
    void saveRateLimitConfig_rejectsNonPositiveCapacityOrRate() {
        InstanceRateLimitEntity existing = InstanceRateLimitEntity.builder()
                .instanceId(INSTANCE_ID)
                .enabled(true)
                .algorithm("token-bucket")
                .capacity(100)
                .rate(10)
                .scope("instance")
                .clientIpEnable(false)
                .build();
        when(rateLimitRepository.findByInstanceId(INSTANCE_ID)).thenReturn(Optional.of(existing));

        InstanceRateLimitDTO zeroCapacity = new InstanceRateLimitDTO();
        zeroCapacity.setCapacity(0);
        assertThrows(IllegalArgumentException.class,
                () -> manager.saveRateLimitConfig(INSTANCE_ID, zeroCapacity),
                "capacity=0 必须抛 IllegalArgumentException");

        InstanceRateLimitDTO negativeRate = new InstanceRateLimitDTO();
        negativeRate.setRate(-1);
        assertThrows(IllegalArgumentException.class,
                () -> manager.saveRateLimitConfig(INSTANCE_ID, negativeRate),
                "rate=-1 必须抛 IllegalArgumentException");

        verify(configVersionManager, never()).saveAsNewVersion(any(), any(), any());
    }

    @Test
    @DisplayName("A-6 熔断阈值非法被拒且不推进版本")
    void saveCircuitBreakerConfig_rejectsNonPositiveThresholds() {
        InstanceCircuitBreakerEntity existing = InstanceCircuitBreakerEntity.builder()
                .instanceId(INSTANCE_ID)
                .enabled(true)
                .failureThreshold(5)
                .timeoutMs(60000)
                .successThreshold(2)
                .build();
        when(circuitBreakerRepository.findByInstanceId(INSTANCE_ID)).thenReturn(Optional.of(existing));

        InstanceCircuitBreakerDTO zeroTimeout = new InstanceCircuitBreakerDTO();
        zeroTimeout.setTimeout(0);
        assertThrows(IllegalArgumentException.class,
                () -> manager.saveCircuitBreakerConfig(INSTANCE_ID, zeroTimeout),
                "timeout=0 必须抛 IllegalArgumentException");

        InstanceCircuitBreakerDTO zeroFailure = new InstanceCircuitBreakerDTO();
        zeroFailure.setFailureThreshold(0);
        assertThrows(IllegalArgumentException.class,
                () -> manager.saveCircuitBreakerConfig(INSTANCE_ID, zeroFailure),
                "failureThreshold=0 必须抛 IllegalArgumentException");

        InstanceCircuitBreakerDTO zeroSuccess = new InstanceCircuitBreakerDTO();
        zeroSuccess.setSuccessThreshold(0);
        assertThrows(IllegalArgumentException.class,
                () -> manager.saveCircuitBreakerConfig(INSTANCE_ID, zeroSuccess),
                "successThreshold=0 必须抛 IllegalArgumentException");

        verify(configVersionManager, never()).saveAsNewVersion(any(), any(), any());
    }

    @Test
    @DisplayName("A-7 版本保存失败必须向上抛（issue #1374），不得吞掉后返回成功")
    void saveVersionFailurePropagatesToCaller() {
        InstanceRateLimitEntity existing = InstanceRateLimitEntity.builder()
                .instanceId(INSTANCE_ID)
                .enabled(false)
                .algorithm("token-bucket")
                .capacity(100)
                .rate(10)
                .scope("instance")
                .clientIpEnable(false)
                .build();
        when(rateLimitRepository.findByInstanceId(INSTANCE_ID)).thenReturn(Optional.of(existing));
        when(configVersionManager.saveAsNewVersion(any(), any(), any()))
                .thenThrow(new IllegalStateException("版本存储不可用"));

        InstanceRateLimitDTO dto = new InstanceRateLimitDTO();
        dto.setCapacity(300);
        dto.setRate(30);

        ApiException ex = assertThrows(ApiException.class,
                () -> manager.saveRateLimitConfig(INSTANCE_ID, dto),
                "saveVersion 失败必须向上抛（issue #1374）：否则接口返回成功而版本缺失、副本间状态分叉");
        assertFalse(ex.getMessage().contains("版本存储不可用"),
                "对外文案只含固定短语，不得泄漏底层异常原文");
    }
}
