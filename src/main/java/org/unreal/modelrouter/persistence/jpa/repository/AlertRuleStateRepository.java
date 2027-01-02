package org.unreal.modelrouter.persistence.jpa.repository;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleStateEntity;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * 自定义告警规则运行态仓库（v3.13 主题 A1 只读，A2 补齐条件更新）。
 */
@Repository
public interface AlertRuleStateRepository extends JpaRepository<AlertRuleStateEntity, Long> {

    /**
     * 批量查状态（列表页左连接：没有状态行的规则不出现在结果中）。
     */
    List<AlertRuleStateEntity> findByRuleIdIn(Collection<Long> ruleIds);

    /**
     * 单条规则的状态（详情页用）。
     */
    Optional<AlertRuleStateEntity> findByRuleId(Long ruleId);

    /**
     * 条件更新状态行（CAS）：仅当 {@code state} 与 {@code version} 都等于读取时的值才写入，
     * 成功时 version 自增 1、返回 1；并发冲突返回 0（调用方据此放弃历史写入）。
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Transactional
    @Query("update AlertRuleStateEntity s set s.state = :state, s.pendingSince = :pendingSince, "
            + "s.firingSince = :firingSince, s.lastEvaluatedAt = :lastEvaluatedAt, s.lastValue = :lastValue, "
            + "s.firingValue = :firingValue, s.lastNotifiedAt = :lastNotifiedAt, "
            + "s.lastSampleCount = :lastSampleCount, s.version = s.version + 1 "
            + "where s.ruleId = :ruleId and s.state = :expectedState and s.version = :expectedVersion")
    int compareAndSet(@Param("ruleId") Long ruleId,
                      @Param("expectedState") String expectedState,
                      @Param("expectedVersion") Long expectedVersion,
                      @Param("state") String state,
                      @Param("pendingSince") LocalDateTime pendingSince,
                      @Param("firingSince") LocalDateTime firingSince,
                      @Param("lastEvaluatedAt") LocalDateTime lastEvaluatedAt,
                      @Param("lastValue") BigDecimal lastValue,
                      @Param("firingValue") BigDecimal firingValue,
                      @Param("lastNotifiedAt") LocalDateTime lastNotifiedAt,
                      @Param("lastSampleCount") Long lastSampleCount);

    /**
     * 原子插入初始状态行（state=OK）。并发插入时由主键冲突兜底，调用方捕获后重读。
     */
    @Modifying
    @Transactional
    @Query(value = "insert into alert_rule_state (rule_id, state, version, last_evaluated_at, last_sample_count) "
            + "values (:ruleId, :state, 0, :lastEvaluatedAt, 0)", nativeQuery = true)
    int insertInitialState(@Param("ruleId") Long ruleId,
                           @Param("state") String state,
                           @Param("lastEvaluatedAt") LocalDateTime lastEvaluatedAt);
}
