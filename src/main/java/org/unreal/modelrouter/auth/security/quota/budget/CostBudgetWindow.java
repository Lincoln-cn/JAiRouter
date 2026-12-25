package org.unreal.modelrouter.auth.security.quota.budget;

import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.Objects;

/**
 * 成本预算的半开统计窗口 {@code [start, end)}。
 *
 * <p>按服务器默认时区的本地时间对齐：{@link CostBudgetPeriod#DAILY} 为自然日，
 * {@link CostBudgetPeriod#MONTHLY} 为自然月。窗口起点包含、终点不包含，恰好在午夜落库的用量
 * 只属于新窗口。</p>
 *
 * @param start 窗口起点（包含）
 * @param end   窗口终点（不包含）
 */
public record CostBudgetWindow(LocalDateTime start, LocalDateTime end) {

    /**
     * 计算参考时间所在的窗口。
     *
     * @param period    周期
     * @param reference 参考时间（通常是「当前时间」）
     * @return 对应的自然日 / 自然月窗口
     */
    public static CostBudgetWindow of(final CostBudgetPeriod period, final LocalDateTime reference) {
        Objects.requireNonNull(period, "period");
        Objects.requireNonNull(reference, "reference");
        return switch (period) {
            case DAILY -> new CostBudgetWindow(
                    reference.toLocalDate().atStartOfDay(),
                    reference.toLocalDate().plusDays(1).atStartOfDay());
            case MONTHLY -> {
                final YearMonth month = YearMonth.from(reference);
                yield new CostBudgetWindow(
                        month.atDay(1).atStartOfDay(),
                        month.plusMonths(1).atDay(1).atStartOfDay());
            }
        };
    }

    /**
     * @param time 待判断时间
     * @return 是否落在 {@code [start, end)} 内
     */
    public boolean contains(final LocalDateTime time) {
        Objects.requireNonNull(time, "time");
        return !time.isBefore(start) && time.isBefore(end);
    }
}
