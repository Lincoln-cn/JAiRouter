package org.unreal.modelrouter.monitor.callhistory;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.auth.security.permission.DataScopeResolver;
import org.unreal.modelrouter.monitor.callhistory.dto.CallHistoryQueryDTO;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * issue #1914：调用历史读接口的同步 JPA 查询不得落在非阻塞事件循环线程上。
 */
@ExtendWith(MockitoExtension.class)
class ApiCallHistoryControllerThreadingTest {

    @Mock
    private ApiCallHistoryService callHistoryService;

    @Mock
    private ApiCallHistoryRecorder callHistoryRecorder;

    @Mock
    private SecurityAuditService securityAuditService;

    @Mock
    private DataScopeResolver dataScopeResolver;

    private ApiCallHistoryController controller;

    @BeforeEach
    void setUp() {
        controller = new ApiCallHistoryController(callHistoryService, callHistoryRecorder,
                securityAuditService, dataScopeResolver);
        when(dataScopeResolver.resolveWithKeys(any(), any(), any()))
                .thenReturn(Mono.just(DataScope.unrestricted()));
    }

    @Test
    void queryRunsOffEventLoop() {
        final AtomicBoolean calledOnNonBlockingThread = new AtomicBoolean(true);
        when(callHistoryService.query(any(), any()))
                .thenAnswer(invocation -> {
                    calledOnNonBlockingThread.set(Schedulers.isInNonBlockingThread());
                    return new PageImpl<>(List.of());
                });

        controller.query(new CallHistoryQueryDTO(), null)
                .subscribeOn(Schedulers.parallel())
                .block();

        assertFalse(calledOnNonBlockingThread.get(),
                "调用历史分页查询应在有界弹性线程池执行，而不是事件循环线程");
    }
}
