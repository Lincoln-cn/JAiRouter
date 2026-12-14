package org.unreal.modelrouter.persistence.jpa.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.unreal.modelrouter.persistence.jpa.entity.SlaBootstrapTokenEntity;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * SLA 一次性接入令牌仓库（issue #1174）。
 */
@Repository
public interface SlaBootstrapTokenRepository extends JpaRepository<SlaBootstrapTokenEntity, String> {

    /**
     * 按令牌哈希查找（明文不落库）。
     *
     * @param tokenHash SHA-256 十六进制摘要
     * @return 令牌行
     */
    Optional<SlaBootstrapTokenEntity> findByTokenHash(String tokenHash);

    /**
     * 列出某账号的全部令牌行（含已消费的），用于吊销与「未使用凭据数」统计。
     *
     * @param accountId 账号主键
     * @return 令牌行列表
     */
    List<SlaBootstrapTokenEntity> findByAccountId(String accountId);

    /**
     * 统计某账号下「未消费且未过期」的令牌数（issue #1219）。
     *
     * <p>过期但未消费的行曾经也被算进去，导致控制台的「待用令牌数」虚高 ——
     * 那些令牌再也不能用了，把它们算成待用会让运维以为还有额度。</p>
     *
     * @param accountId 账号主键
     * @param now       当前时间
     * @return 待用数量
     */
    long countByAccountIdAndUsedAtIsNullAndRevokedAtIsNullAndExpiresAtAfter(
            String accountId, LocalDateTime now);

    /**
     * 批量统计多个账号的「未消费、未吊销且未过期」令牌数，避免逐个账号查一次（issue #1219）。
     *
     * @param accountIds 账号主键集合
     * @param now        当前时间
     * @return 每条为 {@code [accountId, count]}
     */
    /**
     * 统计全平台「未消费、未吊销且未过期」的令牌数，供列表顶部汇总使用（issue #1219）。
     *
     * @param now 当前时间
     * @return 待用令牌总数
     */
    long countByUsedAtIsNullAndRevokedAtIsNullAndExpiresAtAfter(LocalDateTime now);

    @Query("select t.accountId, count(t) from SlaBootstrapTokenEntity t "
            + "where t.usedAt is null and t.revokedAt is null and t.expiresAt > :now "
            + "and t.accountId in :accountIds group by t.accountId")
    List<Object[]> countUnusedByAccountIds(@Param("accountIds") Collection<String> accountIds,
                                           @Param("now") LocalDateTime now);

    /**
     * 分页取「过期、已消费或已吊销」且早于保留期下界的令牌 id（#1218 / #1857 分片清理）。
     *
     * @param cutoff 保留期下界
     * @param pageable 分页参数
     * @return tokenId 列表
     */
    @Query("select t.tokenId from SlaBootstrapTokenEntity t "
            + "where t.expiresAt < :cutoff or t.usedAt < :cutoff or t.revokedAt < :cutoff "
            + "order by t.expiresAt asc, t.tokenId asc")
    List<String> findStaleIds(@Param("cutoff") LocalDateTime cutoff, Pageable pageable);
}
