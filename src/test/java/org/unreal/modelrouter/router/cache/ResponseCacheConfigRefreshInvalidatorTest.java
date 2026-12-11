package org.unreal.modelrouter.router.cache;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.config.event.ConfigSyncEvent;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ResponseCacheConfigRefreshInvalidator} 单测（issue #1654 第 1 条）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("配置刷新时失效响应缓存")
class ResponseCacheConfigRefreshInvalidatorTest {

    @Mock
    private ResponseCacheService responseCacheService;

    @InjectMocks
    private ResponseCacheConfigRefreshInvalidator invalidator;

    @Test
    @DisplayName("REFRESH 事件触发整体失效")
    void refreshInvalidates() {
        when(responseCacheService.invalidateAll()).thenReturn(true);

        invalidator.onConfigSync(ConfigSyncEvent.refresh(Map.of()));

        verify(responseCacheService).invalidateAll();
    }

    @Test
    @DisplayName("ROLLBACK 事件同样触发失效")
    void rollbackInvalidates() {
        when(responseCacheService.invalidateAll()).thenReturn(true);

        invalidator.onConfigSync(ConfigSyncEvent.rollback(Map.of(), "chat"));

        verify(responseCacheService).invalidateAll();
    }

    @Test
    @DisplayName("INSTANCE_UPDATE 触发整体失效（实例/模型配置变更后旧输出不得继续回放）")
    void instanceUpdateInvalidates() {
        when(responseCacheService.invalidateAll()).thenReturn(true);

        invalidator.onConfigSync(ConfigSyncEvent.instanceUpdate(Map.of(), "chat"));

        verify(responseCacheService).invalidateAll();
    }

    @Test
    @DisplayName("MIGRATE 不影响已返回内容，不触发失效")
    void migrateDoesNotInvalidate() {
        invalidator.onConfigSync(new ConfigSyncEvent("MIGRATE", Map.of(), "chat", java.time.Instant.now()));

        verify(responseCacheService, never()).invalidateAll();
    }

    @Test
    @DisplayName("失效抛异常不向上传播，配置刷新不被阻断")
    void failureDoesNotPropagate() {
        when(responseCacheService.invalidateAll()).thenThrow(new IllegalStateException("boom"));

        assertDoesNotThrow(() -> invalidator.onConfigSync(ConfigSyncEvent.refresh(Map.of())));
        verify(responseCacheService).invalidateAll();
    }

    @Test
    @DisplayName("null 事件直接忽略")
    void nullEventIgnored() {
        assertDoesNotThrow(() -> invalidator.onConfigSync(null));
        verify(responseCacheService, never()).invalidateAll();
    }
}
