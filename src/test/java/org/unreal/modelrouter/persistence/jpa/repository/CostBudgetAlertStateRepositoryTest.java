package org.unreal.modelrouter.persistence.jpa.repository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.unreal.modelrouter.ModelRouterApplication;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetStateEntity;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@ContextConfiguration(classes = ModelRouterApplication.class)
class CostBudgetAlertStateRepositoryTest {

    private static final LocalDateTime WS = LocalDateTime.of(2026, 12, 25, 0, 0);
    private static final LocalDateTime NEXT_WS = LocalDateTime.of(2026, 12, 26, 0, 0);
    private static final LocalDateTime T1 = LocalDateTime.of(2026, 12, 25, 10, 0);
    private static final LocalDateTime T2 = LocalDateTime.of(2026, 12, 25, 10, 5);

    @Autowired
    private CostBudgetStateRepository repository;

    @BeforeEach
    void clean() {
        repository.deleteAll();
    }

    @Test
    @DisplayName("插入并读取状态行：budget_id 手工主键、window_start/alerted_level/updated_at 原样往返")
    void insertAndRead() {
        repository.saveAndFlush(CostBudgetStateEntity.builder()
                .budgetId(1L).windowStart(WS).alertedLevel((short) 0).updatedAt(T1).build());

        final CostBudgetStateEntity loaded = repository.findById(1L).orElseThrow();
        assertEquals(WS, loaded.getWindowStart());
        assertEquals((short) 0, loaded.getAlertedLevel());
        assertEquals(T1, loaded.getUpdatedAt());
    }

    @Test
    @DisplayName("advanceAlertedLevel：仅同级窗口且旧 level < 新 level 才更新一行，否则影响 0 行")
    void advanceAlertedLevelOnlyWhenHigher() {
        repository.saveAndFlush(CostBudgetStateEntity.builder()
                .budgetId(1L).windowStart(WS).alertedLevel((short) 0).updatedAt(T1).build());

        assertEquals(1, repository.advanceAlertedLevel(1L, WS, (short) 1, T2));
        assertEquals((short) 1, repository.findById(1L).orElseThrow().getAlertedLevel());
        assertEquals(T2, repository.findById(1L).orElseThrow().getUpdatedAt());

        assertEquals(0, repository.advanceAlertedLevel(1L, WS, (short) 1, T2));
        assertEquals(0, repository.advanceAlertedLevel(1L, WS, (short) 0, T2));
        assertEquals(0, repository.advanceAlertedLevel(1L, NEXT_WS, (short) 2, T2));

        assertEquals(1, repository.advanceAlertedLevel(1L, WS, (short) 2, T2));
        assertEquals((short) 2, repository.findById(1L).orElseThrow().getAlertedLevel());
        assertEquals(0, repository.advanceAlertedLevel(1L, WS, (short) 2, T2));
        assertEquals(0, repository.advanceAlertedLevel(1L, WS, (short) 1, T2));
    }

    @Test
    @DisplayName("resetWindow：仅当库中 window_start 与目标不同才更新为 0 级 + 新窗口 + now")
    void resetOnlyOnDifferentWindow() {
        repository.saveAndFlush(CostBudgetStateEntity.builder()
                .budgetId(1L).windowStart(WS).alertedLevel((short) 2).updatedAt(T1).build());

        assertEquals(1, repository.resetWindow(1L, NEXT_WS, T2));
        final CostBudgetStateEntity reset = repository.findById(1L).orElseThrow();
        assertEquals(NEXT_WS, reset.getWindowStart());
        assertEquals((short) 0, reset.getAlertedLevel());
        assertEquals(T2, reset.getUpdatedAt());

        assertEquals(0, repository.resetWindow(1L, NEXT_WS, T2.plusMinutes(1)));
        assertEquals(T2, repository.findById(1L).orElseThrow().getUpdatedAt());
    }

    @Test
    @DisplayName("状态行互不串扰：推进/重置只影响指定 budget_id")
    void stateRowsAreIsolatedByBudgetId() {
        repository.saveAndFlush(CostBudgetStateEntity.builder()
                .budgetId(1L).windowStart(WS).alertedLevel((short) 0).updatedAt(T1).build());
        repository.saveAndFlush(CostBudgetStateEntity.builder()
                .budgetId(2L).windowStart(WS).alertedLevel((short) 2).updatedAt(T1).build());

        assertEquals(1, repository.advanceAlertedLevel(1L, WS, (short) 1, T2));
        assertEquals(1, repository.resetWindow(1L, NEXT_WS, T2));
        assertEquals(NEXT_WS, repository.findById(1L).orElseThrow().getWindowStart());
        assertEquals((short) 0, repository.findById(1L).orElseThrow().getAlertedLevel());
        assertEquals(WS, repository.findById(2L).orElseThrow().getWindowStart(), "另一个预算的窗口不被重置");
        assertEquals(T1, repository.findById(2L).orElseThrow().getUpdatedAt(), "另一个预算的更新时间不改动");
        assertEquals(0, repository.advanceAlertedLevel(2L, WS, (short) 2, T2));
        assertTrue(repository.existsById(2L));
        assertEquals((short) 2, repository.findById(2L).orElseThrow().getAlertedLevel());
    }
}
