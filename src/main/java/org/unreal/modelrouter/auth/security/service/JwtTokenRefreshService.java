package org.unreal.modelrouter.auth.security.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.dto.BatchRevokeResult;
import org.unreal.modelrouter.common.dto.JwtTokenInfo;
import org.unreal.modelrouter.common.dto.TokenStatus;
import org.unreal.modelrouter.common.exception.AuthenticationException;
import org.unreal.modelrouter.auth.security.authentication.JwtTokenValidator;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.common.util.TokenHashUtils;
import org.unreal.modelrouter.auth.security.audit.ExtendedSecurityAuditService;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * JWT令牌刷新服务
 * 提供令牌刷新和黑名单管理功能
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "jairouter.security.jwt.enabled", havingValue = "true")
public class JwtTokenRefreshService {
    
    private final JwtTokenValidator jwtTokenValidator;
    private final SecurityProperties securityProperties;
    
    // 可选的持久化服务（当启用时自动注入）
    @Autowired(required = false)
    private JwtPersistenceService jwtPersistenceService;
    
    @Autowired(required = false)
    private JwtBlacklistService jwtBlacklistService;
    
    @Autowired(required = false)
    private JwtTokenLifecycleService jwtTokenLifecycleService;
    
    // 审计服务（用于记录JWT操作）
    @Autowired(required = false)
    private ExtendedSecurityAuditService auditService;
    
    /**
     * 刷新JWT令牌
     * @param currentToken 当前的JWT令牌
     * @return 新的JWT令牌
     */
    public Mono<String> refreshToken(final String currentToken) {
        return refreshToken(currentToken, null, null);
    }
    
    /**
     * 刷新JWT令牌（带上下文信息用于审计）
     * @param currentToken 当前的JWT令牌
     * @param ipAddress IP地址
     * @param userAgent 用户代理
     * @return 新的JWT令牌
     */
    public Mono<String> refreshToken(final String currentToken, final String ipAddress, final String userAgent) {
        if (currentToken == null || currentToken.trim().isEmpty()) {
            return Mono.error(new AuthenticationException("当前令牌不能为空", ErrorCode.TOKEN_REQUIRED.code()));
        }
        
        log.debug("开始刷新JWT令牌");
        
        return jwtTokenValidator.refreshToken(currentToken)
            .flatMap(newToken -> {
                // issue #1278：审计用的 userId 从**刷新后的新令牌**提取 —— 本链路的契约是
                // 「已过期 token 换新 token」（前端每 30 分钟就干这件事），旧令牌可能已经过期，
                // 严格的 extractUserId（内部 parseToken 过期即抛）若作为前置门槛，会把合法请求
                // 挡在刷新窗口判断之前。新旧令牌的 subject 同源（doRefreshToken 保留原 subject），
                // userId 口径不变；提取失败只影响审计记录，不影响刷新结果。
                Mono<Void> auditMono = jwtTokenValidator.extractUserId(newToken)
                    .flatMap(userId -> {
                        if (auditService == null) {
                            return Mono.empty();
                        }
                        String oldTokenId = TokenHashUtils.hashToken(currentToken);
                        String newTokenId = TokenHashUtils.hashToken(newToken);
                        return auditService.auditTokenRefreshed(userId, oldTokenId, newTokenId, ipAddress);
                    })
                    .onErrorResume(ex -> {
                        log.warn("记录令牌刷新审计失败: {}", ex.getMessage());
                        return Mono.empty();
                    });
                
                // 如果启用了持久化，保存新令牌并撤销旧令牌
                Mono<Void> persistMono = Mono.empty();
                if (jwtPersistenceService != null) {
                    persistMono = saveTokenOnRefresh(currentToken, newToken);
                }
                
                return Mono.when(auditMono, persistMono).thenReturn(newToken);
            })
            .doOnSuccess(newToken -> log.debug("JWT令牌刷新成功"))
            .doOnError(error -> {
                log.warn("JWT令牌刷新失败: {}", error.getMessage());
                // 记录失败的审计日志
                if (auditService != null) {
                    jwtTokenValidator.extractUserId(currentToken)
                        .flatMap(userId -> {
                            String tokenId = TokenHashUtils.hashToken(currentToken);
                            return auditService.auditTokenValidated(userId, tokenId, false, ipAddress);
                        })
                        .onErrorResume(ex -> {
                            log.warn("记录令牌验证失败审计失败: {}", ex.getMessage());
                            return Mono.empty();
                        })
                        .subscribe();
                }
            });
    }
    
