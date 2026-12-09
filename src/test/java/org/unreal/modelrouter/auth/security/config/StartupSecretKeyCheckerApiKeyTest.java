package org.unreal.modelrouter.auth.security.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.auth.security.config.properties.ApiKey;
import org.unreal.modelrouter.auth.security.config.properties.ApiKeyConfig;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 启动期 API Key 弱口令检查（#1459）.
 *
 * <p>覆盖三块：单值判定 {@code isWeakConfiguredApiKey}、列表定位
 * {@code weakConfiguredApiKeyLabels}、以及生产 / 非生产下的处置分支
 * {@code checkConfiguredApiKeys}。日志本身不参与断言 —— 断言的是「通过 / 不通过」。</p>
 */
class StartupSecretKeyCheckerApiKeyTest {

    private static ApiKey key(final String keyId, final String keyValue) {
        return ApiKey.builder().keyId(keyId).keyValue(keyValue).build();
    }

    private static StartupSecretKeyChecker checkerWith(final List<ApiKey> keys,
                                                       final MockEnvironment environment) {
        final ApiKeyConfig apiKeyConfig = new ApiKeyConfig();
        apiKeyConfig.setKeys(keys);
        final SecurityProperties properties = new SecurityProperties();
        properties.setApiKey(apiKeyConfig);
        final StartupSecretKeyChecker checker = new StartupSecretKeyChecker();
        ReflectionTestUtils.setField(checker, "securityProperties", properties);
        ReflectionTestUtils.setField(checker, "environment", environment);
        return checker;
    }

    private static boolean check(final List<ApiKey> keys, final boolean production) {
        return check(keys, production, new MockEnvironment());
    }

    private static boolean check(final List<ApiKey> keys, final boolean production,
                                 final MockEnvironment environment) {
        final StartupSecretKeyChecker checker = checkerWith(keys, environment);
        final Object result = ReflectionTestUtils.invokeMethod(checker, "checkConfiguredApiKeys", production);
        return Boolean.TRUE.equals(result);
    }

    @Nested
    @DisplayName("生产环境处置（#1570）")
    class ProductionHandling {

        @Test
        @DisplayName("默认拒绝：生产环境命中弱 Key 时 checkConfiguredApiKeys 返回 false")
        void rejectedByDefault() {
            assertThat(check(List.of(key("k1", "sk-test-api-key-12345678")), true)).isFalse();
        }

        @Test
        @DisplayName("显式放行：设置逃生开关后返回 true")
        void allowedWhenOptedIn() {
            // #1643：逃生舱现在统一走 Environment，-D / YAML / 命令行都从这里取；
            // 不再依赖 System.getProperty（MockEnvironment 能覆盖同一优先级语义）。
            final MockEnvironment environment = new MockEnvironment()
                    .withProperty("JAIRouter_ALLOW_WEAK_CONFIGURED_API_KEYS", "true");
            assertThat(check(List.of(key("k1", "sk-test-api-key-12345678")), true, environment)).isTrue();
        }

        @Test
        @DisplayName("非生产环境始终放行")
        void nonProductionAlwaysAllowed() {
            assertThat(check(List.of(key("k1", "sk-test-api-key-12345678")), false)).isTrue();
        }
    }

    @Nested
    @DisplayName("单值判定")
    class SingleValue {

        @Test
        @DisplayName("过短的 Key 视为弱口令")
        void tooShortIsWeak() {
            assertThat(StartupSecretKeyChecker.isWeakConfiguredApiKey("sk-test-api-key-12345678")).isTrue();
        }

        @Test
        @DisplayName("命中示例片段视为弱口令")
        void markerIsWeak() {
            assertThat(StartupSecretKeyChecker.isWeakConfiguredApiKey(
                    "sk-demoa1427b8c39e45f6a7b8c9d0e1f2a3b4")).isTrue();
            assertThat(StartupSecretKeyChecker.isWeakConfiguredApiKey(
                    "sk-changemeplease0a1b2c3d4e5f6a7b8c9")).isTrue();
        }

