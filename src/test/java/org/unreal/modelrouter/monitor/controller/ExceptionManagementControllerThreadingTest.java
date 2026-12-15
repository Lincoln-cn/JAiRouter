package org.unreal.modelrouter.monitor.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.auth.security.permission.DataScopeResolver;
import org.unreal.modelrouter.monitor.dto.ExceptionStatisticsDTO;
import org.unreal.modelrouter.monitor.service.ExceptionManagementService;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.when;

/**
 * issue #1914：异常管理读接口的同步 JPA 查询不得落在非阻塞事件循环线程上。
 */
@ExtendWith(MockitoExtension.class)
class ExceptionManagementControllerThreadingTest {

    @Mock
    private ExceptionManagementService exceptionManagementService;

    @Mock
    private DataScopeResolver dataScopeResolver;

    private ExceptionManagementController controller;

    @BeforeEach
    void setUp() {
        controller = new ExceptionManagementController(exceptionManagementService, dataScopeResolver);
        when(dataScopeResolver.resolveWithKeys(any(), any(), any()))
                .thenReturn(Mono.just(DataScope.unrestricted()));
    }

    @Test
    void statisticsQueryRunsOffEventLoop() {
        final AtomicBoolean calledOnNonBlockingThread = new AtomicBoolean(true);
        when(exceptionManagementService.getExceptionStatistics(any(), any(), any()))
                .thenAnswer(invocation -> {
                    calledOnNonBlockingThread.set(Schedulers.isInNonBlockingThread());
                    return new ExceptionStatisticsDTO();
                });

        controller.getExceptionStatistics(null, null, null)
                .subscribeOn(Schedulers.parallel())
                .block();

        assertFalse(calledOnNonBlockingThread.get(),
                "异常统计查询应在有界弹性线程池执行，而不是事件循环线程");
    }

    @Test
    void recentEventsQueryRunsOffEventLoop() {
        final AtomicBoolean calledOnNonBlockingThread = new AtomicBoolean(true);
        when(exceptionManagementService.getRecentExceptionEvents(anyInt(), any()))
                .thenAnswer(invocation -> {
                    calledOnNonBlockingThread.set(Schedulers.isInNonBlockingThread());
                    return java.util.List.of();
                });

        controller.getRecentExceptionEvents(5, null)
                .subscribeOn(Schedulers.parallel())
                .block();

        assertFalse(calledOnNonBlockingThread.get(),
                "最近异常事件查询应在有界弹性线程池执行，而不是事件循环线程");
    }
}
