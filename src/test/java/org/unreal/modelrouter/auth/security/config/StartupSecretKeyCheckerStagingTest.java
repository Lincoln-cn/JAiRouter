package org.unreal.modelrouter.auth.security.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.env.Environment;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 启动门闩的环境判定（#1452）.
 *
 * <p>staging 与 prod / production 同一口径：它对外可达，且配置里没有默认密钥兜底，
 * 空密钥应当在启动期就被拒绝，而不是等到第一次登录才失败。</p>
 */
class StartupSecretKeyCheckerStagingTest {

    private static boolean productionFor(final String... profiles) {
        final Environment environment = mock(Environment.class);
        when(environment.getActiveProfiles()).thenReturn(profiles);
        final StartupSecretKeyChecker checker = new StartupSecretKeyChecker();
        ReflectionTestUtils.setField(checker, "environment", environment);
        final Object result = ReflectionTestUtils.invokeMethod(checker, "isProductionEnvironment");
        return Boolean.TRUE.equals(result);
    }

    @Test
    @DisplayName("staging 按生产口径处理")
    void stagingIsProductionLike() {
        assertThat(productionFor("staging")).isTrue();
    }

    @Test
    @DisplayName("prod 与 production 仍按生产口径处理")
    void prodAndProductionRemainProductionLike() {
        assertThat(productionFor("prod")).isTrue();
        assertThat(productionFor("production")).isTrue();
        assertThat(productionFor("PROD")).isTrue();
    }

    @Test
    @DisplayName("多个 profile 同时激活时，任一生产类 profile 即生效")
    void anyProductionProfileWins() {
        assertThat(productionFor("dev", "staging")).isTrue();
    }

    @Test
    @DisplayName("dev 不是生产类环境")
    void devIsNotProductionLike() {
        assertThat(productionFor("dev")).isFalse();
        assertThat(productionFor("test")).isFalse();
        assertThat(productionFor()).isFalse();
    }
}
