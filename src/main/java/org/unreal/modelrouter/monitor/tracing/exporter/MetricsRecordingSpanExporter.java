package org.unreal.modelrouter.monitor.tracing.exporter;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import lombok.extern.slf4j.Slf4j;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;

import java.util.Collection;
import java.util.concurrent.TimeUnit;

/**
 * 为 Span 导出器记录导出指标（issue #2139）。
 *
 * <p>导出结果由 {@link SpanExporter#export(Collection)} 返回的 {@link CompletableResultCode} 异步完成，
 * 这里通过 {@code whenComplete} 在真正完成时记录成功/失败与耗时，避免把「已提交」误记成「已成功」。</p>
 */
@Slf4j
public final class MetricsRecordingSpanExporter implements SpanExporter {

    private final SpanExporter delegate;
    private final String exporterType;
    private final MetricsCollector metricsCollector;

    public MetricsRecordingSpanExporter(final SpanExporter delegate, final String exporterType,
                                        final MetricsCollector metricsCollector) {
        this.delegate = delegate;
        this.exporterType = exporterType;
        this.metricsCollector = metricsCollector;
    }

    @Override
    public CompletableResultCode export(final Collection<SpanData> spans) {
        final long startNanos = System.nanoTime();
        final int batchSize = spans == null ? 0 : spans.size();

        final CompletableResultCode result;
        try {
            result = delegate.export(spans);
        } catch (RuntimeException e) {
            log.debug("Span 导出器抛出异常，记录失败指标: exporter={}", exporterType, e);
            record(startNanos, false, batchSize);
            return CompletableResultCode.ofFailure();
        }
        if (result == null) {
            record(startNanos, false, batchSize);
            return CompletableResultCode.ofFailure();
        }
        return result.whenComplete(() -> record(startNanos, result.isSuccess(), batchSize));
    }

    private void record(final long startNanos, final boolean success, final int batchSize) {
        try {
            metricsCollector.recordTraceExport(
                    exporterType,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos),
                    success,
                    batchSize);
        } catch (RuntimeException e) {
            log.debug("记录追踪导出指标失败: exporter={}", exporterType, e);
        }
    }

    @Override
    public CompletableResultCode flush() {
        return delegate.flush();
    }

    @Override
    public CompletableResultCode shutdown() {
        return delegate.shutdown();
    }
}
