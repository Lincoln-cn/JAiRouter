package org.unreal.modelrouter.auth.security.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #1643：启动门闩的逃生舱也必须按「生效值」读取。
 *
 * <p>{@code JAIRouter_ALLOW_WEAK_CONFIGURED_API_KEYS} 原实现直接读
 * {@code System.getenv} → {@code System.getProperty}，绕开 {@code Environment}，
 * 与同类其它门闩（JWT 密钥、管理员口令）的取值口径不一致。现在统一走
 * {@code StartupSecretKeyChecker#resolveConfiguredValue}：环境变量 / 系统属性 /
 * 命令行参数三源都能生效。</p>
 */
class StartupSecretKeyCheckerEscapeHatchTest {

    private static StartupSecretKeyChecker checkerWith(final MockEnvironment environment) {
        final StartupSecretKeyChecker checker = new StartupSecretKeyChecker();
        ReflectionTestUtils.setField(checker, "environment", environment);
        return checker;
    }

    @Test
    @DisplayName("属性形式设为 true 时放行（-D 与 YAML 都能生效）")
    void allowsWhenPropertyIsTrue() {
        final MockEnvironment environment = new MockEnvironment()
                .withProperty("JAIRouter_ALLOW_WEAK_CONFIGURED_API_KEYS", "true");
        assertTrue(checkerWith(environment).allowWeakConfiguredApiKeys());
    }

    @Test
    @DisplayName("未设置或非 true 时保持默认拒绝")
    void deniesWhenNotExplicitlyEnabled() {
        assertFalse(checkerWith(new MockEnvironment()).allowWeakConfiguredApiKeys());
        final MockEnvironment explicitFalse = new MockEnvironment()
                .withProperty("JAIRouter_ALLOW_WEAK_CONFIGURED_API_KEYS", "false");
        assertFalse(checkerWith(explicitFalse).allowWeakConfiguredApiKeys());
    }
}
