package org.unreal.modelrouter.auth.security.quota.budget;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.unreal.modelrouter.ModelRouterApplication;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;
import org.unreal.modelrouter.config.core.MonitoringProperties;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetEntity;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetStateEntity;
import org.unreal.modelrouter.persistence.jpa.entity.TokenUsageEntity;
import org.unreal.modelrouter.persistence.jpa.repository.CostBudgetRepository;
import org.unreal.modelrouter.persistence.jpa.repository.CostBudgetStateRepository;
import org.unreal.modelrouter.persistence.jpa.repository.TokenUsageRepository;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@ContextConfiguration(classes = ModelRouterApplication.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisplayName("B2 预算告警集成：真实 H2 聚合/状态表/CAS、停用移除 Gauge、重启不重发、双实例只一条事件（#2057）")
class CostBudgetAlertIntegrationTest {

    @Autowired
    private CostBudgetRepository budgetRepository;

    @Autowired
    private CostBudgetStateRepository stateRepository;

    @Autowired
    private TokenUsageRepository tokenUsageRepository;

    private MutableClock clock;

    private SimpleMeterRegistry registry;

    private List<Object> events;

    private ApplicationEventPublisher publisher;

    private CostBudgetStatusService statusService;

    private CostBudgetMetrics metrics;

    private CostBudgetAlertService alertService;

    private ApiKeyService apiKeyService;

    @BeforeEach
    void setUp() {
        stateRepository.deleteAllInBatch();
        budgetRepository.deleteAllInBatch();
        tokenUsageRepository.deleteAllInBatch();
        clock = new MutableClock(LocalDateTime.of(2026, 12, 25, 9, 0));
        registry = new SimpleMeterRegistry();
        events = new CopyOnWriteArrayList<>();
        publisher = events::add;
        statusService = new CostBudgetStatusService(budgetRepository, tokenUsageRepository, clock);
        metrics = new CostBudgetMetrics(registry, new MonitoringProperties());
        apiKeyService = mock(ApiKeyService.class);
        lenient().when(apiKeyService.getKeyIdIndex()).thenReturn(Map.of("kid-a", "hash-a"));
        alertService = new CostBudgetAlertService(budgetRepository, stateRepository, statusService, metrics,
                publisher, apiKeyService, clock);
    }

    @AfterEach
    void cleanUp() {
        stateRepository.deleteAllInBatch();
        budgetRepository.deleteAllInBatch();
        tokenUsageRepository.deleteAllInBatch();
    }

    @Test
    @DisplayName("79.99% OK → 80% WARNING 一次 → 99.99% 仍 WARNING 不再发 → 100% 升级 EXCEEDED 一次")
    void boundaryTransitionsAndNoRepeat() {
        final CostBudgetEntity budget = newBudget("GLOBAL", "*", "DAILY", "USD", true, "100");
        final long id = budget.getId();

        usage(null, "USD", "79.99", "2026-12-25T08:00:00");
        alertService.evaluateEnabledBudgets();
        assertEquals(0, events.size());
        assertEquals(CostBudgetLevel.OK, statusService.get(id).level());
        assertEquals((short) 0, stateRepository.findById(id).orElseThrow().getAlertedLevel());

        usage(null, "USD", "0.01", "2026-12-25T08:10:00");
        alertService.evaluateEnabledBudgets();
        assertEquals(1, events.size());
        assertEquals(CostBudgetLevel.WARNING, event(0).level());
        assertEquals((short) 1, stateRepository.findById(id).orElseThrow().getAlertedLevel());

        alertService.evaluateEnabledBudgets();
        assertEquals(1, events.size(), "同窗口同级别不重复提醒");

        usage(null, "USD", "19.99", "2026-12-25T08:20:00");
        alertService.evaluateEnabledBudgets();
        assertEquals(1, events.size());
        assertEquals(CostBudgetLevel.WARNING, statusService.get(id).level());
        assertEquals((short) 1, stateRepository.findById(id).orElseThrow().getAlertedLevel());

        usage(null, "USD", "0.01", "2026-12-25T08:30:00");
        alertService.evaluateEnabledBudgets();
        assertEquals(2, events.size());
        assertEquals(CostBudgetLevel.EXCEEDED, event(1).level());
        assertEquals((short) 2, stateRepository.findById(id).orElseThrow().getAlertedLevel());

        alertService.evaluateEnabledBudgets();
        assertEquals(2, events.size());
        assertEquals(100.0, registry.get("jairouter_budget_spend_amount").tag("budget_id", String.valueOf(id)).gauge().value(), 1e-9);
    }

    @Test
    @DisplayName("重启（新实例共享 DB/state）不重发；跨自然日后窗口重置，重新提醒且旧用量不计入")
    void restartAndWindowRollover() {
        final CostBudgetEntity budget = newBudget("GLOBAL", "*", "DAILY", "USD", true, "100");
        final long id = budget.getId();
        usage(null, "USD", "85", "2026-12-25T08:00:00");

        alertService.evaluateEnabledBudgets();
        assertEquals(1, events.size());

        final CostBudgetAlertService restarted = new CostBudgetAlertService(
                budgetRepository, stateRepository, statusService, metrics, publisher, apiKeyService, clock);
        restarted.evaluateEnabledBudgets();
        assertEquals(1, events.size(), "重启后同窗口同级别不应重发");

        clock.set(LocalDateTime.of(2026, 12, 26, 0, 5));
        usage(null, "USD", "81", "2026-12-26T00:01:00");
        restarted.evaluateEnabledBudgets();

        assertEquals(2, events.size());
        final CostBudgetThresholdReachedEvent second = event(1);
        assertEquals(CostBudgetLevel.WARNING, second.level());
        assertEquals(LocalDateTime.of(2026, 12, 26, 0, 0), second.windowStart());
        assertEquals(0, new BigDecimal("81").compareTo(second.spentAmount()), "旧日 85 用量不计入新窗口");
        final CostBudgetStateEntity state = stateRepository.findById(id).orElseThrow();
        assertEquals(LocalDateTime.of(2026, 12, 26, 0, 0), state.getWindowStart());
        assertEquals((short) 1, state.getAlertedLevel());
        assertEquals(81.0, registry.get("jairouter_budget_spend_amount").tag("budget_id", String.valueOf(id)).gauge().value(), 1e-9);

        restarted.evaluateEnabledBudgets();
        assertEquals(2, events.size());
    }

    @Test
    @DisplayName("GLOBAL 含无 apiKeyId 行、API_KEY 仅自己；多币种各自独立聚合互不混用")
    void globalApiKeyAndCurrencyIsolation() {
        final CostBudgetEntity globalUsd = newBudget("GLOBAL", "*", "DAILY", "USD", true, "100");
        final CostBudgetEntity keyUsd = newBudget("API_KEY", "kid-a", "DAILY", "USD", true, "30");
        final CostBudgetEntity globalCny = newBudget("GLOBAL", "*", "DAILY", "CNY", true, "100");
        usage(null, "USD", "12.50", "2026-12-25T08:00:00");
        usage("kid-a", "USD", "20", "2026-12-25T08:10:00");
        usage("kid-b", "USD", "25", "2026-12-25T08:20:00");
        usage("kid-a", "CNY", "90", "2026-12-25T08:30:00");

        alertService.evaluateEnabledBudgets();

        assertEquals(0, new BigDecimal("57.5").compareTo(statusService.get(globalUsd.getId()).spentAmount()));
        assertEquals(0, new BigDecimal("20").compareTo(statusService.get(keyUsd.getId()).spentAmount()));
        assertEquals(0, new BigDecimal("90").compareTo(statusService.get(globalCny.getId()).spentAmount()));
        assertEquals(CostBudgetLevel.OK, statusService.get(globalUsd.getId()).level());
        assertEquals(CostBudgetLevel.OK, statusService.get(keyUsd.getId()).level());
        assertEquals(CostBudgetLevel.WARNING, statusService.get(globalCny.getId()).level());
        assertEquals(1, events.size());
        assertEquals("CNY", event(0).currency());
        assertEquals(globalCny.getId(), event(0).budgetId());
        assertEquals(57.5, gauge("jairouter_budget_spend_amount", globalUsd.getId()), 1e-9);
        assertEquals(20.0, gauge("jairouter_budget_spend_amount", keyUsd.getId()), 1e-9);
        assertEquals(90.0, gauge("jairouter_budget_spend_amount", globalCny.getId()), 1e-9);
    }

    @Test
    @DisplayName("停用的预算不再评估：暂停后不再告警，已注册 Gauge 被移除；状态查询仍返回 enabled=false")
    void disablingRemovesGaugesAndStopsAlerts() {
        final CostBudgetEntity budget = newBudget("GLOBAL", "*", "DAILY", "USD", true, "100");
        final long id = budget.getId();
        usage(null, "USD", "90", "2026-12-25T08:00:00");

        alertService.evaluateEnabledBudgets();
        assertEquals(1, events.size());
        assertNotNull(registry.find("jairouter_budget_spend_amount").tag("budget_id", String.valueOf(id)).gauge());

        budget.setEnabled(false);
        budgetRepository.saveAndFlush(budget);
        usage(null, "USD", "20", "2026-12-25T08:10:00");
        alertService.evaluateEnabledBudgets();

        assertEquals(1, events.size(), "停用后不再提醒");
        assertNull(registry.find("jairouter_budget_spend_amount").tag("budget_id", String.valueOf(id)).gauge());
        assertNull(registry.find("jairouter_budget_limit_amount").tag("budget_id", String.valueOf(id)).gauge());
        assertNull(registry.find("jairouter_budget_utilization_ratio").tag("budget_id", String.valueOf(id)).gauge());
        final List<CostBudgetStatus> statuses = statusService.list();
        assertEquals(1, statuses.size());
        assertFalse(statuses.get(0).enabled());
        assertEquals(CostBudgetLevel.EXCEEDED, statuses.get(0).level());
    }

    @Test
    @DisplayName("已删除 API Key 的启用预算不再评估/告警/Gauge，但状态查询仍返回历史窗口用量")
    void deletedApiKeyBudgetIsNotEvaluatedButStatusRemains() {
        final CostBudgetEntity budget = newBudget("API_KEY", "kid-deleted", "DAILY", "USD", true, "100");
        final long id = budget.getId();
        usage("kid-deleted", "USD", "120", "2026-12-25T08:00:00");
        when(apiKeyService.getKeyIdIndex()).thenReturn(Map.of());

        alertService.evaluateEnabledBudgets();

        assertTrue(events.isEmpty());
        assertNull(registry.find("jairouter_budget_spend_amount").tag("budget_id", String.valueOf(id)).gauge());
        assertNull(stateRepository.findById(id).orElse(null));
        final CostBudgetStatus status = statusService.get(id);
        assertEquals(CostBudgetLevel.EXCEEDED, status.level());
        assertEquals(0, new BigDecimal("120").compareTo(status.spentAmount()));
    }

    @Test
    @DisplayName("双副本同时评估同一预算：CAS 只让一个副本发事件，另一副本影响行数 0")
    void concurrentReplicasPublishSingleWarning() throws Exception {
        final CostBudgetEntity budget = newBudget("GLOBAL", "*", "DAILY", "USD", true, "100");
        final long id = budget.getId();
        usage(null, "USD", "90", "2026-12-25T08:00:00");

        final SimpleMeterRegistry registryA = new SimpleMeterRegistry();
        final SimpleMeterRegistry registryB = new SimpleMeterRegistry();
        final CostBudgetMetrics metricsA = new CostBudgetMetrics(registryA, new MonitoringProperties());
        final CostBudgetMetrics metricsB = new CostBudgetMetrics(registryB, new MonitoringProperties());
        final CostBudgetAlertService replicaA = new CostBudgetAlertService(
                budgetRepository, stateRepository, statusService, metricsA, publisher, apiKeyService, clock);
        final CostBudgetAlertService replicaB = new CostBudgetAlertService(
                budgetRepository, stateRepository, statusService, metricsB, publisher, apiKeyService, clock);

        final ExecutorService pool = Executors.newFixedThreadPool(2);
        final CountDownLatch ready = new CountDownLatch(2);
        final CountDownLatch start = new CountDownLatch(1);
        try {
            final List<Future<?>> futures = new ArrayList<>();
            for (final CostBudgetAlertService replica : List.of(replicaA, replicaB)) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("start latch timed out");
                    }
                    replica.evaluateEnabledBudgets();
                    return null;
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            start.countDown();
            for (final Future<?> future : futures) {
                future.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(1, events.size(), "两个实例并发评估同一预算只应产生一条告警事件");
        assertEquals(CostBudgetLevel.WARNING, event(0).level());
        assertEquals((short) 1, stateRepository.findById(id).orElseThrow().getAlertedLevel());
        assertEquals(90.0, registryA.get("jairouter_budget_spend_amount").tag("budget_id", String.valueOf(id)).gauge().value(), 1e-9);
        assertEquals(90.0, registryB.get("jairouter_budget_spend_amount").tag("budget_id", String.valueOf(id)).gauge().value(), 1e-9);
    }

    @Test
    @DisplayName("原子初始插入撞主键时不覆盖另一副本已推进的级别与更新时间（#2102 确定性回归）")
    void initialInsertCannotOverwriteAdvancedState() {
        final Long budgetId = 9001L;
        final LocalDateTime dayStart = LocalDateTime.of(2026, 12, 25, 0, 0);
        final LocalDateTime initialTime = LocalDateTime.of(2026, 12, 25, 10, 0);
        final LocalDateTime advancedTime = LocalDateTime.of(2026, 12, 25, 10, 0, 5);
        final LocalDateTime staleRetryTime = LocalDateTime.of(2026, 12, 25, 10, 0, 10);

        assertEquals(1, stateRepository.insertInitialState(budgetId, dayStart, initialTime));
        assertEquals(1, stateRepository.advanceAlertedLevel(budgetId, dayStart, (short) 1, advancedTime));

        assertThrows(DataIntegrityViolationException.class,
                () -> stateRepository.insertInitialState(budgetId, dayStart, staleRetryTime));

        final CostBudgetStateEntity state = stateRepository.findById(budgetId).orElseThrow();
        assertEquals((short) 1, state.getAlertedLevel(), "迟到的初始化 INSERT 不能把已提醒级别覆盖回 0");
        assertEquals(advancedTime, state.getUpdatedAt(), "迟到的初始化 INSERT 不能改动已推进状态的时间");
        assertEquals(dayStart, state.getWindowStart());
    }

    private double gauge(final String name, final Long budgetId) {
        return registry.get(name).tag("budget_id", String.valueOf(budgetId)).gauge().value();
    }

    private CostBudgetThresholdReachedEvent event(final int index) {
        return (CostBudgetThresholdReachedEvent) events.get(index);
    }

    private CostBudgetEntity newBudget(final String scopeType, final String scopeId, final String period,
                                       final String currency, final boolean enabled, final String limit) {
        return budgetRepository.saveAndFlush(CostBudgetEntity.builder()
                .scopeType(scopeType)
                .scopeId(scopeId)
                .period(period)
                .currency(currency)
                .limitAmount(new BigDecimal(limit))
                .enabled(enabled)
                .build());
    }

    private void usage(final String apiKeyId, final String currency, final String amount, final String at) {
        tokenUsageRepository.saveAndFlush(TokenUsageEntity.builder()
                .serviceType("CHAT")
                .modelName("gpt-4o")
                .apiKeyId(apiKeyId)
                .totalTokens(100L)
                .costAmount(new BigDecimal(amount))
                .costCurrency(currency)
                .occurredAt(LocalDateTime.parse(at))
                .build());
    }

    private static final class MutableClock extends Clock {

        private Instant instant;

        private final ZoneId zone = ZoneId.systemDefault();

        MutableClock(final LocalDateTime localDateTime) {
            set(localDateTime);
        }

        void set(final LocalDateTime localDateTime) {
            this.instant = localDateTime.atZone(zone).toInstant();
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(final ZoneId zone) {
            return Clock.fixed(instant, zone);
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
