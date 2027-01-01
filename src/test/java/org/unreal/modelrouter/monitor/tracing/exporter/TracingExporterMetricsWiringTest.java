package org.unreal.modelrouter.monitor.tracing.exporter;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import io.opentelemetry.exporter.logging.LoggingSpanExporter;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;
import org.unreal.modelrouter.monitor.tracing.config.TracingConfiguration;
import org.unreal.modelrouter.monitor.tracing.config.TracingExporterConfiguration;

@DisplayName("#2139 导出器装配接线")
class TracingExporterMetricsWiringTest {

    private TracingConfiguration loggingConfig(boolean loggingEnabled) {
        TracingConfiguration config = new TracingConfiguration();
        config.getExporter().setType("logging");
        config.getExporter().getLogging().setEnabled(loggingEnabled);
        return config;
    }

    @Test
    void wrapsSelectedExporterAndRecordsSuccessfulExport() {
        TracingExporterConfiguration configuration =
            new TracingExporterConfiguration(loggingConfig(true), new MockEnvironment());
        MetricsCollector metricsCollector = mock(MetricsCollector.class);
        ReflectionTestUtils.setField(configuration, "metricsCollector", metricsCollector);

        SpanExporter exporter = configuration.spanExporter();

        assertInstanceOf(MetricsRecordingSpanExporter.class, exporter);
        assertTrue(exporter.export(List.of()).isSuccess());
        verify(metricsCollector).recordTraceExport(eq("logging"), anyLong(), eq(true), eq(0));
    }

    @Test
    void disabledLoggingExporterBecomesNoopWithoutMetrics() {
        TracingExporterConfiguration configuration =
            new TracingExporterConfiguration(loggingConfig(false), new MockEnvironment());

        assertInstanceOf(NoopSpanExporter.class, configuration.spanExporter());
    }

    @Test
    void enabledLoggingExporterIsResponsibleOnlyForLoggingOutputWhenMetricsAreOff() {
        TracingExporterConfiguration configuration =
            new TracingExporterConfiguration(loggingConfig(true), new MockEnvironment());

        assertInstanceOf(LoggingSpanExporter.class, configuration.spanExporter());
    }
}
