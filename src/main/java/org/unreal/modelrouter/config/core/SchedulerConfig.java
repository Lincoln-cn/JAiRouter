package org.unreal.modelrouter.config.core;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.util.ErrorHandler;

/**
 * 全局定时任务调度器配置。
 *
 * <p>#1640：全仓 {@code @Scheduled} 共用这一个池，原实现只设了线程名前缀与池大小：
 * 停机时默认「不等任务完成、不等待终止」，清理/归档任务可能停在半途；任务抛出的异常
 * 只被默认的 {@code LOG_AND_SUPPRESS} 抑制、没有统一打点。这里显式配置：
 * <ul>
 *   <li>停机等待正在执行的任务完成，最多 30s；</li>
 *   <li>统一 {@link ErrorHandler}：记录任务异常（含堆栈）后继续，下一次照常触发。</li>
 * </ul>
 */
@Slf4j
@Configuration
public class SchedulerConfig {

    /** 调度池大小：与 {@code @Scheduled} 数量相比偏小，长任务应迁往独立池（见 #1640）。 */
    public static final int POOL_SIZE = 10;

    /** 停机时等待在途任务完成的上限（秒）。 */
    public static final int AWAIT_TERMINATION_SECONDS = 30;

    @Bean
    public TaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("scheduler-task-");
        scheduler.setPoolSize(POOL_SIZE);
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(AWAIT_TERMINATION_SECONDS);
        scheduler.setErrorHandler(loggingErrorHandler());
        scheduler.initialize();
        return scheduler;
    }

    /**
     * 定时任务统一异常出口：记录后继续，不 rethrow（Spring 的语义同样是「抑制后等下一次触发」）。
     *
     * @return 记录型 ErrorHandler
     */
    static ErrorHandler loggingErrorHandler() {
        return ex -> log.error("定时任务执行失败：{}", ex.getMessage(), ex);
    }
}
