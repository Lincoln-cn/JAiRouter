package org.unreal.modelrouter.auth.security.quota;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 多窗口限额预留的 Redis 超时与待补写语义回归测试（issue #2157）。
 *
 * <p>用可编排的 {@link QuotaCounterBackend} 分别模拟“前窗命令超时 / 明确失败”和
 * “后窗超限拒绝”，通过真实 {@link QuotaLedgerService}、本地账本与后端远端计数观察
 * 超时的结果未知增量是否会被后续结算重复补写。超时的增量不参与待补写，明确失败的增量
 * 仍须保留到后续写入或由冲正抵消。</p>
 *
 * @author JAiRouter Team
 * @since 3.12.3
 */
@DisplayName("QuotaLedgerService 限额预留超时待补写回归（issue #2157）")
class QuotaLedgerServiceReserveWithLimitsTimeoutTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 3, 14, 13, 45, 30);

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private static final QuotaDimension DIMENSION = QuotaDimension.ofApiKey("key-2157");

    private static final long ESTIMATED_TOKENS = 50L;

    /** HOUR 限请求数 10、DAY 限请求数 1；两窗都走 incrementWithLimit。 */
    private static final QuotaLimitSet LIMITS = new QuotaLimitSet(0L, 10L, 0L, 1L, 0L, 0L, 0L);

    private ScriptedQuotaBackend backend;
    private QuotaLedgerService service;

    @BeforeEach
    void setUp() {
        backend = new ScriptedQuotaBackend();
        final QuotaProperties properties = new QuotaProperties();
        properties.setEnabled(true);
        properties.setWindows(List.of(QuotaWindow.HOUR, QuotaWindow.DAY));
        properties.getDistributed().setEnabled(true);
        service = new QuotaLedgerService(InMemoryQuotaLedgerRepository.create().proxy(), properties,
                Clock.fixed(NOW.atZone(ZONE).toInstant(), ZONE), backend, QuotaCounterMetrics.noop());
        // HOUR 远端已有空桶：读数会走 Redis 分支并把本节点 pending 叠加到远端读值上
        backend.seedZero(QuotaWindow.HOUR);
    }

    @Test
    @DisplayName("前窗超时、后窗拒绝：不残留待补写，下一次成功请求结算时不重复计入被拒请求")
    void timeoutThenLaterRejection_shouldNotRetainPending() {
        backend.timeoutNextHourLimit();
        backend.rejectNextDayLimit();

        final Optional<QuotaLimitViolation> rejected = reserve();

        assertTrue(rejected.isPresent(), "后窗超限必须拒绝本次请求");
        assertEquals(QuotaWindow.DAY, rejected.get().window());
        final QuotaUsage hourAfterReject = service.usageStrict(DIMENSION, QuotaWindow.HOUR).orElseThrow();
        assertEquals(0L, hourAfterReject.requestCount(), "被拒请求不得以 pending 形式出现在后续读数中");
        assertEquals(0L, hourAfterReject.tokenCount());
        assertArrayEquals(new long[]{0L, 0L}, backend.values(QuotaWindow.HOUR), "超时命令实际未生效");

        assertTrue(reserve().isEmpty(), "下一次请求应成功预留");
        assertArrayEquals(new long[]{1L, ESTIMATED_TOKENS}, backend.values(QuotaWindow.HOUR));
        assertArrayEquals(new long[]{1L, ESTIMATED_TOKENS}, backend.values(QuotaWindow.DAY));

        service.settle(new QuotaSettlement(DIMENSION, ESTIMATED_TOKENS, 30L, false));

        // 被拒请求若仍留在 pending，这里会额外补写 +1/+50，HOUR 将变成 [2, 80]
        assertArrayEquals(new long[]{1L, 30L}, backend.values(QuotaWindow.HOUR),
                "HOUR 只能收到成功请求的预留及其实际 token 结算");
        assertArrayEquals(new long[]{1L, 30L}, backend.values(QuotaWindow.DAY));
    }

    @Test
    @DisplayName("前窗超时但请求获准：结果未知的增量不进入补写，后续写入只包含新请求")
    void timeoutThenAllow_shouldNotRetryUnknownIncrement() {
        backend.timeoutNextHourLimit();

        assertTrue(reserve().isEmpty(), "fail-open 时前窗超时后仍继续判定，后续 DAY 成功则放行");
        assertArrayEquals(new long[]{0L, 0L}, backend.values(QuotaWindow.HOUR), "超时的远端增量未被重试");

        service.reserve(QuotaRequest.of(DIMENSION, 10L));

        // 旧实现会把被拒/未知的 [+1,+50] 与本次 [+1,+10] 合并，写入 [2, 60]
        assertArrayEquals(new long[]{1L, 10L}, backend.values(QuotaWindow.HOUR),
                "超时结果未知，宁可少计也不能在后续写入中重复补写");
        assertArrayEquals(new long[]{2L, 60L}, backend.values(QuotaWindow.DAY));
    }

    @Test
    @DisplayName("非超时的明确失败：后窗拒绝时 pending 与本地增量由冲正抵消，不残留")
    void explicitFailureThenRejection_shouldCancelPending() {
        backend.failNextHourLimitExplicitly();
        backend.rejectNextDayLimit();

        final Optional<QuotaLimitViolation> rejected = reserve();

        assertTrue(rejected.isPresent());
        assertEquals(QuotaWindow.DAY, rejected.get().window());
        final QuotaUsage hourAfterReject = service.usageStrict(DIMENSION, QuotaWindow.HOUR).orElseThrow();
        assertEquals(0L, hourAfterReject.requestCount(), "明确失败的待补写增量必须被冲正抵消");
        assertEquals(0L, hourAfterReject.tokenCount());
        assertArrayEquals(new long[]{0L, 0L}, backend.values(QuotaWindow.HOUR));
    }

    @Test
    @DisplayName("非超时的明确失败：请求获准时 pending 保留并在下一次写入合并补写")
    void explicitFailureThenAllow_shouldKeepPendingForNextWrite() {
        backend.failNextHourLimitExplicitly();

        assertTrue(reserve().isEmpty(), "fail-open 时明确失败降级放行");
        assertArrayEquals(new long[]{0L, 0L}, backend.values(QuotaWindow.HOUR));

        service.reserve(QuotaRequest.of(DIMENSION, 10L));

        assertArrayEquals(new long[]{2L, 60L}, backend.values(QuotaWindow.HOUR),
                "明确失败的 [+1,+50] 与下一次正常预留 [+1,+10] 必须合并补写");
        assertArrayEquals(new long[]{2L, 60L}, backend.values(QuotaWindow.DAY));
    }

    private Optional<QuotaLimitViolation> reserve() {
        return service.reserveWithLimits(QuotaRequest.of(DIMENSION, ESTIMATED_TOKENS), LIMITS);
    }

    /**
     * 可编排超时 / 明确失败 / 后窗拒绝的远端计数替身；未命中故障时按真实限额语义累加。
     */
    private static final class ScriptedQuotaBackend implements QuotaCounterBackend {

        private final Map<QuotaCounterKey, long[]> values = new LinkedHashMap<>();
        private int timeoutHourLimitRemaining;
        private int explicitFailureHourLimitRemaining;
        private int rejectDayLimitRemaining;

        void seedZero(final QuotaWindow window) {
            values.put(key(window), new long[]{0L, 0L});
        }

        void timeoutNextHourLimit() {
            timeoutHourLimitRemaining = 1;
        }

        void failNextHourLimitExplicitly() {
            explicitFailureHourLimitRemaining = 1;
        }

        void rejectNextDayLimit() {
            rejectDayLimitRemaining = 1;
        }

        long[] values(final QuotaWindow window) {
            final long[] value = values.get(key(window));
            return value == null ? null : value.clone();
        }

        @Override
        public String name() {
            return "scripted";
        }

        @Override
        public Mono<long[]> increment(final QuotaCounterKey key, final long requests, final long tokens) {
            return Mono.just(accumulate(key, requests, tokens));
        }

        @Override
        public Mono<long[]> incrementIfPresent(final QuotaCounterKey key, final long requests, final long tokens) {
            final long[] current = values.get(key);
            if (current == null) {
                return Mono.empty();
            }
            return Mono.just(accumulate(key, requests, tokens));
        }

        @Override
        public Mono<long[]> incrementWithLimit(final QuotaCounterKey key,
                                               final long requests,
                                               final long tokens,
                                               final long maxRequests,
                                               final long maxTokens) {
            if (key.window() == QuotaWindow.HOUR && timeoutHourLimitRemaining > 0) {
                timeoutHourLimitRemaining--;
                return Mono.error(new TimeoutException("模拟 Redis 命令超时（结果未知）"));
            }
            if (key.window() == QuotaWindow.HOUR && explicitFailureHourLimitRemaining > 0) {
                explicitFailureHourLimitRemaining--;
                return Mono.error(new IllegalStateException("模拟 Redis 明确失败"));
            }
            if (key.window() == QuotaWindow.DAY && rejectDayLimitRemaining > 0) {
                rejectDayLimitRemaining--;
                return Mono.empty();
            }
            final long[] current = values.getOrDefault(key, new long[]{0L, 0L});
            final long nextRequests = Math.max(0L, current[0] + requests);
            final long nextTokens = Math.max(0L, current[1] + tokens);
            if ((maxRequests > 0L && nextRequests > maxRequests)
                    || (maxTokens > 0L && nextTokens > maxTokens)) {
                return Mono.empty();
            }
            final long[] next = new long[]{nextRequests, nextTokens};
            values.put(key, next);
            return Mono.just(next.clone());
        }

        @Override
        public Mono<Optional<long[]>> read(final QuotaCounterKey key) {
            final long[] value = values.get(key);
            return Mono.just(Optional.ofNullable(value == null ? null : value.clone()));
        }

        @Override
        public Mono<Long> reset(final String apiKeyId) {
            return Mono.just(0L);
        }

        @Override
        public Mono<Long> reset(final String apiKeyId, final Set<QuotaWindow> windows) {
            return Mono.just(0L);
        }

        @Override
        public Mono<Long> deleteExpired(final QuotaWindow window, final LocalDateTime cutoff) {
            return Mono.just(0L);
        }

        private long[] accumulate(final QuotaCounterKey key, final long requests, final long tokens) {
            final long[] current = values.getOrDefault(key, new long[]{0L, 0L});
            final long[] next = new long[]{
                Math.max(0L, current[0] + requests),
                Math.max(0L, current[1] + tokens)
            };
            values.put(key, next.clone());
            return next;
        }

        private static QuotaCounterKey key(final QuotaWindow window) {
            return new QuotaCounterKey(DIMENSION, window, window.windowStart(NOW));
        }
    }
}
