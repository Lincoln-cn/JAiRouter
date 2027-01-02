package org.unreal.modelrouter.monitor.alertrules;

import jakarta.persistence.criteria.Predicate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleHistoryEntity;
import org.unreal.modelrouter.persistence.jpa.repository.AlertRuleHistoryRepository;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

/**
 * 自定义告警规则历史查询与保留期清理（v3.13 主题 A3，issue #2165）。
 *
 * <p>历史按发生时间倒序分页返回；时间范围为左闭右开 {@code [from, to)}，支持本地时间
 * （ISO_LOCAL_DATE_TIME）与带偏移时间（换算为服务器默认时区）；eventType 仅允许
 * {@code FIRING}/{@code RESOLVED}。规则删除后历史保留，按规则查询不校验规则是否存在。</p>
 *
 * <p>清理按 {@code history-retention-days} 删除过期历史（分片 1000 条/批，单轮上限 200000 条），
 * 由 {@link AlertRuleHistoryCleanupScheduler} 每日调用。</p>
 */
@Slf4j
@Service
public class AlertRuleHistoryService {

    static final int DEFAULT_PAGE_SIZE = 20;
    static final int MAX_PAGE_SIZE = 100;
    static final int CLEANUP_BATCH_SIZE = 1000;
    static final int CLEANUP_MAX_ROWS_PER_RUN = 200_000;

    private final AlertRuleHistoryRepository repository;
    private final AlertRuleProperties properties;
    private final Clock clock;

    @Autowired
    public AlertRuleHistoryService(final AlertRuleHistoryRepository repository,
                                   final AlertRuleProperties properties) {
        this(repository, properties, Clock.systemDefaultZone());
    }

    /**
     * 测试用：可注入固定时钟（保留期清理的截止点用）。
     */
    public AlertRuleHistoryService(final AlertRuleHistoryRepository repository,
                                   final AlertRuleProperties properties,
                                   final Clock clock) {
        this.repository = repository;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * 全局或按规则分页查询历史。
     *
     * @param ruleId    为 null 时查询全局历史
     * @param from      起始时间（含），可为 null
     * @param to        结束时间（不含），可为 null
     * @param eventType FIRING / RESOLVED，可为 null
     * @param page      页码，0 起
     * @param size      每页条数 [1, 100]
     */
    public Page<AlertRuleViews.HistoryView> page(final Long ruleId, final String from, final String to,
                                                 final String eventType, final int page, final int size) {
        if (page < 0) {
            throw invalid("page 不能小于 0");
        }
        if (size < 1 || size > MAX_PAGE_SIZE) {
            throw invalid("size 必须在 [1, " + MAX_PAGE_SIZE + "] 之间");
        }
        final LocalDateTime fromTime = parseTime(from, "from");
        final LocalDateTime toTime = parseTime(to, "to");
        if (fromTime != null && toTime != null && fromTime.isAfter(toTime)) {
            throw invalid("from 不能晚于 to");
        }
        final String type = normalizeEventType(eventType);

        final Specification<AlertRuleHistoryEntity> spec = (root, query, cb) -> {
            final List<Predicate> predicates = new ArrayList<>();
            if (ruleId != null) {
                predicates.add(cb.equal(root.get("ruleId"), ruleId));
            }
            if (fromTime != null) {
                predicates.add(cb.greaterThanOrEqualTo(root.get("occurredAt"), fromTime));
            }
            if (toTime != null) {
                predicates.add(cb.lessThan(root.get("occurredAt"), toTime));
            }
            if (type != null) {
                predicates.add(cb.equal(root.get("eventType"), type));
            }
            return cb.and(predicates.toArray(new Predicate[0]));
        };
        final Pageable pageable = PageRequest.of(page, size,
                Sort.by(Sort.Direction.DESC, "occurredAt").and(Sort.by(Sort.Direction.DESC, "id")));
        return repository.findAll(spec, pageable).map(AlertRuleHistoryService::toView);
    }

    /**
     * 删除超过保留期的历史记录。
     *
     * @return 本轮删除的行数
     */
    public int cleanupExpired() {
        final int retentionDays = properties.getHistoryRetentionDays();
        if (retentionDays <= 0) {
            log.warn("告警规则历史保留天数非法: {}，跳过清理", retentionDays);
            return 0;
        }
        final LocalDateTime cutoff = LocalDateTime.now(clock).minusDays(retentionDays);
        int total = 0;
        while (total < CLEANUP_MAX_ROWS_PER_RUN) {
            final List<Long> ids = repository.findIdsByOccurredAtBefore(cutoff,
                    PageRequest.of(0, CLEANUP_BATCH_SIZE));
            if (ids.isEmpty()) {
                break;
            }
            repository.deleteAllByIdInBatch(ids);
            total += ids.size();
            if (ids.size() < CLEANUP_BATCH_SIZE) {
                break;
            }
        }
        if (total >= CLEANUP_MAX_ROWS_PER_RUN) {
            log.warn("告警规则历史清理达到单轮上限 {} 条，剩余记录留待下次清理", CLEANUP_MAX_ROWS_PER_RUN);
        }
        return total;
    }

    private static String normalizeEventType(final String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        final String normalized = raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (!AlertRuleState.FIRING.name().equals(normalized) && !AlertRuleState.RESOLVED.name().equals(normalized)) {
            throw invalid("不支持的 eventType: " + raw);
        }
        return normalized;
    }

    private static LocalDateTime parseTime(final String raw, final String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        final String text = raw.trim();
        try {
            return LocalDateTime.parse(text, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        } catch (DateTimeParseException ignored) {
            try {
                return OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME)
                        .atZoneSameInstant(ZoneId.systemDefault())
                        .toLocalDateTime();
            } catch (DateTimeParseException ex) {
                throw invalid(field + " 需为 ISO-8601 时间: " + raw);
            }
        }
    }

    private static AlertRuleViews.HistoryView toView(final AlertRuleHistoryEntity entity) {
        return new AlertRuleViews.HistoryView(
                entity.getId(),
                entity.getRuleId(),
                entity.getRuleName(),
                entity.getSeverity(),
                entity.getMetric(),
                entity.getOperator(),
                entity.getThreshold(),
                entity.getMetricValue(),
                entity.getWindowSeconds(),
                entity.getForSeconds(),
                entity.getScopeType(),
                entity.getScopeValue(),
                entity.getCurrency(),
                entity.getWindowStart(),
                entity.getWindowEnd(),
                entity.getOccurredAt(),
                entity.getEventType(),
                entity.getReason());
    }

    private static ApiException invalid(final String message) {
        return ApiException.of(ErrorCode.INVALID_PARAM.code(), message);
    }
}
