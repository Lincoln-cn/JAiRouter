package org.unreal.modelrouter.monitor.alertrules;

import jakarta.persistence.OptimisticLockException;
import jakarta.persistence.criteria.Predicate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.monitor.businessmetrics.BusinessMetricDefinition;
import org.unreal.modelrouter.monitor.businessmetrics.BusinessMetricSource;
import org.unreal.modelrouter.monitor.callhistory.config.CallHistoryProperties;
import org.unreal.modelrouter.monitor.service.TokenUsageRetentionProperties;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleEntity;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleStateEntity;
import org.unreal.modelrouter.persistence.jpa.repository.AlertRuleRepository;
import org.unreal.modelrouter.persistence.jpa.repository.AlertRuleStateRepository;

import java.time.Clock;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 自定义告警规则的服务层（v3.13 主题 A1，issue #2163）。
 *
 * <p>只做规则的持久化、校验、启停与指标目录（字段与校验以
 * {@link AlertRuleValidator} 为准）。规则的条件评估由 A2 的
 * {@link AlertRuleEvaluationService} 负责；本类在禁用、删除与条件变更时
 * 通过 {@link AlertRuleTransitionWriter} 对处于 FIRING 的规则写一次 RESOLVED
 * 历史并重置状态。列表/详情返回的 {@code state / lastValue /
 * lastEvaluatedAt} 来自 {@code alert_rule_state}，没有状态行时为 null。</p>
 */
@Slf4j
@Service
public class AlertRuleService {

    static final int DEFAULT_PAGE_SIZE = 20;
    static final int MAX_PAGE_SIZE = 100;

    private final AlertRuleRepository repository;
    private final AlertRuleStateRepository stateRepository;
    private final AlertRuleValidator validator;
    private final AlertRuleProperties properties;
    private final CallHistoryProperties callHistoryProperties;
    private final TokenUsageRetentionProperties tokenUsageRetentionProperties;
    private final AlertRuleTransitionWriter transitionWriter;
    private final AlertRuleMetrics metrics;
    private final Clock clock;

    @Autowired
    public AlertRuleService(final AlertRuleRepository repository,
                            final AlertRuleStateRepository stateRepository,
                            final AlertRuleValidator validator,
                            final AlertRuleProperties properties,
                            final CallHistoryProperties callHistoryProperties,
                            final TokenUsageRetentionProperties tokenUsageRetentionProperties,
                            final AlertRuleTransitionWriter transitionWriter,
                            final AlertRuleMetrics metrics) {
        this(repository, stateRepository, validator, properties, callHistoryProperties,
                tokenUsageRetentionProperties, transitionWriter, metrics, Clock.systemDefaultZone());
    }

    /** 测试用：可注入固定时钟。 */
    public AlertRuleService(final AlertRuleRepository repository,
                            final AlertRuleStateRepository stateRepository,
                            final AlertRuleValidator validator,
                            final AlertRuleProperties properties,
                            final CallHistoryProperties callHistoryProperties,
                            final TokenUsageRetentionProperties tokenUsageRetentionProperties,
                            final AlertRuleTransitionWriter transitionWriter,
                            final AlertRuleMetrics metrics,
                            final Clock clock) {
        this.repository = repository;
        this.stateRepository = stateRepository;
        this.validator = validator;
        this.properties = properties;
        this.callHistoryProperties = callHistoryProperties;
        this.tokenUsageRetentionProperties = tokenUsageRetentionProperties;
        this.transitionWriter = transitionWriter;
        this.metrics = metrics;
        this.clock = clock;
    }

