package org.unreal.modelrouter.auth.security.quota.budget;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.unreal.modelrouter.ModelRouterApplication;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetEntity;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetStateEntity;
import org.unreal.modelrouter.persistence.jpa.entity.TokenUsageEntity;
import org.unreal.modelrouter.persistence.jpa.repository.CostBudgetRepository;
import org.unreal.modelrouter.persistence.jpa.repository.CostBudgetStateRepository;
import org.unreal.modelrouter.persistence.jpa.repository.TokenUsageRepository;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * issue #2076：成本预算写方法必须通过真实 Spring 事务代理执行，保证两张表的写入原子性，
 * 且 Gauge 只在事务提交后移除。测试方法本身不包事务（{@code NOT_SUPPORTED}），
 * 让每次 service 调用自行开启并提交/回滚事务，避免测试级事务掩盖边界问题。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@ContextConfiguration(classes = ModelRouterApplication.class)
@Import(CostBudgetService.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@DisplayName("B2 成本预算写事务：更新/删除失败整体回滚，提交后才移除 Gauge（#2076）")
class CostBudgetServiceTransactionIntegrationTest {

    @Autowired
    private CostBudgetService service;

    @MockitoSpyBean
    private CostBudgetRepository budgetRepository;

    @MockitoSpyBean
    private CostBudgetStateRepository stateRepository;

    @Autowired
    private TokenUsageRepository tokenUsageRepository;

    @MockitoBean
    private ApiKeyService apiKeyService;

    @MockitoBean
    private CostBudgetMetrics metrics;

    @BeforeEach
    void cleanUp() {
        stateRepository.deleteAllInBatch();
        budgetRepository.deleteAllInBatch();
        tokenUsageRepository.deleteAllInBatch();
    }

    @Test
    @DisplayName("改币种时 state 删除失败：预算仍为 USD、state=2 保留、Gauge 未移除；重试后状态清空且 CNY 告警可触发")
    void updateRollsBackWhenStateCleanupFails_thenRetrySucceedsAndAlertFires() {
        final CostBudgetEntity budget = budgetRepository.saveAndFlush(newBudget("USD"));
        final Long budgetId = budget.getId();
        stateRepository.saveAndFlush(CostBudgetStateEntity.builder()
                .budgetId(budgetId)
                .windowStart(LocalDate.now().atStartOfDay())
                .alertedLevel((short) 2)
                .updatedAt(LocalDateTime.now())
                .build());
        final AtomicInteger deleteAttempts = new AtomicInteger();
        doAnswer(invocation -> {
            if (deleteAttempts.getAndIncrement() == 0) {
                throw new DataAccessResourceFailureException("simulated state delete failure");
            }
            final CostBudgetStateEntity state = stateRepository.findById(budgetId).orElse(null);
            if (state != null) {
                stateRepository.delete(state);
            }
            return null;
        }).when(stateRepository).deleteById(budgetId);

        final DataAccessResourceFailureException failure = assertThrows(DataAccessResourceFailureException.class,
                () -> service.update(budgetId, currency("CNY")));

        assertEquals("simulated state delete failure", failure.getMessage());
        assertEquals("USD", budgetRepository.findById(budgetId).orElseThrow().getCurrency());
        assertEquals(0, new BigDecimal("100")
                        .compareTo(budgetRepository.findById(budgetId).orElseThrow().getLimitAmount()),
                "回滚后限额必须仍是旧值");
        assertEquals((short) 2, stateRepository.findById(budgetId).orElseThrow().getAlertedLevel(),
                "state 行必须随预算更新一起回滚，仍是旧的 EXCEEDED 状态");
        verify(metrics, never()).removeBudget(budgetId);

        final CostBudgetView updated = service.update(budgetId, currency("CNY"));

        assertEquals("CNY", updated.currency());
        assertEquals("CNY", budgetRepository.findById(budgetId).orElseThrow().getCurrency());
        assertTrue(stateRepository.findById(budgetId).isEmpty(), "重试成功提交后旧提醒状态被清理");
        verify(metrics).removeBudget(budgetId);

        tokenUsageRepository.saveAndFlush(TokenUsageEntity.builder()
                .serviceType("CHAT")
                .modelName("gpt-4o")
                .totalTokens(100L)
                .costAmount(new BigDecimal("100.00"))
                .costCurrency("CNY")
                .occurredAt(LocalDate.now().atStartOfDay().plusSeconds(1))
                .build());
        final List<Object> events = new ArrayList<>();
        final Clock clock = Clock.systemDefaultZone();
        final CostBudgetStatusService statusService = new CostBudgetStatusService(
                budgetRepository, tokenUsageRepository, clock);
        final CostBudgetAlertService alertService = new CostBudgetAlertService(
                budgetRepository, stateRepository, statusService, metrics, events::add, apiKeyService, clock);

        alertService.evaluateEnabledBudgets();

        assertEquals(1, events.size(), "旧 state 未残留在 CNY 预算上，重试成功后应能重新触发 EXCEEDED 告警");
        final CostBudgetThresholdReachedEvent event = (CostBudgetThresholdReachedEvent) events.get(0);
        assertEquals(budgetId, event.budgetId());
        assertEquals(CostBudgetLevel.EXCEEDED, event.level());
        assertEquals("CNY", event.currency());
    }

    @Test
    @DisplayName("删除时预算删除失败：已执行的 state 删除也随事务回滚，Gauge 未移除")
    void deleteRollsBackWhenBudgetDeleteFails() {
        final CostBudgetEntity budget = budgetRepository.saveAndFlush(newBudget("USD"));
        final Long budgetId = budget.getId();
        stateRepository.saveAndFlush(CostBudgetStateEntity.builder()
                .budgetId(budgetId)
                .windowStart(LocalDate.now().atStartOfDay())
                .alertedLevel((short) 2)
                .updatedAt(LocalDateTime.now())
                .build());
        doThrow(new DataAccessResourceFailureException("simulated budget delete failure"))
                .when(budgetRepository).delete(any(CostBudgetEntity.class));

        assertThrows(DataAccessResourceFailureException.class, () -> service.delete(budgetId));

        assertTrue(budgetRepository.findById(budgetId).isPresent(), "预算仍存在");
        final CostBudgetStateEntity state = stateRepository.findById(budgetId).orElseThrow();
        assertEquals((short) 2, state.getAlertedLevel(), "先执行的 state 删除必须随预算删除失败一起回滚");
        verify(metrics, never()).removeBudget(budgetId);
    }

    private static CostBudgetRequest currency(final String currency) {
        return new CostBudgetRequest(null, null, null, currency, null, null);
    }

    private static CostBudgetEntity newBudget(final String currency) {
        return CostBudgetEntity.builder()
                .scopeType("GLOBAL")
                .scopeId("*")
                .period("DAILY")
                .currency(currency)
                .limitAmount(new BigDecimal("100"))
                .enabled(true)
                .build();
    }
}
