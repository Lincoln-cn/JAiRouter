package org.unreal.modelrouter.auth.security.quota.budget;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;
import org.unreal.modelrouter.config.core.SchedulerConfig;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetEntity;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetStateEntity;
import org.unreal.modelrouter.persistence.jpa.repository.CostBudgetRepository;
import org.unreal.modelrouter.persistence.jpa.repository.CostBudgetStateRepository;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 成本预算越线巡检：只发事件/指标/日志，不拦截或拒绝任何请求。
 *
 * <p>多副本去重依赖 {@code cost_budget_state} 表的带条件 UPDATE（影响行数 = 1 才发布事件）；
 * 重启后状态仍在库中，因此同一窗口同一级别不会重发；跨窗口后重新可提醒。</p>
 */
@Slf4j
@Service
public class CostBudgetAlertService {

    private final CostBudgetRepository budgetRepository;

    private final CostBudgetStateRepository stateRepository;

    private final CostBudgetStatusService statusService;

    private final CostBudgetMetrics metrics;

    private final ApplicationEventPublisher eventPublisher;

    private final ApiKeyService apiKeyService;

    private final Clock clock;

    @Autowired
    public CostBudgetAlertService(final CostBudgetRepository budgetRepository,
                                  final CostBudgetStateRepository stateRepository,
                                  final CostBudgetStatusService statusService,
                                  final CostBudgetMetrics metrics,
                                  final ApplicationEventPublisher eventPublisher,
                                  final ApiKeyService apiKeyService) {
        this(budgetRepository, stateRepository, statusService, metrics, eventPublisher, apiKeyService,
                Clock.systemDefaultZone());
    }

    public CostBudgetAlertService(final CostBudgetRepository budgetRepository,
                                  final CostBudgetStateRepository stateRepository,
                                  final CostBudgetStatusService statusService,
                                  final CostBudgetMetrics metrics,
                                  final ApplicationEventPublisher eventPublisher,
                                  final ApiKeyService apiKeyService,
                                  final Clock clock) {
        this.budgetRepository = budgetRepository;
        this.stateRepository = stateRepository;
        this.statusService = statusService;
        this.metrics = metrics;
        this.eventPublisher = eventPublisher;
        this.apiKeyService = apiKeyService;
        this.clock = clock;
    }

    /**
     * 每 60 秒巡检一次启用中的预算；单个预算异常不阻断其它预算。
     */
    @Scheduled(fixedDelay = 60_000, scheduler = SchedulerConfig.BLOCKING_SCHEDULER_BEAN_NAME)
    public void evaluateEnabledBudgets() {
        final LocalDateTime now = LocalDateTime.now(clock);
        final List<CostBudgetEntity> budgets = budgetRepository.findAllByOrderByIdAsc();
        final Set<Long> activeIds = new HashSet<>();
        for (final CostBudgetEntity budget : budgets) {
            if (!budget.isEnabled()) {
                continue;
            }
            if (isDeletedApiKeyBudget(budget)) {
                // 已删除 Key 的预算行保留供管理员清理，但不再评估、告警或保留 Gauge。
                continue;
            }
            activeIds.add(budget.getId());
            try {
                evaluateBudget(budget, now);
            } catch (final RuntimeException ex) {
                log.warn("Cost budget evaluation failed: budgetId={} currency={} period={} error={}",
                        budget.getId(), budget.getCurrency(), budget.getPeriod(), ex.getMessage());
            }
        }
        metrics.retainOnly(activeIds);
    }

    private boolean isDeletedApiKeyBudget(final CostBudgetEntity budget) {
        return CostBudgetScopeType.API_KEY.name().equals(budget.getScopeType())
                && !apiKeyService.getKeyIdIndex().containsKey(budget.getScopeId());
    }

    private void evaluateBudget(final CostBudgetEntity budget, final LocalDateTime now) {
        final CostBudgetPeriod period = CostBudgetPeriod.valueOf(budget.getPeriod());
        final CostBudgetWindow window = CostBudgetWindow.of(period, now);
        ensureState(budget.getId(), window.start(), now);
        final CostBudgetStatus status = statusService.calculate(budget, now);
        metrics.refresh(status);
        final CostBudgetLevel level = status.level();
        if (level == CostBudgetLevel.OK) {
            return;
        }
        final int updated = stateRepository.advanceAlertedLevel(
                budget.getId(), window.start(), (short) level.ordinal(), now);
        if (updated > 0) {
            metrics.recordThresholdReached(level);
            eventPublisher.publishEvent(new CostBudgetThresholdReachedEvent(
                    budget.getId(),
                    status.scopeType(),
                    status.scopeId(),
                    status.period(),
                    status.currency(),
                    status.limitAmount(),
                    status.spentAmount(),
                    level,
                    status.windowStart(),
                    status.windowEnd(),
                    now));
            log.warn("Cost budget threshold reached: level={} budgetId={} scopeType={} period={} currency={} "
                            + "limit={} spent={} ratio={} windowStart={} windowEnd={}",
                    level, budget.getId(), status.scopeType(), status.period(), status.currency(),
                    status.limitAmount(), status.spentAmount(), status.utilizationRatio(),
                    status.windowStart(), status.windowEnd());
        }
    }

    private void ensureState(final Long budgetId, final LocalDateTime windowStart, final LocalDateTime now) {
        final Optional<CostBudgetStateEntity> existing = stateRepository.findById(budgetId);
        if (existing.isPresent()) {
            if (existing.get().getWindowStart() == null || !existing.get().getWindowStart().equals(windowStart)) {
                stateRepository.resetWindow(budgetId, windowStart, now);
            }
            return;
        }
        try {
            stateRepository.saveAndFlush(CostBudgetStateEntity.builder()
                    .budgetId(budgetId)
                    .windowStart(windowStart)
                    .alertedLevel((short) 0)
                    .updatedAt(now)
                    .build());
        } catch (final DataIntegrityViolationException ex) {
            if (!stateRepository.existsById(budgetId)) {
                throw ex;
            }
            // 另一副本已先插入同 budget_id 的状态行：继续走 CAS 推进。
        }
    }
}
