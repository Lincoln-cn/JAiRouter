package org.unreal.modelrouter.persistence.jpa.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Repository;
import org.unreal.modelrouter.persistence.jpa.entity.PiiTokenVaultEntity;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 可逆脱敏占位符仓库（#987）。
 */
@Repository
public interface PiiTokenVaultRepository extends JpaRepository<PiiTokenVaultEntity, Long> {

    /**
     * 取回一次请求的全部占位符映射。
     *
     * <p>按 {@code scope_id} 精确查询，不取过期行 —— 过期的映射不该参与还原，
     * 否则一个长时间挂起的请求可能拿到已失效的原文。</p>
     */
    List<PiiTokenVaultEntity> findByScopeIdAndExpiresAtAfter(String scopeId, LocalDateTime now);

    /**
     * 分页取过期映射 id（#1857：分片清理）。
     *
     * @param cutoff 早于该时间的映射会被清理
     * @param pageable 分页参数
     * @return id 列表
     */
    @Query("SELECT e.id FROM PiiTokenVaultEntity e "
            + "WHERE e.expiresAt < :cutoff ORDER BY e.expiresAt ASC, e.id ASC")
    List<Long> findIdsByExpiresAtBefore(@Param("cutoff") LocalDateTime cutoff, Pageable pageable);
}
