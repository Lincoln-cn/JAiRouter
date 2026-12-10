package org.unreal.modelrouter.config.core;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;

/**
 * 默认 {@code @Async} 执行器的容量边界（#1654 第 7 条）。
 *
 * <p>Spring Boot 默认的 {@code applicationTaskExecutor} 队列容量是
 * {@link Integer#MAX_VALUE}：事件量一上来就无限堆积，最终把堆吃满。
 * 这里把它换成显式容量的线程池，并选择 {@code CallerRunsPolicy} ——
 * 队列满时由调用线程执行任务，形成背压而不是静默丢弃（这些 {@code @Async}
 * 监听器承担的是配置变更记录、版本历史、追踪归档等旁路写入，丢一条就是审计缺口）。</p>
 *
 * <p>与 {@code AuditAsyncConfig} 的分工：审计链路的执行器有独立的丢弃计数，
 * 那条链路允许丢（丢必须留痕）；默认执行器不允许丢，宁可让调用方慢一点。</p>
 *
 * @since 3.10.0
 */
@Configuration
public class ApplicationTaskExecutorConfig {

    /** 默认异步执行器 bean 名（Spring Boot 约定的主执行器名）。 */
    public static final String APPLICATION_TASK_EXECUTOR = "applicationTaskExecutor";

    /** 队列容量：最多积压 1000 个旁路任务，超出后由调用线程执行。 */
    static final int QUEUE_CAPACITY = 1000;

    @Bean(name = {APPLICATION_TASK_EXECUTOR, "taskExecutor"}, destroyMethod = "shutdown")
    public ThreadPoolTaskExecutor applicationTaskExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(8);
        executor.setMaxPoolSize(16);
        executor.setQueueCapacity(QUEUE_CAPACITY);
        executor.setKeepAliveSeconds(60);
        executor.setThreadNamePrefix("async-");
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(10);
        return executor;
    }
}
