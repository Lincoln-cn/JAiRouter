package org.unreal.modelrouter.persistence.jpa.repository;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;
import org.unreal.modelrouter.ModelRouterApplication;
import org.unreal.modelrouter.monitor.alertrules.AlertRuleProperties;
import org.unreal.modelrouter.monitor.alertrules.AlertRuleService;
import org.unreal.modelrouter.monitor.alertrules.AlertRuleTransitionWriter;
import org.unreal.modelrouter.monitor.alertrules.AlertRuleValidator;
import org.unreal.modelrouter.monitor.alertrules.AlertRuleViews;
import org.unreal.modelrouter.monitor.callhistory.config.CallHistoryProperties;
import org.unreal.modelrouter.monitor.service.TokenUsageRetentionProperties;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleEntity;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleHistoryEntity;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleStateEntity;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 告警规则两张表的 H2 映射、唯一约束与列表 Specification 查询（v3.13 主题 A1，issue #2163）。
 */
@DataJpaTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ActiveProfiles("test")
@ContextConfiguration(classes = ModelRouterApplication.class)
@DisplayName("告警规则实体 ↔ H2 映射、唯一约束与列表查询")
class AlertRuleRepositoryTest {

    @Autowired
    private AlertRuleRepository ruleRepository;

    @Autowired
    private AlertRuleStateRepository stateRepository;

    @Autowired
    private AlertRuleHistoryRepository historyRepository;

    private AlertRuleService service;

    @BeforeEach
    void setUp() {
        historyRepository.deleteAllInBatch();
        stateRepository.deleteAllInBatch();
        ruleRepository.deleteAllInBatch();
        service = new AlertRuleService(ruleRepository, stateRepository, new AlertRuleValidator(),
                new AlertRuleProperties(), new CallHistoryProperties(), new TokenUsageRetentionProperties(),
                new AlertRuleTransitionWriter(stateRepository, historyRepository),
                java.time.Clock.systemDefaultZone());
    }

    private static AlertRuleEntity.AlertRuleEntityBuilder entity(final String name) {
        return AlertRuleEntity.builder()
                .name(name).description("描述-" + name)
                .metric("ERROR_RATE").operator("GT").threshold(new BigDecimal("10"))
                .windowSeconds(300).forSeconds(0).severity("WARNING").enabled(false)
                .scopeType("GLOBAL").cooldownSeconds(0).createdBy("alice").updatedBy("alice");
    }

    @Test
    @DisplayName("保存后主键/timestamps/version 自动填充，enabled 默认 false；不随数据库改字段")
    void saveFillsIdentityTimestampsAndDefaults() {
        AlertRuleEntity saved = ruleRepository.saveAndFlush(entity("告警-A").build());

        assertNotNull(saved.getId(), "IDENTITY 主键应回填");
        assertNotNull(saved.getCreatedAt(), "created_at 由 @CreationTimestamp 填充");
        assertNotNull(saved.getUpdatedAt(), "updated_at 由 @UpdateTimestamp 填充");
        assertFalse(saved.isEnabled(), "yaml 默认停用");
        assertEquals(0L, saved.getVersion(), "version 初始 0");
        assertNull(saved.getScopeValue());
        assertNull(saved.getCurrency());
        assertEquals(1, ruleRepository.count());
        assertTrue(ruleRepository.findByName("告警-A").isPresent());
        assertTrue(ruleRepository.existsByName("告警-A"));
    }

    @Test
    @DisplayName("名称唯一：重复插入抛 DataIntegrityViolationException")
    void duplicateNameViolatesUniqueConstraint() {
        ruleRepository.saveAndFlush(entity("告警-A").build());

        assertThrows(DataIntegrityViolationException.class,
                () -> ruleRepository.saveAndFlush(entity("告警-A").build()));
        // 冲突后 Hibernate 会话已标记回滚，不能在同一测试事务里继续 count()；
        // 唯一约束本身的存在由这次抛出的 DataIntegrityViolationException 证明。
    }

