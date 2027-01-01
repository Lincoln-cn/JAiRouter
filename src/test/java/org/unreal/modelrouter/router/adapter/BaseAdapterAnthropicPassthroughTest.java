package org.unreal.modelrouter.router.adapter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpRequestDecorator;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.web.reactive.function.client.WebClient;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.router.adapter.processor.StreamingRequestProcessor;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;
import org.unreal.modelrouter.router.adapter.transformer.ResponseTransformer;
import org.unreal.modelrouter.router.handler.ServiceRequestHandler;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import reactor.core.publisher.Mono;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1847：Anthropic 入站 + Claude 上游时，BaseAdapter 必须把分块变换设为恒等函数，
 * 不再经 ClaudeAdapter 转成 OpenAI chunk；其他组合保持原有变换器。
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("BaseAdapter Anthropic 原生流式直通判定（#1847）")
class BaseAdapterAnthropicPassthroughTest {

    @Mock
    private AdapterContext context;
    @Mock
    private RequestProcessingSupport requestSupport;
    @Mock
    private ResilienceSupport resilienceSupport;
    @Mock
    private ResponseTransformer responseTransformer;
    @Mock
    private StreamingRequestProcessor processor;

    private TestAdapter adapter;

    @BeforeEach
    void setUp() {
        when(context.getObjectMapper()).thenReturn(new ObjectMapper());
        when(requestSupport.getStreamingProcessor()).thenReturn(processor);
        when(requestSupport.getResponseTransformer()).thenReturn(responseTransformer);
        when(responseTransformer.adaptModelName(anyString())).thenAnswer(inv -> inv.getArgument(0));
        when(responseTransformer.transformRequest(any(), anyString())).thenAnswer(inv -> inv.getArgument(0));
        when(responseTransformer.transformStreamChunk(anyString()))
                .thenAnswer(inv -> "wrapped:" + inv.getArgument(0));
        doReturn(Mono.empty()).when(processor).processStreamingRequest(
                any(), anyString(), any(), anyString(), any(), any(), anyString(), any(), any());
        adapter = new TestAdapter(context, requestSupport, resilienceSupport, "claude");
    }

    @Test
    @DisplayName("Anthropic 入站属性为 true + claude 上游：使用恒等变换")
    void anthropicInboundWithClaudeUsesIdentityTransform() {
        final Map<String, Object> attributes = new HashMap<>();
        attributes.put(ServiceRequestHandler.ANTHROPIC_INBOUND_ATTRIBUTE, Boolean.TRUE);

        adapter.processStreamingRequestPublic(chatRequest(), "Bearer key", null, "/v1/messages",
                instance(), ModelServiceRegistry.ServiceType.chat, requestWithAttributes(attributes));

        final Function<String, String> fn = captureTransformFn();
        final String chunk = "{\"type\":\"message_start\"}";
        assertEquals(chunk, fn.apply(chunk), "原生直通必须是恒等变换");
    }

    @Test
    @DisplayName("无 Anthropic 入站属性：保留适配器变换")
    void withoutAnthropicAttributeKeepsAdapterTransform() {
        adapter.processStreamingRequestPublic(chatRequest(), "Bearer key", null, "/v1/messages",
                instance(), ModelServiceRegistry.ServiceType.chat, requestWithAttributes(new HashMap<>()));

        final Function<String, String> fn = captureTransformFn();
        final String chunk = "{\"type\":\"message_start\"}";
        assertNotEquals(chunk, fn.apply(chunk), "普通路径仍经适配器转换");
    }

