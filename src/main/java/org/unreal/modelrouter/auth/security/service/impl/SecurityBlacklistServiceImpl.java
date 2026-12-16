package org.unreal.modelrouter.auth.security.service.impl;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.unreal.modelrouter.common.dto.AddBlacklistRequest;
import org.unreal.modelrouter.common.dto.BlacklistEntryDTO;
import org.unreal.modelrouter.common.dto.BlacklistStatsDTO;
import org.unreal.modelrouter.config.core.SchedulerConfig;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityBlacklistEntity;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityBlacklistEntity.BlacklistSource;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityBlacklistEntity.BlacklistStatus;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityBlacklistEntity.BlacklistType;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityBlacklistEntity.RiskLevel;
import org.unreal.modelrouter.persistence.jpa.repository.SecurityBlacklistRepository;
import org.unreal.modelrouter.auth.security.service.SecurityBlacklistService;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 统一安全黑名单服务实现
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SecurityBlacklistServiceImpl implements SecurityBlacklistService {

    private final SecurityBlacklistRepository repository;

    private static final int CLEANUP_BATCH_SIZE = 1000;

    private static final int CLEANUP_MAX_ROWS_PER_RUN = 200_000;

    /**
     * 本副本最近一次"标记过期"清理的完成时间（issue #501）。
     *
     * <p>清理是各副本自己的调度任务（{@code @Scheduled}），没有跨副本排他锁，
     * 因此这里记录的是**本副本**的最近一次清理时间；多副本部署时各副本的值可能不同。
     * 仅当清理**确实标记了过期条目**时才更新 —— 它表示"最近一次生效的清理"。</p>
     */
    private final java.util.concurrent.atomic.AtomicReference<LocalDateTime> lastEffectiveCleanupAt =
            new java.util.concurrent.atomic.AtomicReference<>();

    /**
     * IP 黑名单判定的本地缓存（issue #1342 性能要求：拦截判定在请求链路上，不能每请求查库）。
     *
     * <p>{@code expireAfterWrite} 60 秒 + {@code maximumSize} 10000。名单写入/删除时由
     * {@link #invalidateIpCache} 主动失效对应 IP（保证新增/删除立即生效，不等 TTL）；
     * {@link #cleanupExpiredEntries()} 标记过期条目时全量失效（过期清理会把
     * 「在名单中」变为「不在名单中」）。只缓存 IP 维度：DEVICE 维度仅记录、不参与拦截，
     * 没有请求链路调用方，无需缓存。</p>
     */
    private volatile Cache<String, Boolean> ipBlacklistCache;

    /**
     * IP 黑名单判定缓存的 TTL（秒，issue #1653 第 4 条：吊销/封禁必须能收敛，不能无限期沿用旧判断）。
     * 默认 60 秒；名单写入/删除仍会主动失效对应条目，TTL 只约束"别处改了名单、本副本还不知道"的场景。
     */
    @Value("${jairouter.security.blacklist.cache-ttl-seconds:60}")
    private long ipCacheTtlSeconds = 60;


    /**
     * 延迟构建缓存：测试里用 {@code @InjectMocks} 实例化、不会跑 Spring 的注入与
     * {@code @PostConstruct}，所以不能在字段初始化时读 {@link #ipCacheTtlSeconds}。
     */
    private Cache<String, Boolean> ipCache() {
        Cache<String, Boolean> cache = ipBlacklistCache;
        if (cache != null) {
            return cache;
        }
        synchronized (this) {
            if (ipBlacklistCache == null) {
                ipBlacklistCache = Caffeine.newBuilder()
                        .expireAfterWrite(Duration.ofSeconds(ipCacheTtlSeconds))
                        .maximumSize(10_000)
                        .build();
            }
            return ipBlacklistCache;
        }
    }

    @Override
    @Transactional
    public BlacklistEntryDTO addToBlacklist(final AddBlacklistRequest request, final String addedBy) {
        log.info("添加到黑名单: type={}, value={}, addedBy={}",
                request.getBlacklistType(),
                maskTargetValue(request.getBlacklistType(), request.getTargetValue()),
                addedBy);

        BlacklistType type = BlacklistType.valueOf(request.getBlacklistType().toUpperCase());

        // issue #1863：TOKEN 台账无拦截消费方，令牌封禁请走 JWT 吊销（JwtBlacklistService）
        if (type == BlacklistType.TOKEN) {
            throw new IllegalArgumentException(
                    "TOKEN 类型不在本台账支持范围，请使用令牌吊销接口（/api/auth/jwt/revoke）");
        }

        Optional<SecurityBlacklistEntity> existing =
                repository.findByBlacklistTypeAndTargetValue(type, request.getTargetValue());
        if (existing.isPresent()) {
            SecurityBlacklistEntity entity = existing.get();
            if (entity.getStatus() != BlacklistStatus.ACTIVE) {
                entity.setStatus(BlacklistStatus.ACTIVE);
                entity.setAddedAt(LocalDateTime.now());
                entity.setAddedBy(addedBy);
                entity.setReason(request.getReason());
                if (request.getExpiresInSeconds() != null) {
                    entity.setExpiresAt(LocalDateTime.now().plusSeconds(request.getExpiresInSeconds()));
                }
                entity.setUpdatedAt(LocalDateTime.now());
                repository.save(entity);
                log.info("黑名单条目已重新激活: id={}", entity.getId());
            }
            // issue #1342：名单写入后立即失效对应 IP 的缓存，保证拦截判定不等 TTL
            invalidateIpCache(type, request.getTargetValue());
            return convertToDTO(entity);
        }

        SecurityBlacklistEntity entity = SecurityBlacklistEntity.builder()
                .blacklistType(type)
                .targetValue(request.getTargetValue())
                .targetHash(generateHash(request.getTargetValue()))
                .userId(request.getUserId())
                .reason(request.getReason())
                .riskLevel(parseRiskLevel(request.getRiskLevel()))
                .addedBy(addedBy)
                .addedAt(LocalDateTime.now())
                .expiresAt(request.getExpiresInSeconds() != null
                        ? LocalDateTime.now().plusSeconds(request.getExpiresInSeconds())
                        : null) // null表示永久
                .status(BlacklistStatus.ACTIVE)
                .source(parseSource(request.getSource()))
                .metadata(request.getMetadata())
                .build();

        SecurityBlacklistEntity saved = repository.save(entity);
        log.info("黑名单条目创建成功: id={}, type={}", saved.getId(), type);

        // issue #1342：名单写入后立即失效对应 IP 的缓存，保证拦截判定不等 TTL
        invalidateIpCache(type, request.getTargetValue());
        return convertToDTO(saved);
    }

    @Override
    @Transactional
    public boolean removeFromBlacklist(final Long id) {
        log.info("从黑名单移除: id={}", id);

        Optional<SecurityBlacklistEntity> entity = repository.findById(id);
        if (entity.isEmpty()) {
            log.warn("黑名单条目不存在: id={}", id);
            return false;
        }

        SecurityBlacklistEntity blacklist = entity.get();
        blacklist.setStatus(BlacklistStatus.REMOVED);
        blacklist.setUpdatedAt(LocalDateTime.now());
        repository.save(blacklist);

        // issue #1342：名单删除后立即失效对应 IP 的缓存，保证拦截判定不等 TTL
        invalidateIpCache(blacklist.getBlacklistType(), blacklist.getTargetValue());

        log.info("黑名单条目已移除: id={}", id);
        return true;
    }

    @Override
    @Transactional
    public boolean removeFromBlacklist(final BlacklistType type, final String targetValue) {
        log.info("从黑名单移除: type={}, value={}", type, maskTargetValue(type.name(), targetValue));

        Optional<SecurityBlacklistEntity> entity = repository.findByBlacklistTypeAndTargetValue(type, targetValue);
        if (entity.isEmpty()) {
            log.warn("黑名单条目不存在: type={}, value={}", type, maskTargetValue(type.name(), targetValue));
            return false;
        }

        return removeFromBlacklist(entity.get().getId());
    }

    @Override
    public boolean isInBlacklist(final BlacklistType type, final String targetValue) {
        return repository.isActiveInBlacklist(type, targetValue, BlacklistStatus.ACTIVE, LocalDateTime.now());
    }

    @Override
    public boolean isTokenHashInBlacklist(final String tokenHash) {
        if (tokenHash == null) {
            return false;
        }
        return repository.isHashInBlacklist(tokenHash, BlacklistStatus.ACTIVE, LocalDateTime.now());
    }

    @Override
    public boolean isIpInBlacklist(final String ipAddress) {
        if (ipAddress == null) {
            return false;
        }
        // issue #1342：拦截判定走本地缓存（负值同样缓存），miss 时才查库；
        // 写入/删除名单时主动失效对应 IP，见 invalidateIpCache
        return Boolean.TRUE.equals(
                ipCache().get(ipAddress, ip -> isInBlacklist(BlacklistType.IP, ip)));
    }

    @Override
    public boolean isDeviceInBlacklist(final String deviceIdentifier) {
        if (deviceIdentifier == null) {
            return false;
        }
        return isInBlacklist(BlacklistType.DEVICE, deviceIdentifier);
    }

    @Override
    public BlacklistEntryDTO getBlacklistEntry(final Long id) {
        return repository.findById(id)
                .map(this::convertToDTO)
                .orElse(null);
    }

    @Override
    public Page<BlacklistEntryDTO> getBlacklistPage(
            final BlacklistType type, final String status,
            final int page, final int size) {
        // #1926：page/size 下限夹取，避免非法分页参数把仓储调用变成 500。
        PageRequest pageRequest = PageRequest.of(
                Math.max(0, page), Math.max(1, Math.min(size, 100)),
                Sort.by(Sort.Direction.DESC, "addedAt"));

        Page<SecurityBlacklistEntity> entityPage;
        if (type != null && status != null) {
            BlacklistStatus blacklistStatus = BlacklistStatus.valueOf(status.toUpperCase());
            entityPage = repository.findByBlacklistTypeAndStatus(type, blacklistStatus, pageRequest);
        } else if (type != null) {
            entityPage = repository.findByBlacklistType(type, pageRequest);
        } else if (status != null) {
            BlacklistStatus blacklistStatus = BlacklistStatus.valueOf(status.toUpperCase());
            entityPage = repository.findByStatus(blacklistStatus, pageRequest);
        } else {
            entityPage = repository.findAll(pageRequest);
        }

        return entityPage.map(this::convertToDTO);
    }

    @Override
    public BlacklistStatsDTO getBlacklistStats() {
        long totalActive = repository.countByStatus(BlacklistStatus.ACTIVE);

        List<Object[]> typeCounts = repository.countByType(BlacklistStatus.ACTIVE);
        Map<String, Long> typeMap = new HashMap<>();
        long tokenCount = 0, ipCount = 0, deviceCount = 0;

        for (Object[] row : typeCounts) {
            BlacklistType type = (BlacklistType) row[0];
            Long count = (Long) row[1];
            typeMap.put(type.name(), count);

            switch (type) {
                case TOKEN: tokenCount = count; break;
                case IP: ipCount = count; break;
                case DEVICE: deviceCount = count; break;
            }
        }

        // issue #501：以下 5 个字段此前恒为 null（DTO 里声明了、生产者从不赋值）。
        // 数据本来就在库里（riskLevel / addedAt / expiresAt），在这里算出来再下发。
        long highRiskCount = repository.countByStatusAndRiskLevelIn(
                BlacklistStatus.ACTIVE, List.of(RiskLevel.HIGH));
        long criticalRiskCount = repository.countByStatusAndRiskLevelIn(
                BlacklistStatus.ACTIVE, List.of(RiskLevel.CRITICAL));
        LocalDateTime lastAddedAt = repository.findMaxAddedAt(BlacklistStatus.ACTIVE);
        LocalDateTime lastExpiredAt = repository.findMaxExpiresAt(BlacklistStatus.EXPIRED);
        LocalDateTime lastCleanupAt = lastEffectiveCleanupAt.get();

        return BlacklistStatsDTO.builder()
                .totalActive(totalActive)
                .typeCounts(typeMap)
                .tokenCount(tokenCount)
                .ipCount(ipCount)
                .deviceCount(deviceCount)
                .highRiskCount(highRiskCount)
                .criticalRiskCount(criticalRiskCount)
                .lastAddedAt(formatTimestamp(lastAddedAt))
                .lastExpiredAt(formatTimestamp(lastExpiredAt))
                .lastCleanupAt(formatTimestamp(lastCleanupAt))
                .build();
    }

    /** 时间字段统一用 ISO-8601（与前端 `string` 类型的常见解析方式一致）；null 保持 null。 */
    private static String formatTimestamp(final LocalDateTime value) {
        return value == null ? null : value.format(java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    @Override
    @Scheduled(fixedRate = 300000, scheduler = SchedulerConfig.BLOCKING_SCHEDULER_BEAN_NAME)
    public int cleanupExpiredEntries() {
        log.info("开始清理过期黑名单条目");

        int marked = repository.markExpired(BlacklistStatus.ACTIVE, BlacklistStatus.EXPIRED, LocalDateTime.now());
        log.info("标记过期条目数量: {}", marked);
        if (marked > 0) {
            // 只在"确实有条目被标记为过期"时更新，语义 = 最近一次生效的清理（#501）
            lastEffectiveCleanupAt.set(LocalDateTime.now());
        }

        int deleted = cleanupDeletedExpired();
        log.info("删除过期条目数量: {}", deleted);

        // issue #1342：过期清理会把「在名单中」变为「不在名单中」，全量失效 IP 判定缓存
        ipCache().invalidateAll();

        return marked + deleted;
    }

    /** 分片删除已过期黑名单条目，单轮上限 {@link #CLEANUP_MAX_ROWS_PER_RUN} 行，剩余留到下一轮。 */
    private int cleanupDeletedExpired() {
        final LocalDateTime threshold = LocalDateTime.now().minusDays(7);
        int removed = 0;
        while (removed < CLEANUP_MAX_ROWS_PER_RUN) {
            final List<Long> ids = repository.findIdsByStatusAndExpiresAtBefore(
                    BlacklistStatus.EXPIRED, threshold, PageRequest.of(0, CLEANUP_BATCH_SIZE));
            if (ids.isEmpty()) {
                break;
            }
            repository.deleteAllByIdInBatch(ids);
            removed += ids.size();
            if (ids.size() < CLEANUP_BATCH_SIZE) {
                break;
            }
        }
        if (removed >= CLEANUP_MAX_ROWS_PER_RUN) {
            log.warn("过期黑名单清理达到单轮上限 {} 条，剩余留到下一轮", CLEANUP_MAX_ROWS_PER_RUN);
        }
        return removed;
    }

    @Override
    @Transactional
    public int batchAddToBlacklist(final Iterable<AddBlacklistRequest> requests, final String addedBy) {
        int count = 0;
        for (AddBlacklistRequest request : requests) {
            try {
                addToBlacklist(request, addedBy);
                count++;
            } catch (Exception e) {
                log.warn("批量添加黑名单失败: type={}, error={}",
                        request.getBlacklistType(), e.getMessage());
            }
        }
        log.info("批量添加黑名单完成: 成功数量={}", count);
        return count;
    }

    /**
     * 名单写入/删除后主动失效对应 IP 的判定缓存（issue #1342）。
     *
     * <p>只处理 IP 维度：只有 IP 维度有请求链路缓存（{@link #isIpInBlacklist}），
     * DEVICE 维度仅记录、不参与拦截，TOKEN 维度走 {@code JwtBlacklistService} 另一套机制。</p>
     */
    private void invalidateIpCache(final BlacklistType type, final String targetValue) {
        if (type == BlacklistType.IP && targetValue != null) {
            ipCache().invalidate(targetValue);
        }
    }

    private String generateHash(final String value) {
        if (value == null) {
            return null;
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hexString = new StringBuilder();
            for (byte b : hash) {
                hexString.append(String.format("%02x", b));
            }
            return hexString.toString();
        } catch (Exception e) {
            log.error("生成哈希值失败", e);
            return null;
        }
    }

    private String maskTargetValue(final String type, final String value) {
        if (value == null || value.length() < 8) {
            return value == null ? "null" : value;
        }

        switch (type.toUpperCase()) {
            case "TOKEN":
                return value.substring(0, 8) + "..." + value.substring(value.length() - 8);
            case "IP":
                String[] parts = value.split("\\.");
                if (parts.length >= 2) {
                    return parts[0] + "." + parts[1] + ".xxx.xxx";
                }
                return value;
            case "DEVICE":
                return value.substring(0, Math.min(10, value.length())) + "...";
            default:
                return value.substring(0, 8) + "...";
        }
    }

    private RiskLevel parseRiskLevel(final String riskLevel) {
        if (riskLevel == null || riskLevel.isEmpty()) {
            return RiskLevel.MEDIUM;
        }
        try {
            return RiskLevel.valueOf(riskLevel.toUpperCase());
        } catch (IllegalArgumentException e) {
            return RiskLevel.MEDIUM;
        }
    }

    private BlacklistSource parseSource(final String source) {
        if (source == null || source.isEmpty()) {
            return BlacklistSource.MANUAL;
        }
        try {
            return BlacklistSource.valueOf(source.toUpperCase());
        } catch (IllegalArgumentException e) {
            return BlacklistSource.MANUAL;
        }
    }

    private BlacklistEntryDTO convertToDTO(final SecurityBlacklistEntity entity) {
        LocalDateTime now = LocalDateTime.now();
        boolean expired = entity.isExpired();
        boolean active = entity.isActive();

        // 永久 = expiresAt为null
        boolean permanent = entity.getExpiresAt() == null;

        Long remainingSeconds = null;
        if (entity.getExpiresAt() != null && !expired) {
            remainingSeconds = ChronoUnit.SECONDS.between(now, entity.getExpiresAt());
            if (remainingSeconds < 0) {
                remainingSeconds = 0L;
            }
        }

        return BlacklistEntryDTO.builder()
                .id(entity.getId())
                .blacklistType(entity.getBlacklistType().name())
                .targetValue(entity.getTargetValue())
                .targetValueMasked(maskTargetValue(entity.getBlacklistType().name(), entity.getTargetValue()))
                .userId(entity.getUserId())
                .reason(entity.getReason())
                .riskLevel(entity.getRiskLevel() != null ? entity.getRiskLevel().name() : "MEDIUM")
                .addedBy(entity.getAddedBy())
                .addedAt(entity.getAddedAt())
                .expiresAt(entity.getExpiresAt())
                .permanent(permanent)
                .status(entity.getStatus().name())
                .source(entity.getSource() != null ? entity.getSource().name() : "MANUAL")
                .active(active)
                .expired(expired)
                .remainingSeconds(remainingSeconds)
                .build();
    }
}
