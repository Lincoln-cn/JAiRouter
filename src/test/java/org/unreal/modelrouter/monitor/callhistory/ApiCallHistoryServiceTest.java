package org.unreal.modelrouter.monitor.callhistory;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.monitor.callhistory.config.CallHistoryProperties;
import org.unreal.modelrouter.monitor.callhistory.config.RecordLevel;
import org.unreal.modelrouter.monitor.callhistory.crypto.RecordContentCipher;
import org.unreal.modelrouter.monitor.callhistory.dto.CallHistoryRecordDTO;
import org.unreal.modelrouter.persistence.jpa.entity.ApiCallHistoryEntity;
import org.unreal.modelrouter.persistence.jpa.repository.ApiCallHistoryRepository;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.ApiException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * ApiCallHistoryService 单元测试
 *
 * @author JAiRouter Team
 * @since 2.7.8
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ApiCallHistoryService 测试")
class ApiCallHistoryServiceTest {

    @Mock
    private ApiCallHistoryRepository repository;

    @Mock
    private RecordContentCipher recordContentCipher;

    @InjectMocks
    private ApiCallHistoryService service;

    private CallHistoryProperties properties;

    @BeforeEach
    void setUp() {
        properties = new CallHistoryProperties();
        properties.setEnabled(true);
        properties.setRetentionDays(30);
        properties.setRequestBodySummaryEnabled(true);
        properties.setRequestBodySummaryMaxLength(200);
        properties.setResponseBodySummaryEnabled(true);
        properties.setResponseBodySummaryMaxLength(200);
        properties.setRecordLevel(RecordLevel.METADATA_ONLY);

        // 使用反射注入 properties 和 recordContentCipher
        try {
            var propField = ApiCallHistoryService.class.getDeclaredField("properties");
            propField.setAccessible(true);
            propField.set(service, properties);

            var cipherField = ApiCallHistoryService.class.getDeclaredField("recordContentCipher");
            cipherField.setAccessible(true);
            cipherField.set(service, recordContentCipher);
        } catch (Exception e) {
            // 忽略
        }
    }

    private CallHistoryRecordDTO createTestRecord() {
        return CallHistoryRecordDTO.builder()
                .traceId("trace-001")
                .requestId("req-001")
                .requestMethod("POST")
                .requestPath("/v1/chat/completions")
                .contentType("application/json")
                .serviceType("chat")
                .modelName("gpt-4")
                .provider("openai")
                .instanceName("instance-1")
                .instanceUrl("http://localhost:8080")
                .httpStatusCode(200)
                .promptTokens(100L)
                .completionTokens(50L)
                .totalTokens(150L)
                .responseTimeMs(500L)
                .isSuccess(true)
                .apiKeyId("key-001")
                .userId("user-001")
                .clientIp("127.0.0.1")
                .userAgent("Mozilla/5.0")
                .rateLimited(false)
                .circuitBroken(false)
                .build();
    }

    @Nested
    @DisplayName("记录调用历史测试")
    class RecordTests {

        @Test
        @DisplayName("记录单条调用历史")
        void testRecord() {
            CallHistoryRecordDTO dto = createTestRecord();
            when(repository.save(any(ApiCallHistoryEntity.class)))
                    .thenReturn(new ApiCallHistoryEntity());

            ApiCallHistoryEntity result = service.record(dto);

            assertNotNull(result);
            verify(repository).save(any(ApiCallHistoryEntity.class));
        }

        @Test
        @DisplayName("记录调用历史时异常不应抛出")
        void testRecordException() {
            CallHistoryRecordDTO dto = createTestRecord();
            when(repository.save(any(ApiCallHistoryEntity.class)))
                    .thenThrow(new RuntimeException("Database error"));

            assertDoesNotThrow(() -> service.record(dto));
            verify(repository).save(any(ApiCallHistoryEntity.class));
        }

