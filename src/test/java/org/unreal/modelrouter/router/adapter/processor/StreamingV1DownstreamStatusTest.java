package org.unreal.modelrouter.router.adapter.processor;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.router.adapter.transformer.ResponseTransformer;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * #257 A 部分：{@code /v1} 面在**订阅下游响应体之前**先看下游状态并按真实状态结束
 * （下游 4xx/5xx 不再被统一成「500 + 空体」），legacy {@code /api/**} 面保持「200 + 流内终止」不变。
 *
 * <p>夹具沿用 {@code StreamingRequestProcessorQuotaSettleTest}：真实 {@code StreamingRequestProcessor}
 * + 真实 {@code WebClient}（自定义 {@code ExchangeFunction} 提供桩响应，无网络），
 * 仅 {@link ResponseTransformer} 为桩。</p>
 *
 * <p>依据：{@code StreamingPreCommitErrorProbeWebFluxTest} 已实测 WebFlux 层在首块之前失败会返回 500
 * （不会先提交 200）⇒ 本改动能真正决定客户端看到的状态码。</p>
 *
 * <p><b>#356 更新（2026-10-14）</b>：{@code /v1} 面的实现从 {@code exchangeToMono} 改回
 * {@code retrieve() + onStatus}（原因见 {@code StreamingRequestProcessor} 的注释：前者会让正常流返回空体）。
 * 因此本类的断言形态随之为「外层 Mono 200 + 流 / 失败在流内抛出」—— 与 legacy 面同形。
 * **要求（客户端看到真实状态）未变**：HTTP 层的守住在 {@code StreamingErrorPathRuntimeTest}
 * （{@code face=v1 mode=before429} ⇒ 429）。</p>
 *
 * <p><b>#1300 更新：断言形态再变回「失败在 Mono 阶段抛出」</b>——「外层 Mono 200 + 冷流、
 * 错误在订阅 body 时才出现」意味着上游 HTTP 错误发生在
 * {@code BaseAdapter.processRequestWithRetry} 的 {@code onErrorResume} 已退出之后，
 * 流式配置的 {@code maxRetries} 形同虚设（issue #1300）。改为 {@code toEntityFlux} 后：
 * 响应头阶段的错误（非 2xx / 建连失败）在 Mono 内抛出 ⇒ 可被重试上下文捕获并换实例重试；
 * 拿到 2xx 之后才组装冷流。客户端可见的状态保真要求不变。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("#257 A：/v1 面按下游状态保真")
class StreamingV1DownstreamStatusTest {

    static {
        StepVerifier.setDefaultTimeout(Duration.ofSeconds(10));
    }

    private static final String DOWNSTREAM_PATH = "/chat/completions";

    @Mock
    private ResponseTransformer responseTransformer;

    private StreamingRequestProcessor processor;
    private ModelRouterProperties.ModelInstance instance;

    @BeforeEach
    void setUp() {
        when(responseTransformer.transformStreamChunk(anyString()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        processor = new StreamingRequestProcessor(responseTransformer);

        instance = new ModelRouterProperties.ModelInstance();
        instance.setInstanceId("inst-v1");
        instance.setName("gpt-4");
        instance.setBaseUrl("http://downstream.local");
    }

    @Test
    @DisplayName("#1300：/v1 面 + 下游 429 ⇒ 错误在 Mono 阶段抛出（重试上下文可捕获，状态保真）")
    void v1Face_downstream429_failsInOuterMono() {
        // #1300：修复前外层 Mono 一创建就完成（200 + 冷流），上游 HTTP 错误发生在订阅 body 时 ——
        // 那时 BaseAdapter.processRequestWithRetry 的 onErrorResume 已退出，重试不会发生。
        // 本用例直接断言「订阅 Mono 本身就抛出带真实状态的异常」：这是错误可被重试的充要条件。
        // 客户端可见的状态保真仍由 StreamingErrorPathRuntimeTest.v1FaceKeepsDownstream429 守住。
        StepVerifier.create(stream("/v1/chat/completions",
                errorResponse(HttpStatus.TOO_MANY_REQUESTS)))
                .expectErrorSatisfies(error -> {
                    assertInstanceOf(ResponseStatusException.class, error);
                    assertEquals(HttpStatus.TOO_MANY_REQUESTS,
                            ((ResponseStatusException) error).getStatusCode());
                    // P1：#1300 之后错误体不再被 releaseBody() 丢弃，上游 message 要透传到 reason
                    assertEquals("downstream rejected",
                            ((ResponseStatusException) error).getReason(),
                            "上游错误体里的 message 必须进 ResponseStatusException.reason");
                })
                .verify();
    }

    @Test
    @DisplayName("#1300：/v1 面 + 下游 401 ⇒ 以 401 在 Mono 阶段结束（客户端可据此换密钥而非盲目重试）")
    void v1Face_downstream401_failsInOuterMono() {
        StepVerifier.create(stream("/v1/chat/completions",
                errorResponse(HttpStatus.UNAUTHORIZED)))
                .expectErrorSatisfies(error -> assertEquals(HttpStatus.UNAUTHORIZED,
                        ((ResponseStatusException) error).getStatusCode()))
                .verify();
    }

    @Test
    @DisplayName("#1300：/v1/messages（Anthropic 面）同样在 Mono 阶段保真状态：429 ⇒ 429")
    void anthropicFace_alsoFailsInOuterMono() {
        StepVerifier.create(stream("/v1/messages",
                errorResponse(HttpStatus.TOO_MANY_REQUESTS)))
                .expectErrorSatisfies(error -> assertEquals(HttpStatus.TOO_MANY_REQUESTS,
                        ((ResponseStatusException) error).getStatusCode()))
                .verify();
    }

    @Test
    @DisplayName("/v1 面 + 下游正常 ⇒ 仍是 200 + 流（快失败不误伤成功路径）")
    void v1Face_downstreamOk_stillStreams() {
        Mono<? extends ResponseEntity<?>> result = stream("/v1/chat/completions", sseResponse(
                "data: {\"model\":\"gpt-4\",\"choices\":[{\"delta\":{\"content\":\"hi\"}}]}",
                "data: {\"model\":\"gpt-4\",\"choices\":[],\"usage\":{\"total_tokens\":3}}"));

        final ResponseEntity<?> response = result.block(Duration.ofSeconds(10));
        assertEquals(HttpStatus.OK, response.getStatusCode());
        StepVerifier.create(sseBody(response)).expectNextCount(2).verifyComplete();
    }

    @Test
    @DisplayName("#1300：legacy /api/** 面同样在 Mono 阶段抛出（重试生效；契约变更见注释）")
    void legacyFace_failsInOuterMonoToo() {
        // #1300 行为变更（申报）：修复前 legacy 面是「200 + 流内终止」（#257 有意保守保留），
        // 但那意味着上游 HTTP 错误发生在 body 订阅时、BaseAdapter 的重试上下文已退出 ⇒
        // 流式配置的 maxRetries 不生效（issue #1300）。两个面统一为「响应头阶段错误在 Mono 内抛出」：
        // 错误可被重试（换实例）；重试耗尽时客户端拿到真实状态 + 错误体，而非 200 + 流内异常。
        // 若维护者不接受该契约变化，退路 = 在 BaseAdapter 重试耗尽后把错误包装回「200 + 流内 error」
        //（需单独定夺，不在本修复内）。
        StepVerifier.create(stream("/api/v1/chat/completions",
                errorResponse(HttpStatus.TOO_MANY_REQUESTS)))
                .expectErrorSatisfies(error -> {
                    assertInstanceOf(ResponseStatusException.class, error);
                    assertEquals(HttpStatus.TOO_MANY_REQUESTS,
                            ((ResponseStatusException) error).getStatusCode());
                })
                .verify();
    }

    private Mono<? extends ResponseEntity<?>> stream(final String clientPath, final ClientResponse downstream) {
        return processor.processStreamingRequest(
                chatRequest(), "Bearer downstream", clientOf(downstream), DOWNSTREAM_PATH,
                instance, ServiceType.chat, "openai-compat", clientRequest(clientPath));
    }

    private static WebClient clientOf(final ClientResponse response) {
        return WebClient.builder().exchangeFunction(ignored -> Mono.just(response)).build();
    }

    private static ClientResponse errorResponse(final HttpStatus status) {
        return ClientResponse.create(status)
                .header("Content-Type", "application/json")
                .body("{\"error\":{\"message\":\"downstream rejected\"}}")
                .build();
    }

    private static ClientResponse sseResponse(final String... chunks) {
        final Flux<DataBuffer> body = Flux.fromArray(chunks).map(chunk -> buffer(chunk + "\n\n"));
        return ClientResponse.create(HttpStatus.OK)
                .header("Content-Type", "text/event-stream")
                .body(body)
                .build();
    }

    private static DataBuffer buffer(final String text) {
        return new DefaultDataBufferFactory().wrap(text.getBytes(StandardCharsets.UTF_8));
    }

    private static ServerHttpRequest clientRequest(final String path) {
        return MockServerHttpRequest.get(path).build();
    }

    @SuppressWarnings("unchecked")
    private static Flux<ServerSentEvent<String>> sseBody(final ResponseEntity<?> response) {
        return (Flux<ServerSentEvent<String>>) response.getBody();
    }

    private static ChatDTO.Request chatRequest() {
        return new ChatDTO.Request("gpt-4",
                List.of(new ChatDTO.Message("user", "hello", null)),
                true, 256, 0.0, null, null, null, null, null, null, null);
    }
}
