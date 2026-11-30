package org.unreal.modelrouter.config.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.unreal.modelrouter.common.dto.ServiceInstanceDTO;
import org.unreal.modelrouter.config.dto.CreateServiceInstanceRequest;
import org.unreal.modelrouter.persistence.jpa.entity.ServiceInstanceEntity;
import org.unreal.modelrouter.persistence.jpa.repository.ServiceInstanceRepository;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * issue #1280：实例 path 落库前必须是相对路径。
 *
 * <p>绝对 URL 的 path 会让 Spring 的 URI 构造丢弃 baseUrl、直接把 path 当目标地址，
 * 从而绕过 {@code UrlSecurityValidator} 对云元数据等地址的封禁；协议相对地址（{@code //host/...}）
 * 与控制字符同理。创建与更新两条写入路径都必须拦截。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ServiceInstanceManager path 相对路径校验")
class ServiceInstanceManagerPathValidateTest {

    @Mock
    private ServiceInstanceRepository serviceInstanceRepository;

    @Mock
    private org.unreal.modelrouter.persistence.jpa.repository.InstanceRateLimitRepository rateLimitRepository;

    @Mock
    private org.unreal.modelrouter.persistence.jpa.repository.InstanceCircuitBreakerRepository circuitBreakerRepository;

    @Mock
    private org.unreal.modelrouter.persistence.jpa.repository.ServiceConfigRepository serviceConfigRepository;

    @Mock
    private ConfigurationService configurationService;

    @Mock
    private org.unreal.modelrouter.config.core.manager.ConfigVersionManager configVersionManager;

    @Mock
    private org.unreal.modelrouter.router.model.ModelServiceRegistry modelServiceRegistry;

    @Mock
    private org.unreal.modelrouter.router.circuitbreaker.CircuitBreakerManager circuitBreakerManager;

    private ServiceInstanceManager manager;

    @BeforeEach
    void setUp() {
        manager = new ServiceInstanceManager(
                serviceInstanceRepository, rateLimitRepository, circuitBreakerRepository,
                serviceConfigRepository, configurationService, configVersionManager,
                modelServiceRegistry, circuitBreakerManager);
        when(serviceInstanceRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    private CreateServiceInstanceRequest req(final String path) {
        CreateServiceInstanceRequest request = new CreateServiceInstanceRequest();
        request.setName("inst-1");
        request.setBaseUrl("http://127.0.0.1:8080");
        request.setPath(path);
        return request;
    }

    private ServiceInstanceEntity existingEntity() {
        ServiceInstanceEntity entity = new ServiceInstanceEntity();
        entity.setInstanceName("inst-0");
        entity.setBaseUrl("http://127.0.0.1:8080");
        entity.setPath("/v1/chat/completions");
        return entity;
    }

    // ---------- 创建路径 ----------

    @Test
    @DisplayName("创建：绝对 URL path（云元数据）→ IllegalArgumentException，且不落库")
    void create_rejectsAbsoluteUrlPath() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> manager.createInstance(1L, req("http://169.254.169.254/latest/meta-data/")));
        assertTrue(ex.getMessage().contains("绝对 URL"), "消息应说明拒绝原因: " + ex.getMessage());
        verify(serviceInstanceRepository, never()).save(any());
    }

    @Test
    @DisplayName("创建：https 绝对 URL path → 拒绝")
    void create_rejectsHttpsAbsoluteUrlPath() {
        assertThrows(IllegalArgumentException.class,
                () -> manager.createInstance(1L, req("https://evil.example.com/x")));
        verify(serviceInstanceRepository, never()).save(any());
    }

    @Test
    @DisplayName("创建：协议相对 path（//evil）→ 拒绝")
    void create_rejectsProtocolRelativePath() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> manager.createInstance(1L, req("//evil.example.com/x")));
        assertTrue(ex.getMessage().contains("//"), "消息应说明拒绝原因: " + ex.getMessage());
        verify(serviceInstanceRepository, never()).save(any());
    }

    @Test
    @DisplayName("创建：反斜杠开头 path（\\\\evil）→ 拒绝")
    void create_rejectsBackslashPrefixPath() {
        assertThrows(IllegalArgumentException.class,
                () -> manager.createInstance(1L, req("\\\\evil.example.com\\share")));
        verify(serviceInstanceRepository, never()).save(any());
    }

    @Test
    @DisplayName("创建：含换行/回车的 path → 拒绝")
    void create_rejectsControlChars() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> manager.createInstance(1L, req("/v1\n/chat")));
        assertTrue(ex.getMessage().contains("控制字符"), "消息应说明拒绝原因: " + ex.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> manager.createInstance(1L, req("/v1\r/chat")));
        verify(serviceInstanceRepository, never()).save(any());
    }

    @Test
    @DisplayName("创建：合法相对路径（/ 开头 / 非 / 开头）→ 正常创建")
    void create_allowsRelativePaths() {
        assertDoesNotThrow(() -> manager.createInstance(1L, req("/v1/chat/completions")));
        assertDoesNotThrow(() -> manager.createInstance(1L, req("v1/chat/completions")));
    }

    @Test
    @DisplayName("创建：null/空白 path → 视为空路径放行")
    void create_allowsBlankPath() {
        assertDoesNotThrow(() -> manager.createInstance(1L, req(null)));
        assertDoesNotThrow(() -> manager.createInstance(1L, req("   ")));
    }

    // ---------- 更新路径 ----------

    @Test
    @DisplayName("更新：绝对 URL path → IllegalArgumentException，且不落库")
    void update_rejectsAbsoluteUrlPath() {
        when(serviceInstanceRepository.findById(1L)).thenReturn(Optional.of(existingEntity()));
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> manager.updateInstance(1L, req("http://169.254.169.254/latest/meta-data/")));
        assertTrue(ex.getMessage().contains("绝对 URL"), "消息应说明拒绝原因: " + ex.getMessage());
        verify(serviceInstanceRepository, never()).save(any());
    }

    @Test
    @DisplayName("更新：协议相对 path（//evil）→ 拒绝")
    void update_rejectsProtocolRelativePath() {
        when(serviceInstanceRepository.findById(1L)).thenReturn(Optional.of(existingEntity()));
        assertThrows(IllegalArgumentException.class,
                () -> manager.updateInstance(1L, req("//evil.example.com/x")));
        verify(serviceInstanceRepository, never()).save(any());
    }

    @Test
    @DisplayName("更新：含换行的 path → 拒绝")
    void update_rejectsControlChars() {
        when(serviceInstanceRepository.findById(1L)).thenReturn(Optional.of(existingEntity()));
        assertThrows(IllegalArgumentException.class,
                () -> manager.updateInstance(1L, req("/v1\n/chat")));
        verify(serviceInstanceRepository, never()).save(any());
    }

    @Test
    @DisplayName("更新：合法相对 path → 正常落库")
    void update_allowsRelativePath() {
        ServiceInstanceEntity entity = existingEntity();
        when(serviceInstanceRepository.findById(1L)).thenReturn(Optional.of(entity));
        ServiceInstanceDTO dto = assertDoesNotThrow(
                () -> manager.updateInstance(1L, req("/v2/other")));
        assertEquals("/v2/other", entity.getPath());
    }
}