    /**
     * 撤销JWT令牌（加入黑名单）
     * @param token 要撤销的JWT令牌
     * @return 操作结果
     */
    public Mono<Void> revokeToken(final String token) {
        return revokeToken(token, "Manual revocation", "system");
    }
    
    /**
     * 撤销JWT令牌（加入黑名单）
     * @param token 要撤销的JWT令牌
     * @param reason 撤销原因
     * @param revokedBy 撤销者
     * @return 操作结果
     */
    public Mono<Void> revokeToken(final String token, final String reason, final String revokedBy) {
        if (token == null || token.trim().isEmpty()) {
            return Mono.error(new AuthenticationException("令牌不能为空", ErrorCode.TOKEN_REQUIRED.code()));
        }
        
        log.debug("开始撤销JWT令牌");
        
        // issue #1318：撤销必须容忍「已过期但仍在刷新窗口内」的令牌 —— 用户要撤的往往正是
        // 刚过期的令牌，严格 extractUserId 会在这里就抛 ExpiredJwtException，导致撤不掉。
        // 取属主只容忍 exp 过期，验签与签发者校验仍然严格（伪造令牌仍取不到属主）。
        return jwtTokenValidator.extractUserIdAllowExpired(token)
            // issue #1301：属主提取为空（令牌无 userId/subject 声明）时，原先 flatMap 整链被跳过 ——
            // 黑名单、状态更新、审计全都不做却完成成功，接口还报「令牌撤销成功」（假成功）。
            // 撤销动作不应依赖属主提取结果：拉黑照常执行，审计属主退化记 "unknown"。
            .defaultIfEmpty("unknown")
            .flatMap(userId ->
                jwtTokenValidator.blacklistToken(token)
                    .then(updateTokenStatusOnRevoke(token, reason, revokedBy))
                    .then(recordTokenRevokeAudit(userId, token, reason, revokedBy))
            )
            .doOnSuccess(v -> log.debug("JWT令牌撤销成功"))
            // #1279：黑名单存储写入失败必须让调用方看见，不得吞掉错误假装撤销成功
            .doOnError(error -> log.warn("JWT令牌撤销失败: {}", error.getMessage()));
    }
    
    /**
     * 记录令牌撤销审计日志
     */
    private Mono<Void> recordTokenRevokeAudit(
            final String userId, final String token,
            final String reason, final String revokedBy) {
        if (auditService == null) {
            return Mono.empty();
        }
        
        String tokenId = TokenHashUtils.hashToken(token);
        return auditService.auditTokenRevoked(userId, tokenId, reason, revokedBy)
            .onErrorResume(ex -> {
                log.warn("记录令牌撤销审计失败: {}", ex.getMessage());
                return Mono.empty();
            });
    }
    
    /**
     * 检查令牌是否有效（未被撤销且未过期）
     * @param token JWT令牌
     * @return 令牌是否有效
     */
    public Mono<Boolean> isTokenValid(final String token) {
        if (token == null || token.trim().isEmpty()) {
            return Mono.just(false);
        }
        
        // 如果启用了持久化，检查持久化状态
        if (jwtPersistenceService != null) {
            String tokenHash = TokenHashUtils.hashToken(token);
            return jwtPersistenceService.findByTokenHash(tokenHash)
                .map(tokenInfo -> {
                    // 检查令牌状态
                    if (tokenInfo.getStatus() == TokenStatus.REVOKED) {
                        return false;
                    }
                    if (tokenInfo.getStatus() == TokenStatus.EXPIRED) {
                        return false;
                    }
                    // 检查是否过期
                    if (tokenInfo.getExpiresAt() != null 
                    && tokenInfo.getExpiresAt().isBefore(LocalDateTime.now())) {
                        return false;
                    }
                    return true;
                })
                .switchIfEmpty(Mono.defer(() -> {
                    // 如果持久化中没有找到，检查Redis黑名单
                    return jwtTokenValidator.isTokenBlacklisted(token)
                        .map(isBlacklisted -> !isBlacklisted);
                }))
                .onErrorReturn(true); // 出错时默认认为有效
        }
        
        // 然后检查Redis黑名单
        return jwtTokenValidator.isTokenBlacklisted(token)
            .map(isBlacklisted -> !isBlacklisted)
            .onErrorReturn(true); // Redis错误时默认认为有效
    }
    
