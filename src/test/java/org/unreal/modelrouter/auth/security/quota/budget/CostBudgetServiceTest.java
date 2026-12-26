package org.unreal.modelrouter.auth.security.quota.budget;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;
import org.unreal.modelrouter.persistence.jpa.entity.CostBudgetEntity;
import org.unreal.modelrouter.persistence.jpa.repository.CostBudgetRepository;
import org.unreal.modelrouter.persistence.jpa.repository.CostBudgetStateRepository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("B2 成本预算配置服务：校验、归一、唯一键与状态清理（#2057）")
class CostBudgetServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 25, 10, 0);

    @Mock
    private CostBudgetRepository budgetRepository;

    @Mock
    private CostBudgetStateRepository stateRepository;

    @Mock
    private ApiKeyService apiKeyService;

    private CostBudgetMetrics metrics;

    private CostBudgetService service;

    @BeforeEach
    void setUp() {
        metrics = mock(CostBudgetMetrics.class);
        lenient().when(budgetRepository.saveAndFlush(any(CostBudgetEntity.class))).thenAnswer(invocation -> {
            final CostBudgetEntity entity = invocation.getArgument(0);
            if (entity.getId() == null) {
                entity.setId(1L);
            }
            entity.setCreatedAt(NOW);
            entity.setUpdatedAt(NOW);
            return entity;
        });
        lenient().when(apiKeyService.getKeyIdIndex()).thenReturn(Map.of("kid-1", "hash-1"));
        lenient().when(budgetRepository.existsByScopeTypeAndScopeIdAndPeriodAndCurrency(any(), any(), any(), any()))
                .thenReturn(false);
        lenient().when(budgetRepository.findByScopeTypeAndScopeIdAndPeriodAndCurrency(any(), any(), any(), any()))
                .thenReturn(Optional.empty());
        service = new CostBudgetService(budgetRepository, stateRepository, apiKeyService, metrics);
    }

    @Test
    @DisplayName("创建 GLOBAL 预算：scopeId 归一为 *、币种去空白转大写、enabled 缺省 true")
    void createGlobalNormalizesScopeAndDefaultsEnabled() {
        final CostBudgetView view = service.create(new CostBudgetRequest(
                CostBudgetScopeType.GLOBAL, "ignored", CostBudgetPeriod.MONTHLY, " usd ",
                new BigDecimal("100.50"), null));

        assertEquals(1L, view.id());
        assertEquals(CostBudgetScopeType.GLOBAL, view.scopeType());
        assertEquals("*", view.scopeId());
        assertEquals(CostBudgetPeriod.MONTHLY, view.period());
        assertEquals("USD", view.currency());
        assertEquals(new BigDecimal("100.50"), view.limitAmount());
        assertTrue(view.enabled());
        verify(budgetRepository).existsByScopeTypeAndScopeIdAndPeriodAndCurrency(
                "GLOBAL", "*", "MONTHLY", "USD");
        verify(budgetRepository).saveAndFlush(any(CostBudgetEntity.class));
    }

    @Test
    @DisplayName("创建 API_KEY 预算：scopeId 去空白、enabled=false 原样保留")
    void createApiKeyBudgetTrimsScopeId() {
        final CostBudgetView view = service.create(new CostBudgetRequest(
                CostBudgetScopeType.API_KEY, "  kid-1  ", CostBudgetPeriod.DAILY, "CNY",
                new BigDecimal("20"), Boolean.FALSE));

        assertEquals(CostBudgetScopeType.API_KEY, view.scopeType());
        assertEquals("kid-1", view.scopeId());
        assertFalse(view.enabled());
    }

    @Test
    @DisplayName("币种不在白名单或为空 → 校验错误")
    void createRejectsUnsupportedCurrency() {
        final CostBudgetException unsupported = assertThrows(CostBudgetException.class, () ->
                service.create(new CostBudgetRequest(CostBudgetScopeType.GLOBAL, null, CostBudgetPeriod.DAILY,
                        "AUD", BigDecimal.TEN, null)));
        assertEquals(CostBudgetException.Kind.VALIDATION, unsupported.getKind());

        final CostBudgetException blank = assertThrows(CostBudgetException.class, () ->
                service.create(new CostBudgetRequest(CostBudgetScopeType.GLOBAL, null, CostBudgetPeriod.DAILY,
                        "  ", BigDecimal.TEN, null)));
        assertEquals(CostBudgetException.Kind.VALIDATION, blank.getKind());
        verify(budgetRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("金额必须 > 0、最多 8 位小数、不超过 DECIMAL(18,8)")
    void createRejectsInvalidAmount() {
        for (final String raw : List.of("0", "-1", "0.000000001", "10000000000", "1.123456789")) {
            final CostBudgetException ex = assertThrows(CostBudgetException.class, () ->
                    service.create(new CostBudgetRequest(CostBudgetScopeType.GLOBAL, null, CostBudgetPeriod.DAILY,
                            "USD", new BigDecimal(raw), null)), "amount=" + raw);
            assertEquals(CostBudgetException.Kind.VALIDATION, ex.getKind(), "amount=" + raw);
        }
        final CostBudgetException nullAmount = assertThrows(CostBudgetException.class, () ->
                service.create(new CostBudgetRequest(CostBudgetScopeType.GLOBAL, null, CostBudgetPeriod.DAILY,
                        "USD", null, null)));
        assertEquals(CostBudgetException.Kind.VALIDATION, nullAmount.getKind());
    }

    @Test
    @DisplayName("缺 scopeType / period → 校验错误；API_KEY 缺 scopeId 或指向未知 Key → 校验错误")
    void createRequiresScopeAndExistingApiKey() {
        final CostBudgetException noScope = assertThrows(CostBudgetException.class, () ->
                service.create(new CostBudgetRequest(null, null, CostBudgetPeriod.DAILY, "USD", BigDecimal.ONE, null)));
        assertEquals(CostBudgetException.Kind.VALIDATION, noScope.getKind());

        final CostBudgetException noPeriod = assertThrows(CostBudgetException.class, () ->
                service.create(new CostBudgetRequest(CostBudgetScopeType.GLOBAL, null, null, "USD", BigDecimal.ONE, null)));
        assertEquals(CostBudgetException.Kind.VALIDATION, noPeriod.getKind());

        final CostBudgetException noApiKey = assertThrows(CostBudgetException.class, () ->
                service.create(new CostBudgetRequest(CostBudgetScopeType.API_KEY, "  ", CostBudgetPeriod.DAILY,
                        "USD", BigDecimal.ONE, null)));
        assertEquals(CostBudgetException.Kind.VALIDATION, noApiKey.getKind());

        final CostBudgetException unknownApiKey = assertThrows(CostBudgetException.class, () ->
                service.create(new CostBudgetRequest(CostBudgetScopeType.API_KEY, "kid-unknown", CostBudgetPeriod.DAILY,
                        "USD", BigDecimal.ONE, null)));
        assertEquals(CostBudgetException.Kind.VALIDATION, unknownApiKey.getKind());
        verify(budgetRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("同一 范围×周期×币种 已存在 → 冲突；并发下唯一约束兜底也映射为冲突")
    void createRejectsDuplicate() {
        final CostBudgetRequest request = new CostBudgetRequest(CostBudgetScopeType.GLOBAL, null,
                CostBudgetPeriod.DAILY, "USD", BigDecimal.TEN, null);
        when(budgetRepository.existsByScopeTypeAndScopeIdAndPeriodAndCurrency("GLOBAL", "*", "DAILY", "USD"))
                .thenReturn(true);

        final CostBudgetException duplicate = assertThrows(CostBudgetException.class, () -> service.create(request));
        assertEquals(CostBudgetException.Kind.CONFLICT, duplicate.getKind());
        verify(budgetRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("并发唯一约束异常（save 抛 DataIntegrityViolationException）→ 冲突 409 语义")
    void createTranslatesUniqueConstraintViolation() {
        when(budgetRepository.saveAndFlush(any(CostBudgetEntity.class)))
                .thenThrow(new DataIntegrityViolationException("uk_cost_budget_scope"));

        final CostBudgetException ex = assertThrows(CostBudgetException.class, () ->
                service.create(new CostBudgetRequest(CostBudgetScopeType.GLOBAL, null, CostBudgetPeriod.DAILY,
                        "USD", BigDecimal.TEN, null)));
        assertEquals(CostBudgetException.Kind.CONFLICT, ex.getKind());
    }

    @Test
    @DisplayName("更新保存时唯一约束异常 → 冲突 409，且不清提醒状态、不提前移除 Gauge")
    void updateTranslatesUniqueViolationFromSaveOnly() {
        final CostBudgetEntity existing = entity(5L, "GLOBAL", "*", "DAILY", "USD", "100", true);
        when(budgetRepository.findById(5L)).thenReturn(Optional.of(existing));
        when(budgetRepository.findByScopeTypeAndScopeIdAndPeriodAndCurrency("GLOBAL", "*", "MONTHLY", "USD"))
                .thenReturn(Optional.empty());
        when(budgetRepository.saveAndFlush(existing))
                .thenThrow(new DataIntegrityViolationException("uk_cost_budget_scope"));

        final CostBudgetException ex = assertThrows(CostBudgetException.class, () ->
                service.update(5L, new CostBudgetRequest(null, null, CostBudgetPeriod.MONTHLY, null, null, null)));

        assertEquals(CostBudgetException.Kind.CONFLICT, ex.getKind());
        verify(stateRepository, never()).deleteById(5L);
        verify(metrics, never()).removeBudget(5L);
    }

    @Test
    @DisplayName("更新清理提醒状态失败 → 原始数据访问异常透传，不误报 409，也不移除 Gauge")
    void updateDoesNotTranslateStateCleanupFailureToConflict() {
        final CostBudgetEntity existing = entity(5L, "GLOBAL", "*", "DAILY", "USD", "100", true);
        when(budgetRepository.findById(5L)).thenReturn(Optional.of(existing));
        doThrow(new DataAccessResourceFailureException("simulated state delete failure"))
                .when(stateRepository).deleteById(5L);

        final DataAccessResourceFailureException ex = assertThrows(DataAccessResourceFailureException.class, () ->
                service.update(5L, new CostBudgetRequest(null, null, null, "CNY", null, null)));

        assertEquals("simulated state delete failure", ex.getMessage());
        verify(metrics, never()).removeBudget(5L);
    }

    @Test
    @DisplayName("删除预算失败 → Gauge 不在事务提交前移除")
    void deleteDoesNotRemoveMetricsWhenBudgetDeleteFails() {
        final CostBudgetEntity existing = entity(5L, "GLOBAL", "*", "DAILY", "USD", "100", true);
        when(budgetRepository.findById(5L)).thenReturn(Optional.of(existing));
        doThrow(new DataAccessResourceFailureException("simulated budget delete failure"))
                .when(budgetRepository).delete(existing);

        assertThrows(DataAccessResourceFailureException.class, () -> service.delete(5L));

        verify(stateRepository).deleteById(5L);
        verify(metrics, never()).removeBudget(5L);
    }

    @Test
    @DisplayName("列表按 scopeType / scopeId / period / currency / enabled 过滤，币种去空白归一")
    void listFilters() {
        final CostBudgetEntity globalUsd = entity(1L, "GLOBAL", "*", "DAILY", "USD", "100", true);
        final CostBudgetEntity apiKeyUsd = entity(2L, "API_KEY", "kid-1", "DAILY", "USD", "50", true);
        final CostBudgetEntity globalUsdDisabled = entity(3L, "GLOBAL", "*", "DAILY", "USD", "20", false);
        when(budgetRepository.findAllByOrderByIdAsc()).thenReturn(List.of(globalUsd, apiKeyUsd, globalUsdDisabled));

        final List<CostBudgetView> result = service.list(CostBudgetScopeType.GLOBAL, null, null, " usd ", Boolean.TRUE);

        assertEquals(1, result.size());
        assertEquals(1L, result.get(0).id());
    }

    @Test
    @DisplayName("更新支持部分字段：只改 limitAmount 与 enabled，其余保持")
    void updateAllowsPartial() {
        final CostBudgetEntity existing = entity(5L, "GLOBAL", "*", "DAILY", "USD", "100", true);
        when(budgetRepository.findById(5L)).thenReturn(Optional.of(existing));

        final CostBudgetView view = service.update(5L, new CostBudgetRequest(
                null, null, null, null, new BigDecimal("250.00"), Boolean.FALSE));

        assertEquals(new BigDecimal("250.00"), view.limitAmount());
        assertFalse(view.enabled());
        assertEquals(CostBudgetScopeType.GLOBAL, view.scopeType());
        assertEquals(CostBudgetPeriod.DAILY, view.period());
        assertEquals("USD", view.currency());
        verify(budgetRepository).saveAndFlush(existing);
        verify(metrics).removeBudget(5L);
        verify(stateRepository, never()).deleteById(5L);
    }

    @Test
    @DisplayName("更新把范围/周期/币种改掉：清理旧 alerted 状态与旧 Gauge，并校验新组合")
    void updateResetsStateWhenWindowDimensionChanges() {
        final CostBudgetEntity existing = entity(5L, "API_KEY", "kid-1", "DAILY", "USD", "100", true);
        when(budgetRepository.findById(5L)).thenReturn(Optional.of(existing));

        final CostBudgetView view = service.update(5L, new CostBudgetRequest(
                CostBudgetScopeType.GLOBAL, null, CostBudgetPeriod.MONTHLY, "cny", new BigDecimal("200"), null));

        assertEquals(CostBudgetScopeType.GLOBAL, view.scopeType());
        assertEquals("*", view.scopeId());
        assertEquals(CostBudgetPeriod.MONTHLY, view.period());
        assertEquals("CNY", view.currency());
        verify(stateRepository).deleteById(5L);
        verify(metrics).removeBudget(5L);
    }

    @Test
    @DisplayName("更新改范围到 API_KEY 时未给 scopeId 用原值；指向未知 Key 400")
    void updateToApiKeyUsesProvidedScopeIdAndValidates() {
        final CostBudgetEntity existing = entity(5L, "GLOBAL", "*", "DAILY", "USD", "100", true);
        when(budgetRepository.findById(5L)).thenReturn(Optional.of(existing));

        final CostBudgetException ex = assertThrows(CostBudgetException.class, () ->
                service.update(5L, new CostBudgetRequest(CostBudgetScopeType.API_KEY, null, null, null, null, null)));
        assertEquals(CostBudgetException.Kind.VALIDATION, ex.getKind());

        final CostBudgetView view = service.update(5L, new CostBudgetRequest(
                CostBudgetScopeType.API_KEY, "kid-1", null, null, null, null));
        assertEquals("kid-1", view.scopeId());
        assertEquals(CostBudgetScopeType.API_KEY, view.scopeType());
    }

    @Test
    @DisplayName("API Key 删除后既有 API_KEY 预算仍可停用/改限额，显式回传原 scopeId 也不被 400 阻断")
    void updateExistingApiKeyBudgetAfterKeyDeleted() {
        final CostBudgetEntity existing = entity(5L, "API_KEY", "kid-deleted", "DAILY", "USD", "100", true);
        when(budgetRepository.findById(5L)).thenReturn(Optional.of(existing));

        final CostBudgetView view = service.update(5L, new CostBudgetRequest(
                CostBudgetScopeType.API_KEY, "  kid-deleted  ", null, null, new BigDecimal("50"), Boolean.FALSE));

        assertEquals(CostBudgetScopeType.API_KEY, view.scopeType());
        assertEquals("kid-deleted", view.scopeId());
        assertEquals(new BigDecimal("50"), view.limitAmount());
        assertFalse(view.enabled());
        verify(budgetRepository).saveAndFlush(existing);
        verify(apiKeyService, never()).getKeyIdIndex();
    }

    @Test
    @DisplayName("既有 API_KEY 预算改绑到另一个不存在的 Key 仍校验 400")
    void updateApiKeyBudgetRejectsUnknownNewScope() {
        final CostBudgetEntity existing = entity(5L, "API_KEY", "kid-1", "DAILY", "USD", "100", true);
        when(budgetRepository.findById(5L)).thenReturn(Optional.of(existing));

        final CostBudgetException ex = assertThrows(CostBudgetException.class, () ->
                service.update(5L, new CostBudgetRequest(
                        null, "kid-unknown", null, null, null, null)));
        assertEquals(CostBudgetException.Kind.VALIDATION, ex.getKind());
        verify(budgetRepository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("更新改到与别的预算相同的唯一键 → 冲突")
    void updateRejectsDuplicateWithOtherBudget() {
        final CostBudgetEntity existing = entity(5L, "GLOBAL", "*", "DAILY", "USD", "100", true);
        when(budgetRepository.findById(5L)).thenReturn(Optional.of(existing));
        final CostBudgetEntity other = entity(6L, "GLOBAL", "*", "MONTHLY", "USD", "200", true);
        when(budgetRepository.findByScopeTypeAndScopeIdAndPeriodAndCurrency("GLOBAL", "*", "MONTHLY", "USD"))
                .thenReturn(Optional.of(other));

        final CostBudgetException ex = assertThrows(CostBudgetException.class, () ->
                service.update(5L, new CostBudgetRequest(null, null, CostBudgetPeriod.MONTHLY, null, null, null)));
        assertEquals(CostBudgetException.Kind.CONFLICT, ex.getKind());
        verify(budgetRepository, never()).saveAndFlush(existing);
    }

    @Test
    @DisplayName("更新/删除不存在的预算 → NOT_FOUND")
    void updateOrDeleteMissingBudget() {
        when(budgetRepository.findById(99L)).thenReturn(Optional.empty());

        final CostBudgetException updateEx = assertThrows(CostBudgetException.class, () ->
                service.update(99L, new CostBudgetRequest(null, null, null, null, BigDecimal.ONE, null)));
        assertEquals(CostBudgetException.Kind.NOT_FOUND, updateEx.getKind());

        final CostBudgetException deleteEx = assertThrows(CostBudgetException.class, () -> service.delete(99L));
        assertEquals(CostBudgetException.Kind.NOT_FOUND, deleteEx.getKind());
    }

    @Test
    @DisplayName("删除预算同时删除状态行并移除 Gauge")
    void deleteRemovesStateAndMetrics() {
        final CostBudgetEntity existing = entity(5L, "GLOBAL", "*", "DAILY", "USD", "100", true);
        when(budgetRepository.findById(5L)).thenReturn(Optional.of(existing));

        service.delete(5L);

        verify(stateRepository).deleteById(5L);
        verify(budgetRepository).delete(existing);
        verify(metrics).removeBudget(5L);
    }

    private static CostBudgetEntity entity(final Long id, final String scopeType, final String scopeId,
                                           final String period, final String currency,
                                           final String limit, final boolean enabled) {
        return CostBudgetEntity.builder()
                .id(id)
                .scopeType(scopeType)
                .scopeId(scopeId)
                .period(period)
                .currency(currency)
                .limitAmount(new BigDecimal(limit))
                .enabled(enabled)
                .createdAt(NOW)
                .updatedAt(NOW)
                .build();
    }
}
