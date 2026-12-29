package org.unreal.modelrouter.persistence.jpa.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetStateEntity;

import java.time.LocalDateTime;

/**
 * 成本预算越线提醒状态仓库（v3.11 主题 B）。
 *
 * <p>写入口在 B2 接入：状态推进使用带条件的 UPDATE（窗口或级别满足条件才更新），
 * 靠影响行数保证多副本并发下同一窗口同一级别只提醒一次；首次建行使用不更新已有行的原子 INSERT。</p>
 */
@Repository
public interface CostBudgetStateRepository extends JpaRepository<CostBudgetStateEntity, Long> {

    /**
     * 原子插入初始状态行（{@code alerted_level=0}）。仅执行 INSERT，不经过 JPA merge：
     * 并发首次初始化时若另一副本已插入（甚至已把级别推进到 1/2），主键冲突抛出异常，
     * 绝不能用本地旧的 0 状态覆盖库中已推进的值。调用方负责在冲突后确认行存在并继续走 CAS。
     */
    @Modifying
    @Transactional
    @Query(value = "insert into cost_budget_state (budget_id, window_start, alerted_level, updated_at) "
            + "values (:budgetId, :windowStart, 0, :now)", nativeQuery = true)
    int insertInitialState(@Param("budgetId") Long budgetId,
                           @Param("windowStart") LocalDateTime windowStart,
                           @Param("now") LocalDateTime now);

    /**
     * 条件推进已提醒级别：仅当窗口相同且当前级别低于目标级别时更新（影响行数 = 1 才发布提醒事件）。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("update CostBudgetStateEntity s set s.alertedLevel = :level, s.updatedAt = :now "
            + "where s.budgetId = :budgetId and s.windowStart = :windowStart and s.alertedLevel < :level")
    int advanceAlertedLevel(@Param("budgetId") Long budgetId,
                            @Param("windowStart") LocalDateTime windowStart,
                            @Param("level") short level,
                            @Param("now") LocalDateTime now);

    /**
     * 窗口切换时重置提醒级别（仅当库中窗口与目标窗口不同才更新），保证新窗口可以重新提醒。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("update CostBudgetStateEntity s set s.windowStart = :windowStart, s.alertedLevel = 0, "
            + "s.updatedAt = :now where s.budgetId = :budgetId and s.windowStart <> :windowStart")
    int resetWindow(@Param("budgetId") Long budgetId,
                    @Param("windowStart") LocalDateTime windowStart,
                    @Param("now") LocalDateTime now);
}