    /**
     * 分页列出规则（按 id 倒序）。支持 enabled/severity/metric 精确筛选与 keyword
     * 对 name/description 的大小写不敏感模糊匹配（LIKE 通配符已转义）。
     */
    public Page<AlertRuleViews.AlertRuleView> list(final int page, final int size, final Boolean enabled,
                                                   final String severity, final String metric, final String keyword) {
        if (page < 0) {
            throw invalid("page 不能小于 0");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw invalid("size 必须在 [1, " + MAX_PAGE_SIZE + "] 之间");
        }
        final String severityFilter = normalizeEnumFilter(severity, AlertRuleSeverity::fromString, "severity");
        final String metricFilter = normalizeEnumFilter(metric, AlertRuleMetric::fromString, "metric");
        final String keywordFilter = keyword == null || keyword.isBlank() ? null : keyword.trim().toLowerCase(Locale.ROOT);

        final Specification<AlertRuleEntity> spec = (root, query, cb) -> {
            final List<Predicate> predicates = new ArrayList<>();
            if (enabled != null) {
                predicates.add(cb.equal(root.get("enabled"), enabled));
            }
            if (severityFilter != null) {
                predicates.add(cb.equal(root.get("severity"), severityFilter));
            }
            if (metricFilter != null) {
                predicates.add(cb.equal(root.get("metric"), metricFilter));
            }
            if (keywordFilter != null) {
                final String pattern = "%" + escapeLike(keywordFilter) + "%";
                predicates.add(cb.or(
                        cb.like(cb.lower(root.get("name")), pattern, '\\'),
                        cb.like(cb.lower(root.get("description")), pattern, '\\')));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };

        final Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "id"));
        final Page<AlertRuleEntity> entityPage = repository.findAll(spec, pageable);
        final List<Long> ids = entityPage.getContent().stream()
                .map(AlertRuleEntity::getId)
                .filter(Objects::nonNull)
                .toList();
        final Map<Long, AlertRuleStateEntity> states = ids.isEmpty()
                ? Map.of()
                : stateRepository.findByRuleIdIn(ids).stream()
                .collect(Collectors.toMap(AlertRuleStateEntity::getRuleId, Function.identity()));
        return entityPage.map(entity -> toView(entity, states.get(entity.getId())));
    }

    /**
     * 创建规则：新建规则固定 {@code enabled=false}（启停走专用端点），名称全局唯一。
     */
    public AlertRuleViews.AlertRuleView create(final AlertRuleRequest request, final String operator) {
        final AlertRuleValidator.Normalized normalized = validator.normalize(request);
        final String actor = actorOf(operator);
        final int maxRules = properties.getMaxRules();
        if (maxRules > 0 && repository.count() >= maxRules) {
            throw invalid("告警规则数量已达上限: " + maxRules);
        }
        if (repository.existsByName(normalized.name())) {
            throw invalid("告警规则名称已存在: " + normalized.name());
        }
        final AlertRuleEntity entity = AlertRuleEntity.builder()
                .name(normalized.name())
                .description(normalized.description())
                .metric(normalized.metric().name())
                .operator(normalized.operator().name())
                .threshold(normalized.threshold())
                .windowSeconds(normalized.windowSeconds())
                .forSeconds(normalized.forSeconds())
                .severity(normalized.severity().name())
                .enabled(false)
                .scopeType(normalized.scopeType().name())
                .scopeValue(normalized.scopeValue())
                .cooldownSeconds(normalized.cooldownSeconds())
                .currency(normalized.currency())
                .createdBy(actor)
                .updatedBy(actor)
                .build();
        try {
            return toView(repository.saveAndFlush(entity), null);
        } catch (DataIntegrityViolationException ex) {
            throw invalid("告警规则名称已存在: " + normalized.name());
        }
    }

    /**
     * 更新规则的条件/范围字段；{@code enabled} 不变。请求携带的 version 不匹配、
     * 或并发写入触发 JPA 乐观锁时返回 409 {@code CONFLICT_STATE}。
     */
    @Transactional
    public AlertRuleViews.AlertRuleView update(final Long id, final AlertRuleRequest request, final String operator) {
        final AlertRuleEntity entity = findEntity(id);
        final AlertRuleValidator.Normalized normalized = validator.normalize(request);
        if (request.version() != null && !request.version().equals(entity.getVersion())) {
            throw conflict("告警规则已被其他人修改，请刷新后重试");
        }
        if (!entity.getName().equals(normalized.name()) && repository.existsByName(normalized.name())) {
            throw invalid("告警规则名称已存在: " + normalized.name());
        }
        final AlertRuleEntity before = snapshotOf(entity);
        final boolean conditionChanged = conditionChanged(before, normalized);
        entity.setName(normalized.name());
        entity.setDescription(normalized.description());
        entity.setMetric(normalized.metric().name());
        entity.setOperator(normalized.operator().name());
        entity.setThreshold(normalized.threshold());
        entity.setWindowSeconds(normalized.windowSeconds());
        entity.setForSeconds(normalized.forSeconds());
        entity.setSeverity(normalized.severity().name());
        entity.setScopeType(normalized.scopeType().name());
        entity.setScopeValue(normalized.scopeValue());
        entity.setCooldownSeconds(normalized.cooldownSeconds());
        entity.setCurrency(normalized.currency());
        entity.setUpdatedBy(actorOf(operator));
        try {
            final AlertRuleEntity saved = repository.saveAndFlush(entity);
            if (conditionChanged) {
                final AlertRuleStateEntity state = stateRepository.findByRuleId(id).orElse(null);
                if (state != null && AlertRuleState.FIRING.name().equals(state.getState())) {
                    transitionWriter.resolveFiring(before, state, "rule_updated", LocalDateTime.now(clock));
                }
            }
            return toView(saved, stateRepository.findByRuleId(id).orElse(null));
        } catch (ObjectOptimisticLockingFailureException | OptimisticLockException ex) {
            throw conflict("告警规则已被其他人修改，请刷新后重试");
        } catch (DataIntegrityViolationException ex) {
            throw invalid("告警规则名称已存在: " + normalized.name());
        }
    }

    /**
     * 删除规则并删除其状态行；返回删除前的视图快照供调用方审计。
     * 删除处于 FIRING 的规则先写一次 RESOLVED 历史（reason=rule_deleted）。
     */
    @Transactional
    public AlertRuleViews.AlertRuleView delete(final Long id) {
        final AlertRuleEntity entity = findEntity(id);
        final AlertRuleStateEntity state = stateRepository.findByRuleId(id).orElse(null);
        final AlertRuleViews.AlertRuleView snapshot = toView(entity, state);
        if (state != null) {
            if (AlertRuleState.FIRING.name().equals(state.getState())) {
                transitionWriter.resolveFiring(entity, state, "rule_deleted", LocalDateTime.now(clock));
            }
            stateRepository.delete(state);
        }
        repository.delete(entity);
        try {
            metrics.removeRule(entity.getId());
        } catch (RuntimeException ex) {
            log.warn("注销告警规则指标失败: ruleId={}, error={}", entity.getId(), ex.getMessage());
        }
        return snapshot;
    }

    public AlertRuleViews.AlertRuleView get(final Long id) {
        final AlertRuleEntity entity = findEntity(id);
        return toView(entity, stateRepository.findByRuleId(id).orElse(null));
    }

    /**
     * 启用/禁用规则（幂等：重复启停返回当前状态，不报错）。
     * 从启用切到禁用且处于 FIRING 时先写一次 RESOLVED 历史（reason=rule_disabled）。
     */
    @Transactional
    public AlertRuleViews.AlertRuleView setEnabled(final Long id, final boolean enabled, final String operator) {
        final AlertRuleEntity entity = findEntity(id);
        final boolean wasEnabled = entity.isEnabled();
        entity.setEnabled(enabled);
        entity.setUpdatedBy(actorOf(operator));
        try {
            final AlertRuleEntity saved = repository.saveAndFlush(entity);
            if (wasEnabled && !enabled) {
                final AlertRuleStateEntity state = stateRepository.findByRuleId(id).orElse(null);
                if (state != null && AlertRuleState.FIRING.name().equals(state.getState())) {
                    transitionWriter.resolveFiring(saved, state, "rule_disabled", LocalDateTime.now(clock));
                }
            }
            return toView(saved, stateRepository.findByRuleId(id).orElse(null));
        } catch (ObjectOptimisticLockingFailureException | OptimisticLockException ex) {
            throw conflict("告警规则已被其他人修改，请刷新后重试");
        }
    }

    /**
     * 可告警指标目录（5 项白名单），阈值单位与保留期与业务指标目录一致。
     */
    public List<AlertRuleViews.MetricInfo> catalog() {
        return List.of(AlertRuleMetric.values()).stream()
                .map(metric -> {
                    final BusinessMetricDefinition definition = metric.getDefinition();
                    final BusinessMetricSource source = definition.getSource();
                    final int retentionDays = source == BusinessMetricSource.CALL_HISTORY
                            ? callHistoryProperties.getRetentionDays()
                            : tokenUsageRetentionProperties.getRetentionDays();
                    return new AlertRuleViews.MetricInfo(
                            metric.name(),
                            definition.getName(),
                            definition.getUnit(),
                            source.getTable(),
                            definition.getExpression(),
                            retentionDays,
                            definition.getNote(),
                            definition.isRequiresCurrency());
                })
                .toList();
    }

    private AlertRuleEntity findEntity(final Long id) {
        if (id == null) {
            throw invalid("规则 id 不能为空");
        }
        return repository.findById(id).orElseThrow(() ->
                ApiException.of(ErrorCode.NOT_FOUND.code(), "告警规则不存在: " + id));
    }

    private static AlertRuleViews.AlertRuleView toView(final AlertRuleEntity entity, final AlertRuleStateEntity state) {
        return new AlertRuleViews.AlertRuleView(
                entity.getId(),
                entity.getName(),
                entity.getDescription(),
                entity.getMetric(),
                entity.getOperator(),
                entity.getThreshold(),
                entity.getWindowSeconds(),
                entity.getForSeconds(),
                entity.getSeverity(),
                entity.isEnabled(),
                entity.getScopeType(),
                entity.getScopeValue(),
                entity.getCooldownSeconds(),
                entity.getCurrency(),
                entity.getCreatedBy(),
                entity.getUpdatedBy(),
                entity.getCreatedAt(),
                entity.getUpdatedAt(),
                entity.getVersion(),
                state == null ? null : state.getState(),
                state == null ? null : state.getLastValue(),
                state == null ? null : state.getLastEvaluatedAt());
    }

    private static <T> String normalizeEnumFilter(final String raw,
                                                  final Function<String, T> parser,
                                                  final String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        final T parsed = parser.apply(raw);
        if (parsed == null) {
            throw invalid("不支持的 " + field + ": " + raw);
        }
        return ((Enum<?>) parsed).name();
    }

    private static String actorOf(final String operator) {
        return operator == null || operator.isBlank() ? "system" : operator;
    }

    /**
     * 更新前的规则字段快照：条件变更导致处于 FIRING 的规则归位时，
     * 用旧条件写 RESOLVED 历史（history 记录的是触发该次告警的规则条件）。
     */
    private static AlertRuleEntity snapshotOf(final AlertRuleEntity entity) {
        return AlertRuleEntity.builder()
                .id(entity.getId())
                .name(entity.getName())
                .description(entity.getDescription())
                .metric(entity.getMetric())
                .operator(entity.getOperator())
                .threshold(entity.getThreshold())
                .windowSeconds(entity.getWindowSeconds())
                .forSeconds(entity.getForSeconds())
                .severity(entity.getSeverity())
                .enabled(entity.isEnabled())
                .scopeType(entity.getScopeType())
                .scopeValue(entity.getScopeValue())
                .cooldownSeconds(entity.getCooldownSeconds())
                .currency(entity.getCurrency())
                .createdBy(entity.getCreatedBy())
                .updatedBy(entity.getUpdatedBy())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .version(entity.getVersion())
                .build();
    }

    /**
     * 影响评估结果的"条件"是否发生变化（metric/operator/threshold/window/for/scope/currency）。
     * 名称、描述、severity、cooldown 不属于条件。
     */
    private static boolean conditionChanged(final AlertRuleEntity before,
                                            final AlertRuleValidator.Normalized normalized) {
        final boolean thresholdChanged = before.getThreshold() == null
                || normalized.threshold().compareTo(before.getThreshold()) != 0;
        return thresholdChanged
                || !Objects.equals(before.getMetric(), normalized.metric().name())
                || !Objects.equals(before.getOperator(), normalized.operator().name())
                || before.getWindowSeconds() == null
                || before.getWindowSeconds() != normalized.windowSeconds()
                || before.getForSeconds() == null
                || before.getForSeconds() != normalized.forSeconds()
                || !Objects.equals(before.getScopeType(), normalized.scopeType().name())
                || !Objects.equals(before.getScopeValue(), normalized.scopeValue())
                || !Objects.equals(before.getCurrency(), normalized.currency());
    }

    private static String escapeLike(final String raw) {
        return raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static ApiException invalid(final String message) {
        return ApiException.of(ErrorCode.INVALID_PARAM.code(), message);
    }

    private static ApiException conflict(final String message) {
        return ApiException.of(ErrorCode.CONFLICT_STATE.code(), message);
    }
}
