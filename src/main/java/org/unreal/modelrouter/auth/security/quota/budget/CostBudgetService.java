package org.unreal.modelrouter.auth.security.quota.budget;

import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetEntity;
import org.unreal.modelrouter.persistence.jpa.repository.CostBudgetRepository;
import org.unreal.modelrouter.persistence.jpa.repository.CostBudgetStateRepository;

import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * 成本预算配置管理：校验、归一、唯一键与提醒状态清理。
 *
 * <p>写方法（{@code create}/{@code update}/{@code delete}）各自在一个事务内完成对
 * {@code cost_budget} 与 {@code cost_budget_state} 的修改；任一写入失败整体回滚。
 * Gauge 属于进程内观察量、不参与数据库事务，统一延迟到事务成功提交后再清理
 * （无事务代理的普通单元调用则立即清理）。</p>
 */
@Slf4j
@Service
public class CostBudgetService {

    private final CostBudgetRepository budgetRepository;

    private final CostBudgetStateRepository stateRepository;

    private final ApiKeyService apiKeyService;

    private final CostBudgetMetrics metrics;

    public CostBudgetService(final CostBudgetRepository budgetRepository,
                             final CostBudgetStateRepository stateRepository,
                             final ApiKeyService apiKeyService,
                             final CostBudgetMetrics metrics) {
        this.budgetRepository = budgetRepository;
        this.stateRepository = stateRepository;
        this.apiKeyService = apiKeyService;
        this.metrics = metrics;
    }

    /**
     * 列表（可按维度过滤）。
     */
    public List<CostBudgetView> list(final CostBudgetScopeType scopeType,
                                     final String scopeId,
                                     final CostBudgetPeriod period,
                                     final String currency,
                                     final Boolean enabled) {
        final String normalizedCurrency = currency == null ? null : CostBudgetRules.normalizeCurrency(currency);
        final String trimmedScopeId = scopeId == null ? null : scopeId.trim();
        return budgetRepository.findAllByOrderByIdAsc().stream()
                .filter(budget -> scopeType == null || scopeType.name().equals(budget.getScopeType()))
                .filter(budget -> trimmedScopeId == null || trimmedScopeId.isEmpty()
                        || trimmedScopeId.equals(budget.getScopeId()))
                .filter(budget -> period == null || period.name().equals(budget.getPeriod()))
                .filter(budget -> normalizedCurrency == null || normalizedCurrency.equals(budget.getCurrency()))
                .filter(budget -> enabled == null || enabled == budget.isEnabled())
                .map(CostBudgetView::from)
                .toList();
    }

    /**
     * 新建预算。
     */
    @Transactional(rollbackFor = Exception.class)
    public CostBudgetView create(final CostBudgetRequest request) {
        if (request == null) {
            throw CostBudgetException.validation("request must not be null");
        }
        if (request.scopeType() == null) {
            throw CostBudgetException.validation("scopeType is required");
        }
        if (request.period() == null) {
            throw CostBudgetException.validation("period is required");
        }
        final String scopeType = request.scopeType().name();
        final String period = request.period().name();
        final String scopeId = resolveScopeId(request.scopeType(), request.scopeId(), null, null);
        final String currency = requireCurrency(request.currency());
        final BigDecimal limitAmount = requireAmount(request.limitAmount());
        final boolean enabled = request.enabled() == null || request.enabled();

        if (budgetRepository.existsByScopeTypeAndScopeIdAndPeriodAndCurrency(scopeType, scopeId, period, currency)) {
            throw CostBudgetException.conflict("budget already exists for the same scope, period and currency");
        }
        final CostBudgetEntity entity = CostBudgetEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .period(period)
                .currency(currency)
                .limitAmount(limitAmount)
                .enabled(enabled)
                .build();
        try {
            return CostBudgetView.from(budgetRepository.saveAndFlush(entity));
        } catch (final DataIntegrityViolationException ex) {
            throw CostBudgetException.conflict("budget already exists for the same scope, period and currency");
        }
    }

