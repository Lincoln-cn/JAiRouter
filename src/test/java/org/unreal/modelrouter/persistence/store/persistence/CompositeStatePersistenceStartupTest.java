package org.unreal.modelrouter.persistence.store.persistence;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Mono;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1652：ApplicationReadyEvent 上不得串行 block 探测各层健康。
 *
 * <p>修复前 Redis 不可达时启动同步等 5s×N；修复后事件线程立即返回，
 * 先用本地 H2 提供读写，选层在 boundedElastic 上完成。</p>
 */
@DisplayName("#1652 启动选层不阻塞就绪事件")
class CompositeStatePersistenceStartupTest {

    private CompositeStatePersistenceServiceImpl newComposite(RedisStatePersistenceServiceImpl redis,
                                                             H2StatePersistenceServiceImpl h2,
                                                             FileStatePersistenceServiceImpl file) {
        CompositeStatePersistenceServiceImpl composite = new CompositeStatePersistenceServiceImpl();
        ReflectionTestUtils.setField(composite, "redisService", redis);
        ReflectionTestUtils.setField(composite, "h2Service", h2);
        ReflectionTestUtils.setField(composite, "fileService", file);
        return composite;
    }

    private void stubTiers(RedisStatePersistenceServiceImpl redis,
                           H2StatePersistenceServiceImpl h2,
                           FileStatePersistenceServiceImpl file) {
        when(redis.getTierName()).thenReturn("redis");
        when(redis.getTierPriority()).thenReturn(0);
        when(h2.getTierName()).thenReturn("h2");
        when(h2.getTierPriority()).thenReturn(1);
        when(file.getTierName()).thenReturn("file");
        when(file.getTierPriority()).thenReturn(2);
    }

    @Test
    @DisplayName("Redis 健康探测永挂时，就绪回调立即返回且 H2 立即可用")
    void doesNotBlockOnHangingRedisHealthProbe() {
        RedisStatePersistenceServiceImpl redis = Mockito.mock(RedisStatePersistenceServiceImpl.class);
        H2StatePersistenceServiceImpl h2 = Mockito.mock(H2StatePersistenceServiceImpl.class);
        FileStatePersistenceServiceImpl file = Mockito.mock(FileStatePersistenceServiceImpl.class);
        stubTiers(redis, h2, file);
        when(redis.isHealthy()).thenReturn(Mono.never());
        when(h2.isHealthy()).thenReturn(Mono.just(true));
        when(h2.save(any(), anyString(), any())).thenReturn(Mono.just(true));

        CompositeStatePersistenceServiceImpl composite = newComposite(redis, h2, file);
        composite.onApplicationReady();

        // 事件线程已返回：此刻选层还没做完（Redis 的 block 在后台等超时），但读写有 H2 兜底
        assertEquals("h2", composite.getActiveTierName());
        assertEquals(Boolean.TRUE, composite.save(StatePersistenceService.StateType.CUSTOM, "k",
                Map.of("v", 1)).block());
        verify(h2).save(any(), anyString(), any());

        // 探测确实被放到了另一个线程（而不是同步执行）
        verify(redis, timeout(2000)).isHealthy();
    }

    @Test
    @DisplayName("Redis 可用时后台选层完成后自动切到 Redis")
    void switchesToRedisAfterBackgroundSelection() throws InterruptedException {
        RedisStatePersistenceServiceImpl redis = Mockito.mock(RedisStatePersistenceServiceImpl.class);
        H2StatePersistenceServiceImpl h2 = Mockito.mock(H2StatePersistenceServiceImpl.class);
        FileStatePersistenceServiceImpl file = Mockito.mock(FileStatePersistenceServiceImpl.class);
        stubTiers(redis, h2, file);
        when(redis.isHealthy()).thenReturn(Mono.just(true));
        when(h2.isHealthy()).thenReturn(Mono.just(true));

        CompositeStatePersistenceServiceImpl composite = newComposite(redis, h2, file);
        composite.onApplicationReady();

        long deadline = System.currentTimeMillis() + 3000;
        while (!"redis".equals(composite.getActiveTierName()) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
        }
        assertEquals("redis", composite.getActiveTierName());
    }

    @Test
    @DisplayName("选层抛异常保持 H2 兜底，不中断启动")
    void selectionFailureKeepsH2Fallback() {
        RedisStatePersistenceServiceImpl redis = Mockito.mock(RedisStatePersistenceServiceImpl.class);
        H2StatePersistenceServiceImpl h2 = Mockito.mock(H2StatePersistenceServiceImpl.class);
        FileStatePersistenceServiceImpl file = Mockito.mock(FileStatePersistenceServiceImpl.class);
        stubTiers(redis, h2, file);
        when(redis.isHealthy()).thenThrow(new IllegalStateException("boom"));
        when(h2.isHealthy()).thenReturn(Mono.just(true));

        CompositeStatePersistenceServiceImpl composite = newComposite(redis, h2, file);
        composite.onApplicationReady();

        verify(redis, timeout(2000)).isHealthy();
        assertEquals("h2", composite.getActiveTierName());
        verify(h2, never()).save(any(), anyString(), any());
    }
}
