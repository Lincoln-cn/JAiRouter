package org.unreal.modelrouter.monitor.rejection;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.List;
import java.util.Map;

/**
 * 限流拒绝统计 API 的响应视图（v3.13.1 R，issue #2180）。
 *
 * <p>全局 Jackson 配置会省略 null 字段；本视图没有必须显式出现的 null 值，
 * 仅 {@code BreakdownRow.key}（分组键可为 null，例如未归属用户/API Key 的拒绝事件）
 * 显式声明 {@link JsonInclude.Include#ALWAYS}。</p>
 */
public final class RejectionStatsViews {

    private RejectionStatsViews() {
    }

    /**
     * 时间范围：from/to 是请求（或默认）窗口，effectiveFrom/effectiveTo 是经保留期裁剪后的实际查询窗口。
     */
    public record Range(
            String from,
            String to,
            String effectiveFrom,
            String effectiveTo,
            boolean clamped) {
    }

    /**
     * 汇总：总数与按原因分组的计数（九个原因全部出现，无样本为 0）。
     */
    public record Summary(Range range, long total, Map<String, Long> byReason) {
    }

    /**
     * 时间序列的一个桶；桶内无事件时 count=0。
     */
    public record TimeseriesPoint(String bucketStart, String bucketEnd, long count) {
    }

    public record Timeseries(Range range, String bucket, List<TimeseriesPoint> points) {
    }

    /**
     * 分组分解的一行；key 可为 null（事件里该维度为空），排序时始终排在最后。
     */
    public record BreakdownRow(
            @JsonInclude(JsonInclude.Include.ALWAYS) String key,
            long count) {
    }

    public record Breakdown(
            Range range,
            String groupBy,
            List<BreakdownRow> rows,
            long totalElements,
            int totalPages,
            int page,
            int size) {
    }
}