    @Test
    @DisplayName("状态表：rule_id 为主键，同一规则只能一行，按 ruleIdIn 查询")
    void stateEntityUpsertAndLookup() {
        AlertRuleEntity rule = ruleRepository.saveAndFlush(entity("告警-A").build());
        LocalDateTime evaluatedAt = LocalDateTime.of(2027, 1, 1, 10, 0);
        stateRepository.saveAndFlush(AlertRuleStateEntity.builder()
                .ruleId(rule.getId()).state("FIRING").lastValue(new BigDecimal("12.50000000"))
                .lastEvaluatedAt(evaluatedAt).version(1L).build());

        List<AlertRuleStateEntity> found = stateRepository.findByRuleIdIn(List.of(rule.getId()));
        assertEquals(1, found.size());
        assertEquals("FIRING", found.get(0).getState());
        assertEquals(0, new BigDecimal("12.5").compareTo(found.get(0).getLastValue()));
        assertEquals(evaluatedAt, found.get(0).getLastEvaluatedAt());
    }

    @Test
    @DisplayName("启用规则查询：只返回 enabled=true 且按 id 升序（评估轮询顺序）")
    void findByEnabledTrueOrderByIdAsc() {
        AlertRuleEntity b = ruleRepository.saveAndFlush(entity("启用的B").enabled(true).build());
        AlertRuleEntity c = ruleRepository.saveAndFlush(entity("启用的C").enabled(true).build());
        ruleRepository.saveAndFlush(entity("停用的A").enabled(false).build());

        List<AlertRuleEntity> enabled = ruleRepository.findByEnabledTrueOrderByIdAsc();

        assertEquals(List.of(b.getId(), c.getId()),
                enabled.stream().map(AlertRuleEntity::getId).toList());
    }

    @Test
    @DisplayName("状态表 CAS：state+version 匹配才更新并自增 version；过期 version 返回 0")
    void compareAndSetGuardsConcurrentWrites() {
        AlertRuleEntity rule = ruleRepository.saveAndFlush(entity("告警-CAS").build());
        LocalDateTime t0 = LocalDateTime.of(2027, 1, 1, 10, 0);
        LocalDateTime t1 = t0.plusSeconds(30);
        stateRepository.saveAndFlush(AlertRuleStateEntity.builder()
                .ruleId(rule.getId()).state("OK").version(0L).lastEvaluatedAt(t0).build());

        int updated = stateRepository.compareAndSet(rule.getId(), "OK", 0L, "PENDING", t1, null, t1,
                new BigDecimal("8.00000000"), null, null, 3L);

        assertEquals(1, updated);
        AlertRuleStateEntity after = stateRepository.findByRuleId(rule.getId()).orElseThrow();
        assertEquals("PENDING", after.getState());
        assertEquals(1L, after.getVersion(), "CAS 成功 version 自增");
        assertEquals(t1, after.getPendingSince());
        assertEquals(0, new BigDecimal("8").compareTo(after.getLastValue()));
        assertEquals(3L, after.getLastSampleCount());

        int stale = stateRepository.compareAndSet(rule.getId(), "OK", 0L, "FIRING", t1, t1, t1,
                new BigDecimal("9"), new BigDecimal("9"), t1, 1L);
        assertEquals(0, stale, "旧 state/version 的并发写入必须失败");
        assertEquals("PENDING", stateRepository.findByRuleId(rule.getId()).orElseThrow().getState());
    }

    @Test
    @DisplayName("状态表初始插入：原生 INSERT 写入 OK/version=0/last_sample_count=0")
    void insertInitialState() {
        AlertRuleEntity rule = ruleRepository.saveAndFlush(entity("告警-初始化").build());
        LocalDateTime t0 = LocalDateTime.of(2027, 1, 1, 10, 0);

        int inserted = stateRepository.insertInitialState(rule.getId(), "OK", t0);

        assertEquals(1, inserted);
        AlertRuleStateEntity row = stateRepository.findByRuleId(rule.getId()).orElseThrow();
        assertEquals("OK", row.getState());
        assertEquals(0L, row.getVersion());
        assertEquals(t0, row.getLastEvaluatedAt());
        assertEquals(0L, row.getLastSampleCount());
    }

