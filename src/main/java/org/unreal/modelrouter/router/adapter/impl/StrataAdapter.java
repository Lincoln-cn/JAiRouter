package org.unreal.modelrouter.router.adapter.impl;

import org.unreal.modelrouter.router.adapter.AdapterCapabilities;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiRequestTransformer;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiResponseTransformer;

/**
 * Strata 适配器.
 *
 * <p>面向 Strata（{@code src/strata/serve/server.py}）的本地服务端：聊天补全走 OpenAI 兼容的
 * {@code POST /v1/chat/completions}（也可走 Anthropic 风格的 {@code POST /v1/messages}，
 * 本网关适配器按 OpenAI 协议对接），模型发现走 {@code GET /v1/models}；服务端另提供
 * {@code /models}、{@code /props}、{@code /slots}、{@code /health}、{@code /mcp} 等管理与工具端点。</p>
 *
 * <p>可选能力：</p>
 * <ul>
 *   <li>图像生成：仅在以 {@code --images qwen-image} 之类配置启动服务端时才挂载
 *       {@code POST /v1/images/generations}（OpenAI 形状，另支持 {@code seed}/{@code steps}），
 *       未配置时返回 404（{@code images_not_set_up}）；</li>
 *   <li>视觉输入：仅在以 {@code --vision} 启动（配置 strata-vision）时支持，OpenAI
 *       {@code image_url} 内容块与 Anthropic image 块由 strata-vision 处理，故开启 visionInput，
 *       实际部署需确认服务端已启用视觉；</li>
 *   <li>嵌入、重排序：Strata 服务端不提供 {@code /v1/embeddings} 与 {@code /v1/rerank}，保持 false。</li>
 * </ul>
 *
 * <p>注意：Strata 对请求中的 model 做严格校验（别名的家族前缀匹配，未知模型返回
 * {@code model_not_found}，除非以 {@code strict_model=false} 放开），而本适配器沿用网关统一的
 * 模型名适配链（由实例/服务配置的模型映射决定）；请确保实例侧配置的模型名与 Strata
 * 实际加载的模型或别名一致。</p>
 */
public class StrataAdapter extends OpenAiCompatibleAdapter {

    public static final String ADAPTER_TYPE = "strata";

    public StrataAdapter(final AdapterContext context,
                         final RequestProcessingSupport requestSupport,
                         final ResilienceSupport resilienceSupport,
                         final OpenAiRequestTransformer openAiRequestTransformer,
                         final OpenAiResponseTransformer openAiResponseTransformer) {
        super(context, requestSupport, resilienceSupport,
                openAiRequestTransformer, openAiResponseTransformer,
                ADAPTER_TYPE,
                AdapterCapabilities.builder()
                        .chat(true)
                        .imageGenerate(true)
                        .streaming(true)
                        .visionInput(true)
                        .build());
    }
}