    /**
     * 批量撤销单批并发度上限：逐条撤销是 Redis/DB 写入，全并发会打爆存储；
     * 8 足以吃满存储吞吐，又给 boundedElastic 留出余量。
     */
    private static final int BATCH_REVOKE_CONCURRENCY = 8;

    /**
     * 批量撤销令牌（issue #1297）
     *
     * <p>必须等待全部令牌撤销完成后才完成返回的 {@link Mono}。旧实现
     * {@code Mono.fromRunnable} + {@code subscribe} 逐个 fire-and-forget：HTTP 200 返回时
     * 可能一条都没写进黑名单。现在逐条并发撤销并聚合结果；单条失败不中断其余令牌
     * （#1279 语义：失败必须留痕，由 {@link BatchRevokeResult#getFailures()} 体现，
     * 不再只靠日志吞掉）。每个令牌的撤销链路切到 {@link Schedulers#boundedElastic()}
     * 订阅，避免在 Netty 事件循环线程上跑可能阻塞的 Redis/DB 写入。</p>
     *
     * @param tokens 要撤销的令牌列表（null/空白令牌被跳过，不计入 total）
     * @return 批量撤销结果摘要（total/succeeded/failed/failures），空列表返回空摘要
     */
    public Mono<BatchRevokeResult> revokeTokens(final List<String> tokens) {
        if (tokens == null || tokens.isEmpty()) {
            return Mono.just(BatchRevokeResult.empty());
        }
        
        final List<String> validTokens = tokens.stream()
                .filter(token -> token != null && !token.trim().isEmpty())
                .toList();
        
        if (validTokens.isEmpty()) {
            return Mono.just(BatchRevokeResult.empty());
        }
        
        log.debug("开始批量撤销{}个JWT令牌", validTokens.size());
        
        return Flux.fromIterable(validTokens)
                .index()
                .flatMap(entry -> {
                    final long position = entry.getT1();
                    final String token = entry.getT2();
                    return revokeToken(token)
                            .subscribeOn(Schedulers.boundedElastic())
                            .thenReturn(BatchRevokeResult.singleSuccess())
                            .onErrorResume(error -> {
                                // #1279：单条失败必须留痕且不得吞掉（由聚合结果 failures 体现）
                                log.warn("批量撤销中令牌撤销失败: {}", error.getMessage());
                                return Mono.just(BatchRevokeResult.singleFailure(
                                        "令牌#" + (position + 1) + ": " + error.getMessage()));
                            });
                }, BATCH_REVOKE_CONCURRENCY)
                .collectList()
                .map(BatchRevokeResult::aggregate)
                .doOnSuccess(result -> log.debug("批量撤销JWT令牌完成: {}", result))
                .doOnError(error -> log.warn("批量撤销JWT令牌失败: {}", error.getMessage()));
    }
    
    /**
     * 获取黑名单统计信息
     * @return 黑名单统计信息
     */
    public Mono<Map<String, Object>> getBlacklistStats() {
        return Mono.fromCallable(() -> {
            Map<String, Object> stats = new HashMap<>();
            stats.put("blacklistEnabled", securityProperties.getJwt().isBlacklistEnabled());
            stats.put("lastCleanupTime", System.currentTimeMillis());
            
            return stats;
        });
    }
    
