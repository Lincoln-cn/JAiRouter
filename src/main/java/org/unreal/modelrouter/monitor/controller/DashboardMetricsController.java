package org.unreal.modelrouter.monitor.controller;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.monitor.monitoring.circuitbreaker.MetricsCacheAndRetry;
import reactor.core.publisher.Mono;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.lang.management.OperatingSystemMXBean;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 仪表盘业务指标控制器
 * 提供真实的业务监控数据，而非监控系统自身的状态
 *
 * <p>#1371 指标读点语义（改这块代码前先读完）：</p>
 * <ul>
 *   <li><b>读点名必须与 {@code MeterRegistry} 里的注册名逐字一致。</b>Micrometer 导出到
 *       Prometheus 时会给 Counter 自动补 {@code _total} 后缀，但
 *       {@code registry.find(name)} 用的是<b>注册名</b>，不含该导出后缀 ——
 *       读点不得照抄导出名，也不得自行加 {@code .total}。</li>
 *   <li><b>取不到值返回 {@code null}，与「真的是 0」区分。</b>只有确实查到 meter
 *       且其值为 0 时才返回 {@code 0.0}。此前 {@code catch (Exception) { return 0.0; }}
 *       把「读点名写错 / 指标未注册」静默吞成 0，与真实 0 不可区分，导致概览页长期显示 0。</li>
 *   <li><b>暂无埋点的指标保留键并返回 {@code null}，不补埋点。</b>补埋点会改动其他模块的
 *       运行行为，超出 #1371 范围；前端消费点一律用 {@code || 0} / {@code ?? 0} 兜底，
 *       返回 {@code null} 不会破坏页面。</li>
 *   <li><b>Counter 按注册名聚合全部同名分片求和。</b>埋点方普遍是「无 tag 基础计数器 +
 *       带 tag 分片」两层注册（见 {@code SecurityMetrics}），只取单条会让基础计数器
 *       遮蔽真实业务计数，值恒 0；{@code getGaugeValue} 仍取第一条（Gauge 无分片语义）。</li>
 * </ul>
 *
 * <p>下方常量表集中管理全部指标读点名，每个常量标注其注册来源文件与行号；
 * 改注册名时必须同步核对来源文件并更新 {@code DashboardMetricsControllerMetricsNameTest}，
 * 那条「常量 ↔ 注册源码字面量」的守卫测试就是为了防止下一次漂移。</p>
 */
@RestController
@RequestMapping("/api/dashboard")
public class DashboardMetricsController {

    private static final Logger logger = LoggerFactory.getLogger(DashboardMetricsController.class);

    // =========================================================================
    // 指标读点常量表（#1371）
    // 值 = MeterRegistry 里的真实注册名；右侧标注注册来源，改名时同步核对。
    // =========================================================================

    // ---- 安全认证 / JWT（注册来源：monitor/monitoring/security/SecurityMetrics.java）----

    /** 注册来源：SecurityMetrics.java:95（带 tag 分片，recordAuthenticationSuccess；#1407 删去恒 0 的无 tag 基础计数器） */
    static final String METRIC_AUTHENTICATION_SUCCESSES = "jairouter.security.authentication.successes";
    /** 注册来源：SecurityMetrics.java:105（带 tag 分片，recordAuthenticationFailure；#1407 删去恒 0 的无 tag 基础计数器） */
    static final String METRIC_AUTHENTICATION_FAILURES = "jairouter.security.authentication.failures";
    /** 注册来源：SecurityMetrics.java:41 */
    static final String METRIC_AUTHENTICATION_ATTEMPTS = "jairouter.security.authentication.attempts";
    /** 注册来源：SecurityMetrics.java:132（带 tag 分片，recordJwtValidation；#1407 删去恒 0 的无 tag 基础计数器） */
    static final String METRIC_JWT_VALIDATIONS = "jairouter.security.jwt.validations";
    /** 注册来源：SecurityMetrics.java:50 */
    static final String METRIC_JWT_REFRESHES = "jairouter.security.jwt.refreshes";
    /** 注册来源：SecurityMetrics.java:54 */
    static final String METRIC_JWT_EXPIRED = "jairouter.security.jwt.expired";

