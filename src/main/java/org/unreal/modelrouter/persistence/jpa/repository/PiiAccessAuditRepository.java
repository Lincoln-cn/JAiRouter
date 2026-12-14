package org.unreal.modelrouter.persistence.jpa.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Repository;
import org.unreal.modelrouter.persistence.jpa.entity.PiiAccessAuditEntity;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 可逆脱敏访问审计仓库（#987）。
 */
@Repository
public interface PiiAccessAuditRepository extends JpaRepository<PiiAccessAuditEntity, Long> {

    List<PiiAccessAuditEntity> findByCreatedAtAfterOrderByCreatedAtDesc(LocalDateTime from);

    List<PiiAccessAuditEntity> findTop100ByOrderByCreatedAtDesc();

    /**
     * 分页取过期审计记录 id（#1857：分片清理）。
     */
    @Query("SELECT e.id FROM PiiAccessAuditEntity e "
            + "WHERE e.createdAt < :cutoff ORDER BY e.createdAt ASC, e.id ASC")
    List<Long> findIdsByCreatedAtBefore(@Param("cutoff") LocalDateTime cutoff, Pageable pageable);
}
