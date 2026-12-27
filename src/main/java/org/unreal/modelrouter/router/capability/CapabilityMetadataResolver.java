package org.unreal.modelrouter.router.capability;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 实例能力标签解析器（v3.11 主题 A 引入，词表随主题扩展）.
 *
 * <p>只读取当前 {@link Capability} 对应的保留键；其它 {@code capability.*}
 * 与普通业务标签不参与判断。值去除首尾空白后忽略大小写匹配 true / false，
 * 其余（包括空串）视为 {@link CapabilitySupport#UNKNOWN} 并对同一实例同一键只告警一次。</p>
 *
 * @since 3.11.0
 */
@Slf4j
@Component
public class CapabilityMetadataResolver {

    /** 已告警过的「实例 + 标签键」组合；避免热路径每个请求刷屏. */
    private final Set<String> warnedInvalidKeys = ConcurrentHashMap.newKeySet();

    /**
     * 解析实例对指定能力的声明状态.
     *
     * @param tags        实例原始 tags，可为 null
     * @param capability  能力（{@link Capability#TOOLS} / {@link Capability#VISION}）
     * @param instanceRef 实例标识，仅用于告警去重与日志
     * @return SUPPORTED / UNSUPPORTED / UNKNOWN
     */
    public CapabilitySupport resolve(final Map<String, String> tags,
                                     final Capability capability,
                                     final String instanceRef) {
        if (tags == null || capability == null) {
            return CapabilitySupport.UNKNOWN;
        }
        final String raw = tags.get(capability.tagKey());
        if (raw == null) {
            return CapabilitySupport.UNKNOWN;
        }
        final String normalized = raw.trim();
        if ("true".equalsIgnoreCase(normalized)) {
            return CapabilitySupport.SUPPORTED;
        }
        if ("false".equalsIgnoreCase(normalized)) {
            return CapabilitySupport.UNSUPPORTED;
        }
        final String reference = instanceRef == null || instanceRef.isBlank() ? "<unknown>" : instanceRef;
        if (warnedInvalidKeys.add(reference + '\u0000' + capability.tagKey())) {
            log.warn("实例 {} 的能力标签 {} 值非法（\"{}\"），按 UNKNOWN 处理",
                    reference, capability.tagKey(), raw);
        }
        return CapabilitySupport.UNKNOWN;
    }
}
