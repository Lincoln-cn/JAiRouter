package org.unreal.modelrouter.persistence.jpa.repository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.unreal.modelrouter.ModelRouterApplication;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetEntity;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetStateEntity;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 成本预算两张新表的映射与唯一约束（v3.11 B1）。
 *
 * <p>锁定：主键/timestamps 自动填充、enabled 默认 true、同一（范围 × 对象 × 周期 × 币种）
 * 不能重复、不同币种/周期可共存；状态表 {@code budget_id} 手工赋值、{@code alerted_level} 默认 0。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@ContextConfiguration(classes = ModelRouterApplication.class)
@DisplayName("成本预算实体 ↔ H2 映射与唯一约束")
class CostBudgetRepositoryTest {

    @Autowired
    private CostBudgetRepository budgetRepository;

    @Autowired
    private CostBudgetStateRepository stateRepository;

    @BeforeEach
    void setUp() {
        stateRepository.deleteAllInBatch();
        budgetRepository.deleteAllInBatch();
    }

    private static CostBudgetEntity.CostBudgetEntityBuilder globalDailyUsd() {
        return CostBudgetEntity.builder()
                .scopeType("GLOBAL")
                .scopeId("*")
                .period("DAILY")
                .currency("USD")
                .limitAmount(new BigDecimal("100.00000000"));
    }

    @Test
    @DisplayName("保存后主键/timestamps 自动填充，enabled 默认 true；可按唯一键与启用状态查询")
    void saveFillsIdentityTimestampsAndDefaults() {
        final CostBudgetEntity saved = budgetRepository.saveAndFlush(globalDailyUsd().build());

        assertNotNull(saved.getId(), "IDENTITY 主键应回填");
        assertNotNull(saved.getCreatedAt(), "created_at 自动填充");
        assertNotNull(saved.getUpdatedAt(), "updated_at 自动填充");
        assertTrue(saved.isEnabled(), "enabled 默认 true");
        assertEquals(0, new BigDecimal("100.00000000").compareTo(saved.getLimitAmount()));

        assertTrue(budgetRepository.findByScopeTypeAndScopeIdAndPeriodAndCurrency(
                "GLOBAL", "*", "DAILY", "USD").isPresent());
        assertTrue(budgetRepository.existsByScopeTypeAndScopeIdAndPeriodAndCurrency(
                "GLOBAL", "*", "DAILY", "USD"));
        assertFalse(budgetRepository.existsByScopeTypeAndScopeIdAndPeriodAndCurrency(
                "GLOBAL", "*", "DAILY", "CNY"));
        assertEquals(List.of(saved.getId()),
                budgetRepository.findByEnabledTrueOrderByIdAsc().stream().map(CostBudgetEntity::getId).toList());
    }

    @Test
    @DisplayName("findByEnabledTrueOrderByIdAsc 排除停用的预算并保持 id 升序")
    void enabledFilterAndOrdering() {
        final CostBudgetEntity first = budgetRepository.saveAndFlush(globalDailyUsd().build());
        final CostBudgetEntity disabled = budgetRepository.saveAndFlush(globalDailyUsd()
                .period("MONTHLY").enabled(false).build());
        final CostBudgetEntity third = budgetRepository.saveAndFlush(globalDailyUsd()
                .currency("CNY").limitAmount(new BigDecimal("500")).build());

        assertEquals(List.of(first.getId(), third.getId()),
                budgetRepository.findByEnabledTrueOrderByIdAsc().stream().map(CostBudgetEntity::getId).toList(),
                "停用的 " + disabled.getId() + " 不应出现，启用项按 id 升序");
    }

    @Test
    @DisplayName("同一（范围 × 对象 × 周期 × 币种）重复插入被数据库唯一约束拒绝")
    void duplicateScopePeriodCurrencyRejected() {
        budgetRepository.saveAndFlush(globalDailyUsd().build());

        final CostBudgetEntity duplicate = globalDailyUsd()
                .limitAmount(new BigDecimal("200.00000000"))
                .build();
        assertThrows(DataIntegrityViolationException.class,
                () -> budgetRepository.saveAndFlush(duplicate),
                "uk_cost_budget_scope 必须拦住重复预算");
    }

    @Test
    @DisplayName("不同币种、不同周期、不同对象可共存；API_KEY 维度独立于 GLOBAL")
    void distinctDimensionsCanCoexist() {
        budgetRepository.saveAndFlush(globalDailyUsd().build());
        budgetRepository.saveAndFlush(globalDailyUsd().currency("CNY").build());
        budgetRepository.saveAndFlush(globalDailyUsd().period("MONTHLY").build());
        budgetRepository.saveAndFlush(globalDailyUsd()
                .scopeType("API_KEY").scopeId("key-a").build());
        budgetRepository.saveAndFlush(globalDailyUsd()
                .scopeType("API_KEY").scopeId("key-b").build());

        assertEquals(5, budgetRepository.count());
        assertTrue(budgetRepository.findByScopeTypeAndScopeIdAndPeriodAndCurrency(
                "API_KEY", "key-a", "DAILY", "USD").isPresent());
    }

    @Test
    @DisplayName("状态表：budget_id 手工赋值、alerted_level 默认 0、字段可读回")
    void stateEntityRoundTrips() {
        final CostBudgetEntity budget = budgetRepository.saveAndFlush(globalDailyUsd().build());
        final LocalDateTime windowStart = LocalDateTime.of(2026, 12, 25, 0, 0);
        final LocalDateTime updatedAt = LocalDateTime.of(2026, 12, 25, 8, 30);

        stateRepository.saveAndFlush(CostBudgetStateEntity.builder()
                .budgetId(budget.getId())
                .windowStart(windowStart)
                .updatedAt(updatedAt)
                .build());

        final CostBudgetStateEntity loaded = stateRepository.findById(budget.getId()).orElseThrow();
        assertEquals(windowStart, loaded.getWindowStart());
        assertEquals((short) 0, loaded.getAlertedLevel(), "alerted_level 默认 0");
        assertEquals(updatedAt, loaded.getUpdatedAt());

        loaded.setAlertedLevel((short) 2);
        loaded.setUpdatedAt(updatedAt.plusMinutes(5));
        stateRepository.saveAndFlush(loaded);
        assertEquals((short) 2, stateRepository.findById(budget.getId()).orElseThrow().getAlertedLevel());
    }
}
