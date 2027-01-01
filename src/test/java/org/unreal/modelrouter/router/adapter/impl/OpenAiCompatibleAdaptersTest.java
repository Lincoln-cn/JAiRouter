package org.unreal.modelrouter.router.adapter.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.common.dto.EmbeddingDTO;
import org.unreal.modelrouter.common.dto.ImageEditDTO;
import org.unreal.modelrouter.common.dto.ImageGenerateDTO;
import org.unreal.modelrouter.common.dto.RerankDTO;
import org.unreal.modelrouter.common.dto.SttDTO;
import org.unreal.modelrouter.common.dto.TtsDTO;
import org.unreal.modelrouter.router.adapter.AdapterCapabilities;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;
import org.unreal.modelrouter.router.adapter.tracing.AdapterTracingManager;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiRequestTransformer;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiResponseTransformer;
import org.unreal.modelrouter.router.adapter.transformer.ResponseTransformer;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * OpenAI 兼容内置适配器（NVIDIA / LM Studio / llama.cpp / Strata）的共享基类行为测试.
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("OpenAI 兼容适配器（NVIDIA / LM Studio / llama.cpp / Strata）")
class OpenAiCompatibleAdaptersTest {

    @Mock
    private AdapterContext context;
    @Mock
    private RequestProcessingSupport requestSupport;
    @Mock
    private ResilienceSupport resilienceSupport;
    @Mock
    private ResponseTransformer responseTransformer;
    @Mock
    private AdapterTracingManager tracingManager;
    @Mock
    private OpenAiRequestTransformer openAiRequestTransformer;
    @Mock
    private OpenAiResponseTransformer openAiResponseTransformer;

    private NvidiaAdapter nvidia;
    private LmStudioAdapter lmStudio;
    private LlamaCppAdapter llamaCpp;
    private StrataAdapter strata;

    @BeforeEach
    void setUp() {
        lenient().when(requestSupport.getResponseTransformer()).thenReturn(responseTransformer);
        lenient().when(resilienceSupport.getTracingManager()).thenReturn(tracingManager);
        lenient().when(responseTransformer.adaptModelName(anyString()))
                .thenAnswer(invocation -> invocation.getArgument(0));
        nvidia = new NvidiaAdapter(context, requestSupport, resilienceSupport,
                openAiRequestTransformer, openAiResponseTransformer);
        lmStudio = new LmStudioAdapter(context, requestSupport, resilienceSupport,
                openAiRequestTransformer, openAiResponseTransformer);
        llamaCpp = new LlamaCppAdapter(context, requestSupport, resilienceSupport,
                openAiRequestTransformer, openAiResponseTransformer);
        strata = new StrataAdapter(context, requestSupport, resilienceSupport,
                openAiRequestTransformer, openAiResponseTransformer);
    }

    @Test
    @DisplayName("适配器类型名唯一，能力矩阵按各自上游端点收敛")
    void adapterTypesAndCapabilities() {
        assertEquals("nvidia", nvidia.getAdapterType());
        assertOnlyCapabilities(nvidia.supportCapability(),
                "chat", "embedding", "imageGenerate", "streaming", "visionInput");

        assertEquals("lmstudio", lmStudio.getAdapterType());
        assertOnlyCapabilities(lmStudio.supportCapability(),
                "chat", "embedding", "streaming", "visionInput");

        assertEquals("llamacpp", llamaCpp.getAdapterType());
        assertOnlyCapabilities(llamaCpp.supportCapability(),
                "chat", "embedding", "rerank", "streaming", "visionInput");

        assertEquals("strata", strata.getAdapterType());
        assertOnlyCapabilities(strata.supportCapability(),
                "chat", "imageGenerate", "streaming", "visionInput");

        // contains(ServiceType) 与具名 getter 口径一致
        assertTrue(nvidia.supportCapability().contains(ModelServiceRegistry.ServiceType.imgGen));
        assertFalse(nvidia.supportCapability().contains(ModelServiceRegistry.ServiceType.rerank));
        assertTrue(llamaCpp.supportCapability().contains(ModelServiceRegistry.ServiceType.rerank));
        assertFalse(strata.supportCapability().contains(ModelServiceRegistry.ServiceType.embedding));
    }

