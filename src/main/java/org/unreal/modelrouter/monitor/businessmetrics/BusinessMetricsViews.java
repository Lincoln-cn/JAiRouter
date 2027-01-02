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

    /**
     * 对比窗口内某个指标的基线与变化率。<br>
     * {@code changePct = (current - baseline) / |baseline| * 100}，分母为 0 或任一值为 null 时为 null。
     */
    public record ComparedMetric(
            MetricValue baseline,
            @JsonInclude(JsonInclude.Include.ALWAYS) Double changePct) {
    }

    /**
     * summary 的对比结果：基线窗口（经保留期裁剪后的有效窗口见 range）与逐指标基线值。
     */
    public record SummaryComparison(
            String compare,
            Range range,
            Map<String, ComparedMetric> metrics) {
    }

    /**
     * timeseries 的对比结果：基线窗口信息（逐桶基线与变化率在 {@link TimeseriesPoint} 上）。
     */
    public record TimeseriesComparison(
            String compare,
            Range range) {
    }

    /**
     * summary 响应。<br>
     * comparison 未请求或基线完全超出保留期时为 null（显式序列化）；baselineUnavailable=true
     * 表示对比窗口完全落在保留期之外（不伪造基线）；baselineClamped=true 表示基线被裁剪到保留期边界。
     */
    public record Summary(
            Range range,
            @JsonInclude(JsonInclude.Include.ALWAYS) String currency,
            Map<String, MetricValue> metrics,
            @JsonInclude(JsonInclude.Include.ALWAYS) SummaryComparison comparison,
            boolean baselineClamped,
            boolean baselineUnavailable) {

        public Summary(final Range range,
                       final String currency,
                       final Map<String, MetricValue> metrics) {
            this(range, currency, metrics, null, false, false);
        }
    }

    public record TimeseriesPoint(
            String bucketStart,
            String bucketEnd,
            @JsonInclude(JsonInclude.Include.ALWAYS) Object value,
            long sampleCount,
            Object baselineValue,
            Double changePct) {

        public TimeseriesPoint(final String bucketStart,
                               final String bucketEnd,
                               final Object value,
                               final long sampleCount) {
            this(bucketStart, bucketEnd, value, sampleCount, null, null);
        }
    }

    public record Timeseries(
            Range range,
            @JsonInclude(JsonInclude.Include.ALWAYS) String currency,
            String bucket,
            Map<String, List<TimeseriesPoint>> series,
            @JsonInclude(JsonInclude.Include.ALWAYS) TimeseriesComparison comparison,
            boolean baselineClamped,
            boolean baselineUnavailable) {

        public Timeseries(final Range range,
                          final String currency,
                          final String bucket,
                          final Map<String, List<TimeseriesPoint>> series) {
            this(range, currency, bucket, series, null, false, false);
        }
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