    @Test
    @DisplayName("非 claude 上游：即使带 Anthropic 入站属性也不透传")
    void nonClaudeUpstreamKeepsAdapterTransform() {
        final TestAdapter nonClaude = new TestAdapter(context, requestSupport, resilienceSupport, "openai");
        final Map<String, Object> attributes = new HashMap<>();
        attributes.put(ServiceRequestHandler.ANTHROPIC_INBOUND_ATTRIBUTE, Boolean.TRUE);

        nonClaude.processStreamingRequestPublic(chatRequest(), "Bearer key", null, "/v1/messages",
                instance(), ModelServiceRegistry.ServiceType.chat, requestWithAttributes(attributes));

        final Function<String, String> fn = captureTransformFn();
        final String chunk = "{\"type\":\"message_start\"}";
        assertNotEquals(chunk, fn.apply(chunk));
    }

    @Test
    @DisplayName("#2145 流式请求：适配器改写后的路径被交给 StreamingRequestProcessor")
    void streamingPathHookIsApplied() {
        adapter.setRewriteStreamingPath(true);
        adapter.processStreamingRequestPublic(chatRequest(), "Bearer key", null,
                "/v1beta/models/gemini:generateContent", instance(),
                ModelServiceRegistry.ServiceType.chat, requestWithAttributes(new HashMap<>()));

        verify(processor).processStreamingRequest(any(), anyString(), any(),
                org.mockito.ArgumentMatchers.eq("/v1beta/models/gemini:streamGenerateContent"),
                any(), any(), anyString(), any(), any());
    }

    @SuppressWarnings("unchecked")
    private Function<String, String> captureTransformFn() {
        final ArgumentCaptor<Function<String, String>> captor = ArgumentCaptor.forClass(Function.class);
        verify(processor).processStreamingRequest(
                any(), anyString(), any(), anyString(), any(), any(), anyString(), captor.capture(), any());
        return captor.getValue();
    }

    private ServerHttpRequest requestWithAttributes(final Map<String, Object> attributes) {
        return new ServerHttpRequestDecorator(
                MockServerHttpRequest.post("/v1/messages").build()) {
            @Override
            public Map<String, Object> getAttributes() {
                return attributes;
            }
        };
    }

    private ModelRouterProperties.ModelInstance instance() {
        final ModelRouterProperties.ModelInstance instance = new ModelRouterProperties.ModelInstance();
        instance.setInstanceId("inst");
        instance.setName("claude-instance");
        instance.setBaseUrl("http://downstream.local");
        return instance;
    }

    private ChatDTO.Request chatRequest() {
        return new ChatDTO.Request("claude-3-5-sonnet",
                List.of(new ChatDTO.Message("user", "hello", null)),
                true, 256, 0.0, null, null, null, null, null, null, null);
    }

    private static class TestAdapter extends BaseAdapter {

        private final String adapterType;

        TestAdapter(final AdapterContext context, final RequestProcessingSupport requestSupport,
                    final ResilienceSupport resilienceSupport, final String adapterType) {
            super(context, requestSupport, resilienceSupport);
            this.adapterType = adapterType;
        }

        @Override
        protected String getAdapterType() {
            return adapterType;
        }

        @Override
        public AdapterCapabilities supportCapability() {
            return AdapterCapabilities.builder().chat(true).build();
        }

        @Override
        protected Function<String, String> createStreamTransform() {
            return chunk -> "adapter:" + chunk;
        }

        private boolean rewriteStreamingPath;

        void setRewriteStreamingPath(final boolean rewriteStreamingPath) {
            this.rewriteStreamingPath = rewriteStreamingPath;
        }

        @Override
        protected String adaptStreamingPath(final String path) {
            return rewriteStreamingPath
                    ? path.replace(":generateContent", ":streamGenerateContent")
                    : path;
        }

        Mono<? extends org.springframework.http.ResponseEntity<?>> processStreamingRequestPublic(
                final Object request, final String authorization, final WebClient client,
                final String path, final ModelRouterProperties.ModelInstance instance,
                final ModelServiceRegistry.ServiceType serviceType,
                final ServerHttpRequest httpRequest) {
            return super.processStreamingRequest(request, authorization, client, path,
                    instance, serviceType, httpRequest);
        }
    }
}
