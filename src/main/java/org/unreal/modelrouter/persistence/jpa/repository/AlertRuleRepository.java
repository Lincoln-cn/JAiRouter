package org.unreal.modelrouter.persistence.jpa.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.stereotype.Repository;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleEntity;

import java.util.List;
import java.util.Optional;

/**
 * 自定义告警规则仓库（v3.13 主题 A1，issue #2163）。
 */
@Repository
public interface AlertRuleRepository extends JpaRepository<AlertRuleEntity, Long>,
        JpaSpecificationExecutor<AlertRuleEntity> {

    /**
     * 按规则名查一条（名称唯一约束 {@code uk_alert_rule_name}）。
     */
    Optional<AlertRuleEntity> findByName(String name);

    /**
     * 规则名是否已存在（新增/改名前的预检；并发下仍由数据库唯一约束兜底）。
     */
    boolean existsByName(String name);

    /**
     * 按 id 升序返回启用的规则（v3.13 主题 A2 评估轮询用，issue #2164）。
     */
    List<AlertRuleEntity> findByEnabledTrueOrderByIdAsc();
}
