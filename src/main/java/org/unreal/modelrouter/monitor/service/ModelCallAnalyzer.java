package org.unreal.modelrouter.monitor.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.monitor.dto.ModelCallStats;
import org.unreal.modelrouter.persistence.jpa.repository.ApiCallHistoryRepository;
import org.unreal.modelrouter.persistence.repository.ModelCallStatsRepository;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * 模型调用分析服务
 * 
 * v2.0.0 新增功能：
 * - 模型调用统计分析
 * - 按模型名称聚合统计
 * - 健康状态监控
 * - Top N 模型排行
 * - 异常模型告警
 * 
 * @author JAiRouter Team
 * @since 2.0.0
 */
@Service
public class ModelCallAnalyzer {

    private static final Logger logger = LoggerFactory.getLogger(ModelCallAnalyzer.class);

    /**
     * 趋势窗口上限：7 天（10080 分钟），与调用历史统计默认窗口一致，避免无界分钟桶撑爆内存。
     */
    static final int MAX_TREND_MINUTES = 7 * 24 * 60;

    private final ModelCallStatsRepository statsRepository;

    private final ApiCallHistoryRepository historyRepository;

    private final Clock clock;

    @Autowired
    public ModelCallAnalyzer(final ModelCallStatsRepository statsRepository,
            final ApiCallHistoryRepository historyRepository) {
        this(statsRepository, historyRepository, Clock.systemDefaultZone());
    }

    ModelCallAnalyzer(final ModelCallStatsRepository statsRepository,
            final ApiCallHistoryRepository historyRepository, final Clock clock) {
        this.statsRepository = statsRepository;
        this.historyRepository = historyRepository;
        this.clock = clock;
    }

    /**
     * 获取所有模型的统计摘要
     *
     * @return 统计摘要
     */
    public Map<String, Object> getStatsSummary() {
        Map<String, Object> summary = new HashMap<>();
        summary.put("totalModels", statsRepository.getCount());
        summary.put("totalCalls", statsRepository.getTotalCalls());
        summary.put("totalSuccess", statsRepository.getTotalSuccess());
        summary.put("totalFailure", statsRepository.getTotalFailure());
        summary.put("overallSuccessRate", statsRepository.getOverallSuccessRate());
        summary.put("timestamp", System.currentTimeMillis());
        return summary;
    }

    /**
     * 按服务类型获取统计
     *
     * @param serviceType 服务类型
     * @return 统计列表
     */
    public List<ModelCallStats> getStatsByServiceType(final String serviceType) {
        return statsRepository.getStatsByServiceType(serviceType);
    }

    /**
     * 获取指定模型的统计
     *
     * @param serviceType 服务类型
     * @param modelName 模型名称
     * @return 统计对象
     */
    public ModelCallStats getModelStats(final String serviceType, final String modelName) {
        ModelCallStats stats = statsRepository.get(serviceType, modelName);
        if (stats != null) {
            // 更新 QPS
            double qps = statsRepository.getCurrentQps(serviceType, modelName);
            stats.setCurrentQps(qps);
        }
        return stats;
    }

    /**
     * 获取 Top N 活跃模型
     *
     * @param n 数量
     * @return Top N 统计列表
     */
    public List<ModelCallStats> getTopActiveModels(final int n) {
        return statsRepository.getTopActiveModels(n);
    }

    /**
     * 获取 Top 10 活跃模型
     *
     * @return Top 10 统计列表
     */
    public List<ModelCallStats> getTop10ActiveModels() {
        return getTopActiveModels(10);
    }

    /**
     * 获取健康状态异常的模型
     *
     * @return 统计列表
     */
    public List<ModelCallStats> getUnhealthyModels() {
        return statsRepository.getUnhealthyModels();
    }

