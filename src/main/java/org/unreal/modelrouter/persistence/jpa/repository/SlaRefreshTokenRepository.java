package org.unreal.modelrouter.persistence.jpa.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.unreal.modelrouter.persistence.jpa.entity.SlaRefreshTokenEntity;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * SLA 长期刷新凭据仓库（issue #1174）。
 */
@Repository
public interface SlaRefreshTokenRepository extends JpaRepository<SlaRefreshTokenEntity, String> {

    /**
     * 按凭据哈希查找（明文不落库）。
     *
     * @param tokenHash SHA-256 十六进制摘要
     * @return 凭据行
     */
    Optional<SlaRefreshTokenEntity> findByTokenHash(String tokenHash);

    /**
     * 列出某账号下仍有效的凭据（未吊销）。
     *
     * <p>注意：这里不按过期时间过滤 —— 过期凭据也应当出现在「凭据数」里，让运维看到
     * 「这条已经没人用了但还挂着」，而不是让它凭空消失。</p>
     *
     * @param accountId 账号主键
     * @return 有效凭据列表
     */
    List<SlaRefreshTokenEntity> findByAccountIdAndRevokedAtIsNull(String accountId);

    /**
     * 列出某账号的全部凭据（含已吊销），用于账号详情与清理。
     *
     * @param accountId 账号主键
     * @return 凭据列表
     */
    List<SlaRefreshTokenEntity> findByAccountId(String accountId);

    /**
     * 统计某账号下仍有效的凭据数。
     *
     * @param accountId 账号主键
     * @return 有效凭据数
     */
    long countByAccountIdAndRevokedAtIsNull(String accountId);

    /**
     * 统计全平台未吊销的凭据数，供列表顶部汇总使用（issue #1219）。
     *
     * @return 有效凭据总数
     */
    long countByRevokedAtIsNull();

    /**
     * 批量统计多个账号的有效凭据数，避免逐个账号查一次（issue #1219）。
     *
     * @param accountIds 账号主键集合
     * @return 每条为 {@code [accountId, count]}
     */
    @Query("select t.accountId, count(t) from SlaRefreshTokenEntity t "
            + "where t.revokedAt is null and t.accountId in :accountIds group by t.accountId")
    List<Object[]> countActiveByAccountIds(@Param("accountIds") Collection<String> accountIds);

    /**
     * 分页取「过期或已吊销」且早于保留期下界的凭据 id（#1218 / #1857 分片清理）。
     *
     * @param cutoff 保留期下界
     * @param pageable 分页参数
     * @return tokenId 列表
     */
    @Query("select t.tokenId from SlaRefreshTokenEntity t "
            + "where t.expiresAt < :cutoff or t.revokedAt < :cutoff "
            + "order by t.expiresAt asc, t.tokenId asc")
    List<String> findStaleIds(@Param("cutoff") LocalDateTime cutoff, Pageable pageable);
}
