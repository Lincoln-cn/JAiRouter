package org.unreal.modelrouter.persistence.jpa.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetStateEntity;

/**
 * 成本预算越线提醒状态仓库（v3.11 主题 B）。
 *
 * <p>写入口在 B2 接入：状态推进使用带条件的 UPDATE（窗口或级别满足条件才更新），
 * 靠影响行数保证多副本并发下同一窗口同一级别只提醒一次；本步骤先提供基本 CRUD 与实体映射。</p>
 */
@Repository
public interface CostBudgetStateRepository extends JpaRepository<CostBudgetStateEntity, Long> {
}
