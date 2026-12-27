package org.unreal.modelrouter.router.handler;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.router.adapter.AdapterRegistry;
import org.unreal.modelrouter.router.adapter.ServiceCapability;
import org.unreal.modelrouter.router.capability.Capability;
import org.unreal.modelrouter.router.checker.ServiceStateManager;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #2054: 网关在 ServiceRequestHandler 内一次性推断能力需求，并通过新选路重载下发.
 */
@DisplayName("ServiceRequestHandler 能力需求透传测试（#2054）")
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ServiceRequestHandlerCapabilityRoutingTest {

    private AdapterRegistry adapterRegistry;
    private ModelServiceRegistry registry;
    private ServiceStateManager serviceStateManager;
    private ServiceRequestHandler handler;
    private ServiceRequestExecutor executor;
    private ModelRouterProperties.ModelInstance instance;

    @BeforeEach
    void setUp() throws Exception {
        adapterRegistry = mock(AdapterRegistry.class);
        registry = mock(ModelServiceRegistry.class);
        serviceStateManager = mock(ServiceStateManager.class);
        handler = new ServiceRequestHandler(adapterRegistry, registry, serviceStateManager, null, null);

        when(serviceStateManager.isServiceHealthy(anyString())).thenReturn(true);

        instance = new ModelRouterProperties.ModelInstance();
        instance.setInstanceId("inst-1");
        instance.setName("gpt-4");
        instance.setBaseUrl("http://local");
        instance.setAdapter("default-adapter");

        // 旧 4 参路径与新的 7 参重载都要给出同一个可用实例，测试只关心走了哪条路径
        when(registry.selectInstance(any(), anyString(), anyString(), any())).thenReturn(instance);
        when(registry.selectInstance(any(), anyString(), anyString(), any(), any(), any(), anySet()))
                .thenReturn(instance);

        when(adapterRegistry.getAdapter(any(ModelServiceRegistry.ServiceType.class), any()))
                .thenReturn(mock(ServiceCapability.class));

        executor = mock(ServiceRequestExecutor.class);
        when(executor.execute(any(), any(), any()))
                .thenReturn(Mono.just(ResponseEntity.ok("ok")));
    }

    private ServerHttpRequest request(final ChatDTO.Request dto) {
        ServerHttpRequest raw = MockServerHttpRequest.post("/v1/chat/completions")
                .remoteAddress(new InetSocketAddress("127.0.0.1", 12345))
                .build();
        Map<String, Object> attributes = new HashMap<>(raw.getAttributes());
        if (dto != null) {
            attributes.put(ServiceRequestHandler.REQUEST_DTO_ATTRIBUTE, dto);
        }
        return new ServerHttpRequestDecorator(raw) {
            @Override
            public Map<String, Object> getAttributes() {
                return attributes;
            }
        };
    }

    private static ChatDTO.Request chatRequest(final List<Map<String, Object>> tools) {
        return new ChatDTO.Request(
                "gpt-4",
                List.of(new ChatDTO.Message("user", "hello", null)),
                false, null, null, null, null, null, null, null, null, null, null,
                tools, null);
    }

    private static List<Map<String, Object>> tools() {
        return List.of(Map.of(
                "type", "function",
                "function", Map.of("name", "lookup_weather")));
    }

    private static ChatDTO.Request chatRequestWithImage(final List<Map<String, Object>> tools) {
        final ChatDTO.Options options = ChatDTO.Options.builder()
                .wireMessages(List.of(Map.of(
                        "role", "user",
                        "content", List.of(
                                Map.of("type", "text", "text", "看看这张图"),
                                Map.of("type", "image_url",
                                        "image_url", Map.of("url", "https://images.example.test/cat.png"))))))
                .build();
        return new ChatDTO.Request("gpt-4", List.of(new ChatDTO.Message("user", "hello", null)),
                false, null, null, null, null, null, null, null, null, options, null, tools, null);
    }

    @Test
    @DisplayName("推断到 tools 时，主选择走 7 参重载并携带 Set.of(TOOLS)")
    void shouldPassInferredToolsCapabilityToInitialSelection() throws Exception {
        ResponseEntity<?> response = handler.handleRequest(ServiceEndpoint.CHAT, "gpt-4", "Bearer token",
                request(chatRequest(tools())), executor).block();

        assertNotNull(response);
        verify(registry).selectInstance(
                eq(ModelServiceRegistry.ServiceType.chat), eq("gpt-4"), eq("127.0.0.1"),
                anyMap(), isNull(), isNull(), eq(Set.of(Capability.TOOLS)));
        verify(registry, never()).selectInstance(any(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("无能力信号时保持 4 参旧调用路径（零新增负载）")
    void shouldKeepLegacySelectionCallWhenNoCapabilityInferred() throws Exception {
        ResponseEntity<?> response = handler.handleRequest(ServiceEndpoint.CHAT, "gpt-4", "Bearer token",
                request(chatRequest(null)), executor).block();

        assertNotNull(response);
        verify(registry).selectInstance(
                eq(ModelServiceRegistry.ServiceType.chat), eq("gpt-4"), eq("127.0.0.1"), anyMap());
        verify(registry, never()).selectInstance(any(), anyString(), anyString(), any(), any(), any(),
                org.mockito.ArgumentMatchers.<Set<Capability>>any());
    }

    @Test
    @DisplayName("2094: 归一化 wireMessages 含图片块时，主选择走 7 参重载并携带 Set.of(VISION)")
    void shouldPassInferredVisionCapabilityToInitialSelection() throws Exception {
        ResponseEntity<?> response = handler.handleRequest(ServiceEndpoint.CHAT, "gpt-4", "Bearer token",
                request(chatRequestWithImage(null)), executor).block();

        assertNotNull(response);
        verify(registry).selectInstance(
                eq(ModelServiceRegistry.ServiceType.chat), eq("gpt-4"), eq("127.0.0.1"),
                anyMap(), isNull(), isNull(), eq(Set.of(Capability.VISION)));
        verify(registry, never()).selectInstance(any(), anyString(), anyString(), any());
    }

    @Test
    @DisplayName("2094: 图片与 tools 同时存在时，主选择一次携带 TOOLS+VISION")
    void shouldPassInferredVisionAndToolsCapabilitiesToInitialSelection() throws Exception {
        ResponseEntity<?> response = handler.handleRequest(ServiceEndpoint.CHAT, "gpt-4", "Bearer token",
                request(chatRequestWithImage(tools())), executor).block();

        assertNotNull(response);
        verify(registry).selectInstance(
                eq(ModelServiceRegistry.ServiceType.chat), eq("gpt-4"), eq("127.0.0.1"),
                anyMap(), isNull(), isNull(), eq(Set.of(Capability.TOOLS, Capability.VISION)));
        verify(registry, never()).selectInstance(any(), anyString(), anyString(), any());
    }
}
