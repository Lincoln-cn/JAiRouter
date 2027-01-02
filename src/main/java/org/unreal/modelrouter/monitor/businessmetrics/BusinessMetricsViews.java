package org.unreal.modelrouter.monitor.businessmetrics;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;

/**
 * 业务指标 API 的响应视图（v3.13 B1，issue #2159）。
 *
 * <p>全局 Jackson 配置是 NON_NULL（值+内容），而契约要求 {@code value=null}、
 * {@code currency=null}、{@code key=null} 显式出现，因此这些字段逐一声明
 * {@link JsonInclude.Include#ALWAYS}。</p>
 */
public final class BusinessMetricsViews {

    private BusinessMetricsViews() {
    }

    /**
     * 接口响应里的时间范围。<br>
     * from/to 是请求（或默认）窗口；effectiveFrom/effectiveTo 是经过保留期裁剪后真正查询的窗口。
     */
    public record Range(
            String from,
            String to,
            String effectiveFrom,
            String effectiveTo,
            boolean clamped) {
    }

    /**
     * 单个指标的聚合结果。{@code value} 在无样本或分母为 0 时为 null，必须显式序列化。
     */
    public record MetricValue(
            @JsonInclude(JsonInclude.Include.ALWAYS) Object value,
            long sampleCount,
            String unit) {
    }

    /**
     * 目录条目。
     */
    public record MetricInfo(
            String key,
            String name,
            String unit,
            String source,
            int retentionDays,
            List<String> dimensions,
            boolean requiresCurrency,
            boolean derived,
            String expression,
            String note) {
    }

    public record Catalog(List<MetricInfo> items) {
    }

    public record Summary(
            Range range,
            @JsonInclude(JsonInclude.Include.ALWAYS) String currency,
            Map<String, MetricValue> metrics) {
    }

    public record TimeseriesPoint(
            String bucketStart,
            String bucketEnd,
            @JsonInclude(JsonInclude.Include.ALWAYS) Object value,
            long sampleCount) {
    }

    public record Timeseries(
            Range range,
            @JsonInclude(JsonInclude.Include.ALWAYS) String currency,
            String bucket,
            Map<String, List<TimeseriesPoint>> series) {
    }

    public record BreakdownRow(
            @JsonInclude(JsonInclude.Include.ALWAYS) String key,
            String label,
            Map<String, MetricValue> values) {
    }

    public record Breakdown(
            Range range,
            @JsonInclude(JsonInclude.Include.ALWAYS) String currency,
            String groupBy,
            List<BreakdownRow> rows,
            int totalElements,
            int totalPages,
            int page,
            int size) {
    }
}
