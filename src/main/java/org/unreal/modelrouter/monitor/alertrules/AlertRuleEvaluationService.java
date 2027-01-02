package org.unreal.modelrouter.monitor.alertrules;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.monitor.businessmetrics.BusinessMetricsQueryService;
import org.unreal.modelrouter.monitor.businessmetrics.BusinessMetricsViews;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleEntity;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleStateEntity;
import org.unreal.modelrouter.persistence.jpa.repository.AlertRuleRepository;
import org.unreal.modelrouter.persistence.jpa.repository.AlertRuleStateRepository;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 自定义告警规则评估引擎（v3.13 主题 A2，issue #2164）。
 *
 * <p>每轮读取 {@code enabled=true} 的规则，对每条规则调用业务指标统一查询的 summary 聚合
 * 计算窗口 {@code [now - window_seconds, now)} 的指标值，交给 {@link AlertRuleStateMachine}
 * 求迁移，再经 {@link AlertRuleTransitionWriter} 做 CAS 落库。单条规则失败不影响其他规则，
 * 整体重入由 {@link AlertRuleScheduler} 的 {@code ScheduledTaskLock} 防止。
 * 每轮记录整体耗时 Timer，单条规则失败累加 failures Counter（A3，issue #2165）。</p>
 */
@Slf4j
@Service
public class AlertRuleEvaluationService {

    private static final DateTimeFormatter ISO_LOCAL = DateTimeFormatter.ISO_LOCAL_DATE_TIME;

    private final AlertRuleRepository ruleRepository;
    private final AlertRuleStateRepository stateRepository;
    private final BusinessMetricsQueryService metricsQueryService;
    private final AlertRuleTransitionWriter transitionWriter;
    private final AlertRuleMetrics metrics;
    private final Clock clock;

    @Autowired
    public AlertRuleEvaluationService(final AlertRuleRepository ruleRepository,
                                      final AlertRuleStateRepository stateRepository,
                                      final BusinessMetricsQueryService metricsQueryService,
                                      final AlertRuleTransitionWriter transitionWriter,
                                      final AlertRuleMetrics metrics) {
        this(ruleRepository, stateRepository, metricsQueryService, transitionWriter, metrics,
                Clock.systemDefaultZone());
    }

    /** 测试用：可注入固定时钟。 */
    public AlertRuleEvaluationService(final AlertRuleRepository ruleRepository,
                                      final AlertRuleStateRepository stateRepository,
                                      final BusinessMetricsQueryService metricsQueryService,
                                      final AlertRuleTransitionWriter transitionWriter,
                                      final AlertRuleMetrics metrics,
                                      final Clock clock) {
        this.ruleRepository = ruleRepository;
        this.stateRepository = stateRepository;
        this.metricsQueryService = metricsQueryService;
        this.transitionWriter = transitionWriter;
        this.metrics = metrics;
        this.clock = clock;
    }

    /**
     * 评估全部启用的规则。单条异常只记 warn，不中断本轮其他规则。
     */
    public void evaluateEnabledRules() {
        final long startedNanos = System.nanoTime();
        try {
            final LocalDateTime now = LocalDateTime.now(clock);
            final List<AlertRuleEntity> rules = ruleRepository.findByEnabledTrueOrderByIdAsc();
            for (AlertRuleEntity rule : rules) {
                try {
                    evaluateRule(rule, now);
                } catch (RuntimeException ex) {
                    metrics.recordEvaluationFailure(rule.getId());
                    log.warn("告警规则评估失败: ruleId={}, name={}, error={}",
                            rule.getId(), rule.getName(), ex.getMessage());
                }
            }
        } finally {
            metrics.recordEvaluationDuration(Duration.ofNanos(System.nanoTime() - startedNanos));
        }
    }

    /**
     * 评估单条规则。状态行不存在时先原子插入一行（state=OK），并发插入冲突后重读。
     */
    void evaluateRule(final AlertRuleEntity rule, final LocalDateTime now) {
        AlertRuleStateEntity state = stateRepository.findByRuleId(rule.getId()).orElse(null);
        if (state == null) {
            try {
                stateRepository.insertInitialState(rule.getId(), AlertRuleState.OK.name(), now);
            } catch (DataIntegrityViolationException ex) {
                state = stateRepository.findByRuleId(rule.getId()).orElse(null);
                if (state == null) {
                    throw ex;
                }
            }
            if (state == null) {
                state = stateRepository.findByRuleId(rule.getId()).orElse(null);
                if (state == null) {
                    throw new IllegalStateException("告警规则状态行创建失败: " + rule.getId());
                }
            }
        }

        final int windowSeconds = rule.getWindowSeconds() == null
                ? 0
                : Math.max(0, rule.getWindowSeconds());
        final LocalDateTime windowEnd = now;
        final LocalDateTime windowStart = now.minusSeconds(windowSeconds);
        final AlertRuleMetric metric = AlertRuleMetric.fromString(rule.getMetric());
        if (metric == null) {
            throw new IllegalStateException("未知告警指标: " + rule.getMetric());
        }
        final List<String> filters = scopeFilters(rule);
        final BusinessMetricsQueryService.QueryResult<BusinessMetricsViews.Summary> result =
                metricsQueryService.summary(
                        metric.getDefinition().getKey(),
                        ISO_LOCAL.format(windowStart),
                        ISO_LOCAL.format(windowEnd),
                        filters,
                        rule.getCurrency(),
                        DataScope.unrestricted());
        final BusinessMetricsViews.MetricValue metricValue =
                result.data().metrics().get(metric.getDefinition().getKey());
        final BigDecimal value = toBigDecimal(metricValue == null ? null : metricValue.value());
        final long sampleCount = metricValue == null ? 0L : metricValue.sampleCount();

        final AlertRuleStateMachine.Transition transition =
                AlertRuleStateMachine.evaluate(rule, state, value, sampleCount, now);
        transitionWriter.applyTransition(rule, state, transition, windowStart, windowEnd, now);
    }

    private static List<String> scopeFilters(final AlertRuleEntity rule) {
        final AlertRuleScopeType scopeType = AlertRuleScopeType.fromString(rule.getScopeType());
        if (scopeType == null) {
            throw new IllegalStateException("未知告警范围类型: " + rule.getScopeType());
        }
        if (scopeType == AlertRuleScopeType.GLOBAL) {
            return List.of();
        }
        final String value = rule.getScopeValue();
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("告警范围值不能为空: " + scopeType);
        }
        final String dimension = switch (scopeType) {
            case API_KEY -> "apiKeyId";
            case MODEL -> "model";
            case PROVIDER -> "provider";
            case SERVICE_TYPE -> "serviceType";
            default -> throw new IllegalStateException("未知告警范围类型: " + scopeType);
        };
        return List.of(dimension + ":" + value);
    }

    private static BigDecimal toBigDecimal(final Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal bd) {
            return bd;
        }
        if (value instanceof Number number) {
            return new BigDecimal(number.toString());
        }
        throw new IllegalStateException("指标值不是数字: " + value);
    }
}
