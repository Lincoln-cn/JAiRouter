package org.unreal.modelrouter.router.adapter.request;

import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.pii.PiiDetector;
import org.unreal.modelrouter.router.adapter.builder.RequestBuilder;
import org.unreal.modelrouter.router.adapter.metrics.AdapterMetricsRecorder;
import org.unreal.modelrouter.router.cache.ResponseCacheService;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * v2.9.9: NonStreamingRequestProcessor 响应缓存写挂载测试
 *
 * <p>验证写缓存判定：键非空(2xx 成功路径由 processJsonResponse 调用点结构保证)即写；
 * 键为空（流式/非确定性/未启用 → handler 不生成键）不写；数据 null / 服务未装配不写。
 */
@DisplayName("NonStreamingRequestProcessor 响应缓存写测试")
@ExtendWith(MockitoExtension.class)
class NonStreamingRequestProcessorCacheWriteTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private RequestBuilder requestBuilder;

    @Mock
    private AdapterMetricsRecorder metricsRecorder;

    @Mock
    private TokenUsageExtractor tokenUsageExtractor;

    @Mock
    private ResponseCacheService responseCacheService;

    /**
     * 非敏感探测桩（#1287(b)）：L1 写缓存前的启发式判定走它；piiDetector 为 null 时
     * isSensitivePayload 按 fail-safe 判为敏感、一律不写，会让本类「键非空即写」用例失真。
     */
    @Mock
    private PiiDetector piiDetector;

    private NonStreamingRequestProcessor processor;

    @BeforeEach
    void setUp() throws Exception {
        processor = new NonStreamingRequestProcessor(
                objectMapper, requestBuilder, metricsRecorder, tokenUsageExtractor);
        injectResponseCacheService(responseCacheService);
        org.mockito.Mockito.lenient()
                .when(piiDetector.containsSensitive(org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(false);
        final Field detectorField = NonStreamingRequestProcessor.class.getDeclaredField("piiDetector");
        detectorField.setAccessible(true);
        detectorField.set(processor, piiDetector);
    }

    @Test
    @DisplayName("2xx 成功路径: 键非空时写入缓存")
    void writesWhenCacheKeyPresent() {
        Map<String, Object> transformedData = Map.of("choices", "cached-answer");

        processor.cacheSuccessfulResponse("cache-key-1", transformedData);

        verify(responseCacheService).store("cache-key-1", transformedData);
    }

    @Test
    @DisplayName("非确定性/流式请求由键为空覆盖: 不写缓存")
    void skipsWhenCacheKeyNull() {
        processor.cacheSuccessfulResponse(null, Map.of("choices", "answer"));

        verify(responseCacheService, never()).store(any(), any());
    }

    @Test
    @DisplayName("#2109 非法 JSON 文本不进入精确缓存，回退为结构化下游对象")
    void replacesNonJsonTransformedTextWithStructuredDownstream() {
        final Map<String, Object> downstream = Map.of(
                "id", "chatcmpl-cached-2109",
                "choices", List.of(Map.of(
                        "index", 0,
                        "message", Map.of("role", "assistant", "content", "cached-answer"))));
        final String brokenText = downstream.toString();

        processor.cacheSuccessfulResponse("cache-key-1", brokenText, null, null, downstream);

        final ArgumentCaptor<Object> stored = ArgumentCaptor.forClass(Object.class);
        verify(responseCacheService).store(eq("cache-key-1"), stored.capture());
        assertEquals(downstream, stored.getValue());
    }

    @Test
    @DisplayName("数据为 null 时不写缓存")
    void skipsWhenDataNull() {
        processor.cacheSuccessfulResponse("cache-key-1", null);

        verify(responseCacheService, never()).store(any(), any());
    }

    @Test
    @DisplayName("缓存服务未装配时不抛异常且不写")
    void skipsWhenServiceNotInjected() throws Exception {
        injectResponseCacheService(null);

        processor.cacheSuccessfulResponse("cache-key-1", Map.of("choices", "answer"));

        // 无异常即通过
    }

    private void injectResponseCacheService(final ResponseCacheService service) throws Exception {
        Field field = NonStreamingRequestProcessor.class.getDeclaredField("responseCacheService");
        field.setAccessible(true);
        field.set(processor, service);
    }
}
