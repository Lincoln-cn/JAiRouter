package org.unreal.modelrouter.monitor.tracing.config;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * 安全配置
 *
 * <p>字段与消费方（issue #224 / #2139 逐项核对过）：</p>
 * <ul>
 *   <li><b>真正生效</b>：{@code sanitization.enabled} / {@code inherit-global-rules} /
 *       {@code additional-patterns} / {@code sensitive-attributes}（{@code TracingSanitizationService}，issue #2139 接线）、
 *       {@code access-control.allowed-roles}（{@code TracingSecurityManager}）；{@code sanitization.enabled} 与
 *       {@code access-control.enabled}（无字段，见 {@code TracingSecurityAutoConfiguration}）还是 Bean 注册条件。</li>
 *   <li>{@code encryption.enabled} 只作为 Bean 注册条件被 {@code @ConditionalOnProperty} 读取（无运行时行为字段）。</li>
 * </ul>
 *
 * <p><b>已删除（issue #2139）</b>：{@code access-control.restrict-trace-access} /
 * {@code enable-role-based-filtering}（零消费方、只被回显），{@code encryption.algorithm} /
 * {@code key-size} / {@code key-management.auto-rotation}（只被回显，加密实现是独立组件、不读这些字段）。
 * 此前（#224 批 B）已删除 audit.*、data-retention.*、字段级访问控制等零消费方字段。需要真实能力时，
 * **先实现消费方，再按字段实名加回来**。</p>
 */
@Data
public class TracingSecurityConfig {
    private SanitizationConfig sanitization = new SanitizationConfig();
    private AccessControlConfig accessControl = new AccessControlConfig();
    private EncryptionConfig encryption = new EncryptionConfig();

    /** 脱敏配置；全部字段由 {@code TracingSanitizationService} 消费（issue #2139 接线）。 */
    @Data
    public static class SanitizationConfig {
        private boolean enabled = true;
        private boolean inheritGlobalRules = true;
        private List<String> additionalPatterns = new ArrayList<>();
        private List<String> sensitiveAttributes = new ArrayList<>();
    }

    @Data
    public static class AccessControlConfig {
        private List<String> allowedRoles = new ArrayList<>();
    }

    @Data
    public static class EncryptionConfig {
        private boolean enabled = false;
    }
}