    // ---- 审计（注册来源：auth/security/audit/AuditMetricsService.java，下划线命名族）----

    /** 注册来源：AuditMetricsService.java:63 */
    static final String METRIC_AUDIT_EVENTS_TOTAL = "jairouter_audit_events_total";
    /** 注册来源：AuditMetricsService.java:69 */
    static final String METRIC_AUDIT_EVENTS_SUCCESS_TOTAL = "jairouter_audit_events_success_total";
    /** 注册来源：AuditMetricsService.java:75 */
    static final String METRIC_AUDIT_EVENTS_FAILURE_TOTAL = "jairouter_audit_events_failure_total";

    // ---- 监控系统自身缓存 / 重试（注册来源：monitor/monitoring/circuitbreaker/MetricsCacheAndRetry.java）----

    /** 注册来源：MetricsCacheAndRetry.java:61 */
    static final String METRIC_MONITORING_CACHE_HITS = "jairouter.metrics.cache.hits";
    /** 注册来源：MetricsCacheAndRetry.java:64 */
    static final String METRIC_MONITORING_CACHE_MISSES = "jairouter.metrics.cache.misses";
    /** 注册来源：MetricsCacheAndRetry.java:81 */
    static final String METRIC_MONITORING_CACHE_SIZE = "jairouter.metrics.cache.size";
    /** 注册来源：MetricsCacheAndRetry.java:67 */
    static final String METRIC_MONITORING_RETRY_ATTEMPTS = "jairouter.metrics.retry.attempts";
    /** 注册来源：MetricsCacheAndRetry.java:70 */
    static final String METRIC_MONITORING_RETRY_SUCCESSES = "jairouter.metrics.retry.successes";
    /** 注册来源：MetricsCacheAndRetry.java:73 */
    static final String METRIC_MONITORING_RETRY_FAILURES = "jairouter.metrics.retry.failures";
    /** 注册来源：MetricsCacheAndRetry.java:85 */
    static final String METRIC_MONITORING_RETRY_ACTIVE = "jairouter.metrics.retry.active";

    // ---- 监控降级（注册来源：MetricsDegradationStrategy.java）----

    /** 注册来源：monitor/monitoring/circuitbreaker/MetricsDegradationStrategy.java:95 */
    static final String METRIC_MONITORING_DEGRADATION_LEVEL = "jairouter.metrics.degradation.level";

    // ---- HTTP / 进程（注册来源：Spring Boot Actuator 自带的 MeterBinder，非本仓代码注册）----

    /** 注册来源：Spring Boot Actuator 的 HTTP 观测（WebFlux），注册名即此，无 {@code _total} 后缀 */
    static final String METRIC_HTTP_SERVER_REQUESTS = "http.server.requests";
    /** 注册来源：Spring Boot Actuator 的 ProcessorMetrics */
    static final String METRIC_PROCESS_CPU_USAGE = "process.cpu.usage";
    /** 注册来源：Spring Boot Actuator 的 ProcessorMetrics */
    static final String METRIC_SYSTEM_CPU_USAGE = "system.cpu.usage";
    /** 注册来源：Spring Boot Actuator 的 UptimeMetrics */
    static final String METRIC_PROCESS_UPTIME = "process.uptime";
    /** 注册来源：Spring Boot Actuator 的 UptimeMetrics */
    static final String METRIC_PROCESS_START_TIME = "process.start.time";
    /** 注册来源：Spring Boot Actuator 的 FileDescriptorMetrics（Windows 上可能不注册） */
    static final String METRIC_PROCESS_FILES_OPEN = "process.files.open.files";
    /** 注册来源：Spring Boot Actuator 的 FileDescriptorMetrics（Windows 上可能不注册） */
    static final String METRIC_PROCESS_FILES_MAX = "process.files.max.files";