        @Test
        @DisplayName("字符种类过少视为弱口令")
        void lowEntropyIsWeak() {
            assertThat(StartupSecretKeyChecker.isWeakConfiguredApiKey(
                    "sk-aaaaaaaaaaaaaaaaaaaaaaaaaaaa")).isTrue();
            assertThat(StartupSecretKeyChecker.isWeakConfiguredApiKey(
                    "sk-ababababababababababababab")).isTrue();
        }

        @Test
        @DisplayName("够长且随机的 Key 不判弱")
        void randomLongKeyIsStrong() {
            assertThat(StartupSecretKeyChecker.isWeakConfiguredApiKey(
                    "sk-a8f3c9d2e1b4f6a7c3d5e9f0b2a4c6d8e7f19b2c")).isFalse();
            assertThat(StartupSecretKeyChecker.isWeakConfiguredApiKey(
                    "a8f3c9d2e1b4f6a7c3d5e9f0b2a4c6d8e7f19b2c")).isFalse();
        }

        @Test
        @DisplayName("空值与空白不判弱")
        void blankIsNotWeak() {
            assertThat(StartupSecretKeyChecker.isWeakConfiguredApiKey(null)).isFalse();
            assertThat(StartupSecretKeyChecker.isWeakConfiguredApiKey("")).isFalse();
            assertThat(StartupSecretKeyChecker.isWeakConfiguredApiKey("   ")).isFalse();
        }
    }

    @Nested
    @DisplayName("列表定位")
    class LabelList {

        @Test
        @DisplayName("空列表返回空")
        void emptyReturnsEmpty() {
            assertThat(StartupSecretKeyChecker.weakConfiguredApiKeyLabels(null)).isEmpty();
            assertThat(StartupSecretKeyChecker.weakConfiguredApiKeyLabels(List.of())).isEmpty();
        }

        @Test
        @DisplayName("只报告弱口令条目并带上位置与 keyId")
        void reportsOnlyWeakEntries() {
            final List<String> labels = StartupSecretKeyChecker.weakConfiguredApiKeyLabels(List.of(
                    key("strong-key", "sk-a8f3c9d2e1b4f6a7c3d5e9f0b2a4c6d8e7f19b2c"),
                    key("weak-key", "sk-test-api-key-12345678"),
                    key(null, "sk-demo-0a1b2c3d4e5f6a7b8c9d0e1f2a3b4")));

            assertThat(labels).hasSize(2);
            assertThat(labels.get(0)).contains("weak-key");
            assertThat(labels.get(1)).contains("第 3 个");
        }

        @Test
        @DisplayName("只有哈希的条目无法判断，不报告")
        void hashOnlyEntrySkipped() {
            final ApiKey hashOnly = ApiKey.builder().keyId("hash-only").keyHash("sha256:abcdef").build();

            assertThat(StartupSecretKeyChecker.weakConfiguredApiKeyLabels(List.of(hashOnly))).isEmpty();
        }
    }

    @Nested
    @DisplayName("生产/非生产处置")
    class GateDecision {

        @Test
        @DisplayName("生产环境命中弱口令即不通过")
        void productionRejectsWeakKey() {
            assertThat(check(List.of(key("k1", "sk-test-api-key-12345678")), true)).isFalse();
        }

        @Test
        @DisplayName("非生产环境只提醒，仍然通过")
        void nonProductionPassesWithWarning() {
            assertThat(check(List.of(key("k1", "sk-test-api-key-12345678")), false)).isTrue();
        }

        @Test
        @DisplayName("没有配置任何 Key 时通过")
        void emptyKeysPass() {
            assertThat(check(null, true)).isTrue();
            assertThat(check(List.of(), true)).isTrue();
        }

        @Test
        @DisplayName("全是强 Key 时通过")
        void strongKeysPass() {
            assertThat(check(List.of(
                    key("k1", "sk-a8f3c9d2e1b4f6a7c3d5e9f0b2a4c6d8e7f19b2c")), true)).isTrue();
        }
    }
}
