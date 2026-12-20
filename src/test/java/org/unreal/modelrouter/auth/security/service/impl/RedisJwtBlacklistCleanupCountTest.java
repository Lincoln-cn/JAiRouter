package org.unreal.modelrouter.auth.security.service.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.ReactiveRedisTemplate;
import org.springframework.data.redis.core.ReactiveSetOperations;
import org.springframework.data.redis.core.ReactiveValueOperations;
import org.unreal.modelrouter.common.dto.TokenBlacklistEntry;
import org.unreal.modelrouter.common.util.JacksonHelper;
import org.unreal.modelrouter.persistence.store.StoreManager;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * #2014：Redis 黑名单过期清理必须返回真实删除数。
 *
 * <p>此前 {@link RedisJwtBlacklistServiceImpl#cleanupExpiredEntriesWithCount()}
 * 无论真实删了多少条都固定返回 {@code 0L}，Redis 异常时也被吞掉记成「成功清理 0 条」。
 * 这里用 Redis 模板 mock 覆盖三条语义：只统计真的删掉的过期条目；未过期条目仍拦截；
 * Redis 异常向上传播而不是虚构 0。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("#2014 Redis 黑名单过期清理真实计数")
class RedisJwtBlacklistCleanupCountTest {

    private static final String INDEX_KEY = "jwt:blacklist_index";
    private static final String PREFIX = "jwt:blacklist:";

    @Mock
    private ReactiveRedisTemplate<String, String> redisTemplate;

    @Mock
    private ReactiveSetOperations<String, String> setOps;

    @Mock
    private ReactiveValueOperations<String, String> valueOps;

    @Mock
    private StoreManager storeManager;

    private RedisJwtBlacklistServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new RedisJwtBlacklistServiceImpl(redisTemplate, storeManager);
        lenient().when(redisTemplate.opsForSet()).thenReturn(setOps);
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
        lenient().when(setOps.remove(anyString(), any(Object[].class))).thenReturn(Mono.just(1L));
    }

    private static String entryJson(final String tokenHash, final LocalDateTime expiresAt) {
        final TokenBlacklistEntry entry = new TokenBlacklistEntry(
                tokenHash, expiresAt, "test cleanup", "tester", expiresAt.minusHours(1));
        try {
            return JacksonHelper.getObjectMapper().writeValueAsString(entry);
        } catch (final Exception e) {
            throw new IllegalStateException("serialize blacklist entry failed", e);
        }
    }

    @Test
    @DisplayName("只统计实际删除成功的过期条目，未过期条目清理后仍拦截")
    void cleanupCountsOnlyDeletedExpiredEntries() {
        final LocalDateTime now = LocalDateTime.now();
        when(setOps.members(INDEX_KEY)).thenReturn(Flux.just("expired-a", "expired-b", "live-c"));
        when(valueOps.get(PREFIX + "expired-a"))
                .thenReturn(Mono.just(entryJson("expired-a", now.minusMinutes(5))));
        when(valueOps.get(PREFIX + "expired-b"))
                .thenReturn(Mono.just(entryJson("expired-b", now.minusMinutes(1))));
        when(valueOps.get(PREFIX + "live-c"))
                .thenReturn(Mono.just(entryJson("live-c", now.plusHours(2))));
        when(redisTemplate.delete(PREFIX + "expired-a")).thenReturn(Mono.just(1L));
        // 第二条在清理前已被并发删掉：DEL 返回 0，不能计进「清理数量」。
        when(redisTemplate.delete(PREFIX + "expired-b")).thenReturn(Mono.just(0L));

        final Long removed = service.cleanupExpiredEntriesWithCount().block();

        assertEquals(1L, removed, "只有 DEL 返回删除数 > 0 的过期条目才计数");
        verify(redisTemplate).delete(PREFIX + "expired-a");
        verify(redisTemplate).delete(PREFIX + "expired-b");
        verify(redisTemplate, never()).delete(PREFIX + "live-c");
        verify(setOps).remove(eq(INDEX_KEY), eq("expired-a"));
        verify(setOps).remove(eq(INDEX_KEY), eq("expired-b"));
        verify(setOps, never()).remove(eq(INDEX_KEY), eq("live-c"));

        // 未过期条目仍保留在黑名单中（清理不会误删、也不会误放行）。
        when(redisTemplate.hasKey(PREFIX + "live-c")).thenReturn(Mono.just(true));
        assertTrue(Boolean.TRUE.equals(service.isBlacklisted("live-c").block()),
                "未过期的条目清理后仍应被拦截");
        verify(redisTemplate, never()).delete(PREFIX + "live-c");
        verifyNoInteractions(storeManager);
    }

    @Test
    @DisplayName("没有过期条目时返回 0 而不是空 Mono")
    void cleanupReturnsZeroWhenNothingExpired() {
        final LocalDateTime now = LocalDateTime.now();
        when(setOps.members(INDEX_KEY)).thenReturn(Flux.just("live-c"));
        when(valueOps.get(PREFIX + "live-c"))
                .thenReturn(Mono.just(entryJson("live-c", now.plusHours(2))));

        final Long removed = service.cleanupExpiredEntriesWithCount().block();

        assertEquals(0L, removed);
        verify(redisTemplate, never()).delete(anyString());
        verifyNoInteractions(storeManager);
    }

    @Test
    @DisplayName("Redis 清理失败时以错误终止，不回落为成功删除 0 条")
    void cleanupPropagatesRedisFailure() {
        when(setOps.members(INDEX_KEY))
                .thenReturn(Flux.error(new IllegalStateException("redis unavailable")));

        StepVerifier.create(service.cleanupExpiredEntriesWithCount())
                .expectErrorMatches(error -> error instanceof IllegalStateException
                        && "redis unavailable".equals(error.getMessage()))
                .verify();

        verifyNoInteractions(storeManager);
    }

    @Test
    @DisplayName("Mono<Void> 版本委托给计数版本，同样完成真实删除")
    void voidCleanupDelegatesToCountedCleanup() {
        final LocalDateTime now = LocalDateTime.now();
        when(setOps.members(INDEX_KEY)).thenReturn(Flux.just("expired-a"));
        when(valueOps.get(PREFIX + "expired-a"))
                .thenReturn(Mono.just(entryJson("expired-a", now.minusMinutes(1))));
        when(redisTemplate.delete(PREFIX + "expired-a")).thenReturn(Mono.just(1L));

        StepVerifier.create(service.cleanupExpiredEntries()).verifyComplete();

        verify(redisTemplate).delete(PREFIX + "expired-a");
        verify(setOps).remove(eq(INDEX_KEY), eq("expired-a"));
    }
}