    // ---- ⚠️ 暂无埋点的读点（全仓无任何注册点，2026-12-03 逐一核对）----
    // 这些读点找不到 meter，永远返回 null。前端有消费的保留键（返回 null + 此处注释说明
    // 「该指标暂无埋点」），前端零消费的已从返回结构移除，见各 get*Metrics 方法内的说明。
    // 刻意不补埋点：补埋点会改动其他模块的运行行为，超出 #1371 范围。
    //
    // #1404：下方两个读点已在 #1404 补上真实埋点（此前同样「暂无埋点」），注释随埋点更新；
    // 仍无埋点的是 METRIC_SECURITY_CACHE_* 三个。

    /**
     * 注册来源：auth/security/service/ActiveUserTracker.java（#1404 补埋点）。
     * 口径 = 最近 5 分钟内至少成功认证过一次的去重主体数（估算值）。
     * 前端 SystemMetricsPanel.vue:40 消费。
     */
    static final String METRIC_SECURITY_ACTIVE_USERS = "jairouter.security.active.users";
    /**
     * 该指标暂无埋点：全仓无 {@code jairouter.security.cache.hits} 的注册点
     * （监控系统自身的缓存计数是 {@code jairouter.metrics.cache.hits}，语义不同，不可混用）。
     * 前端 SystemMetricsPanel.vue:46 消费 ⇒ 保留键并返回 {@code null}。
     */
    static final String METRIC_SECURITY_CACHE_HITS = "jairouter.security.cache.hits";
    /**
     * 该指标暂无埋点：全仓无 {@code jairouter.security.cache.misses} 的注册点。
     * 前端 SystemMetricsPanel.vue:47 消费 ⇒ 保留键并返回 {@code null}。
     */
    static final String METRIC_SECURITY_CACHE_MISSES = "jairouter.security.cache.misses";
    /**
     * 该指标暂无埋点：全仓无 {@code jairouter.security.cache.size} 的注册点。
     * 前端 SystemMetricsPanel.vue:48 消费 ⇒ 保留键并返回 {@code null}。
     */
    static final String METRIC_SECURITY_CACHE_SIZE = "jairouter.security.cache.size";
    /**
     * 注册来源：common/filter/ActiveRequestMetricsFilter.java（#1404 补埋点）。
     * 口径 = 当前正在处理的 HTTP 请求数（complete / error / cancel 三种终止都 −1），
     * 不含 {@code /actuator} 自检端点。
     *
     * <p>#1404 顺带修正读点名：原写 {@code http.server.requests.active}（少了
     * {@code jairouter.} 前缀），与本仓 {@code jairouter.*} 命名族及埋点名不一致 ——
     * 名字不对齐就永远读不到值，正是 #1371 那类漂移。现与注册名逐字一致。</p>
     */
    static final String METRIC_HTTP_SERVER_REQUESTS_ACTIVE = "jairouter.http.server.requests.active";

    private final MeterRegistry meterRegistry;

    // issue #2010: 仪表盘整包指标做 10 秒 TTL 缓存，命中时不再逐块扫描 MeterRegistry
    static final String DASHBOARD_METRICS_CACHE_KEY = "dashboard:metrics";
    private static final Duration DASHBOARD_METRICS_CACHE_TTL = Duration.ofSeconds(10);
    private final MetricsCacheAndRetry cacheAndRetry;

    public DashboardMetricsController(final MeterRegistry meterRegistry,
                                      final MetricsCacheAndRetry cacheAndRetry) {
        this.meterRegistry = meterRegistry;
        this.cacheAndRetry = cacheAndRetry;
    }