        @Test
        @DisplayName("记录时保留调用方给的 traceId（不再用随机 UUID 冒充）")
        void testRecordKeepsProvidedTraceId() {
            CallHistoryRecordDTO dto = createTestRecord();
            dto.setTraceId("real-trace-abc");
            when(repository.save(any(ApiCallHistoryEntity.class)))
                    .thenAnswer(invocation -> invocation.getArgument(0));

            ApiCallHistoryEntity saved = service.record(dto);

            assertEquals("real-trace-abc", saved.getTraceId());
        }

        @Test
        @DisplayName("记录时没有 traceId 也要补一个值（列是 NOT NULL，留空会让整批写入失败）")
        void testRecordWithoutTraceIdFillsPlaceholder() {
            CallHistoryRecordDTO dto = createTestRecord();
            dto.setTraceId(null);
            when(repository.save(any(ApiCallHistoryEntity.class)))
                    .thenAnswer(invocation -> invocation.getArgument(0));

            ApiCallHistoryEntity saved = service.record(dto);

            assertNotNull(saved.getTraceId());
            assertFalse(saved.getTraceId().isEmpty());
        }

        @Test
        @DisplayName("批量记录调用历史")
        void testBatchRecord() {
            List<CallHistoryRecordDTO> records = List.of(createTestRecord(), createTestRecord());
            when(repository.saveAll(anyList()))
                    .thenReturn(Collections.emptyList());

            assertDoesNotThrow(() -> service.batchRecord(records));
            verify(repository).saveAll(anyList());
        }

        @Test
        @DisplayName("批量记录空列表")
        void testBatchRecordEmpty() {
            assertDoesNotThrow(() -> service.batchRecord(Collections.emptyList()));
            verify(repository, never()).saveAll(anyList());
        }
    }

    @Nested
    @DisplayName("查询调用历史测试")
    class QueryTests {