    @Test
    @DisplayName("迁移写入器 + 历史表：FIRING 规则被禁用时写一次 RESOLVED 历史并复位 OK")
    void resolveFiringPersistsResolvedHistory() {
        AlertRuleEntity rule = ruleRepository.saveAndFlush(entity("告警-恢复").enabled(true)
                .windowSeconds(120).build());
        LocalDateTime t0 = LocalDateTime.of(2027, 1, 1, 10, 0);
        stateRepository.saveAndFlush(AlertRuleStateEntity.builder()
                .ruleId(rule.getId()).state("FIRING").version(2L)
                .lastValue(new BigDecimal("15.5")).lastEvaluatedAt(t0).build());

        boolean resolved = new org.unreal.modelrouter.monitor.alertrules.AlertRuleTransitionWriter(
                stateRepository, historyRepository)
                .resolveFiring(rule, stateRepository.findByRuleId(rule.getId()).orElseThrow(), "rule_disabled", t0);

        assertTrue(resolved);
        AlertRuleStateEntity after = stateRepository.findByRuleId(rule.getId()).orElseThrow();
        assertEquals("OK", after.getState());
        assertEquals(3L, after.getVersion());
        assertNull(after.getFiringSince());
        assertNull(after.getLastValue());
        assertEquals(0L, after.getLastSampleCount());
        List<AlertRuleHistoryEntity> histories = historyRepository.findAll();
        assertEquals(1, histories.size());
        AlertRuleHistoryEntity h = histories.get(0);
        assertEquals(rule.getId(), h.getRuleId());
        assertEquals("告警-恢复", h.getRuleName());
        assertEquals("RESOLVED", h.getEventType());
        assertEquals("rule_disabled", h.getReason());
        assertEquals(0, new BigDecimal("15.5").compareTo(h.getMetricValue()));
        assertEquals(t0.minusSeconds(120), h.getWindowStart());
        assertEquals(t0, h.getWindowEnd());
    }

    @Test
    @DisplayName("服务生命周期：禁用 FIRING 规则写 RESOLVED 历史并复位；重复禁用不重复写")
    void disablingFiringRuleWritesHistoryAndResetsState() {
        AlertRuleEntity rule = ruleRepository.saveAndFlush(entity("告警-生命周期").enabled(true)
                .windowSeconds(120).build());
        LocalDateTime t0 = LocalDateTime.of(2027, 1, 1, 10, 0);
        stateRepository.saveAndFlush(AlertRuleStateEntity.builder()
                .ruleId(rule.getId()).state("FIRING").version(2L)
                .lastValue(new BigDecimal("15.5")).firingValue(new BigDecimal("14"))
                .lastEvaluatedAt(t0).build());

        AlertRuleViews.AlertRuleView view = service.setEnabled(rule.getId(), false, "carol");

        assertFalse(view.enabled());
        AlertRuleStateEntity after = stateRepository.findByRuleId(rule.getId()).orElseThrow();
        assertEquals("OK", after.getState());
        assertEquals(3L, after.getVersion());
        assertNull(after.getLastValue());
        List<AlertRuleHistoryEntity> histories = historyRepository.findAll();
        assertEquals(1, histories.size());
        assertEquals("RESOLVED", histories.get(0).getEventType());
        assertEquals("rule_disabled", histories.get(0).getReason());
        assertEquals(rule.getId(), histories.get(0).getRuleId());

        service.setEnabled(rule.getId(), false, "carol");
        assertEquals(1, historyRepository.count(), "已不是 FIRING，重复禁用不再写历史");
    }