    /**
     * 获取仪表盘真实业务指标
     *
     * <p>各分块的数值型指标键在指标未注册时取值为 {@code null}（JSON 中为 {@code null}），
     * 与「真的是 0」区分；语义见类 javadoc。</p>
     */
    @GetMapping("/metrics")
    public Mono<RouterResponse<Map<String, Object>>> getDashboardMetrics() {
        return Mono.fromCallable(() -> {
            RouterResponse<Map<String, Object>> cached = getCachedDashboardMetrics();
            if (cached != null) {
                return cached;
            }
            Map<String, Object> metrics = new HashMap<>();

            // JVM 内存指标
            metrics.put("jvm", getJvmMetrics());

            // HTTP 请求指标
            metrics.put("http", getHttpMetrics());

            // 安全认证指标
            metrics.put("security", getSecurityMetrics());

            // 审计指标
            metrics.put("audit", getAuditMetrics());

            // 系统指标
            metrics.put("system", getSystemMetrics());

            // 监控系统自身指标
            metrics.put("monitoring", getMonitoringMetrics());

            RouterResponse<Map<String, Object>> response = RouterResponse.success(metrics);
            cacheAndRetry.cacheMetric(DASHBOARD_METRICS_CACHE_KEY, response, DASHBOARD_METRICS_CACHE_TTL);
            return response;
        }).onErrorResume(e -> {
            // #1263：异常原文可能含内部实现细节，客户端只拿固定文案；详情落日志。
            logger.error("获取仪表盘指标失败", e);
            return Mono.just(RouterResponse.<Map<String, Object>>error("获取指标失败，请稍后重试"));
        });
    }

    /**
     * 读取 10 秒内的仪表盘响应快照；未命中或已过期返回 {@code null}，异常响应不写入缓存。
     */
    @SuppressWarnings("unchecked")
    private RouterResponse<Map<String, Object>> getCachedDashboardMetrics() {
        return (RouterResponse<Map<String, Object>>) cacheAndRetry.getCachedMetric(
                DASHBOARD_METRICS_CACHE_KEY, RouterResponse.class);
    }

    private Map<String, Object> getJvmMetrics() {
        Map<String, Object> jvm = new HashMap<>();

        // 内存使用
        MemoryMXBean memoryBean = ManagementFactory.getMemoryMXBean();
        long usedHeap = memoryBean.getHeapMemoryUsage().getUsed();
        long maxHeap = memoryBean.getHeapMemoryUsage().getMax();
        long committedHeap = memoryBean.getHeapMemoryUsage().getCommitted();

        jvm.put("heapUsedMB", usedHeap / (1024 * 1024));
        jvm.put("heapMaxMB", maxHeap / (1024 * 1024));
        jvm.put("heapCommittedMB", committedHeap / (1024 * 1024));
        jvm.put("heapUsagePercent", maxHeap > 0 ? Math.round(100.0 * usedHeap / maxHeap) : 0);

        // 线程
        jvm.put("threadCount", ManagementFactory.getThreadMXBean().getThreadCount());
        jvm.put("daemonThreadCount", ManagementFactory.getThreadMXBean().getDaemonThreadCount());
        jvm.put("peakThreadCount", ManagementFactory.getThreadMXBean().getPeakThreadCount());

        // 类加载
        jvm.put("loadedClassCount", ManagementFactory.getClassLoadingMXBean().getLoadedClassCount());
        jvm.put("totalLoadedClassCount", ManagementFactory.getClassLoadingMXBean().getTotalLoadedClassCount());

        // GC
        ManagementFactory.getGarbageCollectorMXBeans().forEach(gc -> {
            Map<String, Object> gcInfo = new HashMap<>();
            gcInfo.put("collectionCount", gc.getCollectionCount());
            gcInfo.put("collectionTimeMs", gc.getCollectionTime());
            jvm.put(gc.getName().replaceAll("[^a-zA-Z0-9]", "_"), gcInfo);
        });

        return jvm;
    }

