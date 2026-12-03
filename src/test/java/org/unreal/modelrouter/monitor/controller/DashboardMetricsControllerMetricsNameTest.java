package org.unreal.modelrouter.monitor.controller;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.controller.response.RouterResponse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 仪表盘指标读点与真实注册名的一致性守卫（#1371）。
 *
 * <p>#1371 的根因是读点名与 {@code MeterRegistry} 里的**注册名**漂移（多写 {@code .total}
 * 后缀、把下划线命名族写成点分族），而读取失败被 {@code catch (Exception) { return 0.0; }}
 * 静默吞掉，导致概览页安全 / 审计 / 监控三块长期显示 0，且与「真的是 0」不可区分。</p>
 *
 * <p>本类五条防线：</p>
 * <ol>
 *   <li>已注册的 Counter / Gauge 必须按**注册名**读到真实值（非 0、且等于写入值）；</li>
 *   <li>未注册的指标返回 {@code null} 而不是 {@code 0.0}，且确无埋点的字段已从返回结构移除；</li>
 *   <li>确实注册且值为 0 的指标仍然返回 {@code 0.0}，不被误判为「未注册」；</li>
 *   <li>常量表里的每个名字必须能在**注册来源源码**里找到字面量定义（反漂移）；
 *       声明「暂无埋点」的常量必须在全部注册来源里都查不到（若将来补了埋点，本用例会红，
 *       提醒同步 controller 的读取语义，而不是继续返回 {@code null}）。</li>
 *   <li>Counter 按注册名<b>聚合全部同名分片</b>求和：埋点方是「无 tag 基础计数器（恒 0）
 *       + 带 tag 分片」两层注册（见 {@code SecurityMetrics.recordAuthenticationSuccess}），
 *       只取单条会让基础计数器遮蔽真实业务计数。</li>
 * </ol>
 *
 * <p>A/B 反证（2026-12-03 实测）：把
 * {@code METRIC_AUTHENTICATION_SUCCESSES} 改回旧读点名
 * {@code jairouter.security.authentication.successes.total} 后，用例
 * {@link #registeredCountersAndGaugesAreReadByTheirRegisteredNames()} 与
 * {@link #everyMeterConstantMatchesItsRegistrationSource()} 同时转红，
 * 说明这两条断言确实有检测力。</p>
 *
 * <p>A/B 反证第二轮（2026-12-03 实测）：把 {@code getCounterValue} 的求和改回
 * {@code find(name).counter()} 单取一条后，用例
 * {@link #taggedCounterShardsAreSummedByRegisteredName()} 转红
 * （基础计数器遮蔽 ⇒ 读到 0 而不是 5.0）。</p>
 */
@DisplayName("仪表盘指标读点与真实注册名一致性（#1371）")
class DashboardMetricsControllerMetricsNameTest {

    private static final Path MAIN_JAVA = Path.of("src/main/java/org/unreal/modelrouter");

    /** 注册来源：monitor/monitoring/security/SecurityMetrics.java */
    private static final Path SECURITY_METRICS_SOURCE =
            MAIN_JAVA.resolve("monitor/monitoring/security/SecurityMetrics.java");
    /** 注册来源：monitor/monitoring/circuitbreaker/MetricsCacheAndRetry.java */
    private static final Path CACHE_AND_RETRY_SOURCE =
            MAIN_JAVA.resolve("monitor/monitoring/circuitbreaker/MetricsCacheAndRetry.java");
    /** 注册来源：monitor/monitoring/circuitbreaker/MetricsDegradationStrategy.java */
    private static final Path DEGRADATION_STRATEGY_SOURCE =
            MAIN_JAVA.resolve("monitor/monitoring/circuitbreaker/MetricsDegradationStrategy.java");
    /** 注册来源：monitor/monitoring/error/MetricsErrorHandler.java */
    private static final Path METRICS_ERROR_HANDLER_SOURCE =
            MAIN_JAVA.resolve("monitor/monitoring/error/MetricsErrorHandler.java");
    /** 注册来源：auth/security/audit/AuditMetricsService.java */
    private static final Path AUDIT_METRICS_SOURCE =
            MAIN_JAVA.resolve("auth/security/audit/AuditMetricsService.java");
    /** 注册来源：auth/security/service/ActiveUserTracker.java（#1404 补埋点） */
    private static final Path ACTIVE_USER_TRACKER_SOURCE =
            MAIN_JAVA.resolve("auth/security/service/ActiveUserTracker.java");
    /** 注册来源：common/filter/ActiveRequestMetricsFilter.java（#1404 补埋点） */
    private static final Path ACTIVE_REQUEST_FILTER_SOURCE =
            MAIN_JAVA.resolve("common/filter/ActiveRequestMetricsFilter.java");

    /** 全部「确实有注册点」的读点 → 其注册源码文件 */
    private static final Map<String, Path> CONSTANTS_WITH_REGISTRATION = Map.ofEntries(
            // SecurityMetrics.java
            Map.entry(DashboardMetricsController.METRIC_AUTHENTICATION_SUCCESSES, SECURITY_METRICS_SOURCE),
            Map.entry(DashboardMetricsController.METRIC_AUTHENTICATION_FAILURES, SECURITY_METRICS_SOURCE),
            Map.entry(DashboardMetricsController.METRIC_AUTHENTICATION_ATTEMPTS, SECURITY_METRICS_SOURCE),
            Map.entry(DashboardMetricsController.METRIC_JWT_VALIDATIONS, SECURITY_METRICS_SOURCE),
            Map.entry(DashboardMetricsController.METRIC_JWT_REFRESHES, SECURITY_METRICS_SOURCE),
            Map.entry(DashboardMetricsController.METRIC_JWT_EXPIRED, SECURITY_METRICS_SOURCE),
            // AuditMetricsService.java（下划线命名族）
            Map.entry(DashboardMetricsController.METRIC_AUDIT_EVENTS_TOTAL, AUDIT_METRICS_SOURCE),
            Map.entry(DashboardMetricsController.METRIC_AUDIT_EVENTS_SUCCESS_TOTAL, AUDIT_METRICS_SOURCE),
            Map.entry(DashboardMetricsController.METRIC_AUDIT_EVENTS_FAILURE_TOTAL, AUDIT_METRICS_SOURCE),
            // MetricsCacheAndRetry.java
            Map.entry(DashboardMetricsController.METRIC_MONITORING_CACHE_HITS, CACHE_AND_RETRY_SOURCE),
            Map.entry(DashboardMetricsController.METRIC_MONITORING_CACHE_MISSES, CACHE_AND_RETRY_SOURCE),
            Map.entry(DashboardMetricsController.METRIC_MONITORING_CACHE_SIZE, CACHE_AND_RETRY_SOURCE),
            Map.entry(DashboardMetricsController.METRIC_MONITORING_RETRY_ATTEMPTS, CACHE_AND_RETRY_SOURCE),
            Map.entry(DashboardMetricsController.METRIC_MONITORING_RETRY_SUCCESSES, CACHE_AND_RETRY_SOURCE),
            Map.entry(DashboardMetricsController.METRIC_MONITORING_RETRY_FAILURES, CACHE_AND_RETRY_SOURCE),
            Map.entry(DashboardMetricsController.METRIC_MONITORING_RETRY_ACTIVE, CACHE_AND_RETRY_SOURCE),
            // MetricsDegradationStrategy.java
            Map.entry(DashboardMetricsController.METRIC_MONITORING_DEGRADATION_LEVEL, DEGRADATION_STRATEGY_SOURCE),
            // MetricsErrorHandler.java
            Map.entry(DashboardMetricsController.METRIC_MONITORING_DEGRADATIONS, METRICS_ERROR_HANDLER_SOURCE),
            Map.entry(DashboardMetricsController.METRIC_MONITORING_ERRORS, METRICS_ERROR_HANDLER_SOURCE),
            // #1404 补的两条埋点（此前与其余「暂无埋点」读点同列）
            Map.entry(DashboardMetricsController.METRIC_SECURITY_ACTIVE_USERS, ACTIVE_USER_TRACKER_SOURCE),
            Map.entry(DashboardMetricsController.METRIC_HTTP_SERVER_REQUESTS_ACTIVE,
                    ACTIVE_REQUEST_FILTER_SOURCE));

    /** 全部「暂无埋点」的读点：全仓无注册点，controller 一律返回 {@code null} */
    private static final List<String> CONSTANTS_WITHOUT_REGISTRATION = List.of(
            DashboardMetricsController.METRIC_SECURITY_CACHE_HITS,
            DashboardMetricsController.METRIC_SECURITY_CACHE_MISSES,
            DashboardMetricsController.METRIC_SECURITY_CACHE_SIZE);

    private static final List<Path> ALL_REGISTRATION_SOURCES = List.of(
            SECURITY_METRICS_SOURCE, CACHE_AND_RETRY_SOURCE, DEGRADATION_STRATEGY_SOURCE,
            METRICS_ERROR_HANDLER_SOURCE, AUDIT_METRICS_SOURCE,
            ACTIVE_USER_TRACKER_SOURCE, ACTIVE_REQUEST_FILTER_SOURCE);

    private SimpleMeterRegistry meterRegistry;
    private DashboardMetricsController controller;

    @BeforeEach
    void setUp() {
        meterRegistry = new SimpleMeterRegistry();
        controller = new DashboardMetricsController(meterRegistry);
    }

    @Test
    @DisplayName("已注册指标按注册名读取，值非 0 且与写入值一致")
    void registeredCountersAndGaugesAreReadByTheirRegisteredNames() {
        // 用真实注册名（从常量表取）注册，模拟各模块的真实埋点
        Counter.builder(DashboardMetricsController.METRIC_AUTHENTICATION_SUCCESSES)
                .register(meterRegistry).increment(7);
        Counter.builder(DashboardMetricsController.METRIC_JWT_VALIDATIONS)
                .register(meterRegistry).increment(3);
        Counter.builder(DashboardMetricsController.METRIC_AUDIT_EVENTS_TOTAL)
                .register(meterRegistry).increment(5);
        Counter.builder(DashboardMetricsController.METRIC_MONITORING_ERRORS)
                .register(meterRegistry).increment(2);
        AtomicInteger cacheSizeHolder = new AtomicInteger(42);
        AtomicInteger degradationLevelHolder = new AtomicInteger(3);
        Gauge.builder(DashboardMetricsController.METRIC_MONITORING_CACHE_SIZE,
                        cacheSizeHolder, AtomicInteger::doubleValue)
                .register(meterRegistry);
        Gauge.builder(DashboardMetricsController.METRIC_MONITORING_DEGRADATION_LEVEL,
                        degradationLevelHolder, AtomicInteger::doubleValue)
                .register(meterRegistry);

        Map<String, Object> metrics = fetchMetrics();
        Map<String, Object> security = section(metrics, "security");
        Map<String, Object> audit = section(metrics, "audit");
        Map<String, Object> monitoring = section(metrics, "monitoring");

        // 非 0
        assertNotZero(number(security, "authSuccesses"), "security.authSuccesses");
        assertNotZero(number(security, "jwtValidations"), "security.jwtValidations");
        assertNotZero(number(audit, "totalEvents"), "audit.totalEvents");
        assertNotZero(number(monitoring, "errorsTotal"), "monitoring.errorsTotal");
        assertNotZero(number(monitoring, "cacheSize"), "monitoring.cacheSize");
        assertNotZero(number(monitoring, "degradationLevel"), "monitoring.degradationLevel");

        // 且等于写入值
        assertEquals(7.0, number(security, "authSuccesses"), "authSuccesses 应读到写入值 7");
        assertEquals(3.0, number(security, "jwtValidations"), "jwtValidations 应读到写入值 3");
        assertEquals(5.0, number(audit, "totalEvents"), "audit.totalEvents 应读到写入值 5");
        assertEquals(2.0, number(monitoring, "errorsTotal"), "errorsTotal 应读到写入值 2");
        assertEquals(42.0, number(monitoring, "cacheSize"), "cacheSize 应读到写入值 42");
        assertEquals(3.0, number(monitoring, "degradationLevel"), "degradationLevel 应读到写入值 3");
    }

    @Test
    @DisplayName("未注册指标返回 null 而不是 0.0；确无埋点的字段已从返回结构移除")
    void unregisteredMetricsReturnNullInsteadOfZero() {
        Map<String, Object> metrics = fetchMetrics();
        Map<String, Object> security = section(metrics, "security");
        Map<String, Object> audit = section(metrics, "audit");
        Map<String, Object> http = section(metrics, "http");
        Map<String, Object> monitoring = section(metrics, "monitoring");

        // 暂无埋点 ⇒ 键保留、值为 null（不是 0.0）
        assertNull(number(security, "activeUsers"),
                "activeUsers 未在本 registry 注册时必须返回 null 而不是 0.0（#1404 已补埋点，生产有值）");
        assertNull(number(security, "cacheHits"), "security.cacheHits 无埋点，必须返回 null 而不是 0.0");
        assertNull(number(security, "cacheMisses"), "security.cacheMisses 无埋点，必须返回 null 而不是 0.0");
        assertNull(number(security, "cacheSize"), "security.cacheSize 无埋点，必须返回 null 而不是 0.0");
        assertNull(number(http, "activeRequests"),
                "http.activeRequests 未在本 registry 注册时必须返回 null 而不是 0.0（#1404 已补埋点，生产有值）");
        assertNull(number(http, "totalRequests"), "http.server.requests 未注册时 totalRequests 必须是 null 而不是 0");

        // 名字对齐后仍无注册点的，同样必须是 null
        assertNull(number(security, "authSuccesses"), "authSuccesses 未注册时必须返回 null 而不是 0.0");
        assertNull(number(audit, "totalEvents"), "audit.totalEvents 未注册时必须返回 null 而不是 0.0");
        assertNull(number(monitoring, "errorsTotal"), "errorsTotal 未注册时必须返回 null 而不是 0.0");
        assertNull(number(monitoring, "degradationLevel"), "degradationLevel 未注册时必须返回 null 而不是 0.0");

        // 确无埋点且前端零消费的字段已整体移除（#1371：不返回常量 0）
        assertFalse(security.containsKey("activeApiKeys"),
                "activeApiKeys 无埋点且前端零消费，应已从返回结构移除");
        assertFalse(audit.containsKey("bufferSize"),
                "audit.bufferSize 无埋点且前端零消费，应已从返回结构移除");
        assertFalse(audit.containsKey("healthScore"),
                "audit.healthScore 无埋点且前端零消费，应已从返回结构移除");
    }

    @Test
    @DisplayName("确实注册且值为 0 的指标仍返回 0.0，不被误判为未注册")
    void registeredButZeroMetricsStillReturnZeroNotNull() {
        Counter.builder(DashboardMetricsController.METRIC_AUTHENTICATION_ATTEMPTS)
                .register(meterRegistry); // 注册但从未 increment ⇒ 计数为 0
        AtomicInteger zeroHolder = new AtomicInteger(0);
        Gauge.builder(DashboardMetricsController.METRIC_MONITORING_CACHE_SIZE,
                        zeroHolder, AtomicInteger::doubleValue)
                .register(meterRegistry);

        Map<String, Object> metrics = fetchMetrics();
        Map<String, Object> security = section(metrics, "security");
        Map<String, Object> monitoring = section(metrics, "monitoring");

        assertEquals(0.0, number(security, "authAttempts"),
                "已注册且值为 0 的 Counter 必须返回 0.0，而不是 null");
        assertEquals(0.0, number(monitoring, "cacheSize"),
                "已注册且值为 0 的 Gauge 必须返回 0.0，而不是 null");
    }

    @Test
    @DisplayName("同名不同 tag 的 Counter 分片按注册名聚合求和，不被基础计数器遮蔽")
    void taggedCounterShardsAreSummedByRegisteredName() {
        // 复刻 SecurityMetrics 的两层注册：无 tag 基础计数器（从不 increment ⇒ 恒 0）
        // + 记录时新建带 tag 分片自增（SecurityMetrics.java:106-112 同型）
        Counter.builder(DashboardMetricsController.METRIC_AUTHENTICATION_SUCCESSES)
                .register(meterRegistry);
        Counter.builder(DashboardMetricsController.METRIC_AUTHENTICATION_SUCCESSES)
                .tag("auth_type", "jwt").register(meterRegistry).increment(2);
        Counter.builder(DashboardMetricsController.METRIC_AUTHENTICATION_SUCCESSES)
                .tag("auth_type", "apikey").register(meterRegistry).increment(3);

        Map<String, Object> security = section(fetchMetrics(), "security");

        assertEquals(5.0, number(security, "authSuccesses"),
                "同名分片（基础 0 + 2 + 3）应聚合求和为 5.0 —— "
                        + "读到 0 是基础计数器遮蔽，读到 2 或 3 是只取了单条分片");
    }

    @Test
    @DisplayName("只有基础计数器、无分片时读到基础计数器自己的值")
    void plainCounterWithoutShardsReadsItsOwnValue() {
        Counter.builder(DashboardMetricsController.METRIC_AUTHENTICATION_SUCCESSES)
                .register(meterRegistry).increment(4);

        Map<String, Object> security = section(fetchMetrics(), "security");

        assertEquals(4.0, number(security, "authSuccesses"),
                "单个计数器（无 tag 分片）应读到它自己的计数值 4.0");
    }

    @Test
    @DisplayName("常量表每个读点名都能在注册来源源码里找到字面量定义（防漂移）")
    void everyMeterConstantMatchesItsRegistrationSource() throws IOException {
        assertEquals(21, CONSTANTS_WITH_REGISTRATION.size(),
                "有注册点的读点常量数量应与取证清单一致（21 个：#1371 的 19 个 + #1404 补埋点的 2 个）");

        for (Map.Entry<String, Path> entry : CONSTANTS_WITH_REGISTRATION.entrySet()) {
            String meterName = entry.getKey();
            Path sourceFile = entry.getValue();
            assertTrue(Files.exists(sourceFile),
                    () -> "注册来源源码文件不存在，工作目录可能不对：" + sourceFile.toAbsolutePath());
            String source = Files.readString(sourceFile);
            assertTrue(source.contains("\"" + meterName + "\""),
                    () -> "指标读点常量 \"" + meterName + "\" 在注册来源 "
                            + sourceFile + " 里找不到字面量注册 —— 常量表与注册名已漂移，"
                            + "请以注册名为准同步常量表（#1371）");
        }
    }

    @Test
    @DisplayName("声明「暂无埋点」的读点在全部注册来源里都确实查不到")
    void constantsDeclaredAsUnregisteredAreIndeedAbsent() throws IOException {
        for (String meterName : CONSTANTS_WITHOUT_REGISTRATION) {
            for (Path sourceFile : ALL_REGISTRATION_SOURCES) {
                assertTrue(Files.exists(sourceFile),
                        () -> "注册来源源码文件不存在，工作目录可能不对：" + sourceFile.toAbsolutePath());
                String source = Files.readString(sourceFile);
                assertFalse(source.contains("\"" + meterName + "\""),
                        () -> "指标 \"" + meterName + "\" 在 " + sourceFile
                                + " 里出现了字面量注册，但 controller 仍声明它「暂无埋点」并返回 null —— "
                                + "请把该读点接上真实读取，或说明为何仍不算埋点（#1371）");
            }
        }
    }

    // ======== 工具方法 ========

    private Map<String, Object> fetchMetrics() {
        RouterResponse<Map<String, Object>> response =
                controller.getDashboardMetrics().block();
        assertNotNull(response, "端点不应返回空");
        assertTrue(response.isSuccess(), "端点应返回成功响应，实际 message=" + response.getMessage());
        return response.getData();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> metrics, String name) {
        Object section = metrics.get(name);
        assertNotNull(section, "响应应包含分块 " + name);
        return (Map<String, Object>) section;
    }

    /** 取数值并统一成 Double；键缺失或值为 null 时返回 {@code null}。 */
    private static Double number(Map<String, Object> section, String key) {
        Object value = section.get(key);
        return value == null ? null : ((Number) value).doubleValue();
    }

    private static void assertNotZero(Double value, String label) {
        assertNotNull(value, label + " 应读到值，而不是 null");
        assertTrue(value != 0.0, label + " 应读到非 0 的真实写入值，实际为 " + value);
    }
}
