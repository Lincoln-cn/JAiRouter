package org.unreal.modelrouter.persistence.jpa.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleStateEntity;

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
}
