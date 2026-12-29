package org.unreal.modelrouter.config.core.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.dto.RateLimitConfig;
import org.unreal.modelrouter.common.exception.ClientFacingException;
import org.unreal.modelrouter.config.dto.UpdateServiceConfigRequest;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * issue #2101：通用服务配置更新的 canonical 限流校验。
 */
@DisplayName("ServiceConfigUpdateService 限流校验测试")
class ServiceConfigUpdateServiceRateLimitValidationTest {

    private final ServiceConfigUpdateService service = new ServiceConfigUpdateService();

    private static UpdateServiceConfigRequest requestWith(final RateLimitConfig rateLimit) {
        final UpdateServiceConfigRequest request = new UpdateServiceConfigRequest();
        request.setRateLimit(rateLimit);
        return request;
    }

    private static Map<String, Object> validExistingRateLimit() {
        final Map<String, Object> rateLimit = new LinkedHashMap<>();
        rateLimit.put("enabled", true);
        rateLimit.put("algorithm", "token-bucket");
        rateLimit.put("capacity", 10);
        rateLimit.put("rate", 2);
        rateLimit.put("scope", "service");
        rateLimit.put("key", "");
        return rateLimit;
    }

    private String rejectionOf(final RateLimitConfig incoming, final Map<String, Object> existingRateLimit) {
        final Map<String, Object> existing = new HashMap<>();
        if (existingRateLimit != null) {
            existing.put("rateLimit", existingRateLimit);
        }
        final ClientFacingException error = assertThrows(ClientFacingException.class,
                () -> service.buildServiceConfigUpdate(existing, requestWith(incoming)));
        assertEquals(ErrorCode.INVALID_REQUEST.code(), error.getErrorCode());
        assertTrue(error.getMessage().startsWith("无效的限流配置: "));
        return error.getMessage();
    }

    @Test
    @DisplayName("启用时缺失/不支持 algorithm 被拒绝")
    void rejectsMissingAndUnsupportedAlgorithms() {
        final RateLimitConfig.RateLimitConfigBuilder valid = RateLimitConfig.builder()
                .enabled(true).capacity(10).rate(2).scope("service");
        assertTrue(rejectionOf(valid.algorithm(null).build(), null).contains("algorithm"));
        assertTrue(rejectionOf(valid.algorithm("fixed-window").build(), null).contains("algorithm"));
    }

    @Test
    @DisplayName("容量/速率必须大于 0")
    void rejectsNonPositiveCapacityAndRate() {
        final RateLimitConfig.RateLimitConfigBuilder valid = RateLimitConfig.builder()
                .enabled(true).algorithm("token-bucket").capacity(10).rate(2).scope("service");
        assertTrue(rejectionOf(valid.capacity(0).build(), null).contains("capacity"));
        assertTrue(rejectionOf(valid.capacity(-3).build(), null).contains("capacity"));
        assertTrue(rejectionOf(valid.capacity(10).rate(0).build(), null).contains("rate"));
        assertTrue(rejectionOf(valid.rate(-1).build(), null).contains("rate"));
    }

    @Test
    @DisplayName("scope 必须精确匹配运行时可识别值，大写 SERVICE 不被接受")
    void rejectsMissingUnsupportedAndWrongCaseScope() {
        final RateLimitConfig.RateLimitConfigBuilder valid = RateLimitConfig.builder()
                .enabled(true).algorithm("token-bucket").capacity(10).rate(2);
        assertTrue(rejectionOf(valid.scope(null).build(), null).contains("scope"));
        assertTrue(rejectionOf(valid.scope("global").build(), null).contains("scope"));
        assertTrue(rejectionOf(valid.scope("SERVICE").build(), null).contains("scope"));
    }

    @Test
    @DisplayName("warm-up 需要落库的正数 warmUpPeriod，不能依赖运行时默认 600")
    void rejectsWarmUpWithoutPersistedPositivePeriod() {
        final RateLimitConfig.RateLimitConfigBuilder warmUp = RateLimitConfig.builder()
                .enabled(true).algorithm("warm-up").capacity(10).rate(2).scope("service");
        assertTrue(rejectionOf(warmUp.build(), null).contains("warmUpPeriod"));
        assertTrue(rejectionOf(warmUp.warmUpPeriod(0L).build(), null).contains("warmUpPeriod"));
        assertTrue(rejectionOf(warmUp.warmUpPeriod(-5L).build(), null).contains("warmUpPeriod"));

        final Map<String, Object> existingZeroPeriod = validExistingRateLimit();
        existingZeroPeriod.put("algorithm", "warm-up");
        existingZeroPeriod.put("warmUpPeriod", 0);
        assertTrue(rejectionOf(RateLimitConfig.builder().capacity(20).build(), existingZeroPeriod)
                .contains("warmUpPeriod"));
    }

    @Test
    @DisplayName("warm-up 显式正预热期或继承已有正预热期时保存")
    void acceptsWarmUpWithPositivePeriodFromRequestOrExisting() {
        final RateLimitConfig request = RateLimitConfig.builder()
                .algorithm("warm-up").warmUpPeriod(30L).build();
        final Map<String, Object> updated = service.buildServiceConfigUpdate(null, requestWith(request));
        final Map<?, ?> saved = (Map<?, ?>) updated.get("rateLimit");
        assertEquals("warm-up", saved.get("algorithm"));
        assertEquals(30L, saved.get("warmUpPeriod"));

        final Map<String, Object> existing = validExistingRateLimit();
        existing.put("algorithm", "warm-up");
        existing.put("warmUpPeriod", 45);
        final Map<String, Object> merged = service.buildServiceConfigUpdate(
                Map.of("rateLimit", existing), requestWith(RateLimitConfig.builder().capacity(20).build()));
        final Map<?, ?> savedMerged = (Map<?, ?>) merged.get("rateLimit");
        assertEquals(20, savedMerged.get("capacity"));
        assertEquals(45, savedMerged.get("warmUpPeriod"));
    }

    @Test
    @DisplayName("禁用时保留参数不校验；合法启用配置更新成功且不修改旧 map")
    void acceptsDisabledDraftAndValidEnabledConfigWithoutMutatingExisting() {
        final RateLimitConfig disabled = RateLimitConfig.builder()
                .enabled(false).algorithm("unsupported").capacity(0).rate(-1).scope("SERVICE").build();
        final Map<String, Object> disabledResult = service.buildServiceConfigUpdate(null, requestWith(disabled));
        final Map<?, ?> disabledSaved = (Map<?, ?>) disabledResult.get("rateLimit");
        assertEquals(false, disabledSaved.get("enabled"));
        assertEquals("unsupported", disabledSaved.get("algorithm"));

        final Map<String, Object> existing = validExistingRateLimit();
        final Map<String, Object> snapshot = new LinkedHashMap<>(existing);
        final RateLimitConfig valid = RateLimitConfig.builder()
                .enabled(true).algorithm("token-bucket").capacity(25).rate(5)
                .scope("model").warmUpPeriod(120L).build();
        final Map<String, Object> updated = service.buildServiceConfigUpdate(
                Map.of("rateLimit", existing), requestWith(valid));
        final Map<?, ?> saved = (Map<?, ?>) updated.get("rateLimit");
        assertEquals(25, saved.get("capacity"));
        assertEquals(5, saved.get("rate"));
        assertEquals("model", saved.get("scope"));
        assertEquals(120L, saved.get("warmUpPeriod"));
        assertEquals(snapshot, existing, "校验/合并失败或成功都不得就地修改旧配置");
    }
}