    private Map<String, Object> getHttpMetrics() {
        Map<String, Object> http = new HashMap<>();

        // HTTP 请求统计
        try {
            Timer totalTimer = meterRegistry.find(METRIC_HTTP_SERVER_REQUESTS).timer();
            if (totalTimer != null) {
                http.put("totalRequests", totalTimer.count());
                http.put("avgResponseTimeMs", Math.round(totalTimer.mean(TimeUnit.MILLISECONDS) * 100) / 100.0);
                http.put("maxResponseTimeMs", Math.round(totalTimer.max(TimeUnit.MILLISECONDS)));
            } else {
                // #1371：未注册 ⇒ null，而不是常量 0（0 与「查不到」必须可区分）
                http.put("totalRequests", null);
                http.put("avgResponseTimeMs", null);
                http.put("maxResponseTimeMs", null);
            }

            // 活跃请求数（注册来源与口径见 METRIC_HTTP_SERVER_REQUESTS_ACTIVE 说明）
            http.put("activeRequests", getGaugeValue(METRIC_HTTP_SERVER_REQUESTS_ACTIVE));

        } catch (Exception e) {
            logger.warn("获取HTTP指标失败: {}", e.getMessage());
            http.put("totalRequests", null);
            http.put("avgResponseTimeMs", null);
            http.put("maxResponseTimeMs", null);
            http.put("activeRequests", null);
        }

        return http;
    }

    private Map<String, Object> getSecurityMetrics() {
        Map<String, Object> security = new HashMap<>();

        // 认证统计
        security.put("authSuccesses", getCounterValue(METRIC_AUTHENTICATION_SUCCESSES));
        security.put("authFailures", getCounterValue(METRIC_AUTHENTICATION_FAILURES));
        security.put("authAttempts", getCounterValue(METRIC_AUTHENTICATION_ATTEMPTS));
        // 最近 5 分钟活跃主体数（#1404 已补埋点：ActiveUserTracker）⇒ 有值；未埋点时才是 null
        security.put("activeUsers", getGaugeValue(METRIC_SECURITY_ACTIVE_USERS));
        // #1371：activeApiKeys（原读点 jairouter.security.apikeys.active）已从返回结构移除 ——
        // 全仓无注册点，且 frontend/src/views/** 零消费，移除不破坏页面；不返回常量 0。

        // JWT 统计
        security.put("jwtValidations", getCounterValue(METRIC_JWT_VALIDATIONS));
        security.put("jwtRefreshes", getCounterValue(METRIC_JWT_REFRESHES));
        security.put("jwtExpired", getCounterValue(METRIC_JWT_EXPIRED));

        // 安全缓存（该指标暂无埋点，前端 SystemMetricsPanel.vue:46-48 有消费 ⇒ 保留键返回 null）
        security.put("cacheHits", getCounterValue(METRIC_SECURITY_CACHE_HITS));
        security.put("cacheMisses", getCounterValue(METRIC_SECURITY_CACHE_MISSES));
        security.put("cacheSize", getGaugeValue(METRIC_SECURITY_CACHE_SIZE));

        return security;
    }

    private Map<String, Object> getAuditMetrics() {
        Map<String, Object> audit = new HashMap<>();

        audit.put("totalEvents", getCounterValue(METRIC_AUDIT_EVENTS_TOTAL));
        audit.put("successEvents", getCounterValue(METRIC_AUDIT_EVENTS_SUCCESS_TOTAL));
        audit.put("failureEvents", getCounterValue(METRIC_AUDIT_EVENTS_FAILURE_TOTAL));
        // #1371：bufferSize（原读点 jairouter.audit.buffer.size）与 healthScore
        // （原读点 jairouter.audit.health.score）已从返回结构移除 —— 全仓无注册点，
        // 且 frontend/src/views/** 零消费；不返回常量 0，也不擅自补埋点。

        return audit;
    }

    private Map<String, Object> getSystemMetrics() {
        Map<String, Object> system = new HashMap<>();

        // CPU
        OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
        system.put("availableProcessors", osBean.getAvailableProcessors());
        system.put("systemLoadAverage", osBean.getSystemLoadAverage());

        // 进程 CPU 使用率
        system.put("processCpuUsage", getGaugeValue(METRIC_PROCESS_CPU_USAGE));
        system.put("systemCpuUsage", getGaugeValue(METRIC_SYSTEM_CPU_USAGE));

        // 运行时间
        system.put("uptimeSeconds", getGaugeValue(METRIC_PROCESS_UPTIME));
        system.put("startTime", getGaugeValue(METRIC_PROCESS_START_TIME));

        // 文件描述符
        system.put("openFiles", getGaugeValue(METRIC_PROCESS_FILES_OPEN));
        system.put("maxFiles", getGaugeValue(METRIC_PROCESS_FILES_MAX));

        return system;
    }

