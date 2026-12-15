package org.unreal.modelrouter.persistence.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.auth.security.permission.DataScopeResolver;
import org.unreal.modelrouter.monitor.dto.TokenUsageStatisticsDTO;
import org.unreal.modelrouter.monitor.service.TokenUsageService;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;

/**
 * issue #1914：Token 用量读接口的同步 JPA 查询不得落在非阻塞事件循环线程上。
 */
@ExtendWith(MockitoExtension.class)
class TokenUsageControllerThreadingTest {

    @Mock
    private TokenUsageService tokenUsageService;

    @Mock
    private DataScopeResolver dataScopeResolver;

    private TokenUsageController controller;

    @BeforeEach
    void setUp() {
        controller = new TokenUsageController(tokenUsageService, dataScopeResolver);
        when(dataScopeResolver.resolveWithKeys(any(), any(), any()))
                .thenReturn(Mono.just(DataScope.unrestricted()));
    }

    @Test
    void tokenUsageStatisticsRunsOffEventLoop() {
        final AtomicBoolean calledOnNonBlockingThread = new AtomicBoolean(true);
        when(tokenUsageService.getTokenUsageStatistics(any(), any(), any()))
                .thenAnswer(invocation -> {
                    calledOnNonBlockingThread.set(Schedulers.isInNonBlockingThread());
                    return new TokenUsageStatisticsDTO();
                });

        controller.getTokenUsageStatistics(null, null, null)
                .subscribeOn(Schedulers.parallel())
                .block();

        assertFalse(calledOnNonBlockingThread.get(),
                "Token 用量统计查询应在有界弹性线程池执行，而不是事件循环线程");
    }

    @Test
    void recentUsageRunsOffEventLoop() {
        final AtomicBoolean calledOnNonBlockingThread = new AtomicBoolean(true);
        when(tokenUsageService.getRecentUsage(anyInt(), any()))
                .thenAnswer(invocation -> {
                    calledOnNonBlockingThread.set(Schedulers.isInNonBlockingThread());
                    return java.util.List.of();
                });

        controller.getRecentUsage(20, null)
                .subscribeOn(Schedulers.parallel())
                .block();

        assertFalse(calledOnNonBlockingThread.get(),
                "最近用量查询应在有界弹性线程池执行，而不是事件循环线程");
    }
}