    /**
     * 保存令牌元数据（在令牌颁发时调用）
     * @param token JWT令牌
     * @param userId 用户ID
     * @param deviceInfo 设备信息
     * @param ipAddress IP地址
     * @param userAgent 用户代理
     * @return 保存操作结果
     */
    public Mono<Void> saveTokenMetadata(
            final String token, final String userId,
            final String deviceInfo, final String ipAddress,
            final String userAgent) {
        // 记录审计日志
        Mono<Void> auditMono = Mono.empty();
        if (auditService != null) {
            String tokenId = TokenHashUtils.hashToken(token);
            auditMono = auditService.auditTokenIssued(userId, tokenId, ipAddress, userAgent)
                .onErrorResume(ex -> {
                    log.warn("记录令牌颁发审计失败: {}", ex.getMessage());
                    return Mono.empty();
                });
        }
        
        // 保存持久化数据
        Mono<Void> persistMono = Mono.empty();
        if (jwtPersistenceService != null) {
            persistMono = Mono.fromCallable(() -> {
                try {
                    String tokenHash = TokenHashUtils.hashToken(token);
                    
                    JwtTokenInfo tokenInfo = new JwtTokenInfo();
                    tokenInfo.setId(UUID.randomUUID().toString());
                    tokenInfo.setUserId(userId);
                    tokenInfo.setTokenHash(tokenHash);
                    tokenInfo.setToken(null); // 不存储完整令牌，只存储哈希
                    tokenInfo.setTokenType("Bearer");
                    tokenInfo.setStatus(TokenStatus.ACTIVE);
                    tokenInfo.setIssuedAt(LocalDateTime.now());
                    
                    // 从令牌中提取过期时间
                    try {
                        LocalDateTime expiresAt = LocalDateTime.now().plusMinutes(
                            securityProperties.getJwt().getExpirationMinutes());
                        tokenInfo.setExpiresAt(expiresAt);
                    } catch (Exception e) {
                        log.warn("无法从令牌中提取过期时间，使用默认值", e);
                        tokenInfo.setExpiresAt(LocalDateTime.now().plusMinutes(
                            securityProperties.getJwt().getExpirationMinutes()));
                    }
                    
                    tokenInfo.setDeviceInfo(deviceInfo);
                    tokenInfo.setIpAddress(ipAddress);
                    tokenInfo.setUserAgent(userAgent);
                    tokenInfo.setCreatedAt(LocalDateTime.now());
                    tokenInfo.setUpdatedAt(LocalDateTime.now());
                    
                    return tokenInfo;
                } catch (Exception e) {
                    log.error("创建令牌元数据时发生错误", e);
                    throw new RuntimeException("Failed to create token metadata", e);
                }
            })
            .flatMap(jwtPersistenceService::saveToken)
            .doOnSuccess(v -> log.debug("令牌元数据保存成功: userId={}", userId))
            .doOnError(error -> log.warn("令牌元数据保存失败: {}", error.getMessage()));
        }
        
        return Mono.when(auditMono, persistMono);
    }
    
    /**
     * 在令牌刷新时保存新令牌并撤销旧令牌
     */
    private Mono<Void> saveTokenOnRefresh(final String oldToken, final String newToken) {
        // issue #1278：userId 从新令牌提取 —— 旧令牌可能已过期，严格 extractUserId 会抛，
        // 于是过期令牌刷新后旧令牌的 REVOKED 标记与新令牌元数据双双缺写。新旧 subject 同源。
        return jwtTokenValidator.extractUserId(newToken)
            .flatMap(userId -> {
                // 撤销旧令牌
                String oldTokenHash = TokenHashUtils.hashToken(oldToken);
                Mono<Void> revokeOld = jwtPersistenceService.updateTokenStatus(
                    oldTokenHash, TokenStatus.REVOKED)
                    .doOnError(error -> log.warn("更新旧令牌状态失败: {}", error.getMessage()))
                    .onErrorResume(ex -> Mono.empty());
                
                // 保存新令牌元数据
                Mono<Void> saveNew = saveTokenMetadata(newToken, userId, null, null, null)
                    .doOnError(error -> log.warn("保存新令牌元数据失败: {}", error.getMessage()))
                    .onErrorResume(ex -> Mono.empty());
                
                return Mono.when(revokeOld, saveNew);
            })
            .onErrorResume(ex -> {
                log.warn("令牌刷新时的持久化操作失败: {}", ex.getMessage());
                return Mono.empty(); // 不影响主要的刷新流程
            });
    }

