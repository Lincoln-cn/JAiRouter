package org.unreal.modelrouter.auth.security.quota;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.unreal.modelrouter.auth.security.config.properties.ApiKey;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;

/**
 * {@link QuotaEnforcementService} 预留锁存储有界性测试（issue #1928）。
 *
 * <p>锁条带必须是固定大小的数组：无论遇到多少个不同的 API Key ID，都不能再按 key 永久累积条目。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("QuotaEnforcementService 预留锁条带有界性")
class QuotaEnforcementServiceLockStripesTest {

    private static final int DISTINCT_KEYS = 3_000;
    private static final int MAX_STRIPES = 256;

    @Mock
    private ApiKeyService apiKeyService;

    private QuotaEnforcementService enforcementService;
    private InMemoryQuotaLedgerRepository repository;
    private ServerHttpRequest request;

    @BeforeEach
    void setUp() {
        final ZoneId zone = ZoneId.of("Asia/Shanghai");
        final Clock clock = Clock.fixed(LocalDateTime.of(2026, 3, 14, 13, 45, 30)
                .atZone(zone).toInstant(), zone);
        final Map<String, ApiKey> apiKeyCache = new HashMap<>();
        final Map<String, String> keyIdIndex = new HashMap<>();
        when(apiKeyService.getApiKeyCache()).thenReturn(apiKeyCache);
        when(apiKeyService.getKeyIdIndex()).thenReturn(keyIdIndex);

        repository = InMemoryQuotaLedgerRepository.create();
        final QuotaProperties properties = new QuotaProperties();
        properties.setEnabled(true);
        final QuotaLedgerService ledgerService = new QuotaLedgerService(repository.proxy(), properties, clock);
        enforcementService = new QuotaEnforcementService(ledgerService, properties, apiKeyService, clock);
        request = MockServerWebExchange.from(MockServerHttpRequest
                .post("/api/v1/chat/completions").build()).getRequest();
    }

    @Test
    @DisplayName("大量不同 apiKeyId 调用 tryReserve 后，预留锁存储仍固定有界")
    void reserveLocksStayBoundedAfterManyDistinctApiKeys() throws Exception {
        for (int i = 0; i < DISTINCT_KEYS; i++) {
            assertTrue(enforcementService.tryReserve(request, "key-" + i, 1L).isEmpty());
        }

        final Field field = QuotaEnforcementService.class.getDeclaredField("reserveLocks");
        field.setAccessible(true);
        final Object reserveLocks = field.get(enforcementService);
        final Object[] stripes = assertInstanceOf(Object[].class, reserveLocks,
                "预留锁必须是固定大小的条带数组，不能再是按 key 增长的 Map");
        assertTrue(stripes.length > 0 && stripes.length <= MAX_STRIPES,
                "条带数量应固定且有界（实际 " + stripes.length + "）");
        for (final Object stripe : stripes) {
            assertInstanceOf(Object.class, stripe);
        }
        final Field constant = QuotaEnforcementService.class.getDeclaredField("RESERVE_LOCK_STRIPES");
        constant.setAccessible(true);
        assertEquals(stripes.length, constant.getInt(null));
    }
}
