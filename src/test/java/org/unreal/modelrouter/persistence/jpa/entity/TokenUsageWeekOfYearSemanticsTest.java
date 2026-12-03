package org.unreal.modelrouter.persistence.jpa.entity;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.temporal.WeekFields;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * #1389：token_usage.week_of_year 的口径必须是 ISO-8601（周一为首日、首周含 1 月 4 日=「第一天最少 4 天」）。
 * <p>
 * 原注释写「ISO-8601 周数」，而 {@code @PrePersist} 实现用
 * {@code WeekFields.of(Locale.CHINA).weekOfWeekBasedYear()}；两者是否等价必须以断言钉死，
 * 否则跨年周边的周归属会静默漂移（周统计按 year+weekOfYear 分组，见 TokenUsageService#404）。
 */
@DisplayName("token 用量周字段的 ISO-8601 口径测试")
class TokenUsageWeekOfYearSemanticsTest {

    private static int weekOf(final LocalDateTime occurredAt) {
        final TokenUsageEntity entity = TokenUsageEntity.builder().occurredAt(occurredAt).build();
        entity.prePersist();
        return entity.getWeekOfYear();
    }

    @Test
    @DisplayName("ACC-711-001 2026-01-01 属于 2026 年第 1 周（ISO-8601）")
    void firstDayOf2026IsWeekOne() {
        assertEquals(1, weekOf(LocalDateTime.of(2026, 1, 1, 12, 0)), "2026-01-01 必须属于 ISO 2026-W1");
    }

    @Test
    @DisplayName("ACC-711-002 跨年周归属：2027-01-01 仍属 ISO 2026-W53，不得算 2027 第 1 周")
    void isoWeekBoundaryAcrossYear() {
        assertEquals(53, weekOf(LocalDateTime.of(2027, 1, 1, 12, 0)),
            "2027-01-01 是周五：ISO 首周需 4 天在新年（minimalDaysInFirstWeek=4）⇒ 属 2026-W53");
    }

    @Test
    @DisplayName("ACC-711-003 实现输出逐样本对齐 WeekFields.ISO（#1389 考证：Locale.CHINA 实测 SUNDAY+minimalDays=1，与 ISO 不等价）")
    void implementationFollowsIsoWeekFields() {
        // 考证（写死在断言里会跨 JDK 抖动，故只记在注释）：WeekFields.of(Locale.CHINA) 在本 JDK
        // 实测 firstDayOfWeek=SUNDAY、minimalDaysInFirstWeek=1，2027-01-01 会算成 2027-W1；
        // ISO 口径下它是 2026-W53 ⇒ 实现必须用 WeekFields.ISO，本用例逐样本钉住。
        final LocalDateTime[] samples = {
            LocalDateTime.of(2026, 1, 1, 12, 0),
            LocalDateTime.of(2027, 1, 1, 12, 0),
            LocalDateTime.of(2025, 12, 29, 12, 0),
            LocalDateTime.of(2026, 12, 31, 12, 0),
        };
        for (final LocalDateTime sample : samples) {
            assertEquals(sample.get(WeekFields.ISO.weekOfWeekBasedYear()), weekOf(sample),
                "week_of_year 必须等于 WeekFields.ISO.weekOfWeekBasedYear()：" + sample);
        }
    }
}
