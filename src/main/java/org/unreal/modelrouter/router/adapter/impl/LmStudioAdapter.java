package org.unreal.modelrouter.router.adapter.impl;

import org.unreal.modelrouter.router.adapter.AdapterCapabilities;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiRequestTransformer;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiResponseTransformer;

/**
 * LM Studio 适配器.
 *
 * <p>面向 LM Studio 本地服务（默认 {@code http://localhost:1234}）的 OpenAI 兼容接口：
 * {@code GET /v1/models}、{@code POST /v1/chat/completions}、{@code POST /v1/embeddings}、
 * {@code POST /v1/completions}、{@code POST /v1/responses}、{@code POST /v1/decisions}。
 * 本地模式通常不校验 API Key，但配置了 Key 时本适配器会自动补 {@code Bearer } 前缀。</p>
 *
 * <p>LM Studio 未提供 rerank/TTS/STT/图像生成与图像编辑端点，这些能力保持 false；
 * 多模态模型通过 OpenAI {@code image_url} 内容块接受图片输入，故开启 visionInput。
 * 注意：{@code /v1/responses} 与 {@code /v1/decisions} 属于 LM Studio 自有的扩展端点，
 * 本网关的 chat 请求走标准 {@code /v1/chat/completions}，不涉及这两个端点。</p>
 */
public class LmStudioAdapter extends OpenAiCompatibleAdapter {

    public static final String ADAPTER_TYPE = "lmstudio";

    public LmStudioAdapter(final AdapterContext context,
                           final RequestProcessingSupport requestSupport,
                           final ResilienceSupport resilienceSupport,
                           final OpenAiRequestTransformer openAiRequestTransformer,
                           final OpenAiResponseTransformer openAiResponseTransformer) {
        super(context, requestSupport, resilienceSupport,
                openAiRequestTransformer, openAiResponseTransformer,
                ADAPTER_TYPE,
                AdapterCapabilities.builder()
                        .chat(true)
                        .embedding(true)
                        .streaming(true)
                        .visionInput(true)
                        .build());
    }
}
