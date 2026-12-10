package org.unreal.modelrouter.config.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #1654 第 7 条：默认 @Async 执行器必须有显式队列上限，且不允许静默丢弃。
 */
@DisplayName("ApplicationTaskExecutorConfig 容量边界（#1654 第 7 条）")
class ApplicationTaskExecutorConfigTest {

    @Test
    @DisplayName("队列有界、拒绝策略是 CallerRuns（背压而非丢弃）")
    void executorIsBoundedAndUsesBackpressure() {
        final ThreadPoolTaskExecutor executor = new ApplicationTaskExecutorConfig().applicationTaskExecutor();
        executor.initialize();

        assertEquals(ApplicationTaskExecutorConfig.QUEUE_CAPACITY, executor.getQueueCapacity());
        assertTrue(executor.getQueueCapacity() > 0, "不能让队列无界（默认值 Integer.MAX_VALUE）");
        assertEquals(8, executor.getCorePoolSize());
        assertEquals(16, executor.getMaxPoolSize());
        assertTrue(executor.getThreadPoolExecutor().getRejectedExecutionHandler()
                instanceof ThreadPoolExecutor.CallerRunsPolicy);
        executor.shutdown();
    }
}
