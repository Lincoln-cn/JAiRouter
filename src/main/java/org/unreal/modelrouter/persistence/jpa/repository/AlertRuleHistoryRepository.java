package org.unreal.modelrouter.persistence.jpa.repository;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleHistoryEntity;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 自定义告警规则历史仓库（v3.13 主题 A2 起写入，A3 补齐查询与清理）。
 */
@Repository
public interface AlertRuleHistoryRepository extends JpaRepository<AlertRuleHistoryEntity, Long>,
        JpaSpecificationExecutor<AlertRuleHistoryEntity> {

    /**
     * 分片取过期历史行 id（按发生时间升序），供保留期清理使用（A3，issue #2165）。
     */
    @Query("SELECT h.id FROM AlertRuleHistoryEntity h WHERE h.occurredAt < :cutoffTime "
            + "ORDER BY h.occurredAt ASC, h.id ASC")
    List<Long> findIdsByOccurredAtBefore(@Param("cutoffTime") LocalDateTime cutoffTime, Pageable pageable);
}