    /**
     * 更新（null 字段保持原值）；范围/周期/币种变化会清理旧窗口的提醒状态并移除旧 Gauge。
     */
    @Transactional(rollbackFor = Exception.class)
    public CostBudgetView update(final Long id, final CostBudgetRequest request) {
        if (request == null) {
            throw CostBudgetException.validation("request must not be null");
        }
        final CostBudgetEntity existing = budgetRepository.findById(id)
                .orElseThrow(() -> CostBudgetException.notFound(id));
        final CostBudgetScopeType oldScopeType = CostBudgetScopeType.valueOf(existing.getScopeType());
        final CostBudgetPeriod oldPeriod = CostBudgetPeriod.valueOf(existing.getPeriod());

        final CostBudgetScopeType newScopeType = request.scopeType() != null ? request.scopeType() : oldScopeType;
        final CostBudgetPeriod newPeriod = request.period() != null ? request.period() : oldPeriod;
        final String newScopeId = resolveScopeId(newScopeType, request.scopeId(), oldScopeType, existing.getScopeId());
        final String newCurrency = request.currency() != null
                ? requireCurrency(request.currency()) : existing.getCurrency();
        final BigDecimal newLimitAmount = request.limitAmount() != null
                ? requireAmount(request.limitAmount()) : existing.getLimitAmount();
        final boolean newEnabled = request.enabled() != null ? request.enabled() : existing.isEnabled();

        final String newScopeTypeName = newScopeType.name();
        final String newPeriodName = newPeriod.name();
        final boolean dimensionsChanged = !Objects.equals(oldScopeType.name(), newScopeTypeName)
                || !Objects.equals(existing.getScopeId(), newScopeId)
                || !Objects.equals(oldPeriod.name(), newPeriodName)
                || !Objects.equals(existing.getCurrency(), newCurrency);
        if (dimensionsChanged) {
            final Optional<CostBudgetEntity> other = budgetRepository
                    .findByScopeTypeAndScopeIdAndPeriodAndCurrency(
                            newScopeTypeName, newScopeId, newPeriodName, newCurrency);
            if (other.isPresent() && !Objects.equals(other.get().getId(), id)) {
                throw CostBudgetException.conflict("budget already exists for the same scope, period and currency");
            }
        }

        existing.setScopeType(newScopeTypeName);
        existing.setScopeId(newScopeId);
        existing.setPeriod(newPeriodName);
        existing.setCurrency(newCurrency);
        existing.setLimitAmount(newLimitAmount);
        existing.setEnabled(newEnabled);
        try {
            budgetRepository.saveAndFlush(existing);
        } catch (final DataIntegrityViolationException ex) {
            throw CostBudgetException.conflict("budget already exists for the same scope, period and currency");
        }
        if (dimensionsChanged) {
            stateRepository.deleteById(id);
        }
        removeMetricsAfterCommit(id);
        return CostBudgetView.from(existing);
    }

    /**
     * 删除预算及其提醒状态行、Gauge。
     */
    @Transactional(rollbackFor = Exception.class)
    public void delete(final Long id) {
        final CostBudgetEntity existing = budgetRepository.findById(id)
                .orElseThrow(() -> CostBudgetException.notFound(id));
        stateRepository.deleteById(id);
        budgetRepository.delete(existing);
        removeMetricsAfterCommit(id);
    }

    /**
     * Gauge 清理是进程内状态，必须等数据库事务提交成功后再执行，避免回滚后指标提前消失。
     * 没有事务同步（例如不经过 Spring 代理的直接单元测试调用）时立即清理。
     */
    private void removeMetricsAfterCommit(final Long id) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            metrics.removeBudget(id);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                metrics.removeBudget(id);
            }
        });
    }

    private String resolveScopeId(final CostBudgetScopeType scopeType, final String requestedScopeId,
                                  final CostBudgetScopeType existingScopeType, final String existingScopeId) {
        if (scopeType == CostBudgetScopeType.GLOBAL) {
            return CostBudgetRules.GLOBAL_SCOPE_ID;
        }
        final String trimmedExisting = existingScopeId == null ? null : existingScopeId.trim();
        final String trimmedRequested = requestedScopeId == null ? null : requestedScopeId.trim();
        // 保留原有 API_KEY 范围（含请求显式回传同一个 scopeId）时，不再要求该 Key 仍存在：
        // 已删除 Key 的既有预算必须仍能停用、改限额，之后由管理员手动删除。
        if (existingScopeType == CostBudgetScopeType.API_KEY && trimmedExisting != null
                && (trimmedRequested == null || trimmedRequested.equals(trimmedExisting))) {
            return trimmedExisting;
        }
        final String scopeId = trimmedRequested;
        if (scopeId == null || scopeId.isEmpty()) {
            throw CostBudgetException.validation("scopeId is required for API_KEY budget");
        }
        if (!apiKeyService.getKeyIdIndex().containsKey(scopeId)) {
            throw CostBudgetException.validation("unknown API key for API_KEY budget: " + scopeId);
        }
        return scopeId;
    }

    private String requireCurrency(final String raw) {
        if (!CostBudgetRules.isSupportedCurrency(raw)) {
            throw CostBudgetException.validation("unsupported currency: " + raw);
        }
        return CostBudgetRules.normalizeCurrency(raw);
    }

    private BigDecimal requireAmount(final BigDecimal amount) {
        if (!CostBudgetRules.isValidAmount(amount)) {
            throw CostBudgetException.validation("limitAmount must be > 0 with at most 8 decimal places");
        }
        return amount;
    }
}
