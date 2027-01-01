package org.unreal.modelrouter.monitor.monitoring;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.config.core.ErrorTrackerProperties;
import org.unreal.modelrouter.config.core.MonitoringProperties;
import org.unreal.modelrouter.monitor.monitoring.circuitbreaker.MetricsCacheAndRetry;
import org.unreal.modelrouter.monitor.monitoring.collector.DefaultMetricsCollector;
import org.unreal.modelrouter.monitor.monitoring.error.ErrorCodeResolver;
import org.unreal.modelrouter.monitor.monitoring.error.ErrorMetricsCollector;
import org.unreal.modelrouter.monitor.monitoring.metrics.SseConnectionMetrics;
import reactor.core.publisher.Flux;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 守卫测试（issue #2138）：预置 Grafana 仪表板引用的每个 jairouter_* 指标名都必须是
 * Prometheus 实际渲染出的名字，否则面板只会显示 No data。
 *
 * <p>背景：预置面板曾混用未发布的 {@code _bucket} 直方图序列、写错的指标名
 * （如 {@code jairouter_active_connections}、{@code jairouter_rate_limit_tokens}）和缺
 * {@code _total} 后缀的错误计数器，且这些面板长期没有回归保护。这里以
 * {@link PrometheusMeterRegistry#scrape()} 实测渲染名为准：Counter 渲染名追加
 * {@code _total}，Timer 只发布 {@code _sum}/{@code _count}（未开启直方图桶时没有
 * {@code _bucket}），Gauge 按注册名原样导出。指标改名或删除时本测试会红。</p>
 */
class GrafanaDashboardMetricsGuardTest {

    private static final Path DASHBOARD_DIR = Path.of("monitoring", "grafana", "dashboards");
    private static final Path RULES_DIR = Path.of("monitoring", "prometheus", "rules");

    /** 只抓 jairouter_ 前缀的指标名：PromQL 函数名、告警标签值不会被误判。 */
    private static final Pattern METRIC_NAME = Pattern.compile("\\bjairouter_[a-z0-9_]+\\b");

    private static final Pattern ALERT_RULE = Pattern.compile("(?m)^\\s*-\\s*alert:\\s*([A-Za-z0-9_]+)\\s*$");

    private static final Pattern ALERT_NAME_IN_DASHBOARD =
            Pattern.compile("alertname\\s*=\\s*\\\\?\"([^\"\\\\]+)\\\\?\"");

    @Test
    @DisplayName("Grafana 仪表板引用的指标名只允许是真实注册的渲染名")
    void dashboardExpressionsOnlyUseRealMetricNames() throws IOException {
        Set<String> scraped = scrapedMetricNames();
        List<Path> dashboards = dashboardFiles();
        assertFalse(dashboards.isEmpty(), "预置仪表板目录不应为空");

        ObjectMapper mapper = new ObjectMapper();
        int metricRefs = 0;
        for (Path dashboard : dashboards) {
            String content = Files.readString(dashboard);
            // 仪表板必须是合法 JSON，坏了 Grafana 会直接加载失败
            assertDoesNotThrow(() -> mapper.readTree(content),
                    "仪表板不是合法 JSON: " + dashboard.getFileName());

            Matcher matcher = METRIC_NAME.matcher(content);
            while (matcher.find()) {
                metricRefs++;
                String name = matcher.group();
                assertTrue(scraped.contains(name),
                        "仪表板 " + dashboard.getFileName() + " 引用了不存在的指标 [" + name + "]");
            }
        }
        assertTrue(metricRefs > 0, "仪表板里应至少有若干个 jairouter_* 指标引用（反空转）");
    }

    @Test
    @DisplayName("反空转：仪表板依赖的注册点确实产生了守卫所依赖的指标")
    void registrationPointsActuallyProduceMetrics() {
        Set<String> scraped = scrapedMetricNames();
        List<String> expected = List.of(
                "jairouter_requests_total",
                "jairouter_request_duration_seconds_sum",
                "jairouter_request_duration_seconds_count",
                "jairouter_sse_active_connections",
                "jairouter_rate_limit_remaining",
                "jairouter_backend_health",
                "jairouter_errors_by_severity_total",
                "jairouter_metrics_cache_size",
                "jairouter_metrics_retry_active"
        );
        for (String name : expected) {
            assertTrue(scraped.contains(name), "指标注册点失效，scrape 里缺少 " + name);
        }
        // 仪表板已改用 _sum/_count 计算均值：这些 Timer 目前不开启直方图桶发布
        assertFalse(scraped.contains("jairouter_request_duration_seconds_bucket"),
                "request_duration_seconds 开始发布 _bucket 了，仪表板与守卫需重新评估");
        assertFalse(scraped.contains("jairouter_backend_call_duration_seconds_bucket"),
                "backend_call_duration_seconds 开始发布 _bucket 了，仪表板与守卫需重新评估");
    }

    @Test
    @DisplayName("Grafana 仪表板引用的告警名必须存在于预置告警规则里")
    void dashboardAlertNamesExistInRules() throws IOException {
        Set<String> definedAlerts = new HashSet<>();
        try (Stream<Path> rules = Files.list(RULES_DIR)) {
            for (Path rule : rules.filter(p -> p.getFileName().toString().endsWith(".yml")).toList()) {
                Matcher matcher = ALERT_RULE.matcher(Files.readString(rule));
                while (matcher.find()) {
                    definedAlerts.add(matcher.group(1));
                }
            }
        }
        assertFalse(definedAlerts.isEmpty(), "告警规则目录里应至少定义了一条 alert");

        int alertRefs = 0;
        for (Path dashboard : dashboardFiles()) {
            Matcher matcher = ALERT_NAME_IN_DASHBOARD.matcher(Files.readString(dashboard));
            while (matcher.find()) {
                alertRefs++;
                String alertName = matcher.group(1);
                assertTrue(definedAlerts.contains(alertName),
                        "仪表板 " + dashboard.getFileName() + " 引用了不存在的告警 [" + alertName + "]");
            }
        }
        assertTrue(alertRefs > 0, "仪表板里应至少引用一个告警名（反空转）");
    }

    private List<Path> dashboardFiles() throws IOException {
        try (Stream<Path> files = Files.list(DASHBOARD_DIR)) {
            return files.filter(p -> p.getFileName().toString().endsWith(".json")).sorted().toList();
        }
    }

    /**
     * 触发仪表板依赖的真实注册点，返回 Prometheus scrape 输出里的指标名集合。
     */
    private Set<String> scrapedMetricNames() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MonitoringProperties properties = new MonitoringProperties();
        MetricsMemoryManager memoryManager = new MetricsMemoryManager(properties);
        MetricsCacheAndRetry cacheAndRetry = new MetricsCacheAndRetry(registry);
        try {
            DefaultMetricsCollector collector = new DefaultMetricsCollector(registry, properties, memoryManager);
            collector.recordRequest("chat", "POST", 12L, "200");
            collector.recordBackendCall("normal", "instance", 20L, true);
            collector.recordRateLimit("chat", "token_bucket", true);
            collector.recordCircuitBreaker("chat", "CLOSED", "success");
            collector.recordLoadBalancer("chat", "round_robin", "instance");
            collector.recordHealthCheck("normal", "instance", true, 8L);
            collector.recordRequestSize("chat", 10L, 20L);
            collector.recordRateLimitStatus("chat", "api_key", "token_bucket", 100L, 0.9);
            new SseConnectionMetrics(registry)
                    .track(Flux.just("data: ping"), "/v1/chat/completions")
                    .blockLast();
            ErrorMetricsCollector errors = new ErrorMetricsCollector(
                    registry, new ErrorTrackerProperties(), new ErrorCodeResolver());
            errors.recordError("API", "chat", "MR-400-001", "ERROR",
                    "adapter", "gpt-4", Duration.ofMillis(5));

            Set<String> names = new HashSet<>();
            for (String line : registry.scrape().split("\\R")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                int brace = trimmed.indexOf('{');
                int space = trimmed.indexOf(' ');
                int cut = brace >= 0 ? brace : space;
                if (cut > 0) {
                    names.add(trimmed.substring(0, cut));
                }
            }
            return names;
        } finally {
            cacheAndRetry.shutdown();
            memoryManager.shutdown();
        }
    }
}
