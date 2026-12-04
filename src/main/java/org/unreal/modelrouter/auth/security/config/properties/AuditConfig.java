package org.unreal.modelrouter.auth.security.config.properties;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.HashMap;
import java.util.Map;

/**
 * 审计日志配置属性
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "jairouter.security.audit")
public class AuditConfig {

    /**
     * 是否启用审计日志
     */
    private boolean enabled = true;

    /**
     * 默认保留天数
     */
    private int retentionDays = 90;

    /**
     * 日志级别: DEBUG, INFO, WARN, ERROR
     */
    private String logLevel = "INFO";

    /**
     * 是否在审计日志中包含请求体
     */
    private boolean includeRequestBody = false;

    /**
     * 是否在审计日志中包含响应体
     */
    private boolean includeResponseBody = false;

    /**
     * 清理任务执行时间（Cron表达式）
     */
    private String cleanupSchedule = "0 0 2 * * *";  // 每天凌晨2点

    /**
     * 每次清理的最大记录数
     */
    private int cleanupBatchSize = 10000;

    /**
     * 最大存储大小（MB），0表示不限制
     */
    private long maxStorageSizeMb = 0;

    /**
     * 是否启用压缩归档
     */
    private boolean enableArchive = true;

    /**
     * 归档路径
     */
    private String archivePath = "logs/audit/archive";

    /**
     * 按风险等级的保留策略。
     *
     * <p>字段默认留空，内置默认值由 {@link #getRetentionDaysByRiskLevel(String)} 给出。
     * 若这里预置大写键，Spring 绑定小写键（{@code retention-by-risk-level.low: 7}）时是
     * <b>合并</b>而非替换，用户配置会被预置的大写键遮蔽而静默失效（issue #1428）。</p>
     */
    private Map<String, Integer> retentionByRiskLevel = new HashMap<>();

    /**
     * 按事件类型的保留策略
     */
    private Map<String, Integer> retentionByEventType = new HashMap<>();

    /**
     * 导出配置
     */
    private ExportConfig export = new ExportConfig();

    /**
     * 导出配置
     */
    @Data
    public static class ExportConfig {
        /**
         * 最大导出记录数
         */
        private int maxExportRecords = 100000;

        /**
         * 导出文件格式
         */
        private String defaultFormat = "CSV";

        /**
         * 导出临时目录
         */
        private String tempPath = "logs/audit/export";

        /**
         * 导出文件保留时间（小时）
         */
        private int fileRetentionHours = 24;
    }

    /**
     * 根据风险等级获取保留天数
     *
     * <p>查找顺序：精确匹配 → 大小写不敏感匹配 → {@code retentionDays} 兜底。
     * yml 里可能写小写键（如 {@code retention-by-risk-level.low: 7}），而调用方传的是
     * {@code RiskLevel} 枚举名（大写），不做大小写不敏感查找时小写键会静默失效（issue #1428）。</p>
     */
    public int getRetentionDaysByRiskLevel(final String riskLevel) {
        if (riskLevel != null) {
            final Integer exact = retentionByRiskLevel.get(riskLevel);
            if (exact != null) {
                return exact;
            }
            for (Map.Entry<String, Integer> entry : retentionByRiskLevel.entrySet()) {
                if (riskLevel.equalsIgnoreCase(entry.getKey())) {
                    return entry.getValue();
                }
            }
            final Integer builtin = builtinRetentionDays(riskLevel);
            if (builtin != null) {
                return builtin;
            }
        }
        return retentionDays;
    }

    /**
     * 内置默认保留天数（与历史默认值一致：LOW 30 / MEDIUM 90 / HIGH 365 / CRITICAL 730）。
     *
     * <p>仅在配置里没有该等级（任意大小写）时使用；不在字段上预置，理由见
     * {@code retentionByRiskLevel} 的注释。</p>
     */
    private static Integer builtinRetentionDays(final String riskLevel) {
        if ("LOW".equalsIgnoreCase(riskLevel)) {
            return 30;
        }
        if ("MEDIUM".equalsIgnoreCase(riskLevel)) {
            return 90;
        }
        if ("HIGH".equalsIgnoreCase(riskLevel)) {
            return 365;
        }
        if ("CRITICAL".equalsIgnoreCase(riskLevel)) {
            return 730;
        }
        return null;
    }

    /**
     * 根据事件类型获取保留天数
     */
    public int getRetentionDaysByEventType(final String eventType) {
        return retentionByEventType.getOrDefault(eventType, retentionDays);
    }
}