    private Map<String, Object> getMonitoringMetrics() {
        Map<String, Object> monitoring = new HashMap<>();

        // 监控系统缓存（注意：这是监控系统自身的缓存）
        monitoring.put("cacheHits", getCounterValue(METRIC_MONITORING_CACHE_HITS));
        monitoring.put("cacheMisses", getCounterValue(METRIC_MONITORING_CACHE_MISSES));
        monitoring.put("cacheSize", getGaugeValue(METRIC_MONITORING_CACHE_SIZE));

        // 重试统计
        monitoring.put("retryAttempts", getCounterValue(METRIC_MONITORING_RETRY_ATTEMPTS));
        monitoring.put("retrySuccesses", getCounterValue(METRIC_MONITORING_RETRY_SUCCESSES));
        monitoring.put("retryFailures", getCounterValue(METRIC_MONITORING_RETRY_FAILURES));
        monitoring.put("retryActive", getGaugeValue(METRIC_MONITORING_RETRY_ACTIVE));

        // 降级统计
        monitoring.put("degradationLevel", getGaugeValue(METRIC_MONITORING_DEGRADATION_LEVEL));

        return monitoring;
    }

    /**
     * 读取 Gauge 指标值。
     *
     * <p>#1371：指标未注册或读取异常时返回 {@code null}，而不是 {@code 0.0} ——
     * 「查不到」与「真的是 0」必须可区分。只有确实查到 meter 且值为 0 才返回 {@code 0.0}。</p>
     *
     * @param name 指标注册名（见类内常量表）
     * @return 指标当前值；未注册或读取失败返回 {@code null}
     */
    private Double getGaugeValue(final String name) {
        try {
            Gauge gauge = meterRegistry.find(name).gauge();
            return gauge == null ? null : gauge.value();
        } catch (Exception e) {
            logger.warn("读取指标 {} 失败: {}", name, e.getMessage());
            return null;
        }
    }

    /**
     * 读取 Counter 指标值：按<b>注册名</b>聚合全部同名计数器的计数后求和。
     *
     * <p>#1371 后续（值恒 0 的第二层根因）：{@code SecurityMetrics} 等埋点方是
     * 「构造器注册一个<b>无 tag 基础计数器</b>（从不 increment）+ 记录时
     * {@code Counter.builder(同名).tag(...).register(...).increment()} <b>带 tag 分片</b>自增」。
     * 若只取 {@code find(name).counter()} 的第一条匹配，拿到的往往是那个恒 0 的基础计数器，
     * 真实业务计数被遮蔽（且同名多 meter 时取到哪一条还不确定）⇒ 这里改为对
     * {@code find(name).counters()} 全部分片求和，基础计数器贡献 0、不影响总和。</p>
     *
     * <p>语义同 {@link #getGaugeValue(String)} —— 无任何同名计数器或读取异常返回 {@code null}，
     * 只有查到 meter 且求和为 0 才返回 {@code 0.0}。</p>
     *
     * @param name 指标注册名（见类内常量表）
     * @return 全部同名分片的计数之和；无同名计数器或读取失败返回 {@code null}
     */
    private Double getCounterValue(final String name) {
        try {
            final Collection<Counter> counters = meterRegistry.find(name).counters();
            if (counters.isEmpty()) {
                return null;
            }
            double sum = 0.0;
            for (final Counter counter : counters) {
                sum += counter.count();
            }
            return sum;
        } catch (Exception e) {
            logger.warn("读取指标 {} 失败: {}", name, e.getMessage());
            return null;
        }
    }
}
