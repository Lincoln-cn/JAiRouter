package org.unreal.modelrouter.monitor.tracing.exporter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.monitor.tracing.query.TraceQueryService.SpanRecord;
import org.unreal.modelrouter.monitor.tracing.query.TraceQueryService.TraceExportRequest;
import org.unreal.modelrouter.monitor.tracing.query.TraceQueryService.TraceExportResult;
import org.unreal.modelrouter.monitor.tracing.query.TraceQueryService.TraceRecord;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * TraceExporter 单元测试
 *
 * 测试覆盖：
 * - exportTraces: 时间过滤、格式选择、数量限制
 * - exportAsJson: 空列表、单条、多条记录
 * - exportAsCsv: 空列表、单条、多条记录
 * - exportAsDetailedJson: Span信息包含
 */
@DisplayName("TraceExporter 单元测试")
class TraceExporterTest {

    private TraceExporter exporter;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        exporter = new TraceExporter();
    }

    private SpanRecord createSpan(String spanId, String traceId, String operation,
                                  double duration, boolean error, String statusCode) {
        Instant now = Instant.now();
        return new SpanRecord(
            spanId, traceId, operation,
            now.minusMillis((long) duration), now,
            duration, error, statusCode, new HashMap<>()
        );
    }

    private TraceRecord createTraceWithTime(String traceId, String serviceName,
                                            List<SpanRecord> spans, double duration, Instant createdAt) {
        return new TraceRecord(traceId, serviceName, spans, duration, createdAt);
    }

    @Nested
    @DisplayName("exportTraces 测试")
    class ExportTracesTest {

        @Test
        @DisplayName("空列表导出")
        void testEmptyList() {
            List<TraceRecord> traces = new ArrayList<>();
            TraceExportRequest request = new TraceExportRequest(
                Instant.now().minusSeconds(3600),
                Instant.now().plusSeconds(1000),
                "json",
                100
            );

            TraceExportResult result = exporter.exportTraces(traces, request);

            assertEquals(0, result.getRecordCount());
            assertEquals("json", result.getFormat());
            assertNotNull(result.getData());
        }

        @Test
        @DisplayName("负数 maxRecords 返回空结果而不抛异常")
        void testNegativeMaxRecordsReturnsEmpty() {
            Instant now = Instant.now();
            SpanRecord span = createSpan("span-1", "trace-1", "test-op", 100.0, false, "200");
            TraceRecord trace = createTraceWithTime("trace-1", "test-service", List.of(span), 100.0, now);
            TraceExportRequest request = new TraceExportRequest(
                now.minusSeconds(1000),
                now.plusSeconds(1000),
                "json",
                -1
            );

            TraceExportResult result = exporter.exportTraces(List.of(trace), request);

            assertEquals(0, result.getRecordCount());
            assertEquals("json", result.getFormat());
        }

        @Test
        @DisplayName("null format 按 json 回落且不抛 NPE")
        void testNullFormatFallsBackToJson() {
            Instant now = Instant.now();
            SpanRecord span = createSpan("span-1", "trace-1", "test-op", 100.0, false, "200");
            TraceRecord trace = createTraceWithTime("trace-1", "test-service", List.of(span), 100.0, now);
            TraceExportRequest request = new TraceExportRequest(
                now.minusSeconds(1000),
                now.plusSeconds(1000),
                null,
                100
            );

            TraceExportResult result = exporter.exportTraces(List.of(trace), request);

            assertEquals(1, result.getRecordCount());
            assertEquals("json", result.getFormat());
            assertEquals("trace-1", objectMapper.readTree(result.getData())
                .path("traces").get(0).path("traceId").asText());
        }

        @Test
        @DisplayName("单条记录JSON导出")
        void testSingleTraceJson() {
            Instant now = Instant.now();
            SpanRecord span = createSpan("span-1", "trace-1", "test-op", 100.0, false, "200");
            TraceRecord trace = createTraceWithTime("trace-1", "test-service", List.of(span), 100.0, now);

            List<TraceRecord> traces = List.of(trace);

            TraceExportRequest request = new TraceExportRequest(
                now.minusSeconds(1000),
                now.plusSeconds(1000),
                "json",
                100
            );

            TraceExportResult result = exporter.exportTraces(traces, request);

            assertEquals(1, result.getRecordCount());
            assertEquals("json", result.getFormat());
            assertEquals("trace-1", objectMapper.readTree(result.getData())
                .path("traces").get(0).path("traceId").asText());
        }

        @Test
        @DisplayName("多条记录CSV导出")
        void testMultipleTracesCsv() {
            Instant now = Instant.now();

            SpanRecord span1 = createSpan("span-1", "trace-1", "op1", 50.0, false, "200");
            TraceRecord trace1 = createTraceWithTime("trace-1", "service-a", List.of(span1), 50.0, now);

            SpanRecord span2 = createSpan("span-2", "trace-2", "op2", 150.0, true, "500");
            TraceRecord trace2 = createTraceWithTime("trace-2", "service-b", List.of(span2), 150.0, now);

            List<TraceRecord> traces = List.of(trace1, trace2);

            TraceExportRequest request = new TraceExportRequest(
                now.minusSeconds(1000),
                now.plusSeconds(1000),
                "csv",
                100
            );

            TraceExportResult result = exporter.exportTraces(traces, request);

            assertEquals(2, result.getRecordCount());
            assertEquals("csv", result.getFormat());
            assertTrue(result.getData().contains("traceId,serviceName,duration,spanCount,createdAt"));
            assertTrue(result.getData().contains("trace-1"));
            assertTrue(result.getData().contains("trace-2"));
        }

        @Test
        @DisplayName("时间范围过滤")
        void testTimeRangeFilter() {
            Instant now = Instant.now();
            Instant oldTime = now.minusSeconds(7200); // 2小时前

            TraceRecord oldTrace = createTraceWithTime("old-trace", "service-old", new ArrayList<>(), 100.0, oldTime);
            TraceRecord recentTrace = createTraceWithTime("recent-trace", "service-recent", new ArrayList<>(), 100.0, now);

            List<TraceRecord> traces = List.of(oldTrace, recentTrace);

            // 查询最近1小时
            TraceExportRequest request = new TraceExportRequest(
                now.minusSeconds(3600),
                now.plusSeconds(1000),
                "json",
                100
            );

            TraceExportResult result = exporter.exportTraces(traces, request);

            assertEquals(1, result.getRecordCount());
            assertTrue(result.getData().contains("recent-trace"));
            assertFalse(result.getData().contains("old-trace"));
        }

        @Test
        @DisplayName("时间上下界均为 null 时导出全部记录而不抛 NPE")
        void testNullTimeBoundsExportAll() {
            Instant now = Instant.now();
            TraceRecord oldTrace = createTraceWithTime("old-trace", "service-old", new ArrayList<>(), 100.0, now.minusSeconds(7200));
            TraceRecord recentTrace = createTraceWithTime("recent-trace", "service-recent", new ArrayList<>(), 100.0, now);
            TraceExportRequest request = new TraceExportRequest(null, null, "json", 100);

            TraceExportResult result = exporter.exportTraces(List.of(oldTrace, recentTrace), request);

            assertEquals(2, result.getRecordCount());
            assertTrue(result.getData().contains("old-trace"));
            assertTrue(result.getData().contains("recent-trace"));
        }

        @Test
        @DisplayName("仅 startTime 为 null 时按 endTime 过滤")
        void testNullStartTimeFiltersByEndTime() {
            Instant now = Instant.now();
            TraceRecord oldTrace = createTraceWithTime("old-trace", "service-old", new ArrayList<>(), 100.0, now.minusSeconds(7200));
            TraceRecord recentTrace = createTraceWithTime("recent-trace", "service-recent", new ArrayList<>(), 100.0, now);
            TraceExportRequest request = new TraceExportRequest(null, now.minusSeconds(3600), "json", 100);

            TraceExportResult result = exporter.exportTraces(List.of(oldTrace, recentTrace), request);

            assertEquals(1, result.getRecordCount());
            assertTrue(result.getData().contains("old-trace"));
            assertFalse(result.getData().contains("recent-trace"));
        }

        @Test
        @DisplayName("仅 endTime 为 null 时按 startTime 过滤")
        void testNullEndTimeFiltersByStartTime() {
            Instant now = Instant.now();
            TraceRecord oldTrace = createTraceWithTime("old-trace", "service-old", new ArrayList<>(), 100.0, now.minusSeconds(7200));
            TraceRecord recentTrace = createTraceWithTime("recent-trace", "service-recent", new ArrayList<>(), 100.0, now);
            TraceExportRequest request = new TraceExportRequest(now.minusSeconds(3600), null, "json", 100);

            TraceExportResult result = exporter.exportTraces(List.of(oldTrace, recentTrace), request);

            assertEquals(1, result.getRecordCount());
            assertTrue(result.getData().contains("recent-trace"));
            assertFalse(result.getData().contains("old-trace"));
        }

        @Test
        @DisplayName("数量限制测试")
        void testMaxRecordsLimit() {
            Instant now = Instant.now();

            List<TraceRecord> traces = new ArrayList<>();
            for (int i = 1; i <= 10; i++) {
                TraceRecord trace = createTraceWithTime("trace-" + i, "service-" + i, new ArrayList<>(), 100.0, now);
                traces.add(trace);
            }

            // 限制导出3条
            TraceExportRequest request = new TraceExportRequest(
                now.minusSeconds(1000),
                now.plusSeconds(1000),
                "json",
                3
            );

            TraceExportResult result = exporter.exportTraces(traces, request);

            assertEquals(3, result.getRecordCount());
        }

        @Test
        @DisplayName("默认格式JSON")
        void testDefaultFormat() {
            Instant now = Instant.now();
            TraceRecord trace = createTraceWithTime("trace-1", "service", new ArrayList<>(), 100.0, now);

            List<TraceRecord> traces = List.of(trace);

            TraceExportRequest request = new TraceExportRequest(
                now.minusSeconds(1000),
                now.plusSeconds(1000),
                "unknown", // 未知格式
                100
            );

            TraceExportResult result = exporter.exportTraces(traces, request);

            assertEquals("unknown", result.getFormat());
            assertEquals(1, objectMapper.readTree(result.getData()).path("traces").size());
        }
    }

    @Nested
    @DisplayName("exportAsJson 测试")
    class ExportAsJsonTest {

        @Test
        @DisplayName("空列表导出")
        void testEmptyList() {
            List<TraceRecord> traces = new ArrayList<>();
            String json = exporter.exportAsJson(traces);

            JsonNode root = objectMapper.readTree(json);
            assertTrue(root.has("traces"));
            assertTrue(root.path("traces").isArray());
            assertEquals(0, root.path("traces").size());
        }

        @Test
        @DisplayName("单条记录导出")
        void testSingleTrace() {
            Instant now = Instant.now();
            SpanRecord span = createSpan("span-1", "trace-1", "op", 100.0, false, "200");
            TraceRecord trace = createTraceWithTime("trace-1", "service", List.of(span), 100.0, now);

            String json = exporter.exportAsJson(List.of(trace));

            JsonNode node = objectMapper.readTree(json).path("traces").get(0);
            assertEquals("trace-1", node.path("traceId").asText());
            assertEquals("service", node.path("serviceName").asText());
            assertEquals(100.0, node.path("duration").asDouble());
            assertEquals(1, node.path("spanCount").asInt());
        }

        @Test
        @DisplayName("多条记录导出")
        void testMultipleTraces() {
            Instant now = Instant.now();

            TraceRecord trace1 = createTraceWithTime("trace-1", "service-a", new ArrayList<>(), 50.0, now);
            TraceRecord trace2 = createTraceWithTime("trace-2", "service-b", new ArrayList<>(), 150.0, now);

            String json = exporter.exportAsJson(List.of(trace1, trace2));

            JsonNode traces = objectMapper.readTree(json).path("traces");
            assertEquals(2, traces.size());
            assertEquals("trace-1", traces.get(0).path("traceId").asText());
            assertEquals("trace-2", traces.get(1).path("traceId").asText());
        }

        @Test
        @DisplayName("特殊字符按 JSON 规则转义")
        void testSpecialCharactersEscaped() {
            Instant now = Instant.now();
            String tricky = "trace\"x\nnext";
            TraceRecord trace = createTraceWithTime(tricky, "svc\\name", new ArrayList<>(), 10.0, now);

            String json = exporter.exportAsJson(List.of(trace));

            JsonNode node = objectMapper.readTree(json).path("traces").get(0);
            assertEquals(tricky, node.path("traceId").asText());
            assertEquals("svc\\name", node.path("serviceName").asText());
        }
    }

    @Nested
    @DisplayName("exportAsCsv 测试")
    class ExportAsCsvTest {

        @Test
        @DisplayName("空列表导出")
        void testEmptyList() {
            List<TraceRecord> traces = new ArrayList<>();
            String csv = exporter.exportAsCsv(traces);

            assertEquals("traceId,serviceName,duration,spanCount,createdAt\n", csv);
        }

        @Test
        @DisplayName("单条记录导出")
        void testSingleTrace() {
            Instant now = Instant.now();
            TraceRecord trace = createTraceWithTime("trace-1", "service", new ArrayList<>(), 100.0, now);

            String csv = exporter.exportAsCsv(List.of(trace));

            assertTrue(csv.startsWith("traceId,serviceName,duration,spanCount,createdAt\n"));
            assertTrue(csv.contains("trace-1"));
            assertTrue(csv.contains("service"));
            assertTrue(csv.contains("100.0"));
        }

        @Test
        @DisplayName("多条记录导出")
        void testMultipleTraces() {
            Instant now = Instant.now();

            TraceRecord trace1 = createTraceWithTime("trace-1", "service-a", new ArrayList<>(), 50.0, now);
            TraceRecord trace2 = createTraceWithTime("trace-2", "service-b", new ArrayList<>(), 150.0, now);

            String csv = exporter.exportAsCsv(List.of(trace1, trace2));

            assertTrue(csv.contains("trace-1"));
            assertTrue(csv.contains("trace-2"));
        }

        @Test
        @DisplayName("逗号、引号、换行与公式前缀按 CSV 规则转义")
        void testCsvEscaping() {
            Instant now = Instant.now();
            TraceRecord trace = createTraceWithTime(
                "=cmd,\"x\"", "svc\nline", new ArrayList<>(), 10.0, now);

            String csv = exporter.exportAsCsv(List.of(trace));

            assertTrue(csv.contains("\"'=cmd,\"\"x\"\"\""), "公式前缀应与逗号/引号一起正确转义: " + csv);
            assertTrue(csv.contains("\"svc\nline\""), "换行应整体加引号: " + csv);
        }
    }

    @Nested
    @DisplayName("exportAsDetailedJson 测试")
    class ExportAsDetailedJsonTest {

        @Test
        @DisplayName("包含Span信息")
        void testContainsSpanInfo() {
            Instant now = Instant.now();

            SpanRecord span1 = createSpan("span-1", "trace-1", "operation-1", 50.0, false, "200");
            SpanRecord span2 = createSpan("span-2", "trace-1", "operation-2", 100.0, true, "500");

            TraceRecord trace = createTraceWithTime("trace-1", "service", List.of(span1, span2), 150.0, now);

            String json = exporter.exportAsDetailedJson(List.of(trace));

            JsonNode spans = objectMapper.readTree(json).path("traces").get(0).path("spans");
            assertEquals(2, spans.size());
            assertEquals("span-1", spans.get(0).path("spanId").asText());
            assertEquals("span-2", spans.get(1).path("spanId").asText());
            assertEquals("operation-1", spans.get(0).path("operationName").asText());
            assertFalse(spans.get(0).path("error").asBoolean());
            assertTrue(spans.get(1).path("error").asBoolean());
        }

        @Test
        @DisplayName("空Span列表")
        void testEmptySpans() {
            Instant now = Instant.now();
            TraceRecord trace = createTraceWithTime("trace-1", "service", new ArrayList<>(), 100.0, now);

            String json = exporter.exportAsDetailedJson(List.of(trace));

            JsonNode spans = objectMapper.readTree(json).path("traces").get(0).path("spans");
            assertTrue(spans.isArray());
            assertEquals(0, spans.size());
        }
    }
}