    /**
     * 获取所有模型统计（带分页和过滤）
     *
     * @param serviceType 服务类型过滤（可选）
     * @param page 页码（从 1 开始）
     * @param size 每页数量
     * @param sortBy 排序字段 (totalCalls, successRate, avgResponseTime 等)
     * @param ascending 是否升序
     * @return 分页结果
     */
    public Map<String, Object> getAllModelStats(final String serviceType, final int page, final int size,
            final String sortBy, final boolean ascending) {
        List<ModelCallStats> allStats = new ArrayList<>(statsRepository.getAllStats());

        // 过滤
        if (serviceType != null && !serviceType.isEmpty()) {
            allStats = allStats.stream()
                    .filter(s -> s.getServiceType().equals(serviceType))
                    .collect(Collectors.toList());
        }

        // 更新 QPS
        for (ModelCallStats stats : allStats) {
            double qps = statsRepository.getCurrentQps(stats.getServiceType(), stats.getModelName());
            stats.setCurrentQps(qps);
        }

        // 排序
        Comparator<ModelCallStats> comparator = getComparator(sortBy);
        if (!ascending) {
            comparator = comparator.reversed();
        }
        allStats.sort(comparator);

        // 分页
        // #1926：page 下限 1、size 夹取到 1..100；long 计算避免大页码溢出。
        int effectivePage = Math.max(1, page);
        int effectiveSize = Math.max(1, Math.min(size, 100));
        int total = allStats.size();
        long fromLong = (long) (effectivePage - 1) * effectiveSize;
        List<ModelCallStats> pagedStats = fromLong >= total
                ? new ArrayList<>()
                : allStats.subList((int) fromLong, (int) Math.min(fromLong + effectiveSize, total));

        Map<String, Object> result = new HashMap<>();
        result.put("content", pagedStats);
        result.put("total", total);
        result.put("page", effectivePage);
        result.put("size", effectiveSize);
        result.put("totalPages", (total + effectiveSize - 1) / effectiveSize);
        result.put("timestamp", System.currentTimeMillis());

        return result;
    }

    /**
     * 获取比较器
     */
    private Comparator<ModelCallStats> getComparator(final String sortBy) {
        switch (sortBy != null ? sortBy : "totalCalls") {
            case "successRate":
                return Comparator.comparingDouble(ModelCallStats::getSuccessRate);
            case "avgResponseTime":
                return Comparator.comparingDouble(ModelCallStats::getAvgResponseTime);
            case "failureCount":
                return Comparator.comparingLong(ModelCallStats::getFailureCount);
            case "currentQps":
                return Comparator.comparingDouble(ModelCallStats::getCurrentQps);
            case "totalCalls":
            default:
                return Comparator.comparingLong(ModelCallStats::getTotalCalls);
        }
    }

    /**
     * 获取按服务类型分组的统计
     *
     * @return 分组统计
     */
    public Map<String, Object> getGroupedByServiceType() {
        Map<String, Object> result = new HashMap<>();

        for (ModelCallStats stats : statsRepository.getAllStats()) {
            String serviceType = stats.getServiceType();
            result.computeIfAbsent(serviceType, k -> {
                Map<String, Object> group = new HashMap<>();
                group.put("serviceType", serviceType);
                group.put("models", new ArrayList<ModelCallStats>());
                group.put("totalCalls", 0L);
                group.put("totalSuccess", 0L);
                group.put("totalFailure", 0L);
                group.put("avgSuccessRate", 0.0);
                return group;
            });

            @SuppressWarnings("unchecked")
            Map<String, Object> group = (Map<String, Object>) result.get(serviceType);
            @SuppressWarnings("unchecked")
            List<ModelCallStats> models = (List<ModelCallStats>) group.get("models");
            models.add(stats);

            // 累加
            long totalCalls = (long) group.get("totalCalls") + stats.getTotalCalls();
            long totalSuccess = (long) group.get("totalSuccess") + stats.getSuccessCount();
            long totalFailure = (long) group.get("totalFailure") + stats.getFailureCount();
            group.put("totalCalls", totalCalls);
            group.put("totalSuccess", totalSuccess);
            group.put("totalFailure", totalFailure);

            // 计算平均成功率
            double avgSuccessRate = (double) totalSuccess / (totalCalls > 0 ? totalCalls : 1);
            group.put("avgSuccessRate", avgSuccessRate);
        }

        return result;
    }

