package org.unreal.modelrouter.persistence.jpa.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleHistoryEntity;

/**
 * 自定义告警规则历史仓库（v3.13 主题 A2 起写入，A3 补齐查询与清理）。
 */
@Repository
public interface AlertRuleHistoryRepository extends JpaRepository<AlertRuleHistoryEntity, Long> {
}
