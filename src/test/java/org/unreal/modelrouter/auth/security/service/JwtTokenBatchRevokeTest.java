package org.unreal.modelrouter.auth.security.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.unreal.modelrouter.auth.security.authentication.JwtTokenValidator;
import org.unreal.modelrouter.auth.security.config.properties.JwtConfig;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.common.dto.BatchRevokeResult;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 批量撤销JWT令牌测试（issue #1297：批量撤销是 fire-and-forget）
 *
 * <p>核心断言是时序：返回的 {@link Mono} 必须等待全部令牌撤销完成才发出信号
 * （旧实现 {@code Mono.fromRunnable} + {@code subscribe} 会立刻完成，可能一条都没
 * 撤销成功就返回了）。用例覆盖：全部成功 / 一个失败且带慢撤销 / 全部失败 /
 * 空列表；A/B 反证 = 把实现改回 fire-and-forget 后本类时序断言必须红。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class JwtTokenBatchRevokeTest {

    private static final String TOKEN_A = "token-a";
    private static final String TOKEN_B = "token-b";
    private static final String TOKEN_C = "token-c";

    @Mock
    private JwtTokenValidator jwtTokenValidator;

    private JwtTokenRefreshService tokenRefreshService;

    @BeforeEach
    void setUp() {
        // 初始化安全配置（模板取自 JwtTokenRefreshServiceTest）
        SecurityProperties securityProperties = new SecurityProperties();
        JwtConfig jwtConfig = new JwtConfig();
        jwtConfig.setEnabled(true);
        jwtConfig.setExpirationMinutes(60);
        jwtConfig.setRefreshExpirationDays(7);
        jwtConfig.setBlacklistEnabled(true);
        securityProperties.setJwt(jwtConfig);

        when(jwtTokenValidator.extractUserId(anyString())).thenReturn(Mono.just("test-user-id"));
        when(jwtTokenValidator.extractUserIdAllowExpired(anyString())).thenReturn(Mono.just("test-user-id"));

        tokenRefreshService = new JwtTokenRefreshService(jwtTokenValidator, securityProperties);
    }

    @Test
    @DisplayName("全部成功：摘要 failed=0 且每个令牌都调用了撤销")
    void batchRevoke_allSuccess_revokesEveryTokenAndReportsCleanSummary() {
        when(jwtTokenValidator.blacklistToken(TOKEN_A)).thenReturn(Mono.empty());
        when(jwtTokenValidator.blacklistToken(TOKEN_B)).thenReturn(Mono.empty());
        when(jwtTokenValidator.blacklistToken(TOKEN_C)).thenReturn(Mono.empty());

        Mono<BatchRevokeResult> result = tokenRefreshService.revokeTokens(
                Arrays.asList(TOKEN_A, TOKEN_B, TOKEN_C));

        StepVerifier.create(result)
                .assertNext(summary -> {
                    assertEquals(3, summary.getTotal());
                    assertEquals(3, summary.getSucceeded());
                    assertEquals(0, summary.getFailed());
                    assertTrue(summary.getFailures().isEmpty());
                })
                .verifyComplete();

        // verifyComplete() 后逐个断言：每个令牌都被真正撤销
        verify(jwtTokenValidator).blacklistToken(TOKEN_A);
        verify(jwtTokenValidator).blacklistToken(TOKEN_B);
        verify(jwtTokenValidator).blacklistToken(TOKEN_C);
    }

    @Test
    @DisplayName("一个失败：摘要 failed=1、其余仍被撤销、且方法等全部完成后才完成")
    void batchRevoke_oneFailureWithSlowStub_waitsForAllRevokesToFinish() {
        AtomicBoolean slowRevocationFinished = new AtomicBoolean(false);

        when(jwtTokenValidator.blacklistToken(TOKEN_A)).thenReturn(Mono.empty());
        when(jwtTokenValidator.blacklistToken(TOKEN_B))
                .thenReturn(Mono.error(new RuntimeException("黑名单写入失败")));
        // 慢撤销：200ms 后才结束并打标记 —— 用于验证「Mono 发出前 revoke 已全部结束」
        when(jwtTokenValidator.blacklistToken(TOKEN_C)).thenReturn(
                Mono.delay(Duration.ofMillis(200))
                        .doOnSuccess(v -> slowRevocationFinished.set(true))
                        .then());

        Mono<BatchRevokeResult> result = tokenRefreshService.revokeTokens(
                Arrays.asList(TOKEN_A, TOKEN_B, TOKEN_C));

        StepVerifier.create(result)
                // 先消费 onSubscribe（订阅信号本身不算业务信号）
                .expectSubscription()
                // 时序断言一：订阅后 100ms 内不得有 onNext/onComplete —— fire-and-forget 会立刻完成
                .expectNoEvent(Duration.ofMillis(100))
                // 时序断言二：信号发出的时刻，慢撤销必须已经结束
                .assertNext(summary -> {
                    assertEquals(3, summary.getTotal());
                    assertEquals(2, summary.getSucceeded());
                    assertEquals(1, summary.getFailed());
                    // #1279 语义：单条失败必须在摘要里留痕，不再只靠日志吞掉
                    assertEquals(1, summary.getFailures().size());
                    assertTrue(summary.getFailures().get(0).contains("黑名单写入失败"));
                    assertTrue(slowRevocationFinished.get(),
                            "返回的 Mono 发出信号前，全部 revoke 必须已经结束");
                })
                .verifyComplete();

        // 失败不中断其余令牌：A、C 仍被撤销
        verify(jwtTokenValidator).blacklistToken(TOKEN_A);
        verify(jwtTokenValidator).blacklistToken(TOKEN_C);
    }

    @Test
    @DisplayName("全部失败：摘要 failed=N 且逐条留痕")
    void batchRevoke_allFailures_reportsFailedSummaryWithTraces() {
        when(jwtTokenValidator.blacklistToken(TOKEN_A))
                .thenReturn(Mono.error(new RuntimeException("失败A")));
        when(jwtTokenValidator.blacklistToken(TOKEN_B))
                .thenReturn(Mono.error(new RuntimeException("失败B")));

        Mono<BatchRevokeResult> result = tokenRefreshService.revokeTokens(
                Arrays.asList(TOKEN_A, TOKEN_B));

        StepVerifier.create(result)
                .assertNext(summary -> {
                    assertEquals(2, summary.getTotal());
                    assertEquals(0, summary.getSucceeded());
                    assertEquals(2, summary.getFailed());
                    assertEquals(2, summary.getFailures().size());
                })
                .verifyComplete();
    }

    @Test
    @DisplayName("空列表与 null 列表：空摘要不报错、不触发任何撤销")
    void batchRevoke_emptyOrNullList_returnsEmptySummaryWithoutRevoking() {
        Mono<BatchRevokeResult> emptyResult = tokenRefreshService.revokeTokens(Collections.emptyList());
        StepVerifier.create(emptyResult)
                .assertNext(summary -> {
                    assertEquals(0, summary.getTotal());
                    assertEquals(0, summary.getSucceeded());
                    assertEquals(0, summary.getFailed());
                })
                .verifyComplete();

        Mono<BatchRevokeResult> nullResult = tokenRefreshService.revokeTokens(null);
        StepVerifier.create(nullResult)
                .assertNext(summary -> assertEquals(0, summary.getTotal()))
                .verifyComplete();

        // 空/null 列表不得触发任何撤销
        verify(jwtTokenValidator, never()).blacklistToken(anyString());
    }
}