    @Test
    @DisplayName("列表：enabled/severity/metric 精确过滤 + keyword 对 name/description 模糊匹配，id 倒序分页")
    void listFiltersAndPaginates() {
        AlertRuleEntity first = ruleRepository.saveAndFlush(entity("重试率-生产").enabled(true)
                .severity("WARNING").metric("ERROR_RATE").build());
        ruleRepository.saveAndFlush(entity("重试率-测试").enabled(false)
                .severity("WARNING").metric("ERROR_RATE").build());
        ruleRepository.saveAndFlush(entity("延迟-生产").enabled(true)
                .severity("CRITICAL").metric("LATENCY_AVG_MS").build());

        Page<AlertRuleViews.AlertRuleView> page = service.list(0, 10, true, "warning", "ERROR_RATE", "生产");

        assertEquals(1, page.getTotalElements());
        assertEquals(first.getId(), page.getContent().get(0).id());
        assertEquals("重试率-生产", page.getContent().get(0).name());
        assertNull(page.getContent().get(0).state(), "未评估过则状态字段为 null");
    }

    @Test
    @DisplayName("列表：keyword 中的 % 与 _ 被转义为字面量，不作为通配符")
    void listEscapesLikeWildcards() {
        ruleRepository.saveAndFlush(entity("rate_100%").build());
        ruleRepository.saveAndFlush(entity("rateX100Y").build());

        Page<AlertRuleViews.AlertRuleView> page = service.list(0, 10, null, null, null, "rate_100%");

        assertEquals(1, page.getTotalElements());
        assertEquals("rate_100%", page.getContent().get(0).name());
    }

    @Test
    @DisplayName("列表：第二页与 id 倒序")
    void listSecondPageDescOrder() {
        ruleRepository.saveAndFlush(entity("规则-1").build());
        ruleRepository.saveAndFlush(entity("规则-2").build());
        ruleRepository.saveAndFlush(entity("规则-3").build());

        Page<AlertRuleViews.AlertRuleView> firstPage = service.list(0, 2, null, null, null, null);
        Page<AlertRuleViews.AlertRuleView> secondPage = service.list(1, 2, null, null, null, null);

        assertEquals(3, firstPage.getTotalElements());
        assertEquals(2, firstPage.getTotalPages());
        assertEquals(List.of("规则-3", "规则-2"),
                firstPage.getContent().stream().map(AlertRuleViews.AlertRuleView::name).toList());
        assertEquals(List.of("规则-1"),
                secondPage.getContent().stream().map(AlertRuleViews.AlertRuleView::name).toList());
    }

    @Test
    @DisplayName("列表：状态行按规则合并到视图；多条规则状态互不串行")
    void listJoinsStateRows() {
        AlertRuleEntity firing = ruleRepository.saveAndFlush(entity("告警-A").build());
        AlertRuleEntity pending = ruleRepository.saveAndFlush(entity("告警-B").build());
        LocalDateTime evaluatedAt = LocalDateTime.of(2027, 1, 1, 10, 0);
        stateRepository.saveAndFlush(AlertRuleStateEntity.builder()
                .ruleId(firing.getId()).state("FIRING").lastValue(new BigDecimal("12.5"))
                .lastEvaluatedAt(evaluatedAt).build());
        stateRepository.saveAndFlush(AlertRuleStateEntity.builder()
                .ruleId(pending.getId()).state("PENDING").lastValue(new BigDecimal("8.0"))
                .lastEvaluatedAt(evaluatedAt).build());

        Page<AlertRuleViews.AlertRuleView> page = service.list(0, 10, null, null, null, null);

        List<AlertRuleViews.AlertRuleView> views = page.getContent();
        assertEquals(2, views.size());
        assertEquals("告警-B", views.get(0).name());
        assertEquals("PENDING", views.get(0).state());
        assertEquals(0, new BigDecimal("8.0").compareTo(views.get(0).lastValue()));
        assertEquals("告警-A", views.get(1).name());
        assertEquals("FIRING", views.get(1).state());
        assertEquals(evaluatedAt, views.get(1).lastEvaluatedAt());
    }
}
