package org.unreal.modelrouter.config.core;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #1640 守卫：调度器必须配置优雅停机与统一错误出口。
 *
 * <p>这些属性没有公开 getter，因此从 {@code ThreadPoolTaskScheduler} / 父类字段读；
 * 断言写成具体值（30s / 10 线程）是为了让「有人改回默认值」立即变红。</p>
 */
@DisplayName("#1640 调度器优雅停机与错误处理守卫")
class SchedulerShutdownConfigTest {

    private Logger configLogger;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void attachAppender() {
        configLogger = (Logger) LoggerFactory.getLogger(SchedulerConfig.class);
        appender = new ListAppender<>();
        appender.start();
        configLogger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        configLogger.detachAppender(appender);
        appender.stop();
    }

    @Test
    @DisplayName("停机时等待在途任务，最多 30s，且线程池 10 线程")
    void configuresGracefulShutdown() {
        final TaskScheduler bean = new SchedulerConfig().taskScheduler();
        final ThreadPoolTaskScheduler scheduler = (ThreadPoolTaskScheduler) bean;

        assertEquals(Boolean.TRUE,
                ReflectionTestUtils.getField(scheduler, "waitForTasksToCompleteOnShutdown"),
                "必须开启 setWaitForTasksToCompleteOnShutdown(true)，否则停机硬切清理/归档任务");
        assertEquals(30_000L,
                ReflectionTestUtils.getField(scheduler, "awaitTerminationMillis"),
                "必须设置终止等待上限（30s，Spring 6 把秒换算成毫秒存放）");
        assertEquals(10, ReflectionTestUtils.getField(scheduler, "poolSize"));
        assertEquals("scheduler-task-", scheduler.getThreadNamePrefix());
        scheduler.shutdown();
    }

    @Test
    @DisplayName("任务异常：记录 ERROR 后继续，不向外抛")
    void errorHandlerLogsAndSuppresses() {
        assertDoesNotThrow(() -> SchedulerConfig.loggingErrorHandler()
                .handleError(new IllegalStateException("boom")));

        assertTrue(appender.list.stream().anyMatch(e -> e.getLevel() == Level.ERROR
                        && e.getFormattedMessage().contains("定时任务执行失败")),
                "应记录一条 ERROR 说明定时任务失败");
        assertNotNull(appender.list);
    }
}
