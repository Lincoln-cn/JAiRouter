package org.unreal.modelrouter.monitor.alertrules;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.persistence.jpa.entity.AlertRuleHistoryEntity;
import org.unreal.modelrouter.persistence.jpa.repository.AlertRuleHistoryRepository;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.stream.LongStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 告警历史查询与保留期清理（v3.13 主题 A3，issue #2165）。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("AlertRuleHistoryService：参数校验、分页映射与保留期清理")
class AlertRuleHistoryServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2027, 1, 2, 12, 0, 0);
    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2027-01-02T04:00:00Z"), ZoneId.systemDefault());

    @Mock
    private AlertRuleHistoryRepository repository;

    private AlertRuleProperties properties;
    private AlertRuleHistoryService service;

    @BeforeEach
    void setUp() {
        properties = new AlertRuleProperties();
        service = new AlertRuleHistoryService(repository, properties, CLOCK);
    }

    private static AlertRuleHistoryEntity history() {
        return AlertRuleHistoryEntity.builder()
                .id(5L).ruleId(1L).ruleName("错误率过高").severity("CRITICAL").metric("ERROR_RATE")
                .operator("GTE").threshold(new BigDecimal("10")).metricValue(new BigDecimal("12.5"))
                .windowSeconds(300).forSeconds(60).scopeType("MODEL").scopeValue("gpt-x")
                .currency(null).windowStart(NOW.minusSeconds(300)).windowEnd(NOW).occurredAt(NOW)
                .eventType("FIRING").reason(null)
                .build();
    }

    @Test
    @DisplayName("分页：默认 page=0、size=20，按 occurredAt desc、id desc；实体映射为 HistoryView")
    void pageMapsEntityToView() {
        Pageable expected = PageRequest.of(0, 20);
        when(repository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(history()), expected, 1));

        Page<AlertRuleViews.HistoryView> result = service.page(null, null, null, null, 0, 20);

        assertEquals(1, result.getTotalElements());
        AlertRuleViews.HistoryView view = result.getContent().get(0);
        assertEquals(5L, view.id());
        assertEquals(1L, view.ruleId());
        assertEquals("错误率过高", view.ruleName());
        assertEquals("CRITICAL", view.severity());
        assertEquals("ERROR_RATE", view.metric());
        assertEquals("GTE", view.operator());
        assertEquals(new BigDecimal("10"), view.threshold());
        assertEquals(new BigDecimal("12.5"), view.metricValue());
        assertEquals(300, view.windowSeconds());
        assertEquals(60, view.forSeconds());
        assertEquals("MODEL", view.scopeType());
        assertEquals("gpt-x", view.scopeValue());
        assertNull(view.currency());
        assertEquals(NOW.minusSeconds(300), view.windowStart());
        assertEquals(NOW, view.windowEnd());
        assertEquals(NOW, view.occurredAt());
        assertEquals("FIRING", view.eventType());
        assertNull(view.reason());

        ArgumentCaptor<Pageable> captor = ArgumentCaptor.forClass(Pageable.class);
        verify(repository).findAll(any(Specification.class), captor.capture());
        Pageable used = captor.getValue();
        assertEquals(0, used.getPageNumber());
        assertEquals(20, used.getPageSize());
        assertEquals(2, used.getSort().stream().count());
        assertEquals("occurredAt", used.getSort().getOrderFor("occurredAt").getProperty());
        assertEquals(org.springframework.data.domain.Sort.Direction.DESC,
                used.getSort().getOrderFor("occurredAt").getDirection());
        assertEquals(org.springframework.data.domain.Sort.Direction.DESC,
                used.getSort().getOrderFor("id").getDirection());
    }

    @Test
    @DisplayName("page 为负、size 越界、from 晚于 to、时间/事件类型非法 → 400 INVALID_PARAM")
    void invalidParametersRejected() {
        assertInvalid(() -> service.page(null, null, null, null, -1, 20));
        assertInvalid(() -> service.page(null, null, null, null, 0, 0));
        assertInvalid(() -> service.page(null, null, null, null, 0, 101));
        assertInvalid(() -> service.page(null, "2027-01-02T00:00:00", "2027-01-01T00:00:00",
                null, 0, 20));
        assertInvalid(() -> service.page(null, "not-a-date", null, null, 0, 20));
        assertInvalid(() -> service.page(null, null, "not-a-date", null, 0, 20));
        assertInvalid(() -> service.page(null, null, null, "OK", 0, 20));
        assertInvalid(() -> service.page(null, null, null, "PENDING", 0, 20));
        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("eventType 大小写归一且仅接受 FIRING/RESOLVED；带偏移时间解析成功")
    void eventTypeNormalizedAndOffsetTimeAccepted() {
        when(repository.findAll(any(Specification.class), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(), PageRequest.of(0, 20), 0));

        service.page(1L, "2027-01-01T10:00:00+08:00", "2027-01-02T10:00:00Z", "firing", 0, 20);
        service.page(null, null, null, "Resolved", 1, 50);

        verify(repository, times(2)).findAll(any(Specification.class), any(Pageable.class));
    }

    @Test
    @DisplayName("清理：按保留天数计算截止点，分片删除直到不足一批")
    void cleanupDeletesExpiredInBatches() {
        properties.setHistoryRetentionDays(30);
        LocalDateTime cutoff = LocalDateTime.now(CLOCK).minusDays(30);
        List<Long> first = LongStream.rangeClosed(1, 1000).boxed().toList();
        List<Long> tail = List.of(1001L, 1002L);
        when(repository.findIdsByOccurredAtBefore(eq(cutoff), any(Pageable.class)))
                .thenReturn(first, tail);

        int deleted = service.cleanupExpired();

        assertEquals(1002, deleted);
        verify(repository).deleteAllByIdInBatch(first);
        verify(repository).deleteAllByIdInBatch(tail);
        verify(repository, times(2)).findIdsByOccurredAtBefore(eq(cutoff), any(Pageable.class));
    }

    @Test
    @DisplayName("清理：保留天数非法时不访问仓库")
    void cleanupSkipsWhenRetentionInvalid() {
        properties.setHistoryRetentionDays(0);

        assertEquals(0, service.cleanupExpired());
        verifyNoInteractions(repository);
    }

    @Test
    @DisplayName("清理：单轮达到 200000 条上限即停止")
    void cleanupStopsAtPerRunCap() {
        properties.setHistoryRetentionDays(90);
        List<Long> batch = LongStream.rangeClosed(1, 1000).boxed().toList();
        when(repository.findIdsByOccurredAtBefore(any(), any(Pageable.class))).thenReturn(batch);

        int deleted = service.cleanupExpired();

        assertEquals(200_000, deleted);
        verify(repository, times(200)).deleteAllByIdInBatch(anyList());
    }

    private static void assertInvalid(final org.junit.jupiter.api.function.Executable action) {
        ApiException ex = assertThrows(ApiException.class, action);
        assertEquals(ErrorCode.INVALID_PARAM.code(), ex.getErrorCode());
        assertNotNull(ex.getMessage());
    }
}
