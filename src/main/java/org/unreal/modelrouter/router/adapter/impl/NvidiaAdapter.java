package org.unreal.modelrouter.router.adapter.impl;

import org.unreal.modelrouter.router.adapter.AdapterCapabilities;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiRequestTransformer;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiResponseTransformer;

/**
 * NVIDIA 适配器.
 *
 * <p>面向 NVIDIA 云端 NIM（{@code https://integrate.api.nvidia.com/v1}）与自托管 NIM 容器：
 * 聊天补全走 OpenAI 兼容的 {@code POST /v1/chat/completions}（{@code Authorization: Bearer <NVIDIA_API_KEY>}），
 * 嵌入走 {@code POST /v1/embeddings}；自托管 NVIDIA Visual GenAI NIM 额外提供 OpenAI 兼容的
 * {@code POST /v1/images/generations}，故开启 imageGenerate。</p>
 *
 * <p>能力收敛说明：NVIDIA 的 rerank 端点是 {@code POST /v1/ranking}（字段为
 * {@code model/query/passages/top_n}），与本网关 OpenAiRequestTransformer 产出的 Jina 风格
 * {@code /rerank} 请求（{@code query/documents}）口径不同，故能力设为 false，避免路由后静默报错；
 * 云端 TTS/STT 走 Riva 专用接口而非 OpenAI 协议，同样不开启。</p>
 */
public class NvidiaAdapter extends OpenAiCompatibleAdapter {

    public static final String ADAPTER_TYPE = "nvidia";

    public NvidiaAdapter(final AdapterContext context,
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
                        .imageGenerate(true)
                        .streaming(true)
                        .visionInput(true)
                        .build());
    }
}
