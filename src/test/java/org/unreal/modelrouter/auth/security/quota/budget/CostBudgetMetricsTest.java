package org.unreal.modelrouter.auth.security.quota.budget;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.config.core.MonitoringProperties;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("B2 成本预算指标：Gauge 标签、阈值计数器、停用/删除清理（#2057）")
class CostBudgetMetricsTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 25, 10, 0);

    private SimpleMeterRegistry registry;

    private CostBudgetMetrics metrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        metrics = new CostBudgetMetrics(registry, new MonitoringProperties());
    }

    @Test
    @DisplayName("三个 Gauge 名称与标签（budget_id/scope_type/period/currency），数值来自状态")
    void gaugesUseMonitoringPrefixAndTags() {
        metrics.refresh(status(7L, "GLOBAL", "DAILY", "USD", "100", "85", "0.850000", CostBudgetLevel.WARNING, true));

        assertEquals(85.0, registry.get("jairouter_budget_spend_amount")
                .tags("budget_id", "7", "scope_type", "GLOBAL", "period", "DAILY", "currency", "USD")
                .gauge().value(), 1e-9);
        assertEquals(100.0, registry.get("jairouter_budget_limit_amount")
                .tags("budget_id", "7", "scope_type", "GLOBAL", "period", "DAILY", "currency", "USD")
                .gauge().value(), 1e-9);
        assertEquals(0.85, registry.get("jairouter_budget_utilization_ratio")
                .tags("budget_id", "7", "scope_type", "GLOBAL", "period", "DAILY", "currency", "USD")
                .gauge().value(), 1e-9);
    }

    @Test
    @DisplayName("同一预算再次刷新：Gauge 值更新而不是重复注册")
    void refreshUpdatesExistingGauges() {
        metrics.refresh(status(7L, "GLOBAL", "DAILY", "USD", "100", "85", "0.850000", CostBudgetLevel.WARNING, true));
        metrics.refresh(status(7L, "GLOBAL", "DAILY", "USD", "100", "120", "1.200000", CostBudgetLevel.EXCEEDED, true));

        assertEquals(120.0, registry.get("jairouter_budget_spend_amount").tag("budget_id", "7").gauge().value(), 1e-9);
        assertEquals(1.2, registry.get("jairouter_budget_utilization_ratio").tag("budget_id", "7").gauge().value(), 1e-9);
        assertEquals(3, registry.getMeters().size());
    }

    @Test
    @DisplayName("阈值计数 budget_threshold_reached_total{level=warning|exceeded} 各等级独立累加")
    void thresholdCountersAreTaggedByLevel() {
        metrics.recordThresholdReached(CostBudgetLevel.WARNING);
        metrics.recordThresholdReached(CostBudgetLevel.WARNING);
        metrics.recordThresholdReached(CostBudgetLevel.EXCEEDED);

        assertEquals(2.0, registry.get("jairouter_budget_threshold_reached_total").tag("level", "warning").counter().count(), 1e-9);
        assertEquals(1.0, registry.get("jairouter_budget_threshold_reached_total").tag("level", "exceeded").counter().count(), 1e-9);
    }

    @Test
    @DisplayName("removeBudget 与 retainOnly(启用集合) 会移除停用/删除预算的 Gauge")
    void removeAndRetainOnly() {
        metrics.refresh(status(7L, "GLOBAL", "DAILY", "USD", "100", "10", "0.100000", CostBudgetLevel.OK, true));
        metrics.refresh(status(8L, "API_KEY", "MONTHLY", "CNY", "200", "20", "0.100000", CostBudgetLevel.OK, true));

        metrics.retainOnly(Set.of(8L));
        assertNull(registry.find("jairouter_budget_spend_amount").tag("budget_id", "7").gauge());
        assertNotNull(registry.find("jairouter_budget_spend_amount").tag("budget_id", "8").gauge());

        metrics.removeBudget(8L);
        assertNull(registry.find("jairouter_budget_spend_amount").tag("budget_id", "8").gauge());
        assertNull(registry.find("jairouter_budget_limit_amount").tag("budget_id", "8").gauge());
        assertNull(registry.find("jairouter_budget_utilization_ratio").tag("budget_id", "8").gauge());
    }

    @Test
    @DisplayName("monitoring.prefix 可配置：自定义前缀生效，空前缀时指标不带下划线开头")
    void prefixIsConfigurable() {
        final MonitoringProperties custom = new MonitoringProperties();
        custom.setPrefix("custom");
        final CostBudgetMetrics customMetrics = new CostBudgetMetrics(registry, custom);
        customMetrics.refresh(status(9L, "GLOBAL", "DAILY", "USD", "100", "10", "0.100000", CostBudgetLevel.OK, true));
        assertTrue(registry.find("custom_budget_spend_amount").tag("budget_id", "9").gauge() != null);

        final SimpleMeterRegistry emptyPrefixRegistry = new SimpleMeterRegistry();
        final MonitoringProperties empty = new MonitoringProperties();
        empty.setPrefix("");
        new CostBudgetMetrics(emptyPrefixRegistry, empty)
                .refresh(status(10L, "GLOBAL", "DAILY", "USD", "100", "10", "0.100000", CostBudgetLevel.OK, true));
        assertNotNull(emptyPrefixRegistry.find("budget_spend_amount").tag("budget_id", "10").gauge());
    }

    private static CostBudgetStatus status(final Long id, final String scopeType, final String period,
                                           final String currency, final String limit, final String spent,
                                           final String ratio, final CostBudgetLevel level, final boolean enabled) {
        final BigDecimal limitAmount = new BigDecimal(limit);
        final BigDecimal spentAmount = new BigDecimal(spent);
        return new CostBudgetStatus(id, CostBudgetScopeType.valueOf(scopeType), "*", CostBudgetPeriod.valueOf(period),
                currency, limitAmount, spentAmount, limitAmount.subtract(spentAmount).max(BigDecimal.ZERO),
                new BigDecimal(ratio), level, enabled, NOW.minusHours(1), NOW.plusHours(1), NOW);
    }
}
