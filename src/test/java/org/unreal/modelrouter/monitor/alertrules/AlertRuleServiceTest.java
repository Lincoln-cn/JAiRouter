package org.unreal.modelrouter.monitor.alertrules;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.monitor.callhistory.config.CallHistoryProperties;
import org.unreal.modelrouter.monitor.service.TokenUsageRetentionProperties;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleEntity;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleStateEntity;
import org.unreal.modelrouter.persistence.jpa.repository.AlertRuleRepository;
import org.unreal.modelrouter.persistence.jpa.repository.AlertRuleStateRepository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 告警规则服务：CRUD、启停、上限、重复名、乐观锁冲突与目录（v3.13 主题 A1，issue #2163）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AlertRuleService：CRUD/启停/上限/冲突与指标目录")
class AlertRuleServiceTest {

    @Mock
    private AlertRuleRepository repository;

    @Mock
    private AlertRuleStateRepository stateRepository;

    @Mock
    private AlertRuleTransitionWriter transitionWriter;

    @Mock
    private AlertRuleMetrics alertRuleMetrics;

    private AlertRuleProperties properties;
    private CallHistoryProperties callHistoryProperties;
    private TokenUsageRetentionProperties tokenUsageProperties;
    private AlertRuleService service;

    @BeforeEach
    void setUp() {
        properties = new AlertRuleProperties();
        callHistoryProperties = new CallHistoryProperties();
        tokenUsageProperties = new TokenUsageRetentionProperties();
        service = new AlertRuleService(repository, stateRepository, new AlertRuleValidator(), properties,
                callHistoryProperties, tokenUsageProperties, transitionWriter, alertRuleMetrics,
                java.time.Clock.systemDefaultZone());
    }

    private static AlertRuleRequest request(final String name) {
        return new AlertRuleRequest(name, "描述", "ERROR_RATE", "GT", new BigDecimal("10"), 120, 30,
                "WARNING", "GLOBAL", null, 60, null, 7L);
    }

    private static AlertRuleRequest requestWithoutVersion(final String name) {
        return new AlertRuleRequest(name, null, "ERROR_RATE", "GT", new BigDecimal("10"), null, null,
                "WARNING", "GLOBAL", null, null, null, null);
    }

    private static AlertRuleEntity existing(final String name) {
        return AlertRuleEntity.builder()
                .id(1L).name(name).description("旧描述")
                .metric(AlertRuleMetric.ERROR_RATE.name()).operator(AlertRuleOperator.GT.name())
                .threshold(new BigDecimal("5")).windowSeconds(300).forSeconds(0)
                .severity(AlertRuleSeverity.INFO.name()).enabled(true)
                .scopeType(AlertRuleScopeType.GLOBAL.name())
                .cooldownSeconds(0).createdBy("alice").updatedBy("alice").version(7L)
                .build();
    }

    private static AlertRuleStateEntity state(final String stateName) {
        return AlertRuleStateEntity.builder()
                .ruleId(1L).state(stateName).lastValue(new BigDecimal("12.5"))
                .lastEvaluatedAt(LocalDateTime.of(2027, 1, 1, 10, 0)).version(1L).build();
    }

    private static void assertApiError(final ApiException ex, final ErrorCode code, final String messagePart) {
        assertEquals(code.code(), ex.getErrorCode());
        assertEquals(code.status(), ex.getStatus());
        if (messagePart != null) {
            assertTrue(ex.getMessage().contains(messagePart),
                    "消息应包含 " + messagePart + "，实际: " + ex.getMessage());
        }
    }

    private void stubCreateHappy() {
        when(repository.saveAndFlush(any(AlertRuleEntity.class))).thenAnswer(invocation -> {
            AlertRuleEntity entity = invocation.getArgument(0);
            entity.setId(9L);
            return entity;
        });
    }