    @Test
    @DisplayName("transformRequest 按 DTO 类型分派，模型名适配回调委托统一链")
    void transformRequestDispatchesByDtoType() {
        ChatDTO.Request chat = new ChatDTO.Request("gpt-4", Collections.emptyList(), false, 100,
                0.7, 0.9, null, null, null, null, null, null);
        EmbeddingDTO.Request embedding = new EmbeddingDTO.Request("text-embedding", "hello",
                null, null, null, null);
        RerankDTO.Request rerank = new RerankDTO.Request("reranker", "q", List.of("a", "b"), 1, true, null);
        TtsDTO.Request tts = new TtsDTO.Request("tts-1", "hello", "alloy", "mp3", 1.0);
        ImageEditDTO.Request imageEdit = new ImageEditDTO.Request(List.of(), "make it blue",
                null, null, null, "gpt-image-1", 1, null, null, null, null, null,
                "1024x1024", false, null);
        SttDTO.Request stt = new SttDTO.Request("whisper-1", null, "zh", null, "json", 0.0);

        Object chatOut = new Object();
        Object embeddingOut = new Object();
        Object rerankOut = new Object();
        Object ttsOut = new Object();
        Object imageEditOut = new Object();
        Object sttOut = new Object();

        when(openAiRequestTransformer.transformChatRequest(same(chat), any())).thenReturn(chatOut);
        when(openAiRequestTransformer.transformEmbeddingRequest(same(embedding), any())).thenReturn(embeddingOut);
        when(openAiRequestTransformer.transformRerankRequest(same(rerank), any())).thenReturn(rerankOut);
        when(openAiRequestTransformer.transformTtsRequest(same(tts), any())).thenReturn(ttsOut);
        when(openAiRequestTransformer.transformImageEditRequest(same(imageEdit), any())).thenReturn(imageEditOut);
        when(openAiRequestTransformer.transformSttRequest(same(stt), any())).thenReturn(sttOut);

        assertSame(chatOut, lmStudio.transformRequest(chat, "lmstudio"));
        assertSame(embeddingOut, nvidia.transformRequest(embedding, "nvidia"));
        assertSame(rerankOut, llamaCpp.transformRequest(rerank, "llamacpp"));
        assertSame(ttsOut, lmStudio.transformRequest(tts, "lmstudio"));
        assertSame(imageEditOut, nvidia.transformRequest(imageEdit, "nvidia"));
        assertSame(sttOut, lmStudio.transformRequest(stt, "lmstudio"));

        verify(openAiRequestTransformer).transformChatRequest(same(chat), any());
        verify(openAiRequestTransformer).transformEmbeddingRequest(same(embedding), any());
        verify(openAiRequestTransformer).transformRerankRequest(same(rerank), any());
        verify(openAiRequestTransformer).transformTtsRequest(same(tts), any());
        verify(openAiRequestTransformer).transformImageEditRequest(same(imageEdit), any());
        verify(openAiRequestTransformer).transformSttRequest(same(stt), any());

        ArgumentCaptor<OpenAiRequestTransformer.ModelNameAdapter> captor =
                ArgumentCaptor.forClass(OpenAiRequestTransformer.ModelNameAdapter.class);
        verify(openAiRequestTransformer).transformChatRequest(same(chat), captor.capture());
        when(responseTransformer.adaptModelName("alias")).thenReturn("mapped");
        assertEquals("mapped", captor.getValue().adaptModelName("alias"));
    }

    @Test
    @DisplayName("图像生成请求与未知对象原样透传，不调用任何 DTO 转换")
    void transformRequestPassesThroughImageGenerateAndUnknownObjects() {
        ImageGenerateDTO.Request imageGenerate = new ImageGenerateDTO.Request("a cat", "qwen-image",
                1, null, null, "1024x1024", null, null);
        assertSame(imageGenerate, strata.transformRequest(imageGenerate, "strata"));
        assertSame(imageGenerate, nvidia.transformRequest(imageGenerate, "nvidia"));

        Object unknown = "some-payload";
        assertSame(unknown, llamaCpp.transformRequest(unknown, "llamacpp"));
        verifyNoInteractions(openAiRequestTransformer);
    }

    @Test
    @DisplayName("响应与流式 chunk 委托 OpenAiResponseTransformer")
    void responseAndStreamChunkDelegateToOpenAiResponseTransformer() {
        when(openAiResponseTransformer.transformResponse("raw")).thenReturn("standard-response");
        assertEquals("standard-response", nvidia.transformResponse("raw", "nvidia"));

        when(openAiResponseTransformer.transformStreamChunk("data: {}")).thenReturn("{}");
        assertEquals("{}", llamaCpp.transformStreamChunk("data: {}"));
        assertEquals("{}", strata.transformStreamChunk("data: {}"));
    }

    @Test
    @DisplayName("认证头自动补 Bearer 前缀且不重复，空值不发认证头")
    void authorizationHeaderAddsBearerPrefixOnceAndHandlesBlank() {
        assertEquals("Bearer sk-test", nvidia.getAuthorizationHeader("sk-test", "nvidia"));
        assertEquals("Bearer sk-test", nvidia.getAuthorizationHeader("Bearer sk-test", "nvidia"));
        assertEquals("bearer sk-test", nvidia.getAuthorizationHeader("bearer sk-test", "nvidia"));
        assertNull(strata.getAuthorizationHeader(null, "strata"));
        assertNull(strata.getAuthorizationHeader("   ", "strata"));
    }

    private static void assertOnlyCapabilities(final AdapterCapabilities caps, final String... expectedTrue) {
        final Set<String> expected = Set.of(expectedTrue);
        assertEquals(expected.contains("chat"), caps.isSupportChat(), "chat");
        assertEquals(expected.contains("embedding"), caps.isSupportEmbedding(), "embedding");
        assertEquals(expected.contains("rerank"), caps.isSupportRerank(), "rerank");
        assertEquals(expected.contains("tts"), caps.isSupportTts(), "tts");
        assertEquals(expected.contains("stt"), caps.isSupportStt(), "stt");
        assertEquals(expected.contains("imageGenerate"), caps.isSupportImageGenerate(), "imageGenerate");
        assertEquals(expected.contains("imageEdit"), caps.isSupportImageEdit(), "imageEdit");
        assertEquals(expected.contains("streaming"), caps.isSupportStreaming(), "streaming");
        assertEquals(expected.contains("visionInput"), caps.isSupportVisionInput(), "visionInput");
    }
}
