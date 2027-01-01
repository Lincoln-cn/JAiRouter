package org.unreal.modelrouter.router.adapter.impl;

import io.opentelemetry.api.trace.Span;
import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.common.dto.EmbeddingDTO;
import org.unreal.modelrouter.common.dto.ImageEditDTO;
import org.unreal.modelrouter.common.dto.RerankDTO;
import org.unreal.modelrouter.common.dto.SttDTO;
import org.unreal.modelrouter.common.dto.TtsDTO;
import org.unreal.modelrouter.monitor.tracing.TracingContext;
import org.unreal.modelrouter.monitor.tracing.TracingContextHolder;
import org.unreal.modelrouter.router.adapter.AdapterCapabilities;
import org.unreal.modelrouter.router.adapter.BaseAdapter;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiRequestTransformer;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiResponseTransformer;

/**
 * OpenAI 兼容协议适配器的共享基类.
 *
 * <p>面向「上游直接说 OpenAI 协议」的产品（NVIDIA NIM、LM Studio、llama.cpp、Strata 等），
 * 复用网关既有的 {@link OpenAiRequestTransformer} / {@link OpenAiResponseTransformer} 做请求形状转换与
 * 响应归整，子类只需声明适配器类型与能力矩阵，不重复实现传输细节。</p>
 *
 * <p>约定：</p>
 * <ul>
 *   <li>{@link #transformRequest(Object, String)} 与 {@link NormalOpenAiAdapter} 一样按 DTO 类型分派，
 *       OpenAI 图像生成请求（imageGenerate）没有对应的转换器方法，按原样透传；</li>
 *   <li>认证头：与 vLLM 适配器同思路，模型名适配后若尚未带 {@code Bearer } 前缀则自动补上，
 *       空值原样返回 null（不发认证头）；</li>
 *   <li>流式与非流式响应统一委托 {@link OpenAiResponseTransformer}。</li>
 * </ul>
 */
public abstract class OpenAiCompatibleAdapter extends BaseAdapter {

    private static final String BEARER_PREFIX = "Bearer ";

    private final OpenAiRequestTransformer requestTransformer;
    private final OpenAiResponseTransformer responseTransformer;
    private final String adapterType;
    private final AdapterCapabilities capabilities;

    protected OpenAiCompatibleAdapter(final AdapterContext context,
                                      final RequestProcessingSupport requestSupport,
                                      final ResilienceSupport resilienceSupport,
                                      final OpenAiRequestTransformer openAiRequestTransformer,
                                      final OpenAiResponseTransformer openAiResponseTransformer,
                                      final String adapterType,
                                      final AdapterCapabilities capabilities) {
        super(context, requestSupport, resilienceSupport);
        this.requestTransformer = openAiRequestTransformer;
        this.responseTransformer = openAiResponseTransformer;
        this.adapterType = adapterType;
        this.capabilities = capabilities;
    }

    @Override
    public AdapterCapabilities supportCapability() {
        return capabilities;
    }

    @Override
    protected String getAdapterType() {
        return adapterType;
    }

    @Override
    protected Object transformRequest(final Object request, final String ignoredAdapterType) {
        addTracingAttributes(request);

        OpenAiRequestTransformer.ModelNameAdapter modelNameAdapter = this::adaptModelName;

        if (request instanceof ChatDTO.Request chatRequest) {
            return requestTransformer.transformChatRequest(chatRequest, modelNameAdapter);
        } else if (request instanceof EmbeddingDTO.Request embeddingRequest) {
            return requestTransformer.transformEmbeddingRequest(embeddingRequest, modelNameAdapter);
        } else if (request instanceof RerankDTO.Request rerankRequest) {
            return requestTransformer.transformRerankRequest(rerankRequest, modelNameAdapter);
        } else if (request instanceof TtsDTO.Request ttsRequest) {
            return requestTransformer.transformTtsRequest(ttsRequest, modelNameAdapter);
        } else if (request instanceof ImageEditDTO.Request imageEditRequest) {
            return requestTransformer.transformImageEditRequest(imageEditRequest, modelNameAdapter);
        } else if (request instanceof SttDTO.Request sttRequest) {
            return requestTransformer.transformSttRequest(sttRequest, modelNameAdapter);
        }

        return request;
    }

    /**
     * 添加追踪属性（与 NormalOpenAiAdapter 同口径，外加部署类型）。
     */
    private void addTracingAttributes(final Object request) {
        TracingContext tracingContext = TracingContextHolder.getCurrentContext();
        if (tracingContext == null || !tracingContext.isActive()) {
            return;
        }

        try {
            Span currentSpan = tracingContext.getCurrentSpan();
            if (currentSpan != null) {
                currentSpan.setAttribute("adapter.api_standard", "openai");
                currentSpan.setAttribute("adapter.version", "v1");
                currentSpan.setAttribute("adapter.deployment_type", adapterType);
            }
        } catch (RuntimeException e) {
            // 忽略追踪错误
        }
    }

    @Override
    protected Object transformResponse(final Object response, final String ignoredAdapterType) {
        return responseTransformer.transformResponse(response);
    }

    @Override
    protected String transformStreamChunk(final String chunk) {
        return responseTransformer.transformStreamChunk(chunk);
    }

    @Override
    protected String getAuthorizationHeader(final String authorization, final String ignoredAdapterType) {
        if (authorization == null || authorization.isBlank()) {
            return null;
        }
        if (authorization.regionMatches(true, 0, BEARER_PREFIX, 0, BEARER_PREFIX.length())) {
            return authorization;
        }
        return BEARER_PREFIX + authorization;
    }
}
