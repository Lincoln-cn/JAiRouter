package org.unreal.modelrouter.config.core;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 阻塞型任务独立调度池守卫（#1722）。
 *
 * <p>#1640 给调度器补了停机等待与统一 ErrorHandler，但「长任务迁独立池」一直没做：
 * 5 个会在调度线程上阻塞的任务（{@code .block()} 或同步 JPA）和其余几十个毫秒级任务共用
 * 一个 10 线程池，一次上游变慢就会连带拖慢密钥清理与配额窗口重置。本守卫钉住三件事：</p>
 * <ul>
 *   <li>两个池确实存在，且线程名前缀不同（能区分是谁在跑）；</li>
 *   <li>会阻塞的方法全部指向阻塞池；</li>
 *   <li>其余任务不指向阻塞池 —— 不然池会被快任务占满，等于没拆。</li>
 * </ul>
 *
 * <p>第三点用「显式登记表 + 双向断言」守住：多一个或少一个都会红。</p>
 */
class BlockingSchedulerPoolTest {

    /** 会在调度线程上阻塞的方法（类简名#方法名）。改这个集合时必须同时改对应 {@code @Scheduled}。 */
    private static final Set<String> EXPECTED_BLOCKING = new TreeSet<>(List.of(
            "AdaptiveThresholdManager#evaluateAndAdjustThresholds",
            "ApiCallHistoryCleanupScheduler#cleanup",
            "ApiKeyExpirationScheduler#checkExpiredKeys",
            "ApiKeyExpirationScheduler#dailyExpirationCleanup",
            "ApiKeyRotationScheduler#checkRotationNeeded",
            "ApiKeyRotationScheduler#dailyRotationStatusCheck",
            "ApiKeyService#refreshCacheFromSharedStore",
            "AlertRuleHistoryCleanupScheduler#cleanup",
            "AlertRuleScheduler#evaluate",
            "AuditLogCleanupTask#checkStorageSize",
            "AuditLogCleanupTask#cleanupExpiredAuditLogs",
            "AuditLogCleanupTask#generateDailyReport",
            "CircuitBreakerManager#reconcileSharedOpenStates",
            "ClusterConfigSyncService#tick",
            "ClusterHealthShareService#refresh",
            "CostBudgetAlertService#evaluateEnabledBudgets",
            "ExporterHealthChecker#performHealthCheck",
            "JwtCleanupServiceImpl#performScheduledCleanup",
            "JwtBlacklistCacheManager#syncLocalCacheWithRedis",
            "MetricsBatchReporter#reportBatch",
            "PiiVaultCleanupScheduler#cleanup",
            "QuotaLedgerService#cleanupExpired",
            "QuotaLedgerService#flush",
            "RejectionStatsCleanupScheduler#cleanup",
            "SemanticCacheAuditCleanupScheduler#cleanup",
            "SecurityAlertScheduler#checkWindowAggregatedAlerts",
            "SecurityBlacklistServiceImpl#cleanupExpiredEntries",
            "SecurityLogArchiveService#scheduleArchive",
            "SlaCredentialCleanupScheduler#cleanup",
            "StorageHealthMetricsService#checkStorageHealth",
            "TagsHeaderConfigSyncService#poll",
            "TokenUsageCleanupScheduler#cleanup",
            "TraceArchiveService#cleanup"
    ));

    @Test
    @DisplayName("两个调度池的线程名前缀不同，便于区分")
    void twoSchedulersUseDifferentThreadNames() {
        final SchedulerConfig config = new SchedulerConfig();
        final ThreadPoolTaskScheduler fast = (ThreadPoolTaskScheduler) config.taskScheduler();
        final Object blocking = config.blockingSchedulerTaskExecutor();

        assertThat(fast).isNotNull();
        assertThat(blocking).isInstanceOf(ThreadPoolTaskScheduler.class);
        final ThreadPoolTaskScheduler blockingScheduler = (ThreadPoolTaskScheduler) blocking;

        assertThat(fast.getThreadNamePrefix()).isEqualTo("scheduler-task-");
        assertThat(blockingScheduler.getThreadNamePrefix()).isEqualTo("scheduler-blocking-");
        assertThat(fast.getThreadNamePrefix()).isNotEqualTo(blockingScheduler.getThreadNamePrefix());
    }

    @Test
    @DisplayName("会阻塞的调度方法全部指向阻塞池，其余方法不指向它")
    void onlyBlockingMethodsTargetTheBlockingPool() throws Exception {
        final Set<String> allScheduled = new LinkedHashSet<>();
        final Set<String> onBlockingPool = new TreeSet<>();

        for (Class<?> type : scanModelRouterClasses()) {
            for (Method method : type.getDeclaredMethods()) {
                final Scheduled scheduled = method.getAnnotation(Scheduled.class);
                if (scheduled == null) {
                    continue;
                }
                final String key = type.getSimpleName() + "#" + method.getName();
                allScheduled.add(key);
                if (SchedulerConfig.BLOCKING_SCHEDULER_BEAN_NAME.equals(scheduled.scheduler())) {
                    onBlockingPool.add(key);
                }
            }
        }

        assertThat(allScheduled)
                .as("反空转：必须真的扫到 @Scheduled 方法，否则本守卫在空转")
                .hasSizeGreaterThan(40);

        assertThat(onBlockingPool)
                .as("指向阻塞池的方法应当恰好是登记表里的那些")
                .isEqualTo(EXPECTED_BLOCKING);

        assertThat(allScheduled)
                .as("登记表里的每个方法都必须带 @Scheduled（改名/删除会在这里暴露）")
                .containsAll(EXPECTED_BLOCKING);
    }

    private static List<Class<?>> scanModelRouterClasses() throws Exception {
        final PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        final ClassLoader loader = BlockingSchedulerPoolTest.class.getClassLoader();
        final List<Class<?>> classes = new ArrayList<>();
        for (Resource resource : resolver.getResources("classpath*:org/unreal/modelrouter/**/*.class")) {
            final String path = resource.getURL().getPath();
            final int idx = path.indexOf("org/unreal/modelrouter/");
            if (idx < 0) {
                continue;
            }
            final String className = path.substring(idx, path.length() - ".class".length())
                    .replace('/', '.');
            if (className.contains("$")) {
                continue;
            }
            try {
                classes.add(Class.forName(className, false, loader));
            } catch (Throwable ignored) {
                // 非本模块产物或依赖缺失的类跳过，不影响守卫主断言
            }
        }
        return classes;
    }
}
