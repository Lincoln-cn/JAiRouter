package org.unreal.modelrouter.pii;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.persistence.jpa.entity.PiiAccessAuditEntity;
import org.unreal.modelrouter.persistence.jpa.repository.PiiAccessAuditRepository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 可逆脱敏的访问审计（#987）。
 *
 * <p>记录「哪个请求还原了几处 PII、由谁发起、走哪个路径」，不含任何原值。
 * 审计写入失败不影响主链路（只记 warn）。</p>
 */
@Service
public class PiiAuditService {

    private static final Logger log = LoggerFactory.getLogger(PiiAuditService.class);
    /** 清理单批行数（#1857）. */
    private static final int CLEANUP_BATCH_SIZE = 1000;
    /** 单轮清理上限（#1857）. */
    private static final int CLEANUP_MAX_ROWS_PER_RUN = 200_000;

    private final PiiAccessAuditRepository repository;

    public PiiAuditService(PiiAccessAuditRepository repository) {
        this.repository = repository;
    }

    /**
     * 记录一次还原行为。
     *
     * @param scopeId       本次请求的脱敏作用域
     * @param caller        调用方标识（API Key 或用户名），可为 null
     * @param path          请求路径
     * @param restoredCount 实际还原的占位符数量
     */
    public void record(String scopeId, String caller, String path, int restoredCount) {
        if (restoredCount <= 0) {
            return;
        }
        try {
            repository.save(PiiAccessAuditEntity.builder()
                    .scopeId(scopeId)
                    .caller(caller)
                    .path(path)
                    .restoredCount(restoredCount)
                    .createdAt(LocalDateTime.now())
                    .build());
        } catch (RuntimeException e) {
            log.warn("记录可逆脱敏审计失败（不影响响应）: {}", e.toString());
        }
    }

    /**
     * 最近的审计记录，用于控制台排查。
     */
    /**
     * 记录一次「脱敏/还原本身失败」的审计。
     *
     * <p>与 {@link #record} 的分工：{@code record} 记正常还原（数量 &gt; 0），本方法记失败，
     * 用 {@code path} 承载操作名与异常类型，不落任何原文（#1395）。</p>
     */
    public void recordFailure(String scopeId, String operation, String reason) {
        try {
            String path = "pii-" + (operation == null ? "UNKNOWN" : operation)
                    + "-failed:" + (reason == null ? "unknown" : reason);
            if (path.length() > 200) {
                path = path.substring(0, 200);
            }
            repository.save(PiiAccessAuditEntity.builder()
                    .scopeId(scopeId)
                    .caller(null)
                    .path(path)
                    .restoredCount(0)
                    .createdAt(LocalDateTime.now())
                    .build());
        } catch (RuntimeException e) {
            log.warn("记录可逆脱敏失败审计失败: {}", e.toString());
        }
    }

    public List<PiiAccessAuditEntity> recent() {
        return repository.findTop100ByOrderByCreatedAtDesc();
    }

    /**
     * 删除保留期之外的审计记录。
     */
    public int cleanup(int retentionDays) {
        if (retentionDays <= 0) {
            log.warn("可逆脱敏审计保留天数为 {}，本次跳过清理", retentionDays);
            return 0;
        }
        final LocalDateTime cutoff = LocalDateTime.now().minusDays(retentionDays);
        int total = 0;
        while (total < CLEANUP_MAX_ROWS_PER_RUN) {
            final List<Long> ids = repository.findIdsByCreatedAtBefore(
                    cutoff, PageRequest.of(0, CLEANUP_BATCH_SIZE));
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
            log.warn("可逆脱敏审计清理达到单轮上限 {} 条，剩余留到下一轮", CLEANUP_MAX_ROWS_PER_RUN);
        }
        return total;
    }
}
