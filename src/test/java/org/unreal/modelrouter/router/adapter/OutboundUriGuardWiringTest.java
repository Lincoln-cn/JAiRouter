package org.unreal.modelrouter.router.adapter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.ResponseEntity;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.unreal.modelrouter.common.exception.SecurityException;
import org.unreal.modelrouter.router.adapter.builder.RequestBuilder;
import org.unreal.modelrouter.router.adapter.metrics.AdapterMetricsRecorder;
import org.unreal.modelrouter.router.adapter.processor.StreamingRequestProcessor;
import org.unreal.modelrouter.router.adapter.request.NonStreamingRequestProcessor;
import org.unreal.modelrouter.router.adapter.request.TokenUsageExtractor;
import org.unreal.modelrouter.router.adapter.transformer.ResponseTransformer;
import org.unreal.modelrouter.router.model.ModelRouterProperties.ModelInstance;
import reactor.core.publisher.Mono;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

/**
 * issue #1280 出站断言的接线测试：恶意 path（模拟绕过写入侧校验）到达两个出站构造点时
 * 必须被拒绝、且不得产出指向外部的请求（ExchangeFunction 零调用）。
 *
 * <p>本类守护的是「构造点确实调用了 {@link OutboundRequestUriGuard}」——若未来有人移除
 * guard 调用，绝对 URL path 会展开到 {@code http://169.254.169.254/...} 并触发 ExchangeFunction，
 * 本类立刻红。guard 本身的判定矩阵见 {@link OutboundRequestUriGuardTest}。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("出站 URL 同源断言接线（构造点拒绝恶意 path，零外部请求）")
class OutboundUriGuardWiringTest {

    private static final String BASE = "http://127.0.0.1:8080";
    private static final String EVIL_PATH = "http://169.254.169.254/latest/meta-data/";

    @Mock
    private TokenUsageExtractor tokenUsageExtractor;

    /** 捕获 WebClient 真实展开后发出的请求 URL；计数为 0 即证明没有任何请求出站。 */
    private final List<URI> sentRequests = new ArrayList<>();

    private WebClient client;

    @BeforeEach
    void setUp() {
        client = WebClient.builder()
                .baseUrl(BASE)
                .exchangeFunction(request -> {
                    sentRequests.add(request.url());
                    return Mono.just(ClientResponse.create(org.springframework.http.HttpStatus.OK).build());
                })
                .build();
    }

    private ModelInstance instance() {
        ModelInstance instance = mock(ModelInstance.class);
        lenient().when(instance.getName()).thenReturn("inst-1");
        lenient().when(instance.getBaseUrl()).thenReturn(BASE);
        lenient().when(instance.getHeaders()).thenReturn(Map.of());
        return instance;
    }

    /**
     * 生产链路 httpRequest 恒非空（构造点之后的 isNativeResponse 等直接读其 attributes），
     * 测试给一个空 attributes 的 mock 以贴近真实调用形态。
     */
    private ServerHttpRequest httpRequest() {
        ServerHttpRequest httpRequest = mock(ServerHttpRequest.class);
        lenient().when(httpRequest.getAttributes()).thenReturn(new java.util.HashMap<>());
        return httpRequest;
    }

    @Test
    @DisplayName("非流式构造点：恶意 path → SecurityException，且零请求发出")
    void nonStreaming_rejectsAbsoluteUrlPath() {
        // TokenUsageExtractor 的提取方法是包级可见，这里不显式 stub，
        // 依赖 Mockito 默认返回 null（extractKeyIdFromRequest/extractRequestModel 均返回 null 足够走到 guard）
        NonStreamingRequestProcessor processor = new NonStreamingRequestProcessor(
                new ObjectMapper(),
                mock(RequestBuilder.class),
                mock(AdapterMetricsRecorder.class),
                tokenUsageExtractor);

        Mono<? extends ResponseEntity<?>> result = processor.processRequest(
                "body", "Bearer x", client, EVIL_PATH, instance(),
                null, String.class, "openai",
                Function.identity(), Function.identity(), null, httpRequest(), Map.of());

        SecurityException ex = assertThrows(SecurityException.class, () -> result.block());
        assertTrue(ex.getMessage().contains("不同源"), "消息应说明拒绝原因: " + ex.getMessage());
        assertTrue(sentRequests.isEmpty(), "不得产出指向外部的请求: " + sentRequests);
    }

    @Test
    @DisplayName("流式构造点：恶意 path → SecurityException，且零请求发出")
    void streaming_rejectsAbsoluteUrlPath() {
        StreamingRequestProcessor processor =
                new StreamingRequestProcessor(mock(ResponseTransformer.class));

        Mono<? extends ResponseEntity<?>> result = processor.processStreamingRequest(
                "body", "Bearer x", client, EVIL_PATH, instance(),
                null, "openai", Function.identity(), null);

        SecurityException ex = assertThrows(SecurityException.class, () -> result.block());
        assertTrue(ex.getMessage().contains("不同源"), "消息应说明拒绝原因: " + ex.getMessage());
        assertTrue(sentRequests.isEmpty(), "不得产出指向外部的请求: " + sentRequests);
    }

    @Test
    @DisplayName("非流式构造点：合法 path → 请求发往 baseUrl 同源地址（正向反证）")
    void nonStreaming_sendsSameOriginRequest() {
        NonStreamingRequestProcessor processor = new NonStreamingRequestProcessor(
                new ObjectMapper(),
                mock(RequestBuilder.class),
                mock(AdapterMetricsRecorder.class),
                tokenUsageExtractor);

        Mono<? extends ResponseEntity<?>> result = processor.processRequest(
                "body", "Bearer x", client, "/v1/chat/completions", instance(),
                null, String.class, "openai",
                Function.identity(), Function.identity(), null, httpRequest(), Map.of());
        result.onErrorResume(e -> Mono.empty()).block();

        assertEquals(1, sentRequests.size(), "合法路径应正常出站: " + sentRequests);
        assertEquals("http://127.0.0.1:8080/v1/chat/completions", sentRequests.get(0).toString());
    }
}