    /**
     * 获取模型调用趋势（最近 N 分钟，按自然分钟分桶）。
     *
     * <p>数据取自调用历史表 {@code api_call_history} 的 {@code createdAt}，按分钟聚合；
     * 返回从窗口首个分钟到当前分钟（含）共 effectiveMinutes 个桶，时间戳升序，
     * 无调用的分钟桶计数为 0。每个桶字段：{@code timestamp}（桶起始时刻 epoch 毫秒）、
     * {@code totalCalls}、{@code totalSuccess}、{@code totalFailure}。</p>
     *
     * <p>{@code minutes} 下限夹取为 1、上限夹取为 {@value #MAX_TREND_MINUTES}（7 天）。
     * 窗口对齐到分钟：例如 {@code now = 10:30:45}、{@code minutes = 3} 时覆盖
     * {@code [10:28:00, 10:30:45]}，三个桶的 timestamp 分别为 10:28:00、10:29:00、10:30:00。
     * 只统计调用历史已落库的记录；历史记录关闭（{@code jairouter.call-history.enabled=false}）时各桶为 0。</p>
     *
     * @param minutes 分钟数
     * @return 趋势数据（按时间升序）
     */
    public List<Map<String, Object>> getCallTrend(final int minutes) {
        final int effectiveMinutes = Math.max(1, Math.min(minutes, MAX_TREND_MINUTES));
        final ZoneId zone = clock.getZone();
        final Instant now = clock.instant();
        final LocalDateTime nowLocal = LocalDateTime.ofInstant(now, zone);
        final LocalDateTime currentMinute = nowLocal.truncatedTo(ChronoUnit.MINUTES);
        final LocalDateTime windowStart = currentMinute.minusMinutes(effectiveMinutes - 1L);

        // #2013：真实时间桶，取自 api_call_history 的分钟级聚合（空窗口返回空行）。
        final List<Object[]> rows = historyRepository.countByMinute(windowStart, nowLocal);
        final Map<LocalDateTime, long[]> counts = new HashMap<>();
        if (rows != null) {
            for (final Object[] row : rows) {
                if (row == null || row.length < 7 || row[0] == null || row[1] == null || row[2] == null
                        || row[3] == null || row[4] == null || row[5] == null) {
                    continue;
                }
                final LocalDateTime bucket = LocalDateTime.of(
                        ((Number) row[0]).intValue(),
                        ((Number) row[1]).intValue(),
                        ((Number) row[2]).intValue(),
                        ((Number) row[3]).intValue(),
                        ((Number) row[4]).intValue());
                if (bucket.isBefore(windowStart) || bucket.isAfter(currentMinute)) {
                    continue;
                }
                final long total = ((Number) row[5]).longValue();
                final long success = row[6] == null ? 0L : ((Number) row[6]).longValue();
                counts.merge(bucket, new long[] {total, success},
                        (left, right) -> new long[] {left[0] + right[0], left[1] + right[1]});
            }
        }

        final List<Map<String, Object>> trend = new ArrayList<>(effectiveMinutes);
        for (int i = 0; i < effectiveMinutes; i++) {
            final LocalDateTime bucketStart = windowStart.plusMinutes(i);
            final long[] bucketCounts = counts.getOrDefault(bucketStart, new long[] {0L, 0L});
            final long total = bucketCounts[0];
            final long success = bucketCounts[1];
            final Map<String, Object> point = new HashMap<>();
            point.put("timestamp", bucketStart.atZone(zone).toInstant().toEpochMilli());
            point.put("totalCalls", total);
            point.put("totalSuccess", success);
            point.put("totalFailure", Math.max(0L, total - success));
            trend.add(point);
        }
        return trend;
    }

    /**
     * 刷新所有模型的 QPS
     */
    public void refreshQps() {
        for (ModelCallStats stats : statsRepository.getAllStats()) {
            double qps = statsRepository.getCurrentQps(stats.getServiceType(), stats.getModelName());
            stats.setCurrentQps(qps);
        }
    }

    /**
     * 定时任务：每分钟刷新 QPS
     */
    @Scheduled(fixedRate = 60000)
    public void scheduledRefresh() {
        refreshQps();
        logger.debug("模型调用统计已刷新");
    }

    /**
     * 定时任务：每小时清理非活跃模型统计（超过 24 小时无调用）
     */
    @Scheduled(fixedRate = 3600000)
    public void scheduledCleanup() {
        long inactiveThreshold = 24 * 60 * 60 * 1000; // 24 小时
        long currentTime = System.currentTimeMillis();

        List<String> toRemove = new ArrayList<>();
        for (ModelCallStats stats : statsRepository.getAllStats()) {
            if (!stats.isActive() && currentTime - stats.getStatsStartTime() > inactiveThreshold) {
                toRemove.add(stats.getServiceType() + ":" + stats.getModelName());
            }
        }

        for (String key : toRemove) {
            String[] parts = key.split(":");
            if (parts.length == 2) {
                statsRepository.remove(parts[0], parts[1]);
            }
        }

        if (!toRemove.isEmpty()) {
            logger.info("清理了 {} 个非活跃模型统计", toRemove.size());
        }
    }
    
    /**
     * 清空所有模型统计
     */
    public void clearAllStats() {
        statsRepository.clearAll();
        logger.info("已清空所有模型统计");
    }
}
