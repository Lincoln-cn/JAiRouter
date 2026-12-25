package org.unreal.modelrouter.persistence.jpa.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetEntity;

import java.util.List;
import java.util.Optional;

/**
 * 成本预算配置仓库（v3.11 主题 B）。
 */
@Repository
public interface CostBudgetRepository extends JpaRepository<CostBudgetEntity, Long> {

    /**
     * 按唯一键（范围 × 周期 × 币种）查一条预算。
     */
    Optional<CostBudgetEntity> findByScopeTypeAndScopeIdAndPeriodAndCurrency(
            String scopeType, String scopeId, String period, String currency);

    /**
     * 唯一键是否已存在（新增前的预检；并发下仍由数据库唯一约束兜底）。
     */
    boolean existsByScopeTypeAndScopeIdAndPeriodAndCurrency(
            String scopeType, String scopeId, String period, String currency);

    /**
     * 启用中的预算，供状态查询与越线巡检使用；顺序稳定便于前端展示。
     */
    List<CostBudgetEntity> findByEnabledTrueOrderByIdAsc();

    /**
     * 全部预算（含停用），按 id 升序；列表页与巡检用。
     */
    List<CostBudgetEntity> findAllByOrderByIdAsc();
}
