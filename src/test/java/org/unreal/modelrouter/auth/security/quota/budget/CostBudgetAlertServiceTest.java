package org.unreal.modelrouter.auth.security.quota.budget;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.scheduling.annotation.Scheduled;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;
import org.unreal.modelrouter.config.core.SchedulerConfig;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetEntity;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetStateEntity;
import org.unreal.modelrouter.persistence.jpa.repository.CostBudgetRepository;
import org.unreal.modelrouter.persistence.jpa.repository.CostBudgetStateRepository;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyShort;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("B2 预算阈值评估：WARNING/EXCEEDED、直跳、CAS 败者不发、停用跳过、窗口切换（#2057）")
class CostBudgetAlertServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 25, 10, 0);
    private static final LocalDateTime DAY_START = LocalDateTime.of(2026, 12, 25, 0, 0);
    private static final LocalDateTime DAY_END = LocalDateTime.of(2026, 12, 26, 0, 0);

    @Mock
    private CostBudgetRepository budgetRepository;

    @Mock
    private CostBudgetStateRepository stateRepository;

    @Mock
    private CostBudgetStatusService statusService;

    @Mock
    private CostBudgetMetrics metrics;

    @Mock
    private ApiKeyService apiKeyService;

    private List<Object> events;

    private CostBudgetAlertService service;

    private Logger alertLogger;

    private ListAppender<ILoggingEvent> logAppender;

    @BeforeEach
    void setUp() {
        final Clock fixedClock = Clock.fixed(NOW.atZone(ZoneId.systemDefault()).toInstant(), ZoneId.systemDefault());
        events = new ArrayList<>();
        final ApplicationEventPublisher publisher = events::add;
        service = new CostBudgetAlertService(budgetRepository, stateRepository, statusService, metrics, publisher,
                apiKeyService, fixedClock);
        alertLogger = (Logger) LoggerFactory.getLogger(CostBudgetAlertService.class);
        logAppender = new ListAppender<>();
        logAppender.start();
        alertLogger.addAppender(logAppender);
    }

    @AfterEach
    void tearDown() {
        alertLogger.detachAppender(logAppender);
    }

    @Test
    @DisplayName("首次达到 WARNING：CAS 成功 → 事件 + 提示计数 + 结构化日志字段齐全")
    void warningPublishesOnceWithStructuredLog() {
        final CostBudgetEntity budget = budget(1L, true);
        final CostBudgetStatus status = status(budget, CostBudgetLevel.WARNING);
        when(budgetRepository.findAllByOrderByIdAsc()).thenReturn(List.of(budget));
        when(stateRepository.findById(1L)).thenReturn(Optional.of(state(1L, DAY_START, (short)0)));
        when(statusService.calculate(budget, NOW)).thenReturn(status);
        when(stateRepository.advanceAlertedLevel(1L, DAY_START, (short)1, NOW)).thenReturn(1);

        service.evaluateEnabledBudgets();

        verify(metrics).refresh(status);
        verify(metrics).recordThresholdReached(CostBudgetLevel.WARNING);
        verify(metrics).retainOnly(Set.of(1L));
        assertEquals(1, events.size());
        final CostBudgetThresholdReachedEvent event = (CostBudgetThresholdReachedEvent) events.get(0);
        assertEquals(1L, event.budgetId());
        assertEquals(CostBudgetScopeType.GLOBAL, event.scopeType());
        assertEquals("*", event.scopeId());
        assertEquals(CostBudgetPeriod.DAILY, event.period());
        assertEquals("USD", event.currency());
        assertEquals(0, new BigDecimal("100").compareTo(event.limitAmount()));
        assertEquals(0, new BigDecimal("85").compareTo(event.spentAmount()));
        assertEquals(CostBudgetLevel.WARNING, event.level());
        assertEquals(DAY_START, event.windowStart());
        assertEquals(DAY_END, event.windowEnd());
        assertEquals(NOW, event.reachedAt());
        final String message = logAppender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.contains("Cost budget threshold reached"))
                .findFirst().orElse("");
        assertTrue(message.contains("level=WARNING"));
        assertTrue(message.contains("budgetId=1"));
        assertTrue(message.contains("scopeType=GLOBAL"));
        assertTrue(message.contains("currency=USD"));
        assertTrue(message.contains("limit=100"));
        assertTrue(message.contains("spent=85"));
        assertTrue(message.contains("windowStart=2026-12-25T00:00"));
    }

    @Test
    @DisplayName("CAS 受影响行数=0（别的副本已提醒）→ 不发事件、不计阈值告警")
    void losingCasDoesNotPublish() {
        final CostBudgetEntity budget = budget(1L, true);
        final CostBudgetStatus status = status(budget, CostBudgetLevel.WARNING);
        when(budgetRepository.findAllByOrderByIdAsc()).thenReturn(List.of(budget));
        when(stateRepository.findById(1L)).thenReturn(Optional.of(state(1L, DAY_START, (short)0)));
        when(statusService.calculate(budget, NOW)).thenReturn(status);
        when(stateRepository.advanceAlertedLevel(1L, DAY_START, (short)1, NOW)).thenReturn(0);

        service.evaluateEnabledBudgets();

        assertTrue(events.isEmpty());
        verify(metrics, never()).recordThresholdReached(any());
        verify(metrics).refresh(status);
    }

    @Test
    @DisplayName("OK 状态不推进 alerted_level、不发事件")
    void okStatusDoesNotAdvance() {
        final CostBudgetEntity budget = budget(1L, true);
        final CostBudgetStatus status = status(budget, CostBudgetLevel.OK);
        when(budgetRepository.findAllByOrderByIdAsc()).thenReturn(List.of(budget));
        when(stateRepository.findById(1L)).thenReturn(Optional.of(state(1L, DAY_START, (short)0)));
        when(statusService.calculate(budget, NOW)).thenReturn(status);

        service.evaluateEnabledBudgets();

        verify(stateRepository, never()).advanceAlertedLevel(anyLong(), any(), anyShort(), any());
        assertTrue(events.isEmpty());
        verify(metrics).refresh(status);
    }

    @Test
    @DisplayName("从 0 直跳 EXCEEDED：只发 EXCEEDED 一次，不先发 WARNING")
    void directJumpOnlyPublishesExceeded() {
        final CostBudgetEntity budget = budget(2L, true);
        final CostBudgetStatus status = status(budget, CostBudgetLevel.EXCEEDED);
        when(budgetRepository.findAllByOrderByIdAsc()).thenReturn(List.of(budget));
        when(stateRepository.findById(2L)).thenReturn(Optional.of(state(2L, DAY_START, (short)0)));
        when(statusService.calculate(budget, NOW)).thenReturn(status);
        when(stateRepository.advanceAlertedLevel(2L, DAY_START, (short)2, NOW)).thenReturn(1);

        service.evaluateEnabledBudgets();

        assertEquals(1, events.size());
        assertEquals(CostBudgetLevel.EXCEEDED, ((CostBudgetThresholdReachedEvent) events.get(0)).level());
        verify(metrics).recordThresholdReached(CostBudgetLevel.EXCEEDED);
        verify(metrics, never()).recordThresholdReached(CostBudgetLevel.WARNING);
    }

    @Test
    @DisplayName("停用预算不评估、不告警、不注册 Gauge")
    void disabledBudgetIsSkippedAndGaugesRemoved() {
        when(budgetRepository.findAllByOrderByIdAsc()).thenReturn(List.of(budget(3L, false)));

        service.evaluateEnabledBudgets();

        verifyNoInteractions(statusService);
        verify(metrics, never()).refresh(any());
        verify(metrics).retainOnly(Set.of());
        assertTrue(events.isEmpty());
    }

    @Test
    @DisplayName("已删除 API Key 的启用预算：跳过评估、不告警、不保留 Gauge、不创建提醒状态")
    void deletedApiKeyBudgetIsSkipped() {
        final CostBudgetEntity budget = apiKeyBudget(21L, "kid-deleted", true);
        when(budgetRepository.findAllByOrderByIdAsc()).thenReturn(List.of(budget));
        when(apiKeyService.getKeyIdIndex()).thenReturn(Map.of());

        service.evaluateEnabledBudgets();

        verifyNoInteractions(statusService);
        verify(metrics, never()).refresh(any());
        verify(metrics, never()).recordThresholdReached(any());
        verify(metrics).retainOnly(Set.of());
        verify(stateRepository, never()).findById(anyLong());
        verify(stateRepository, never()).insertInitialState(anyLong(), any(), any());
        assertTrue(events.isEmpty());
    }

    @Test
    @DisplayName("Key 仍存在的 API_KEY 预算照常评估（已删 Key 跳过用例的对照）")
    void existingApiKeyBudgetIsEvaluated() {
        final CostBudgetEntity budget = apiKeyBudget(22L, "kid-1", true);
        final CostBudgetStatus status = status(budget, CostBudgetLevel.EXCEEDED);
        when(budgetRepository.findAllByOrderByIdAsc()).thenReturn(List.of(budget));
        when(apiKeyService.getKeyIdIndex()).thenReturn(Map.of("kid-1", "hash-1"));
        when(stateRepository.findById(22L)).thenReturn(Optional.of(state(22L, DAY_START, (short) 0)));
        when(statusService.calculate(budget, NOW)).thenReturn(status);
        when(stateRepository.advanceAlertedLevel(22L, DAY_START, (short) 2, NOW)).thenReturn(1);

        service.evaluateEnabledBudgets();

        verify(metrics).refresh(status);
        verify(metrics).retainOnly(Set.of(22L));
        verify(metrics).recordThresholdReached(CostBudgetLevel.EXCEEDED);
        assertEquals(1, events.size());
        assertEquals(CostBudgetScopeType.API_KEY, ((CostBudgetThresholdReachedEvent) events.get(0)).scopeType());
    }

    @Test
    @DisplayName("窗口切换：旧窗口 high alerted_level 被归零后，新窗口仍会重新提醒")
    void windowRolloverResetsState() {
        final CostBudgetEntity budget = budget(4L, true);
        final CostBudgetStatus status = status(budget, CostBudgetLevel.WARNING);
        final LocalDateTime yesterday = DAY_START.minusDays(1);
        when(budgetRepository.findAllByOrderByIdAsc()).thenReturn(List.of(budget));
        when(stateRepository.findById(4L)).thenReturn(Optional.of(state(4L, yesterday, (short)2)));
        when(stateRepository.resetWindow(4L, DAY_START, NOW)).thenReturn(1);
        when(statusService.calculate(budget, NOW)).thenReturn(status);
        when(stateRepository.advanceAlertedLevel(4L, DAY_START, (short)1, NOW)).thenReturn(1);

        service.evaluateEnabledBudgets();

        verify(stateRepository).resetWindow(4L, DAY_START, NOW);
        assertEquals(1, events.size());
        verify(metrics).recordThresholdReached(CostBudgetLevel.WARNING);
    }

    @Test
    @DisplayName("首次评估：没有 state 行时原子 INSERT budget_id/window_start/alerted_level=0/updated_at")
    void missingStateRowIsInserted() {
        final CostBudgetEntity budget = budget(5L, true);
        final CostBudgetStatus status = status(budget, CostBudgetLevel.WARNING);
        when(budgetRepository.findAllByOrderByIdAsc()).thenReturn(List.of(budget));
        when(stateRepository.findById(5L)).thenReturn(Optional.empty());
        when(stateRepository.insertInitialState(5L, DAY_START, NOW)).thenReturn(1);
        when(statusService.calculate(budget, NOW)).thenReturn(status);
        when(stateRepository.advanceAlertedLevel(5L, DAY_START, (short)1, NOW)).thenReturn(1);

        service.evaluateEnabledBudgets();

        verify(stateRepository).insertInitialState(5L, DAY_START, NOW);
        verify(stateRepository, never()).saveAndFlush(any(CostBudgetStateEntity.class));
        assertEquals(1, events.size());
    }

    @Test
    @DisplayName("首次插入并发撞唯一键（DataIntegrityViolationException）被容错，继续跑 CAS")
    void initialStateInsertRaceIsTolerated() {
        final CostBudgetEntity budget = budget(6L, true);
        final CostBudgetStatus status = status(budget, CostBudgetLevel.WARNING);
        when(budgetRepository.findAllByOrderByIdAsc()).thenReturn(List.of(budget));
        when(stateRepository.findById(6L)).thenReturn(Optional.empty());
        when(stateRepository.insertInitialState(6L, DAY_START, NOW))
                .thenThrow(new DataIntegrityViolationException("state exists"));
        when(stateRepository.existsById(6L)).thenReturn(true);
        when(statusService.calculate(budget, NOW)).thenReturn(status);
        when(stateRepository.advanceAlertedLevel(6L, DAY_START, (short)1, NOW)).thenReturn(1);

        service.evaluateEnabledBudgets();

        assertEquals(1, events.size());
    }

    @Test
    @DisplayName("首次 INSERT 失败且库中仍无行：异常向上抛出，不推进状态、不发事件")
    void initialStateInsertFailureWithoutExistingRowIsNotSwallowed() {
        final CostBudgetEntity budget = budget(61L, true);
        when(budgetRepository.findAllByOrderByIdAsc()).thenReturn(List.of(budget));
        when(stateRepository.findById(61L)).thenReturn(Optional.empty());
        when(stateRepository.insertInitialState(61L, DAY_START, NOW))
                .thenThrow(new DataIntegrityViolationException("insert failed"));
        when(stateRepository.existsById(61L)).thenReturn(false);

        service.evaluateEnabledBudgets();

        verify(stateRepository, never()).advanceAlertedLevel(anyLong(), any(), anyShort(), any());
        verify(metrics, never()).recordThresholdReached(any());
        assertTrue(events.isEmpty());
    }

    @Test
    @DisplayName("单个预算评估异常不影响其它预算，活跃 Gauge 集合保留失败的启用预算")
    void evaluationFailureDoesNotStopOtherBudgets() {
        final CostBudgetEntity failing = budget(7L, true);
        final CostBudgetEntity healthy = budget(8L, true);
        final CostBudgetStatus healthyStatus = status(healthy, CostBudgetLevel.OK);
        when(budgetRepository.findAllByOrderByIdAsc()).thenReturn(List.of(failing, healthy));
        when(stateRepository.findById(7L)).thenReturn(Optional.of(state(7L, DAY_START, (short)0)));
        when(stateRepository.findById(8L)).thenReturn(Optional.of(state(8L, DAY_START, (short)0)));
        when(statusService.calculate(failing, NOW)).thenThrow(new IllegalStateException("db hiccup"));
        when(statusService.calculate(healthy, NOW)).thenReturn(healthyStatus);

        service.evaluateEnabledBudgets();

        verify(metrics).refresh(healthyStatus);
        verify(metrics).retainOnly(Set.of(7L, 8L));
        assertTrue(events.isEmpty());
    }

    @Test
    @DisplayName("调度声明：fixedDelay=60000ms，挂在阻塞调度器 blockingSchedulerTaskExecutor")
    void schedulerAnnotationIsSixtySecondsOnBlockingScheduler() throws Exception {
        final Method method = CostBudgetAlertService.class.getMethod("evaluateEnabledBudgets");
        final Scheduled scheduled = method.getAnnotation(Scheduled.class);
        assertNotNull(scheduled);
        assertEquals(60_000L, scheduled.fixedDelay());
        assertEquals(SchedulerConfig.BLOCKING_SCHEDULER_BEAN_NAME, scheduled.scheduler());
    }

    private static CostBudgetEntity budget(final Long id, final boolean enabled) {
        return budget(id, "GLOBAL", "*", enabled);
    }

    private static CostBudgetEntity apiKeyBudget(final Long id, final String scopeId, final boolean enabled) {
        return budget(id, "API_KEY", scopeId, enabled);
    }

    private static CostBudgetEntity budget(final Long id, final String scopeType, final String scopeId,
                                           final boolean enabled) {
        return CostBudgetEntity.builder()
                .id(id)
                .scopeType(scopeType)
                .scopeId(scopeId)
                .period("DAILY")
                .currency("USD")
                .limitAmount(new BigDecimal("100"))
                .enabled(enabled)
                .build();
    }

    private static CostBudgetStateEntity state(final Long budgetId, final LocalDateTime windowStart, final short level) {
        return CostBudgetStateEntity.builder()
                .budgetId(budgetId)
                .windowStart(windowStart)
                .alertedLevel(level)
                .updatedAt(windowStart)
                .build();
    }

    private static CostBudgetStatus status(final CostBudgetEntity budget, final CostBudgetLevel level) {
        final BigDecimal spent = switch (level) {
            case OK -> new BigDecimal("10");
            case WARNING -> new BigDecimal("85");
            case EXCEEDED -> new BigDecimal("120");
        };
        final BigDecimal limit = budget.getLimitAmount();
        final BigDecimal ratio = spent.divide(limit, 6, java.math.RoundingMode.HALF_UP);
        return new CostBudgetStatus(budget.getId(), CostBudgetScopeType.valueOf(budget.getScopeType()),
                budget.getScopeId(), CostBudgetPeriod.DAILY, "USD",
                limit, spent, limit.subtract(spent).max(BigDecimal.ZERO), ratio, level, true,
                DAY_START, DAY_END, NOW);
    }
}
