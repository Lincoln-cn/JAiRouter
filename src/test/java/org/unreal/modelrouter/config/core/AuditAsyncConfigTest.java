package org.unreal.modelrouter.config.core;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link AuditAsyncConfig}：审计执行器必须有界，队列满时丢弃但不抛异常，且留下指标（#1651）。
 */
class AuditAsyncConfigTest {

    @SuppressWarnings("unchecked")
    private static ObjectProvider<MeterRegistry> registryProvider(final MeterRegistry registry) {
        ObjectProvider<MeterRegistry> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(registry);
        return provider;
    }

    @Test
    void executorUsesBoundedPoolAndBoundedQueue() {
        ThreadPoolTaskExecutor executor = new AuditAsyncConfig().auditTaskExecutor(registryProvider(new SimpleMeterRegistry()));
        executor.initialize();
        try {
            assertThat(executor.getCorePoolSize()).isEqualTo(2);
            assertThat(executor.getMaxPoolSize()).isEqualTo(4);
            assertThat(executor.getThreadPoolExecutor().getQueue().remainingCapacity())
                    .isEqualTo(AuditAsyncConfig.QUEUE_CAPACITY);
        } finally {
            executor.shutdown();
        }
    }

    @Test
    void rejectedTaskIsDroppedAndCountedInsteadOfThrowing() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ThreadPoolTaskExecutor executor = new AuditAsyncConfig().auditTaskExecutor(registryProvider(registry));
        executor.initialize();
        try {
            ThreadPoolExecutor pool = executor.getThreadPoolExecutor();
            // 直接触发拒绝处理器：证明它会吞掉任务并计数，而不是把异常抛回发布方
            pool.getRejectedExecutionHandler().rejectedExecution(() -> { }, pool);
            assertThat(registry.counter(AuditAsyncConfig.METRIC_DROPPED).count()).isEqualTo(1.0);
        } finally {
            executor.shutdown();
        }
    }
}