    private void stubUpdateHappy() {
        when(repository.saveAndFlush(any(AlertRuleEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(stateRepository.findByRuleId(1L)).thenReturn(Optional.empty());
    }

    // ==================== create ====================

    @Test
    @DisplayName("创建：归一字段写入实体，enabled=false、createdBy/updatedBy=操作人、未设置任何状态")
    void createNormalizesAndPersists() {
        when(repository.count()).thenReturn(0L);
        when(repository.existsByName("新规则")).thenReturn(false);
        stubCreateHappy();

        AlertRuleViews.AlertRuleView view = service.create(request("新规则"), "alice");

        ArgumentCaptor<AlertRuleEntity> captor = ArgumentCaptor.forClass(AlertRuleEntity.class);
        verify(repository).saveAndFlush(captor.capture());
        AlertRuleEntity saved = captor.getValue();
        assertEquals("新规则", saved.getName());
        assertEquals("描述", saved.getDescription());
        assertEquals(AlertRuleMetric.ERROR_RATE.name(), saved.getMetric());
        assertEquals(AlertRuleOperator.GT.name(), saved.getOperator());
        assertEquals(new BigDecimal("10"), saved.getThreshold());
        assertEquals(120, saved.getWindowSeconds());
        assertEquals(30, saved.getForSeconds());
        assertEquals(AlertRuleSeverity.WARNING.name(), saved.getSeverity());
        assertEquals(AlertRuleScopeType.GLOBAL.name(), saved.getScopeType());
        assertEquals(60, saved.getCooldownSeconds());
        assertFalse(saved.isEnabled(), "新建规则默认停用，用户手工启用");
        assertEquals("alice", saved.getCreatedBy());
        assertEquals("alice", saved.getUpdatedBy());
        assertNull(saved.getCurrency());
        assertNull(saved.getScopeValue());
        assertEquals(9L, view.id());
        assertNull(view.state());
        assertNull(view.lastValue());
        assertNull(view.lastEvaluatedAt());
        assertFalse(view.enabled());
    }

    @Test
    @DisplayName("创建：操作人空白归一为 system")
    void createBlankOperatorBecomesSystem() {
        when(repository.count()).thenReturn(0L);
        when(repository.existsByName("新规则")).thenReturn(false);
        stubCreateHappy();

        service.create(requestWithoutVersion("新规则"), "  ");

        ArgumentCaptor<AlertRuleEntity> captor = ArgumentCaptor.forClass(AlertRuleEntity.class);
        verify(repository).saveAndFlush(captor.capture());
        assertEquals("system", captor.getValue().getCreatedBy());
        assertEquals("system", captor.getValue().getUpdatedBy());
    }

    @Test
    @DisplayName("创建：操作人 null 归一为 system")
    void createNullOperatorBecomesSystem() {
        when(repository.count()).thenReturn(0L);
        when(repository.existsByName("新规则")).thenReturn(false);
        stubCreateHappy();

        service.create(requestWithoutVersion("新规则"), null);

        ArgumentCaptor<AlertRuleEntity> captor = ArgumentCaptor.forClass(AlertRuleEntity.class);
        verify(repository).saveAndFlush(captor.capture());
        assertEquals("system", captor.getValue().getCreatedBy());
    }

    @Test
    @DisplayName("创建：校验失败 400，不触达仓库")
    void createRejectsInvalidRequest() {
        AlertRuleRequest invalid = new AlertRuleRequest("x", null, "NO_SUCH", "GT", BigDecimal.ONE, null, null,
                "INFO", "GLOBAL", null, null, null, null);

        ApiException ex = assertThrows(ApiException.class, () -> service.create(invalid, "alice"));

        assertApiError(ex, ErrorCode.INVALID_PARAM, "不支持的指标");
        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("创建：达到 max-rules 上限 400，不写库")
    void createRejectsWhenLimitReached() {
        properties.setMaxRules(2);
        when(repository.count()).thenReturn(2L);

        ApiException ex = assertThrows(ApiException.class, () -> service.create(request("新规则"), "alice"));

        assertApiError(ex, ErrorCode.INVALID_PARAM, "已达上限");
        verify(repository, never()).saveAndFlush(any());
        verify(repository, never()).existsByName(any());
    }

    @Test
    @DisplayName("创建：max-rules<=0 表示不限制，不查 count")
    void createUnlimitedWhenMaxRulesNonPositive() {
        properties.setMaxRules(0);
        when(repository.existsByName("新规则")).thenReturn(false);
        stubCreateHappy();

        assertNotNull(service.create(request("新规则"), "alice"));
        verify(repository, never()).count();
    }

    @Test
    @DisplayName("创建：名称已存在 400，不写库")
    void createRejectsDuplicateName() {
        when(repository.count()).thenReturn(1L);
        when(repository.existsByName("新规则")).thenReturn(true);

        ApiException ex = assertThrows(ApiException.class, () -> service.create(request("新规则"), "alice"));

        assertApiError(ex, ErrorCode.INVALID_PARAM, "名称已存在");
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("创建：并发下唯一约束冲突（DataIntegrityViolation）转 400 名称已存在")
    void createConvertsUniqueViolation() {
        when(repository.count()).thenReturn(0L);
        when(repository.existsByName("新规则")).thenReturn(false);
        when(repository.saveAndFlush(any(AlertRuleEntity.class))).thenThrow(new DataIntegrityViolationException("dup"));

        ApiException ex = assertThrows(ApiException.class, () -> service.create(request("新规则"), "alice"));

        assertApiError(ex, ErrorCode.INVALID_PARAM, "名称已存在");
    }

    // ==================== update ====================

    @Test
    @DisplayName("更新：改名查重、全字段覆盖、createdBy/createdAt/enabled 保留、返回状态合并视图")
    void updateOverwritesFieldsAndKeepsEnabled() {
        AlertRuleEntity entity = existing("旧名");
        when(repository.findById(1L)).thenReturn(Optional.of(entity));
        when(repository.existsByName("新规则")).thenReturn(false);
        when(repository.saveAndFlush(any(AlertRuleEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(stateRepository.findByRuleId(1L)).thenReturn(Optional.of(state("FIRING")));

        AlertRuleViews.AlertRuleView view = service.update(1L, request("新规则"), "bob");

        verify(repository).existsByName("新规则");
        verify(repository).saveAndFlush(entity);
        assertEquals("新规则", entity.getName());
        assertEquals("描述", entity.getDescription());
        assertEquals(new BigDecimal("10"), entity.getThreshold());
        assertEquals(120, entity.getWindowSeconds());
        assertEquals(30, entity.getForSeconds());
        assertEquals(60, entity.getCooldownSeconds());
        assertEquals(AlertRuleSeverity.WARNING.name(), entity.getSeverity());
        assertEquals("bob", entity.getUpdatedBy());
        assertEquals("alice", entity.getCreatedBy());
        assertEquals(7L, entity.getVersion(), "version 交给 JPA @Version 管理，不手工改");
        assertTrue(entity.isEnabled(), "更新不得意外改动启停状态");
        assertEquals(1L, view.id());
        assertEquals("FIRING", view.state());
        assertEquals(new BigDecimal("12.5"), view.lastValue());
        assertNotNull(view.lastEvaluatedAt());
    }

    @Test
    @DisplayName("更新：条件变更且处于 FIRING 时以旧条件写 RESOLVED 历史")
    void updateConditionChangeResolvesFiring() {
        AlertRuleEntity entity = existing("旧名");
        AlertRuleStateEntity firing = state("FIRING");
        when(repository.findById(1L)).thenReturn(Optional.of(entity));
        when(repository.existsByName("新规则")).thenReturn(false);
        when(repository.saveAndFlush(any(AlertRuleEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(stateRepository.findByRuleId(1L)).thenReturn(Optional.of(firing));

        service.update(1L, request("新规则"), "bob");

        ArgumentCaptor<AlertRuleEntity> snapshotCaptor = ArgumentCaptor.forClass(AlertRuleEntity.class);
        verify(transitionWriter).resolveFiring(snapshotCaptor.capture(), eq(firing), eq("rule_updated"), any(LocalDateTime.class));
        assertEquals(new BigDecimal("5"), snapshotCaptor.getValue().getThreshold(), "历史使用变更前的阈值");
        assertEquals("旧名", snapshotCaptor.getValue().getName());
        assertEquals("FIRING", firing.getState(), "更新不直接改状态，交 CAS 迁移写入器处理");
    }

    @Test
    @DisplayName("更新：名称不变时不触发查重")
    void updateSameNameSkipsExistsCheck() {
        AlertRuleEntity entity = existing("同名");
        when(repository.findById(1L)).thenReturn(Optional.of(entity));
        stubUpdateHappy();

        service.update(1L, request("同名"), "bob");

        verify(repository, never()).existsByName(any());
        verify(repository).saveAndFlush(entity);
    }

    @Test
    @DisplayName("更新：请求携带的 version 与库中不一致 → 409，不写库")
    void updateStaleVersionConflicts() {
        AlertRuleEntity entity = existing("旧名");
        entity.setVersion(6L);
        when(repository.findById(1L)).thenReturn(Optional.of(entity));

        ApiException ex = assertThrows(ApiException.class, () -> service.update(1L, request("新规则"), "bob"));

        assertApiError(ex, ErrorCode.CONFLICT_STATE, "已被其他人修改");
        assertEquals(org.springframework.http.HttpStatus.CONFLICT, ex.getStatus());
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("更新：并发下乐观锁异常 → 409")
    void updateOptimisticLockFailureConflicts() {
        AlertRuleEntity entity = existing("同名");
        when(repository.findById(1L)).thenReturn(Optional.of(entity));
        when(repository.saveAndFlush(any(AlertRuleEntity.class)))
                .thenThrow(new ObjectOptimisticLockingFailureException(AlertRuleEntity.class, 1L));

        ApiException ex = assertThrows(ApiException.class, () -> service.update(1L, request("同名"), "bob"));

        assertApiError(ex, ErrorCode.CONFLICT_STATE, "已被其他人修改");
    }

    @Test
    @DisplayName("更新：改名撞名 → 400；非法请求体 → 400")
    void updateRejectsDuplicateAndInvalid() {
        AlertRuleEntity entity = existing("旧名");
        when(repository.findById(1L)).thenReturn(Optional.of(entity));
        when(repository.existsByName("新规则")).thenReturn(true);

        ApiException dup = assertThrows(ApiException.class, () -> service.update(1L, request("新规则"), "bob"));
        assertApiError(dup, ErrorCode.INVALID_PARAM, "名称已存在");

        AlertRuleRequest invalid = new AlertRuleRequest("x", null, "ERROR_RATE", "GT", null, null, null,
                "INFO", "GLOBAL", null, null, null, null);
        ApiException bad = assertThrows(ApiException.class, () -> service.update(1L, invalid, "bob"));
        assertApiError(bad, ErrorCode.INVALID_PARAM, "threshold");
        verify(repository, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("更新：id 不存在或为 null → 404")
    void updateMissingIdNotFound() {
        when(repository.findById(42L)).thenReturn(Optional.empty());

        ApiException ex = assertThrows(ApiException.class, () -> service.update(42L, request("新规则"), "bob"));
        assertEquals(ErrorCode.NOT_FOUND.code(), ex.getErrorCode());
        assertEquals(org.springframework.http.HttpStatus.NOT_FOUND, ex.getStatus());

        ApiException nullId = assertThrows(ApiException.class, () -> service.update(null, request("新规则"), "bob"));
        assertEquals(ErrorCode.INVALID_PARAM.code(), nullId.getErrorCode());
    }

    // ==================== delete ====================

    @Test
    @DisplayName("删除：先删状态行再删规则行，返回删除前快照（含状态字段）")
    void deleteRemovesStateThenRuleAndReturnsSnapshot() {
        AlertRuleEntity entity = existing("旧名");
        AlertRuleStateEntity state = state("FIRING");
        when(repository.findById(1L)).thenReturn(Optional.of(entity));
        when(stateRepository.findByRuleId(1L)).thenReturn(Optional.of(state));

        AlertRuleViews.AlertRuleView snapshot = service.delete(1L);

        var order = inOrder(stateRepository, repository);
        order.verify(stateRepository).delete(state);
        order.verify(repository).delete(entity);
        assertEquals("旧名", snapshot.name());
        assertEquals("FIRING", snapshot.state());
        assertEquals(1L, snapshot.id());
        verify(transitionWriter).resolveFiring(eq(entity), eq(state), eq("rule_deleted"), any(LocalDateTime.class));
        verify(alertRuleMetrics).removeRule(1L);
    }

    @Test
    @DisplayName("删除：没有状态行时只删规则行，不调 delete(state)")
    void deleteWithoutStateSkipsStateDelete() {
        AlertRuleEntity entity = existing("旧名");
        when(repository.findById(1L)).thenReturn(Optional.of(entity));
        when(stateRepository.findByRuleId(1L)).thenReturn(Optional.empty());

        AlertRuleViews.AlertRuleView snapshot = service.delete(1L);

        verify(stateRepository, never()).delete(any(AlertRuleStateEntity.class));
        verify(repository).delete(entity);
        verify(alertRuleMetrics).removeRule(1L);
        assertNull(snapshot.state());
    }

    @Test
    @DisplayName("删除：id 不存在 → 404，不删任何东西")
    void deleteMissingNotFound() {
        when(repository.findById(99L)).thenReturn(Optional.empty());

        ApiException ex = assertThrows(ApiException.class, () -> service.delete(99L));

        assertEquals(ErrorCode.NOT_FOUND.code(), ex.getErrorCode());
        verify(repository, never()).delete(any(AlertRuleEntity.class));
        verifyNoInteractions(stateRepository);
    }

    @Test
    @DisplayName("删除：id 为 null → 400")
    void deleteNullIdInvalid() {
        ApiException ex = assertThrows(ApiException.class, () -> service.delete(null));
        assertApiError(ex, ErrorCode.INVALID_PARAM, "id");
    }

    // ==================== get / setEnabled ====================

    @Test
    @DisplayName("详情：合并状态行字段；不存在 → 404")
    void getReturnsViewWithState() {
        AlertRuleEntity entity = existing("旧名");
        entity.setEnabled(false);
        when(repository.findById(1L)).thenReturn(Optional.of(entity));
        when(stateRepository.findByRuleId(1L)).thenReturn(Optional.of(state("PENDING")));

        AlertRuleViews.AlertRuleView view = service.get(1L);

        assertEquals(1L, view.id());
        assertEquals("PENDING", view.state());
        assertEquals(new BigDecimal("12.5"), view.lastValue());
        assertEquals(LocalDateTime.of(2027, 1, 1, 10, 0), view.lastEvaluatedAt());
        assertFalse(view.enabled());

        when(repository.findById(77L)).thenReturn(Optional.empty());
        ApiException ex = assertThrows(ApiException.class, () -> service.get(77L));
        assertEquals(ErrorCode.NOT_FOUND.code(), ex.getErrorCode());
    }

    @Test
    @DisplayName("启停：翻转 enabled 并记录 updatedBy，保留状态行")
    void setEnabledFlipsFlagAndAuditsActor() {
        AlertRuleEntity entity = existing("旧名");
        when(repository.findById(1L)).thenReturn(Optional.of(entity));
        when(repository.saveAndFlush(any(AlertRuleEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(stateRepository.findByRuleId(1L)).thenReturn(Optional.of(state("OK")));

        AlertRuleViews.AlertRuleView disabled = service.setEnabled(1L, false, "carol");
        assertFalse(entity.isEnabled());
        assertEquals("carol", entity.getUpdatedBy());
        assertFalse(disabled.enabled());
        assertEquals("OK", disabled.state());

        AlertRuleViews.AlertRuleView enabled = service.setEnabled(1L, true, "dave");
        assertTrue(entity.isEnabled());
        assertEquals("dave", entity.getUpdatedBy());
        assertTrue(enabled.enabled());
    }

    @Test
    @DisplayName("禁用：处于 FIRING 时写 RESOLVED 历史（reason=rule_disabled）；启用不写")
    void disableFiringResolvesHistory() {
        AlertRuleEntity entity = existing("旧名");
        AlertRuleStateEntity firing = state("FIRING");
        when(repository.findById(1L)).thenReturn(Optional.of(entity));
        when(repository.saveAndFlush(any(AlertRuleEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(stateRepository.findByRuleId(1L)).thenReturn(Optional.of(firing));

        service.setEnabled(1L, false, "carol");

        verify(transitionWriter).resolveFiring(eq(entity), eq(firing), eq("rule_disabled"), any(LocalDateTime.class));

        reset(transitionWriter);
        when(repository.findById(1L)).thenReturn(Optional.of(entity));
        service.setEnabled(1L, true, "carol");
        verify(transitionWriter, never()).resolveFiring(any(), any(), any(), any());
    }

    @Test
    @DisplayName("启停：乐观锁异常 → 409；不存在 → 404")
    void setEnabledConflictAndNotFound() {
        AlertRuleEntity entity = existing("旧名");
        when(repository.findById(1L)).thenReturn(Optional.of(entity));
        when(repository.saveAndFlush(any(AlertRuleEntity.class)))
                .thenThrow(new ObjectOptimisticLockingFailureException(AlertRuleEntity.class, 1L));

        ApiException conflict = assertThrows(ApiException.class, () -> service.setEnabled(1L, true, "carol"));
        assertApiError(conflict, ErrorCode.CONFLICT_STATE, "已被其他人修改");

        when(repository.findById(88L)).thenReturn(Optional.empty());
        ApiException missing = assertThrows(ApiException.class, () -> service.setEnabled(88L, true, "carol"));
        assertEquals(ErrorCode.NOT_FOUND.code(), missing.getErrorCode());
    }

    // ==================== list ====================

    @Test
    @DisplayName("列表：Page 映射视图并用状态表填充 state/lastValue/lastEvaluatedAt；排序 id 倒序")
    @SuppressWarnings("unchecked")
    void listMapsViewsAndJoinsStates() {
        AlertRuleEntity entity = existing("旧名");
        when(repository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(entity), PageRequest.of(0, 20), 1));
        when(stateRepository.findByRuleIdIn(List.of(1L))).thenReturn(List.of(state("FIRING")));

        Page<AlertRuleViews.AlertRuleView> page = service.list(0, 20, true, "info", "error_rate", "  重试 ");

        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
        verify(repository).findAll(any(Specification.class), pageableCaptor.capture());
        Pageable pageable = pageableCaptor.getValue();
        assertEquals(0, pageable.getPageNumber());
        assertEquals(20, pageable.getPageSize());
        assertEquals(Sort.by(Sort.Direction.DESC, "id"), pageable.getSort());

        assertEquals(1, page.getTotalElements());
        AlertRuleViews.AlertRuleView view = page.getContent().get(0);
        assertEquals(1L, view.id());
        assertEquals("FIRING", view.state());
        assertEquals(new BigDecimal("12.5"), view.lastValue());
        assertNotNull(view.lastEvaluatedAt());
        assertEquals(7L, view.version());
    }

    @Test
    @DisplayName("列表：无结果时不查询状态表")
    @SuppressWarnings("unchecked")
    void listEmptySkipsStateLookup() {
        when(repository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(Page.empty(PageRequest.of(0, 20)));

        Page<AlertRuleViews.AlertRuleView> page = service.list(0, 20, null, null, null, null);

        assertTrue(page.isEmpty());
        verify(stateRepository, never()).findByRuleIdIn(any());
    }

    @Test
    @DisplayName("列表：page<0、size 越界、非法枚举过滤 → 400，不查库")
    void listValidatesArguments() {
        assertApiError(assertThrows(ApiException.class, () -> service.list(-1, 20, null, null, null, null)),
                ErrorCode.INVALID_PARAM, "page");
        assertApiError(assertThrows(ApiException.class, () -> service.list(0, 0, null, null, null, null)),
                ErrorCode.INVALID_PARAM, "size");
        assertApiError(assertThrows(ApiException.class, () -> service.list(0, 101, null, null, null, null)),
                ErrorCode.INVALID_PARAM, "size");
        assertApiError(assertThrows(ApiException.class, () -> service.list(0, 20, null, "CRITICAL2", null, null)),
                ErrorCode.INVALID_PARAM, "severity");
        assertApiError(assertThrows(ApiException.class, () -> service.list(0, 20, null, null, "TOTAL_TOKENS", null)),
                ErrorCode.INVALID_PARAM, "metric");
        verifyNoInteractions(repository);
    }

    // ==================== catalog ====================

    @Test
    @DisplayName("目录：5 个指标按枚举序，带单位/聚合/保留期/是否需要币种（TOKEN_TOTAL 映射 B1 的 total_tokens）")
    void catalogMapsFiveMetrics() {
        callHistoryProperties.setRetentionDays(30);
        tokenUsageProperties.setRetentionDays(90);

        List<AlertRuleViews.MetricInfo> items = service.catalog();

        assertEquals(5, items.size());
        assertEquals(List.of("REQUEST_COUNT", "ERROR_RATE", "LATENCY_AVG_MS", "TOKEN_TOTAL", "COST_AMOUNT"),
                items.stream().map(AlertRuleViews.MetricInfo::key).toList());

        AlertRuleViews.MetricInfo requests = items.get(0);
        assertEquals("api_call_history", requests.source());
        assertEquals(30, requests.retentionDays());
        assertFalse(requests.requiresCurrency());
        assertNotNull(requests.aggregation());
        assertNotNull(requests.name());
        assertNotNull(requests.unit());

        AlertRuleViews.MetricInfo tokens = items.get(3);
        assertEquals("token_usage", tokens.source());
        assertEquals(90, tokens.retentionDays());
        assertFalse(tokens.requiresCurrency());
        assertTrue(tokens.aggregation().contains("total_tokens"), "聚合表达式来自 B1 指标定义");

        AlertRuleViews.MetricInfo cost = items.get(4);
        assertEquals("token_usage", cost.source());
        assertEquals(90, cost.retentionDays());
        assertTrue(cost.requiresCurrency());
    }
}
