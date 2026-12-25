package org.unreal.modelrouter.auth.security.quota.budget;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.config.core.MonitoringProperties;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 预算观测指标。
 *
 * <p>Gauge 标签仅含 budget_id（系统数字 id）与范围/周期/币种维度，绝不携带 scopeId 或 API Key。</p>
 */
@Component
public class CostBudgetMetrics {

    private static final String SPEND_GAUGE = "budget_spend_amount";

    private static final String LIMIT_GAUGE = "budget_limit_amount";

    private static final String RATIO_GAUGE = "budget_utilization_ratio";

    private static final String THRESHOLD_COUNTER = "budget_threshold_reached_total";

    private final MeterRegistry registry;

    private final String metricPrefix;

    private final Map<Long, Registration> registrations = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public CostBudgetMetrics(final MeterRegistry registry, final MonitoringProperties monitoringProperties) {
        this.registry = registry;
        this.metricPrefix = resolvePrefix(monitoringProperties);
    }

    private static String resolvePrefix(final MonitoringProperties properties) {
        if (properties == null) {
            return "jairouter_";
        }
        final String raw = properties.getPrefix();
        if (raw == null || raw.isBlank()) {
            return "";
        }
        return raw.trim() + "_";
    }

    /**
     * 注册或更新某预算的三个 Gauge；维度（范围/周期/币种）变化时先移除旧 Gauge。
     */
    public synchronized void refresh(final CostBudgetStatus status) {
        final long id = status.budgetId();
        final String signature = status.scopeType().name() + "|" + status.period().name() + "|" + status.currency();
        Registration registration = registrations.get(id);
        if (registration != null && !registration.signature().equals(signature)) {
            unregister(registration);
            registrations.remove(id);
            registration = null;
        }
        if (registration == null) {
            final AtomicReference<BigDecimal> spent = new AtomicReference<>(BigDecimal.ZERO);
            final AtomicReference<BigDecimal> limit = new AtomicReference<>(BigDecimal.ZERO);
            final AtomicReference<BigDecimal> ratio = new AtomicReference<>(BigDecimal.ZERO);
            final String budgetId = String.valueOf(id);
            final String scopeType = status.scopeType().name();
            final String period = status.period().name();
            final String currency = status.currency();
            final Meter spentMeter = Gauge.builder(metricPrefix + SPEND_GAUGE, spent, CostBudgetMetrics::doubleValue)
                    .tags("budget_id", budgetId, "scope_type", scopeType, "period", period, "currency", currency)
                    .register(registry);
            final Meter limitMeter = Gauge.builder(metricPrefix + LIMIT_GAUGE, limit, CostBudgetMetrics::doubleValue)
                    .tags("budget_id", budgetId, "scope_type", scopeType, "period", period, "currency", currency)
                    .register(registry);
            final Meter ratioMeter = Gauge.builder(metricPrefix + RATIO_GAUGE, ratio, CostBudgetMetrics::doubleValue)
                    .tags("budget_id", budgetId, "scope_type", scopeType, "period", period, "currency", currency)
                    .register(registry);
            registration = new Registration(signature, spent, limit, ratio, List.of(spentMeter, limitMeter, ratioMeter));
            registrations.put(id, registration);
        }
        registration.spent().set(status.spentAmount());
        registration.limit().set(status.limitAmount());
        registration.ratio().set(status.utilizationRatio());
    }

    private static double doubleValue(final AtomicReference<BigDecimal> ref) {
        final BigDecimal value = ref.get();
        return value == null ? 0d : value.doubleValue();
    }

    /**
     * 仅当去重后的阈值事件真正发布时调用：各级别独立累加。
     */
    public void recordThresholdReached(final CostBudgetLevel level) {
        if (level == null || level == CostBudgetLevel.OK) {
            return;
        }
        Counter.builder(metricPrefix + THRESHOLD_COUNTER)
                .tag("level", level.name().toLowerCase(Locale.ROOT))
                .register(registry)
                .increment();
    }

    /**
     * 移除某预算的所有 Gauge。
     */
    public synchronized void removeBudget(final Long budgetId) {
        final Registration registration = registrations.remove(budgetId);
        if (registration != null) {
            unregister(registration);
        }
    }

    /**
     * 仅保留仍处于启用状态的预算 Gauge；停用或已删除的巡检后移除。
     */
    public synchronized void retainOnly(final Set<Long> activeBudgetIds) {
        for (final Long id : Set.copyOf(registrations.keySet())) {
            if (!activeBudgetIds.contains(id)) {
                removeBudget(id);
            }
        }
    }

    private void unregister(final Registration registration) {
        for (final Meter meter : registration.meters()) {
            registry.remove(meter);
        }
    }

    private record Registration(
            String signature,
            AtomicReference<BigDecimal> spent,
            AtomicReference<BigDecimal> limit,
            AtomicReference<BigDecimal> ratio,
            List<Meter> meters) {
    }
}
