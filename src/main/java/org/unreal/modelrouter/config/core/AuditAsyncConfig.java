package org.unreal.modelrouter.config.core;

import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * 审计事件的专用异步执行器（#1651）。
 *
 * <p>审计监听器原先走 Spring Boot 默认的 {@code applicationTaskExecutor}：队列容量无界、
 * 拒绝策略是 {@code AbortPolicy}，队列/线程池一满任务就被拒，而拒绝异常又消失在
 * {@code publishEvent} 的调用栈里 —— 审计记录无声丢失。</p>
 *
 * <p>这里给审计一条独立的、容量显式的通道：队列满时丢弃任务，但必须留痕 ——
 * 打 {@code jairouter.audit.dropped} 指标并写一条 ERROR 日志。审计是旁路记录，
 * 不允许反过来拖垮认证链路。</p>
 *
 * @since 3.10.0
 */
@Configuration
public class AuditAsyncConfig {

    private static final Logger log = LoggerFactory.getLogger(AuditAsyncConfig.class);

    /** 审计监听器使用的执行器 bean 名。 */
    public static final String AUDIT_TASK_EXECUTOR = "auditTaskExecutor";

    /** 审计任务被拒绝（队列满）的累计条数。 */
    public static final String METRIC_DROPPED = "jairouter.audit.dropped";

    /** 队列容量：突发流量下最多积压 2000 条审计。 */
    static final int QUEUE_CAPACITY = 2000;

    @Bean(name = AUDIT_TASK_EXECUTOR, destroyMethod = "shutdown")
    public ThreadPoolTaskExecutor auditTaskExecutor(final ObjectProvider<MeterRegistry> meterRegistryProvider) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(4);
        executor.setQueueCapacity(QUEUE_CAPACITY);
        executor.setKeepAliveSeconds(60);
        executor.setThreadNamePrefix("audit-");
        executor.setRejectedExecutionHandler((runnable, pool) -> {
            MeterRegistry registry = meterRegistryProvider.getIfAvailable();
            if (registry != null) {
                registry.counter(METRIC_DROPPED).increment();
            }
            log.error("审计任务队列已满（active={}, queue={}），本条审计记录被丢弃",
                    pool.getActiveCount(), pool.getQueue().size());
        });
        return executor;
    }
}
