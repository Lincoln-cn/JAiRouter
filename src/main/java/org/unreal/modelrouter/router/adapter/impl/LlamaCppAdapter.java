package org.unreal.modelrouter.router.adapter.impl;

import org.unreal.modelrouter.router.adapter.AdapterCapabilities;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiRequestTransformer;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiResponseTransformer;

/**
 * llama.cpp（llama-server）适配器.
 *
 * <p>面向 llama.cpp 的 HTTP 服务端（默认 {@code http://127.0.0.1:8080}）：
 * {@code POST /v1/chat/completions}、{@code POST /v1/completions}、{@code POST /v1/embeddings}、
 * {@code GET /v1/models}，以及需要 {@code --rerank}/{@code --reranking} 启动参数才会挂载的
 * {@code POST /v1/rerank}（{@code /v1/reranking} 为别名）。</p>
 *
 * <p>rerank 请求为 Jina 风格（{@code model/query/documents/top_n/return_documents}），响应为
 * {@code results[].index/relevance_score}，与 {@link OpenAiRequestTransformer} /
 * {@link OpenAiResponseTransformer} 的输出口径一致，故开启 rerank 能力；若上游未以
 * {@code --rerank} 启动，该端点会返回 404，需在实例层面按实际部署情况决定是否路由重排请求。</p>
 *
 * <p>llama.cpp 不提供 TTS/STT/图像生成/图像编辑，这些能力保持 false；多模态模型经
 * {@code image_url} 内容块接受图片输入，故开启 visionInput。</p>
 */
public class LlamaCppAdapter extends OpenAiCompatibleAdapter {

    public static final String ADAPTER_TYPE = "llamacpp";

    public LlamaCppAdapter(final AdapterContext context,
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
                        .rerank(true)
                        .streaming(true)
                        .visionInput(true)
                        .build());
    }
}
