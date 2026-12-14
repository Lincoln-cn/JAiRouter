package org.unreal.modelrouter.persistence.jpa.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * SLA 长期刷新凭据（issue #1174）。
 *
 * <p>一次性接入令牌换来的长期凭据，只存哈希。SLA 工具用它定期（默认 45 分钟）换新的访问
 * 令牌，刷新时滚动续期并记录 {@code lastUsedAt}/{@code clientIp} —— 这两列是排查「凭据是否
 * 被搬到别的机器上跑」的唯一线索。吊销即写 {@code revokedAt}，之后任何刷新请求一律拒绝。</p>
 *
 * <p>与访问令牌的分工：访问令牌是 60 分钟的 JWT（无状态、能被既有黑名单机制即时作废），
 * 刷新凭据是库里的行（能被精确吊销、可以按账号一次清空）。两者都不含密码。</p>
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Entity
@Table(name = "sla_refresh_tokens",
       indexes = {
               @Index(name = "idx_sla_refresh_tokens_account", columnList = "account_id"),
               @Index(name = "idx_sla_refresh_tokens_expires", columnList = "expires_at"),
               @Index(name = "idx_sla_refresh_tokens_revoked", columnList = "revoked_at")
       },
       uniqueConstraints = @UniqueConstraint(
               name = "uk_sla_refresh_tokens_hash", columnNames = "token_hash"))
public class SlaRefreshTokenEntity {

    /** 凭据主键（UUID 字符串）。 */
    @Id
    @Column(name = "token_id", nullable = false, length = 64)
    private String tokenId;

    /** 归属的 SLA 服务账号。 */
    @Column(name = "account_id", nullable = false, length = 64)
    private String accountId;

    /** 凭据明文与盐拼串后的 SHA-256 十六进制摘要。 */
    @Column(name = "token_hash", nullable = false, length = 128)
    private String tokenHash;

    /** 签发时间。 */
    @Column(name = "issued_at", nullable = false)
    private LocalDateTime issuedAt;

    /** 过期时间（滚动续期时重算）。 */
    @Column(name = "expires_at", nullable = false)
    private LocalDateTime expiresAt;

    /**
     * 绝对过期时间（issue #1214）：滚动续期也不能越过它。
     *
     * <p>没有这一列时，滚动续期等于「只要还在用就永不过期」，凭据一旦泄漏可以无限续命。
     * 存量行的该列为空，读取时按 {@code issuedAt + 365 天} 兜底，并在下次刷新时回填。</p>
     */
    @Column(name = "absolute_expires_at")
    private LocalDateTime absoluteExpiresAt;

    /** 吊销时间；非空即视为失效。 */
    @Column(name = "revoked_at")
    private LocalDateTime revokedAt;

    /** 最后一次成功刷新的时间。 */
    @Column(name = "last_used_at")
    private LocalDateTime lastUsedAt;

    /** 最后一次刷新的来源 IP。 */
    @Column(name = "client_ip", length = 64)
    private String clientIp;
}
