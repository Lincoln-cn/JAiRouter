package org.unreal.modelrouter.monitor.tracing.exporter;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;

@DisplayName("#2139 导出器指标采集装饰器")
class MetricsRecordingSpanExporterTest {

    private final SpanExporter delegate = mock(SpanExporter.class);
    private final MetricsCollector metricsCollector = mock(MetricsCollector.class);
    private final MetricsRecordingSpanExporter exporter =
        new MetricsRecordingSpanExporter(delegate, "logging", metricsCollector);

    @Test
    void recordsSuccessWithBatchSizeWhenDelegateCompletesSuccessfully() {
        when(delegate.export(any())).thenReturn(CompletableResultCode.ofSuccess());

        CompletableResultCode result = exporter.export(List.of(mock(SpanData.class)));

        assertTrue(result.isSuccess());
        verify(metricsCollector).recordTraceExport(eq("logging"), anyLong(), eq(true), eq(1));
    }

    @Test
    void recordsFailureWhenDelegateReportsFailure() {
        CompletableResultCode failed = new CompletableResultCode();
        failed.fail();
        when(delegate.export(any())).thenReturn(failed);

        CompletableResultCode result = exporter.export(List.of());

        assertFalse(result.isSuccess());
        verify(metricsCollector).recordTraceExport(eq("logging"), anyLong(), eq(false), eq(0));
    }

    @Test
    void recordsFailureWhenDelegateThrows() {
        when(delegate.export(any())).thenThrow(new RuntimeException("export boom"));

        CompletableResultCode result = exporter.export(List.of(mock(SpanData.class)));

        assertFalse(result.isSuccess());
        verify(metricsCollector).recordTraceExport(eq("logging"), anyLong(), eq(false), eq(1));
    }

    @Test
    void recordsFailureWhenDelegateReturnsNull() {
        when(delegate.export(any())).thenReturn(null);

        CompletableResultCode result = exporter.export(List.of());

        assertFalse(result.isSuccess());
        verify(metricsCollector).recordTraceExport(eq("logging"), anyLong(), eq(false), eq(0));
    }

    @Test
    void metricsExceptionDoesNotBreakExportResult() {
        when(delegate.export(any())).thenReturn(CompletableResultCode.ofSuccess());
        doThrow(new RuntimeException("metrics down"))
            .when(metricsCollector).recordTraceExport(anyString(), anyLong(), anyBoolean(), anyInt());

        CompletableResultCode result = exporter.export(List.of(mock(SpanData.class)));

        assertTrue(result.isSuccess());
    }

    @Test
    void delegatesFlushAndShutdown() {
        CompletableResultCode flush = CompletableResultCode.ofSuccess();
        CompletableResultCode shutdown = CompletableResultCode.ofSuccess();
        when(delegate.flush()).thenReturn(flush);
        when(delegate.shutdown()).thenReturn(shutdown);

        assertSame(flush, exporter.flush());
        assertSame(shutdown, exporter.shutdown());
    }
}
