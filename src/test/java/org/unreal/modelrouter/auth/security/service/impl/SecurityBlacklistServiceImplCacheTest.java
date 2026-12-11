package org.unreal.modelrouter.auth.security.service.impl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import com.github.benmanes.caffeine.cache.Cache;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.unreal.modelrouter.common.dto.AddBlacklistRequest;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityBlacklistEntity;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityBlacklistEntity.BlacklistSource;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityBlacklistEntity.BlacklistStatus;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityBlacklistEntity.BlacklistType;
import org.unreal.modelrouter.persistence.jpa.entity.SecurityBlacklistEntity.RiskLevel;
import org.unreal.modelrouter.persistence.jpa.repository.SecurityBlacklistRepository;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link SecurityBlacklistServiceImpl} 的 IP 判定本地缓存行为测试（issue #1342）。
 *
 * <p>覆盖：① 缓存命中不重复查库（verify 调用次数）；② 新增黑名单后缓存立即失效、
 * 判定马上反映新名单；③ 删除黑名单后缓存立即失效；④ DEVICE 维度判定不缓存
 * （保持「仅记录」路径的原有查库语义）；⑤ 不同 IP 的缓存互不影响。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("IP 黑名单判定本地缓存测试（issue #1342）")
class SecurityBlacklistServiceImplCacheTest {

    private static final String IP = "1.2.3.4";

    @Mock
    private SecurityBlacklistRepository repository;

    @InjectMocks
    private SecurityBlacklistServiceImpl service;

    @Test
    @DisplayName("缓存命中时同一 IP 不重复查库")
    void cacheHitAvoidsRepeatedDatabaseQuery() {
        whenActiveIpLookup(IP).thenReturn(true);

        assertTrue(service.isIpInBlacklist(IP));
        assertTrue(service.isIpInBlacklist(IP));
        assertTrue(service.isIpInBlacklist(IP));

        verify(repository, times(1))
                .isActiveInBlacklist(eq(BlacklistType.IP), eq(IP), eq(BlacklistStatus.ACTIVE), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("新增黑名单后缓存立即失效，判定马上反映新名单")
    void addInvalidatesCacheImmediately() {
        whenActiveIpLookup(IP).thenReturn(false, true);
        when(repository.findByBlacklistTypeAndTargetValue(BlacklistType.IP, IP)).thenReturn(Optional.empty());
        when(repository.save(any(SecurityBlacklistEntity.class))).thenReturn(fullEntity());

        assertFalse(service.isIpInBlacklist(IP)); // 首次查库：不在名单

        service.addToBlacklist(AddBlacklistRequest.builder()
                .blacklistType("IP")
                .targetValue(IP)
                .reason("滥用")
                .build(), "admin");

        assertTrue(service.isIpInBlacklist(IP)); // 缓存已失效，重新查库后立即命中
        verify(repository, times(2))
                .isActiveInBlacklist(eq(BlacklistType.IP), eq(IP), eq(BlacklistStatus.ACTIVE), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("删除黑名单后缓存立即失效，判定马上放行")
    void removeInvalidatesCacheImmediately() {
        final SecurityBlacklistEntity entity = fullEntity();
        whenActiveIpLookup(IP).thenReturn(true, false);
        when(repository.findByBlacklistTypeAndTargetValue(BlacklistType.IP, IP)).thenReturn(Optional.of(entity));
        when(repository.findById(7L)).thenReturn(Optional.of(entity));
        when(repository.save(any(SecurityBlacklistEntity.class))).thenReturn(entity);

        assertTrue(service.isIpInBlacklist(IP)); // 首次查库：在名单

        service.removeFromBlacklist(BlacklistType.IP, IP);

        assertFalse(service.isIpInBlacklist(IP)); // 缓存已失效，重新查库后放行
        verify(repository, times(2))
                .isActiveInBlacklist(eq(BlacklistType.IP), eq(IP), eq(BlacklistStatus.ACTIVE), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("DEVICE 维度判定不缓存（仅记录路径保持原语义）")
    void deviceLookupIsNotCached() {
        when(repository.isActiveInBlacklist(
                eq(BlacklistType.DEVICE), eq("dev-1"), eq(BlacklistStatus.ACTIVE), any(LocalDateTime.class)))
                .thenReturn(true);

        assertTrue(service.isDeviceInBlacklist("dev-1"));
        assertTrue(service.isDeviceInBlacklist("dev-1"));

        verify(repository, times(2))
                .isActiveInBlacklist(eq(BlacklistType.DEVICE), eq("dev-1"), eq(BlacklistStatus.ACTIVE), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("不同 IP 的缓存互不影响")
    void cacheEntriesAreIndependentPerIp() {
        whenActiveIpLookup("1.1.1.1").thenReturn(true);
        whenActiveIpLookup("2.2.2.2").thenReturn(false);

        assertTrue(service.isIpInBlacklist("1.1.1.1"));
        assertFalse(service.isIpInBlacklist("2.2.2.2"));
        assertTrue(service.isIpInBlacklist("1.1.1.1"));
        assertFalse(service.isIpInBlacklist("2.2.2.2"));

        verify(repository, times(1))
                .isActiveInBlacklist(eq(BlacklistType.IP), eq("1.1.1.1"), eq(BlacklistStatus.ACTIVE), any(LocalDateTime.class));
        verify(repository, times(1))
                .isActiveInBlacklist(eq(BlacklistType.IP), eq("2.2.2.2"), eq(BlacklistStatus.ACTIVE), any(LocalDateTime.class));
    }

    private org.mockito.stubbing.OngoingStubbing<Boolean> whenActiveIpLookup(final String ip) {
        return when(repository.isActiveInBlacklist(
                eq(BlacklistType.IP), eq(ip), eq(BlacklistStatus.ACTIVE), any(LocalDateTime.class)));
    }

    /** 字段齐全的 ACTIVE 实体，供 add/remove 流程中的 convertToDTO 使用。 */
    private SecurityBlacklistEntity fullEntity() {
        return SecurityBlacklistEntity.builder()
                .id(7L)
                .blacklistType(BlacklistType.IP)
                .targetValue(IP)
                .targetHash("hash-1")
                .userId("u-1")
                .reason("测试")
                .riskLevel(RiskLevel.MEDIUM)
                .addedBy("admin")
                .addedAt(LocalDateTime.now())
                .status(BlacklistStatus.ACTIVE)
                .source(BlacklistSource.MANUAL)
                .build();
    }

    @Test
    @DisplayName("判定缓存默认 TTL 为 60 秒（issue #1653 第 4 条）")
    void cacheTtlDefaultsTo60Seconds() {
        @SuppressWarnings("unchecked")
        Cache<String, Boolean> cache = (Cache<String, Boolean>) ReflectionTestUtils.invokeMethod(service, "ipCache");
        assertEquals(Duration.ofSeconds(60), cache.policy().expireAfterWrite().get().getExpiresAfter());
    }

    @Test
    @DisplayName("判定缓存 TTL 可由配置覆盖")
    void cacheTtlIsConfigurable() {
        ReflectionTestUtils.setField(service, "ipCacheTtlSeconds", 5L);
        @SuppressWarnings("unchecked")
        Cache<String, Boolean> cache = (Cache<String, Boolean>) ReflectionTestUtils.invokeMethod(service, "ipCache");
        assertEquals(Duration.ofSeconds(5), cache.policy().expireAfterWrite().get().getExpiresAfter());
    }
}
