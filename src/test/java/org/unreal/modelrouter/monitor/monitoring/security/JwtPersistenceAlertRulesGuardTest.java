package org.unreal.modelrouter.monitor.monitoring.security;

import io.micrometer.prometheusmetrics.PrometheusConfig;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.auth.security.audit.AuditMetricsService;
import org.unreal.modelrouter.auth.security.metrics.StorageHealthMetricsService;
import org.unreal.modelrouter.auth.security.service.impl.JwtCleanupMetrics;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 守卫测试（issue #1327）：jwt-persistence-alerts.yml 的每个 expr 引用的指标名都必须是
 * 真实注册的 Prometheus 渲染名，否则告警规则永远不会触发。
 *
 * <p>背景：该规则文件原先 18 条里有 17 条引用了从未注册的指标（如
 * {@code jairouter_security_storage_memory_usage_bytes}），规则形同虚设。改写规则时以
 * {@link PrometheusMeterRegistry#scrape()} 实测渲染名为准：Micrometer 的 Counter 渲染名追加
 * {@code _total}，Timer 追加 {@code _seconds_sum}/{@code _seconds_count}（没有 {@code _bucket}）。
 * 指标改名或删除时本测试会红，防止规则再度变成永不触发。</p>
 */
class JwtPersistenceAlertRulesGuardTest {

    private static final Path RULES_FILE =
            Path.of("monitoring", "prometheus", "rules", "jwt-persistence-alerts.yml");

    /**
     * 只抓 {@code jairouter_} / {@code jwt_} 前缀的 token：
     * PromQL 函数名（rate、increase 等）与 {@code up} 不带这些前缀，不会被误判。
     */
    private static final Pattern METRIC_NAME = Pattern.compile("\\b(?:jairouter_[a-z0-9_]+|jwt_[a-z0-9_]+)\\b");

    @Test
    @DisplayName("告警规则 expr 只允许引用真实存在的指标")
    void ruleExpressionsOnlyUseRealMetricNames() throws IOException {
        Set<String> scraped = scrapedMetricNames();
        List<String> exprs = readExprLines();
        assertFalse(exprs.isEmpty(), "规则文件里应至少有一条 expr");

        for (String expr : exprs) {
            // 去掉 {label="value"} 部分，避免把标签名当指标名
            String stripped = expr.replaceAll("\\{[^}]*}", "");
            Matcher matcher = METRIC_NAME.matcher(stripped);
            while (matcher.find()) {
                String name = matcher.group();
                assertTrue(scraped.contains(name),
                        "告警规则 expr 引用了不存在的指标 [" + name + "]（expr=" + expr + "）");
            }
        }
    }

    @Test
    @DisplayName("反空转：四个注册点确实产生了守卫所依赖的指标")
    void registrationPointsActuallyProduceMetrics() {
        Set<String> scraped = scrapedMetricNames();
        assertTrue(scraped.contains("jairouter_security_jwt_validations_total"), "SecurityMetrics 注册点失效（jwt.validations 只剩记账时才注册的分片）");
        assertTrue(scraped.contains("jwt_cleanup_failures_total"), "JwtCleanupMetrics 注册点失效");
        assertTrue(scraped.contains("jwt_storage_memory_usage_percent"), "StorageHealthMetricsService 注册点失效");
        assertTrue(scraped.contains("jairouter_audit_events_failure_total"), "AuditMetricsService 注册点失效");
    }

    /**
     * 与生产一致的四个注册点，返回 scrape 输出里的指标名集合。
     *
     * <p>JWT 那条要走一次真实记账（见下）：#1407 删掉恒 0 的无 tag 基础计数器后，
     * {@code jwt.validations} 只剩带 tag 分片，而分片是记账时才注册的。
     */
    private Set<String> scrapedMetricNames() {
        PrometheusMeterRegistry registry = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        // #1407：无 tag 基础计数器已删（恒 0）；真实序列是带 tag 的分片、记账时才注册。
        // 这里触发一次记账，让 scrape 面出现 jairouter_security_jwt_validations_total{result=...}。
        SecurityMetrics securityMetrics = new SecurityMetrics(registry);
        securityMetrics.recordJwtValidation(true);
        securityMetrics.recordJwtValidation(false);
        new JwtCleanupMetrics(registry);
        StorageHealthMetricsService storageHealth = new StorageHealthMetricsService(registry);
        storageHealth.init();
        new AuditMetricsService(registry).initMetrics();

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
    }

    private List<String> readExprLines() throws IOException {
        List<String> exprs = new ArrayList<>();
        for (String line : Files.readAllLines(RULES_FILE)) {
            String trimmed = line.trim();
            if (trimmed.startsWith("expr:")) {
                exprs.add(trimmed.substring("expr:".length()).trim());
            }
        }
        return exprs;
    }
}
