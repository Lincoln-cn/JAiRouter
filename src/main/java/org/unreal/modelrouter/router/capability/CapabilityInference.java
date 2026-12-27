package org.unreal.modelrouter.router.capability;

import org.unreal.modelrouter.common.dto.ChatDTO;
import org.unreal.modelrouter.router.model.ModelServiceRegistry.ServiceType;

import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 请求侧能力推断（纯函数，v3.11 主题 A 引入，v3.12 主题 A 扩充）.
 *
 * <p>只读取归一化后的 {@link ChatDTO.Request}：{@code tools()} 非空即需要
 * {@link Capability#TOOLS}；空数组 / null / 只有 tool_choice 均不推断。
 * {@code wireMessages()} 的某条消息 {@code content} 为数组且其中有对象块的
 * {@code type} 等于 {@code image_url} 时，需要 {@link Capability#VISION}。
 * 不读取模型名、供应商、自然语言，不查线程本地或数据库。</p>
 *
 * <p>旧版 OpenAI {@code functions} 不进入 {@link ChatDTO.Request}（DTO 没有该字段，
 * 网关也未实现其透传），因此这里不把它当作可用信号；支持旧协议属于独立的请求协议工作。</p>
 *
 * @since 3.11.0
 */
public final class CapabilityInference {

    private CapabilityInference() {
    }

    /**
     * 推断本次请求所需的模型能力.
     *
     * @param serviceType 服务类型；只有 {@link ServiceType#chat} 参与推断
     * @param requestDto  归一化请求 DTO；非 {@link ChatDTO.Request} 视为无信号
     * @return 不可变的能力集合；无正向识别时为空集（不加约束）
     */
    public static Set<Capability> infer(final ServiceType serviceType, final Object requestDto) {
        if (serviceType != ServiceType.chat || !(requestDto instanceof ChatDTO.Request request)) {
            return Set.of();
        }
        final EnumSet<Capability> required = EnumSet.noneOf(Capability.class);
        final List<Map<String, Object>> tools = request.tools();
        if (tools != null && !tools.isEmpty()) {
            required.add(Capability.TOOLS);
        }
        if (requiresVision(request)) {
            required.add(Capability.VISION);
        }
        return required.isEmpty() ? Set.of() : Collections.unmodifiableSet(required);
    }

    /**
     * 按 OpenAI wire 形状识别图片块，不校验 URL 合法性（由入口解析负责）.
     *
     * @param request 归一化请求
     * @return wireMessages 是否包含 {@code type=image_url} 的对象块
     */
    private static boolean requiresVision(final ChatDTO.Request request) {
        final List<Map<String, Object>> wireMessages = request.wireMessages();
        if (wireMessages == null) {
            return false;
        }
        for (final Map<String, Object> message : wireMessages) {
            if (message == null) {
                continue;
            }
            final Object content = message.get("content");
            if (!(content instanceof List<?> parts)) {
                continue;
            }
            for (final Object part : parts) {
                if (part instanceof Map<?, ?> partMap && "image_url".equals(partMap.get("type"))) {
                    return true;
                }
            }
        }
        return false;
    }
}
