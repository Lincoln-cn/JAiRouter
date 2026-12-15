package org.unreal.modelrouter.router.circuitbreaker.monitor;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.when;

/**
 * #1912 的守卫：熔断器实例列表接口不能把同步 JPA 查询跑在 WebFlux 事件循环线程上。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("#1912 熔断器实例列表查询移出事件循环线程")
class CircuitBreakerMonitorControllerThreadGuardTest {

    @Mock
    private CircuitBreakerMonitorService monitorService;
    @Mock
    private CircuitBreakerEventRecorder eventRecorder;
    @Mock
    private CircuitBreakerAdminService adminService;

    @InjectMocks
    private CircuitBreakerMonitorController controller;

    @Test
    @DisplayName("GET /instances 的服务调用不在非阻塞事件循环线程上执行")
    void listInstancesRunsServiceCallOffEventLoop() {
        AtomicBoolean calledOnNonBlocking = new AtomicBoolean(false);
        when(adminService.listInstances()).thenAnswer(invocation -> {
            calledOnNonBlocking.set(Schedulers.isInNonBlockingThread());
            return List.<CircuitBreakerInstanceView>of();
        });

        ResponseEntity<List<CircuitBreakerInstanceView>> response =
                Mono.defer(() -> controller.listInstances())
                        .subscribeOn(Schedulers.parallel())
                        .block();

        assertNotNull(response);
        assertFalse(calledOnNonBlocking.get(), "实例列表查询不应在非阻塞事件循环线程上执行");
    }
}