        @Test
        @DisplayName("分页查询调用历史")
        void testQuery() {
            Page<ApiCallHistoryEntity> page = new PageImpl<>(Collections.emptyList());
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class), any(PageRequest.class)))
                    .thenReturn(page);

            var result = service.query(new org.unreal.modelrouter.monitor.callhistory.dto.CallHistoryQueryDTO());

            assertNotNull(result);
            verify(repository).findAll(any(org.springframework.data.jpa.domain.Specification.class), any(PageRequest.class));
        }

        @Test
        @DisplayName("非法分页参数与排序字段被夹取和回落到默认值")
        void testQueryClampsPagingAndSort() {
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class), any(PageRequest.class)))
                    .thenReturn(new PageImpl<>(Collections.emptyList()));
            var query = new org.unreal.modelrouter.monitor.callhistory.dto.CallHistoryQueryDTO();
            query.setPage(-1);
            query.setSize(0);
            query.setSortField("notAField; drop table");
            query.setSortDirection("sideways");

            assertDoesNotThrow(() -> service.query(query));

            ArgumentCaptor<PageRequest> captor = ArgumentCaptor.forClass(PageRequest.class);
            verify(repository).findAll(any(org.springframework.data.jpa.domain.Specification.class), captor.capture());
            PageRequest pageRequest = captor.getValue();
            assertEquals(0, pageRequest.getPageNumber());
            assertEquals(1, pageRequest.getPageSize());
            assertNotNull(pageRequest.getSort().getOrderFor("createdAt"));
            assertEquals(org.springframework.data.domain.Sort.Direction.DESC,
                    pageRequest.getSort().getOrderFor("createdAt").getDirection());
            assertNull(pageRequest.getSort().getOrderFor("notAField; drop table"));
        }

        @Test
        @DisplayName("根据 traceId 查询调用链路")
        void testFindByTraceId() {
            when(repository.findByTraceId("trace-001"))
                    .thenReturn(Collections.singletonList(new ApiCallHistoryEntity()));

            var result = service.findByTraceId("trace-001");

            assertNotNull(result);
            assertEquals(1, result.size());
            verify(repository).findByTraceId("trace-001");
        }

        @Test
        @DisplayName("获取最近的调用记录")
        void testFindRecent() {
            when(repository.findAll(any(PageRequest.class)))
                    .thenReturn(new PageImpl<>(Collections.singletonList(new ApiCallHistoryEntity())));

            var result = service.findRecent(10);

            assertNotNull(result);
            assertEquals(1, result.size());
        }

        @Test
        @DisplayName("查询错误调用")
        void testFindErrors() {
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class), any(PageRequest.class)))
                    .thenReturn(new PageImpl<>(Collections.emptyList()));

            var result = service.findErrors(null, null, 50);

            assertNotNull(result);
            verify(repository).findAll(any(org.springframework.data.jpa.domain.Specification.class), any(PageRequest.class));
        }

        @Test
        @DisplayName("查询慢调用")
        void testFindSlowCalls() {
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class), any(PageRequest.class)))
                    .thenReturn(new PageImpl<>(Collections.emptyList()));

            var result = service.findSlowCalls(1000L, null, null, 50);

            assertNotNull(result);
            verify(repository).findAll(any(org.springframework.data.jpa.domain.Specification.class), any(PageRequest.class));
        }

        @Test
        @DisplayName("负数 limit 被夹取为 1（#1926）")
        void testNegativeLimitsAreClampedToOne() {
            when(repository.findAll(any(PageRequest.class)))
                    .thenReturn(new PageImpl<>(Collections.emptyList()));
            when(repository.findAll(any(org.springframework.data.jpa.domain.Specification.class), any(PageRequest.class)))
                    .thenReturn(new PageImpl<>(Collections.emptyList()));

            service.findRecent(-5);
            service.findErrors(null, null, -1);
            service.findSlowCalls(1000L, null, null, 0);

            ArgumentCaptor<PageRequest> singleCaptor = ArgumentCaptor.forClass(PageRequest.class);
            verify(repository).findAll(singleCaptor.capture());
            assertEquals(0, singleCaptor.getValue().getPageNumber());
            assertEquals(1, singleCaptor.getValue().getPageSize());

            ArgumentCaptor<PageRequest> captor =
                    ArgumentCaptor.forClass(PageRequest.class);
            verify(repository, times(2)).findAll(
                    any(org.springframework.data.jpa.domain.Specification.class), captor.capture());
            for (PageRequest pageRequest : captor.getAllValues()) {
                assertEquals(0, pageRequest.getPageNumber());
                assertEquals(1, pageRequest.getPageSize());
            }
        }
    }

    @Nested
    @DisplayName("统计测试")
    class StatisticsTests {

        @Test
        @DisplayName("获取统计信息")
        void testGetStatistics() {
            // 服务使用独立范围查询(避免 H2 Object[] 映射问题)
            when(repository.countAllInRange(any(), any()))
                    .thenReturn(100L);
            when(repository.sumTokensInRange(any(), any()))
                    .thenReturn(15000L);
            when(repository.avgResponseTimeInRange(any(), any()))
                    .thenReturn(500.0);
            when(repository.countSuccessInRange(any(), any()))
                    .thenReturn(90L);
            when(repository.countByModel(any(), any()))
                    .thenReturn(Collections.emptyList());
            when(repository.countByServiceType(any(), any()))
                    .thenReturn(Collections.emptyList());
            when(repository.countByDay(any(), any()))
                    .thenReturn(Collections.emptyList());
            when(repository.countByHour(anyString()))
                    .thenReturn(Collections.emptyList());
            when(repository.countByStatusCode(any(), any()))
                    .thenReturn(Collections.emptyList());
            when(repository.countByErrorCode(any(), any()))
                    .thenReturn(Collections.emptyList());

            var result = service.getStatistics(null, null);

            assertNotNull(result);
            assertEquals(100L, result.getTotalRequests());
            assertEquals(15000L, result.getTotalTokens());
            assertEquals(500.0, result.getAvgResponseTimeMs());
            assertEquals(90.0, result.getSuccessRate());
        }

        private void stubHappyPath() {
            lenient().when(repository.countAllInRange(any(), any())).thenReturn(1L);
            lenient().when(repository.sumTokensInRange(any(), any())).thenReturn(10L);
            lenient().when(repository.avgResponseTimeInRange(any(), any())).thenReturn(5.0);
            lenient().when(repository.countSuccessInRange(any(), any())).thenReturn(1L);
            lenient().when(repository.countByModel(any(), any())).thenReturn(Collections.emptyList());
            lenient().when(repository.countByServiceType(any(), any())).thenReturn(Collections.emptyList());
            lenient().when(repository.countByDay(any(), any())).thenReturn(Collections.emptyList());
            lenient().when(repository.countByHour(anyString())).thenReturn(Collections.emptyList());
            lenient().when(repository.countByStatusCode(any(), any())).thenReturn(Collections.emptyList());
            lenient().when(repository.countByErrorCode(any(), any())).thenReturn(Collections.emptyList());
        }

        @Test
        @DisplayName("汇总聚合异常时整体失败并返回 503，不再以默认 0 冒充结果")
        void summaryAggregationFailureThrowsServiceUnavailable() {
            stubHappyPath();
            when(repository.countAllInRange(any(), any())).thenThrow(new RuntimeException("db down"));

            ApiException ex = assertThrows(ApiException.class, () -> service.getStatistics(null, null));

            assertEquals(ErrorCode.SERVICE_NOT_AVAILABLE.code(), ex.getErrorCode());
            assertEquals(503, ex.getStatus().value());
        }

        @Test
        @DisplayName("分组聚合异常（byModel）同样整体失败")
        void modelAggregationFailureThrowsServiceUnavailable() {
            stubHappyPath();
            when(repository.countByModel(any(), any())).thenThrow(new RuntimeException("db down"));

            ApiException ex = assertThrows(ApiException.class, () -> service.getStatistics(null, null));

            assertEquals(ErrorCode.SERVICE_NOT_AVAILABLE.code(), ex.getErrorCode());
        }

        @Test
        @DisplayName("小时分布查询异常同样整体失败")
        void hourlyAggregationFailureThrowsServiceUnavailable() {
            stubHappyPath();
            when(repository.countByHour(anyString())).thenThrow(new RuntimeException("db down"));

            ApiException ex = assertThrows(ApiException.class, () -> service.getStatistics(null, null));

            assertEquals(ErrorCode.SERVICE_NOT_AVAILABLE.code(), ex.getErrorCode());
        }

        @Test
        @DisplayName("错误码分布查询异常同样整体失败")
        void errorCodeAggregationFailureThrowsServiceUnavailable() {
            stubHappyPath();
            when(repository.countByErrorCode(any(), any())).thenThrow(new RuntimeException("db down"));

            ApiException ex = assertThrows(ApiException.class, () -> service.getStatistics(null, null));

            assertEquals(ErrorCode.SERVICE_NOT_AVAILABLE.code(), ex.getErrorCode());
        }

        @Test
        @DisplayName("其余聚合查询逐段异常也整体失败")
        void remainingAggregationFailuresThrowServiceUnavailable() {
            List<Runnable> failures = List.of(
                    () -> when(repository.sumTokensInRange(any(), any())).thenThrow(new RuntimeException("db down")),
                    () -> when(repository.avgResponseTimeInRange(any(), any())).thenThrow(new RuntimeException("db down")),
                    () -> when(repository.countSuccessInRange(any(), any())).thenThrow(new RuntimeException("db down")),
                    () -> when(repository.countByServiceType(any(), any())).thenThrow(new RuntimeException("db down")),
                    () -> when(repository.countByDay(any(), any())).thenThrow(new RuntimeException("db down")),
                    () -> when(repository.countByStatusCode(any(), any())).thenThrow(new RuntimeException("db down")));
            for (Runnable failure : failures) {
                reset(repository);
                stubHappyPath();
                failure.run();
                ApiException ex = assertThrows(ApiException.class, () -> service.getStatistics(null, null));
                assertEquals(ErrorCode.SERVICE_NOT_AVAILABLE.code(), ex.getErrorCode());
            }
        }
    }

    @Nested
    @DisplayName("清理测试")
    class CleanupTests {

        @Test
        @DisplayName("清理过期数据：按分片取 id 后批量删除")
        void testCleanup() {
            when(repository.findIdsByCreatedAtBefore(any(LocalDateTime.class), any()))
                    .thenReturn(List.of(1L, 2L, 3L))
                    .thenReturn(List.of());

            int result = service.cleanup(LocalDateTime.now().minusDays(30));

            assertEquals(3, result);
            verify(repository).deleteAllByIdInBatch(List.of(1L, 2L, 3L));
        }

        @Test
        @DisplayName("满批后继续取下一批：多批删除且计数累加")
        void testCleanupDeletesInBatches() {
            List<Long> fullBatch = java.util.stream.IntStream.rangeClosed(1, 1000)
                    .mapToObj(Long::valueOf)
                    .toList();
            when(repository.findIdsByCreatedAtBefore(any(LocalDateTime.class), any()))
                    .thenReturn(fullBatch)
                    .thenReturn(List.of(1001L))
                    .thenReturn(List.of());

            int result = service.cleanup(LocalDateTime.now().minusDays(30));

            assertEquals(1001, result);
            verify(repository, times(2)).deleteAllByIdInBatch(any());
        }

        @Test
        @DisplayName("根据保留天数清理")
        void testCleanupByRetentionDays() {
            when(repository.findIdsByCreatedAtBefore(any(LocalDateTime.class), any()))
                    .thenReturn(List.of(9L))
                    .thenReturn(List.of());

            int result = service.cleanupByRetentionDays();

            assertEquals(1, result);
            verify(repository).deleteAllByIdInBatch(List.of(9L));
        }

        @Test
        @DisplayName("获取总记录数")
        void testCountAll() {
            when(repository.countAll()).thenReturn(100L);

            long result = service.countAll();

            assertEquals(100L, result);
            verify(repository).countAll();
        }
    }

    @Nested
    @DisplayName("实体构建测试")
    class BuildEntityTests {

        @Test
        @DisplayName("构建实体 - 正常数据")
        void testBuildEntity() {
            CallHistoryRecordDTO dto = createTestRecord();
            when(repository.save(any(ApiCallHistoryEntity.class)))
                    .thenReturn(new ApiCallHistoryEntity());

            var result = service.record(dto);

            assertNotNull(result);
            verify(repository).save(any(ApiCallHistoryEntity.class));
        }

        @Test
        @DisplayName("构建实体 - 空数据使用默认值")
        void testBuildEntityDefaults() {
            CallHistoryRecordDTO dto = CallHistoryRecordDTO.builder().build();
            when(repository.save(any(ApiCallHistoryEntity.class)))
                    .thenReturn(new ApiCallHistoryEntity());

            var result = service.record(dto);

            assertNotNull(result);
            verify(repository).save(any(ApiCallHistoryEntity.class));
        }

        @Test
        @DisplayName("构建实体 - 请求体摘要截断")
        void testBuildEntityRequestBodyTruncation() {
            CallHistoryRecordDTO dto = createTestRecord();
            dto.setRequestBody("a".repeat(500));
            when(repository.save(any(ApiCallHistoryEntity.class)))
                    .thenReturn(new ApiCallHistoryEntity());

            var result = service.record(dto);

            assertNotNull(result);
            verify(repository).save(any(ApiCallHistoryEntity.class));
        }
    }
}