    /**
     * 在令牌刷新时保存新令牌并撤销旧令牌（带上下文信息）
     */
    public Mono<Void> saveTokenOnRefreshWithContext(
            final String oldToken, final String newToken,
            final String deviceInfo, final String ipAddress,
            final String userAgent) {
        // issue #1278：同 saveTokenOnRefresh —— userId 从新令牌提取，避免旧令牌已过期时
        // 严格 extractUserId 抛错导致元数据缺写。
        return jwtTokenValidator.extractUserId(newToken)
            .flatMap(userId -> {
                // 撤销旧令牌
                String oldTokenHash = TokenHashUtils.hashToken(oldToken);
                Mono<Void> revokeOld = jwtPersistenceService.updateTokenStatus(
                    oldTokenHash, TokenStatus.REVOKED)
                    .doOnError(error -> log.warn("更新旧令牌状态失败: {}", error.getMessage()))
                    .onErrorResume(ex -> Mono.empty());
                
                // 保存新令牌元数据（包含上下文信息）
                Mono<Void> saveNew = saveTokenMetadata(newToken, userId, deviceInfo, ipAddress, userAgent)
                    .doOnError(error -> log.warn("保存新令牌元数据失败: {}", error.getMessage()))
                    .onErrorResume(ex -> Mono.empty());
                
                return Mono.when(revokeOld, saveNew);
            })
            .onErrorResume(ex -> {
                log.warn("令牌刷新时的持久化操作失败: {}", ex.getMessage());
                return Mono.empty(); // 不影响主要的刷新流程
            });
    }
    
    /**
     * 在令牌撤销时更新持久化状态
     */
    private Mono<Void> updateTokenStatusOnRevoke(final String token, final String reason, final String revokedBy) {
        if (jwtPersistenceService == null && jwtBlacklistService == null && jwtTokenLifecycleService == null) {
            return Mono.empty();
        }
        
        String tokenHash = TokenHashUtils.hashToken(token);
        
        // 优先使用生命周期服务进行状态更新
        Mono<Void> updateStatus = Mono.empty();
        if (jwtTokenLifecycleService != null) {
            updateStatus = jwtTokenLifecycleService.updateTokenStatus(tokenHash, TokenStatus.REVOKED, reason, revokedBy)
                .onErrorResume(ex -> {
                    log.warn("使用生命周期服务更新令牌状态失败: {}", ex.getMessage());
                    return Mono.empty();
                });
        } else if (jwtPersistenceService != null) {
            // 回退到直接使用持久化服务
            updateStatus = jwtPersistenceService.findByTokenHash(tokenHash)
                .flatMap(tokenInfo -> {
                    tokenInfo.setStatus(TokenStatus.REVOKED);
                    tokenInfo.setRevokeReason(reason);
                    tokenInfo.setRevokedBy(revokedBy);
                    tokenInfo.setRevokedAt(LocalDateTime.now());
                    tokenInfo.setUpdatedAt(LocalDateTime.now());
                    return jwtPersistenceService.saveToken(tokenInfo);
                })
                .onErrorResume(ex -> {
                    log.warn("更新令牌持久化状态失败: {}", ex.getMessage());
                    return Mono.empty();
                });
        }
        
        Mono<Void> addToBlacklist = Mono.empty();
        if (jwtBlacklistService != null) {
            // #1279：黑名单写入失败必须上抛，不得吞掉（记账与审计失败仍降级，不阻断撤销主链）
            addToBlacklist = jwtBlacklistService.addToBlacklist(tokenHash, reason, revokedBy);
        }
        
        return Mono.when(updateStatus, addToBlacklist);
    }
}