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
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.unreal.modelrouter.auth.audit.ConfigChangeAuditService;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.config.core.dto.ServiceConfiguration;
import org.unreal.modelrouter.config.core.manager.ConfigVersionManager;
import org.unreal.modelrouter.config.dto.CreateServiceConfigRequest;
import org.unreal.modelrouter.config.sync.converter.ServiceConfigConverter;
import org.unreal.modelrouter.config.sync.merger.ConfigMerger;
import org.unreal.modelrouter.config.sync.repository.StoreConfigRepository;
import org.unreal.modelrouter.config.sync.validator.ServiceConfigValidator;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceConfigRepository;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * issue #1374：双写失败不得被静默吞掉。
 *
 * <p>原实现 {@code saveServiceConfig} 同步 StoreManager 失败时只打 warn、方法照常返回
 * （Controller 返 200），数据库与 StoreManager 状态分叉；{@code deleteServiceConfig} 同族。
 * 修复后失败向上抛（包成 {@link ApiException} 由全局异常处理器映射为 5xx），
 * {@code @Transactional} 下整链回滚。</p>
 *
 * <p>行为断言：同步/删除失败必须抛 {@link ApiException}、对外文案不含底层异常原文、
 * 后续步骤（版本分配、数据库删除）不得继续执行。A/B 反证：把 catch 改回吞掉后本类必须红。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ServiceConfigManager 双写失败必须向上抛（issue #1374）")
class ServiceConfigManagerStoreSyncFailureTest {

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
        manager = new ServiceConfigManager(validator, merger, converter, configRepository,
                jpaRepository, modelServiceRegistry, configChangeAuditService, configVersionManager);
        when(converter.fromCreateRequest(any())).thenReturn(ServiceConfiguration.defaultConfig());
        when(jpaRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    @Test
    @DisplayName("C-1 同步 StoreManager 失败必须抛 ApiException，不得返回成功")
    void saveServiceConfig_storeSyncFailurePropagates() {
        doThrow(new IllegalStateException("StoreManager 不可用")).when(configRepository).save(any(), any());

        CreateServiceConfigRequest request = CreateServiceConfigRequest.builder()
                .serviceType("chat")
                .adapter("openai")
                .loadBalanceType("round-robin")
                .build();

        ApiException ex = assertThrows(ApiException.class,
                () -> manager.saveServiceConfig("chat", request),
                "双写失败必须向上抛（issue #1374）：200 + 只打日志会让 DB 与 StoreManager 状态分叉");
        assertFalse(ex.getMessage().contains("StoreManager 不可用"),
                "对外文案只含固定短语，不得泄漏底层异常原文");
        verify(configVersionManager, never()).saveAsNewVersion(any(), any(), any());
    }

    @Test
    @DisplayName("C-2 StoreManager 删除失败必须抛 ApiException，且不得继续删数据库")
    void deleteServiceConfig_storeDeleteFailurePropagates() {
        doThrow(new IllegalStateException("StoreManager 不可用")).when(configRepository).delete(any());

        assertThrows(ApiException.class,
                () -> manager.deleteServiceConfig("chat"),
                "删除失败必须向上抛（issue #1374），同保存路径口径");

        verify(jpaRepository, never()).deleteAllByServiceType(any());
        verify(configVersionManager, never()).saveAsNewVersion(any(), any(), any());
    }
}
