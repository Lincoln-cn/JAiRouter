package org.unreal.modelrouter.auth.security.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.common.dto.BatchRevokeResult;
import org.unreal.modelrouter.common.dto.TokenStatus;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.List;

/**
 * JWT令牌管理服务
 * 提供令牌撤销、状态更新等管理操作
 *
 * @since v2.17.0
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class JwtTokenManagementService {

    /**
     * 批量撤销的单批并发度上限（与 {@link JwtTokenRefreshService} 同值）。
     */
    private static final int BATCH_REVOKE_CONCURRENCY = 8;

    // Optional services
    @Autowired(required = false)
    private JwtPersistenceService jwtPersistenceService;

    @Autowired(required = false)
    private JwtBlacklistService jwtBlacklistService;

    /**
     * 计算令牌哈希值
     *
     * @param token JWT令牌
     * @return SHA-256哈希值（Base64编码）
     */
    public String calculateTokenHash(final String token) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(token.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(hash);
        } catch (Exception ex) {
            log.warn("计算令牌哈希失败: {}", ex.getMessage());
            return String.valueOf(token.hashCode()); // 降级到简单哈希
        }
    }

    /**
     * 更新令牌在持久化存储中的状态
     *
     * @param token JWT令牌
     * @param status 新状态
     * @param reason 状态变更原因
     * @param updatedBy 操作者
     * @return Mono<Void>
     */
    public Mono<Void> updateTokenStatus(final String token, final TokenStatus status,
                                         final String reason, final String updatedBy) {
        if (jwtPersistenceService == null) {
            log.warn("JwtPersistenceService不可用，无法更新令牌状态");
            return Mono.empty();
        }

        try {
            String tokenHash = calculateTokenHash(token);
            log.info("更新令牌状态: tokenHash={}, status={}, reason={}",
                    tokenHash.substring(0, Math.min(10, tokenHash.length())) + "...", status, reason);

            return jwtPersistenceService.findByTokenHash(tokenHash)
                    .flatMap(tokenInfo -> {
                        tokenInfo.setStatus(status);
                        tokenInfo.setRevokeReason(reason);
                        tokenInfo.setRevokedBy(updatedBy);
                        tokenInfo.setRevokedAt(LocalDateTime.now());
                        tokenInfo.setUpdatedAt(LocalDateTime.now());
                        return jwtPersistenceService.saveToken(tokenInfo);
                    })
                    .doOnSuccess(v -> log.info("令牌状态已更新: status={}", status))
                    .onErrorResume(ex -> {
                        log.error("更新令牌持久化状态失败: {}", ex.getMessage(), ex);
                        return Mono.empty();
                    });
        } catch (Exception ex) {
            log.error("更新令牌持久化状态异常: {}", ex.getMessage(), ex);
            return Mono.empty();
        }
    }

    /**
     * 批量更新令牌状态
     *
     * @param tokens JWT令牌列表
     * @param status 新状态
     * @param reason 状态变更原因
     * @param updatedBy 操作者
     * @return Mono<Void>
     */
    public Mono<Void> batchUpdateTokenStatus(final List<String> tokens, final TokenStatus status,
                                              final String reason, final String updatedBy) {
        if (jwtPersistenceService == null || tokens == null || tokens.isEmpty()) {
            return Mono.empty();
        }

        try {
            List<String> tokenHashes = tokens.stream()
                    .map(this::calculateTokenHash)
                    .toList();

            return jwtPersistenceService.batchUpdateTokenStatus(tokenHashes, status, reason, updatedBy)
                    .onErrorResume(ex -> {
                        log.warn("批量更新令牌持久化状态失败: {}", ex.getMessage());
                        return Mono.empty();
                    });
        } catch (Exception ex) {
            log.warn("批量更新令牌持久化状态异常: {}", ex.getMessage());
            return Mono.empty();
        }
    }

    /**
     * 通过tokenHash撤销令牌
     *
     * @param tokenHash 令牌哈希值
     * @param reason 撤销原因
     * @param revokedBy 操作者
     * @return Mono<Void>
     */
    public Mono<Void> revokeTokenByHash(final String tokenHash, final String reason, final String revokedBy) {
        if (jwtPersistenceService == null) {
            return Mono.error(new RuntimeException("令牌持久化服务未启用"));
        }

        return jwtPersistenceService.findByTokenHash(tokenHash)
                .switchIfEmpty(Mono.error(new RuntimeException("令牌不存在")))
                .flatMap(tokenInfo -> {
                    // 更新令牌状态
                    tokenInfo.setStatus(TokenStatus.REVOKED);
                    tokenInfo.setRevokeReason(reason != null ? reason : "手动撤销");
                    tokenInfo.setRevokedBy(revokedBy);
                    tokenInfo.setRevokedAt(LocalDateTime.now());
                    tokenInfo.setUpdatedAt(LocalDateTime.now());

                    // 保存更新后的令牌信息
                    Mono<Void> saveToken = jwtPersistenceService.saveToken(tokenInfo);

                    // 添加到黑名单
                    Mono<Void> addToBlacklist = Mono.empty();
                    if (jwtBlacklistService != null) {
                        // #1279：黑名单写入失败必须上抛，不得吞掉
                        addToBlacklist = jwtBlacklistService.addToBlacklist(tokenHash, reason, revokedBy);
                    }

                    return Mono.when(saveToken, addToBlacklist);
                });
    }

    /**
     * 批量通过tokenHash撤销令牌（issue #1297）
     *
     * <p>等待全部令牌撤销完成后才完成返回的 {@link Mono}；单条失败不中断其余令牌
     * （#1279 语义：失败必须留痕，由 {@link BatchRevokeResult#getFailures()} 体现，
     * 不再只靠日志吞掉）。每个令牌的撤销链路切到 {@link Schedulers#boundedElastic()}
     * 订阅，避免在 Netty 事件循环线程上跑可能阻塞的 JPA/Redis 写入。</p>
     *
     * @param tokenHashes 令牌哈希值列表
     * @param reason 撤销原因
     * @param revokedBy 操作者
     * @return 批量撤销结果摘要（total/succeeded/failed/failures），空列表返回空摘要
     */
    public Mono<BatchRevokeResult> batchRevokeTokensByHash(final List<String> tokenHashes,
                                                           final String reason, final String revokedBy) {
        if (jwtPersistenceService == null) {
            return Mono.error(new RuntimeException("令牌持久化服务未启用"));
        }

        if (tokenHashes == null || tokenHashes.isEmpty()) {
            return Mono.just(BatchRevokeResult.empty());
        }

        log.info("批量撤销令牌: count={}, reason={}, revokedBy={}",
                tokenHashes.size(), reason, revokedBy);

        // 逐个撤销并聚合每个令牌的结果（issue #1297：等待全部完成、失败留痕不得吞掉）
        return Flux.fromIterable(tokenHashes)
                .index()
                .flatMap(entry -> {
                    final long position = entry.getT1();
                    final String tokenHash = entry.getT2();
                    return revokeTokenByHash(tokenHash, reason, revokedBy)
                            .subscribeOn(Schedulers.boundedElastic())
                            .thenReturn(BatchRevokeResult.singleSuccess())
                            .onErrorResume(ex -> {
                                log.warn("撤销令牌失败: tokenHash={}, error={}", tokenHash, ex.getMessage());
                                return Mono.just(BatchRevokeResult.singleFailure(
                                        "令牌#" + (position + 1) + ": " + ex.getMessage()));
                            });
                }, BATCH_REVOKE_CONCURRENCY)
                .collectList()
                .map(BatchRevokeResult::aggregate)
                .doOnSuccess(result -> log.debug("批量撤销令牌完成: {}", result))
                .doOnError(error -> log.warn("批量撤销令牌失败: {}", error.getMessage()));
    }

    /**
     * 检查持久化服务是否可用
     *
     * @return 是否可用
     */
    public boolean isPersistenceServiceAvailable() {
        return jwtPersistenceService != null;
    }

    /**
     * 检查黑名单服务是否可用
     *
     * @return 是否可用
     */
    public boolean isBlacklistServiceAvailable() {
        return jwtBlacklistService != null;
    }
}