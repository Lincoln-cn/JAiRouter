package org.unreal.modelrouter.monitor.tracing.exporter;

import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;

import java.util.Collection;

/**
 * 空 Span 导出器：当日志导出器被关闭（{@code jairouter.tracing.exporter.logging.enabled=false}）时使用，
 * 不输出任何 span 但保留导出链路可正常 flush/shutdown（issue #2139）。
 */
public final class NoopSpanExporter implements SpanExporter {

    @Override
    public CompletableResultCode export(final Collection<SpanData> spans) {
        return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode flush() {
        return CompletableResultCode.ofSuccess();
    }

    @Override
    public CompletableResultCode shutdown() {
        return CompletableResultCode.ofSuccess();
    }
}
