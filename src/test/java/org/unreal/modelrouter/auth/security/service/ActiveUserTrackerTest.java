package org.unreal.modelrouter.auth.security.service;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.auth.security.authentication.JwtTokenValidator;
import org.unreal.modelrouter.auth.security.config.CustomReactiveAuthenticationManager;
import org.unreal.modelrouter.auth.security.config.properties.ApiKey;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.model.ApiKeyAuthentication;
import org.unreal.modelrouter.auth.security.model.JwtAuthentication;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 最近活跃主体追踪器及其认证挂点测试（issue #1404）。
 *
 * <p>口径 = 最近 5 分钟内至少成功认证过一次的**去重主体数**：同一主体连续认证仍计 1，
 * 不同主体累加；认证失败不计入。</p>
 *
 * <p><b>A/B 反证</b>（2026-12-04 实测，红文见 PR 正文）：把
 * {@code CustomReactiveAuthenticationManager#recordActiveUser} 里的
 * {@code activeUserTracker.touch(...)} 调用注释掉后，
 * {@link #apiKeyAuthenticationSuccessIsCountedAsActiveUser} 与
 * {@link #jwtAuthenticationSuccessIsCountedAsActiveUser} 同时转红（gauge 恒 0）——
 * 证明「不 touch 时 gauge 为 0」，也即挂点确实是唯一写入口。</p>
 */
@DisplayName("ActiveUserTracker 活跃主体数埋点（#1404）")
class ActiveUserTrackerTest {

    private static final String METRIC = "jairouter.security.active.users";

    private SimpleMeterRegistry meterRegistry;
    private ActiveUserTracker tracker;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        tracker = new ActiveUserTracker();
        injectRegistry(tracker, meterRegistry);
        tracker.registerActiveUsersMetric();
    }

    @Test
    @DisplayName("gauge 按注册名注册成功，未有任何认证时为 0")
    void gaugeIsRegisteredAndStartsAtZero() {
        Gauge gauge = meterRegistry.find(METRIC).gauge();

        assertNotNull(gauge, "注册后 find(\"" + METRIC + "\").gauge() 必须非 null");
        assertEquals(0.0, gauge.value(), 0.001, "不 touch 时 gauge 必须是 0");
    }

    @Test
    @DisplayName("touch 一个主体后 gauge 变为 1；同一主体重复 touch 仍计 1（去重）")
    void touchRaisesTheGaugeAndDeduplicatesByPrincipal() {
        tracker.touch("alice");
        assertEquals(1.0, gaugeValue(), 0.001, "touch 后必须 > 0");

        tracker.touch("alice");
        tracker.touch("alice");
        assertEquals(1.0, gaugeValue(), 0.001, "同一主体重复认证仍计 1（口径是去重主体数）");

        tracker.touch("bob");
        assertEquals(2.0, gaugeValue(), 0.001, "不同主体累加");
    }

    @Test
    @DisplayName("主体名为 null / 空白时不计入（无法去重的匿名主体不进口径）")
    void blankPrincipalIsIgnored() {
        tracker.touch(null);
        tracker.touch("");
        tracker.touch("   ");

        assertEquals(0.0, gaugeValue(), 0.001, "空白主体不该计入");
    }

    @Test
    @DisplayName("API Key 认证成功后计入活跃主体（挂点在认证管理器出口）")
    void apiKeyAuthenticationSuccessIsCountedAsActiveUser() {
        ApiKeyService apiKeyService = mock(ApiKeyService.class);
        when(apiKeyService.validateApiKey(anyString(), any(), any()))
                .thenReturn(Mono.just(ApiKey.builder().keyId("key-alpha").build()));

        CustomReactiveAuthenticationManager manager =
                new CustomReactiveAuthenticationManager(apiKeyService, mock(JwtTokenValidator.class),
                        enabledProperties(), tracker);

        manager.authenticate(new ApiKeyAuthentication("sk-secret")).block();

        assertEquals(1.0, gaugeValue(), 0.001,
                "API Key 认证成功后 gauge 必须为 1 —— 读到 0 说明 touch 没接上（A/B 反证点）");
    }

    @Test
    @DisplayName("JWT 认证成功后计入活跃主体（同一挂点覆盖两类认证）")
    void jwtAuthenticationSuccessIsCountedAsActiveUser() {
        JwtTokenValidator jwtTokenValidator = mock(JwtTokenValidator.class);
        when(jwtTokenValidator.validateToken("token-1"))
                .thenReturn(Mono.just(new JwtAuthentication("alice", "token-1", java.util.List.of("USER"))));

        CustomReactiveAuthenticationManager manager =
                new CustomReactiveAuthenticationManager(mock(ApiKeyService.class), jwtTokenValidator,
                        enabledProperties(), tracker);

        manager.authenticate(new JwtAuthentication("token-1")).block();

        assertEquals(1.0, gaugeValue(), 0.001,
                "JWT 认证成功后 gauge 必须为 1 —— 读到 0 说明 touch 没接上（A/B 反证点）");
    }

    @Test
    @DisplayName("两类主体先后认证累加为 2；认证失败不计入")
    void mixedPrincipalsAccumulateAndFailuresDoNotCount() {
        ApiKeyService apiKeyService = mock(ApiKeyService.class);
        when(apiKeyService.validateApiKey(anyString(), any(), any()))
                .thenReturn(Mono.just(ApiKey.builder().keyId("key-alpha").build()))
                .thenReturn(Mono.error(new IllegalArgumentException("无效 API Key")));
        JwtTokenValidator jwtTokenValidator = mock(JwtTokenValidator.class);
        when(jwtTokenValidator.validateToken("token-1"))
                .thenReturn(Mono.just(new JwtAuthentication("alice", "token-1", java.util.List.of("USER"))));

        CustomReactiveAuthenticationManager manager =
                new CustomReactiveAuthenticationManager(apiKeyService, jwtTokenValidator,
                        enabledProperties(), tracker);

        manager.authenticate(new ApiKeyAuthentication("sk-secret")).block();
        manager.authenticate(new JwtAuthentication("token-1")).block();
        assertEquals(2.0, gaugeValue(), 0.001, "API Key 主体 + JWT 主体 = 2");

        try {
            manager.authenticate(new ApiKeyAuthentication("sk-bad")).block();
        } catch (RuntimeException expected) {
            // 认证失败按设计抛出，此处吞掉只为了断言「失败不计入」
        }
        assertEquals(2.0, gaugeValue(), 0.001, "认证失败不得计入活跃主体");
    }

    // ======== 工具方法 ========

    private double gaugeValue() {
        Gauge gauge = meterRegistry.find(METRIC).gauge();
        assertNotNull(gauge, "gauge 必须已注册");
        return gauge.value();
    }

    private static SecurityProperties enabledProperties() {
        SecurityProperties properties = new SecurityProperties();
        properties.getApiKey().setEnabled(true);
        properties.getJwt().setEnabled(true);
        return properties;
    }

    /** meterRegistry 字段是 {@code @Autowired(required = false)}，单测里用反射注入 */
    private static void injectRegistry(ActiveUserTracker target, SimpleMeterRegistry registry) {
        try {
            java.lang.reflect.Field field = ActiveUserTracker.class.getDeclaredField("meterRegistry");
            field.setAccessible(true);
            field.set(target, registry);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("注入 meterRegistry 失败", e);
        }
    }
}
