package org.unreal.modelrouter.persistence.jpa.repository;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import org.unreal.modelrouter.persistence.jpa.entity.TokenUsageEntity;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

/**
 * Token 使用量统计仓库接口
 *
 * @author JAiRouter Team
 * @since 1.9.5
 */
@Repository
public interface TokenUsageRepository extends JpaRepository<TokenUsageEntity, Long> {

    // ========== 基本查询方法 ==========

    /**
     * 根据追踪 ID 查找
     */
    List<TokenUsageEntity> findByTraceId(String traceId);

    /**
     * 根据模型名称查找
     */
    List<TokenUsageEntity> findByModelName(String modelName);

    /**
     * 根据服务类型查找（大小写不敏感）
     * <p>
     * #1369：修复前 token_usage.serviceType 固定写入大写 "CHAT"，修复后与 call_history 一致
     * 写 {@code ServiceType.name()}（如 embedding）；此处用 UPPER 统一比较，兼容两种存量口径。
     */
    @Query("SELECT t FROM TokenUsageEntity t WHERE UPPER(t.serviceType) = UPPER(:serviceType)")
    List<TokenUsageEntity> findByServiceType(@Param("serviceType") String serviceType);

    /**
     * 根据 API Key ID 查找
     */
    List<TokenUsageEntity> findByApiKeyId(String apiKeyId);


    // ========== 时间范围查询 ==========

    /**
     * 根据时间范围查询
     */
    @Query("SELECT t FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "ORDER BY t.occurredAt DESC")
    List<TokenUsageEntity> findByTimeRange(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 受限视图：时间范围内「本人」的用量（issue #1811）。
     *
     * <p>过滤条件下推到 SQL —— 记录 {@code userId} 命中<b>或</b> {@code apiKeyId} 属于本人密钥，
     * 与 {@code DataScope#owns} 的并集口径一致。调用方必须保证 {@code apiKeyIds} 非空。</p>
     */
    @Query("SELECT t FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "AND (t.userId = :userId OR t.apiKeyId IN :apiKeyIds) "
           + "ORDER BY t.occurredAt DESC")
    List<TokenUsageEntity> findByTimeRangeAndScope(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime,
            @Param("userId") String userId,
            @Param("apiKeyIds") Collection<String> apiKeyIds,
            Pageable pageable);

    /**
     * 受限视图：只按 userId 过滤（本人没有可匹配的密钥时）。
     */
    @Query("SELECT t FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "AND t.userId = :userId "
           + "ORDER BY t.occurredAt DESC")
    List<TokenUsageEntity> findByTimeRangeAndUserId(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime,
            @Param("userId") String userId,
            Pageable pageable);

    /**
     * 受限视图：只按密钥集合过滤（记录没有 userId 时）。
     */
    @Query("SELECT t FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "AND t.apiKeyId IN :apiKeyIds "
           + "ORDER BY t.occurredAt DESC")
    List<TokenUsageEntity> findByTimeRangeAndApiKeyIds(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime,
            @Param("apiKeyIds") Collection<String> apiKeyIds,
            Pageable pageable);

    /**
     * 统计时间范围内的 token 使用量
     */
    @Query("SELECT COALESCE(SUM(t.totalTokens), 0) "
           + "FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime")
    long countTotalTokensByTimeRange(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    // ========== 统计查询 ==========

    /**
     * 按模型名称统计 token 使用量
     */
    @Query("SELECT t.modelName, SUM(t.totalTokens), SUM(t.promptTokens), SUM(t.completionTokens), COUNT(t) "
           + "FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "GROUP BY t.modelName ORDER BY SUM(t.totalTokens) DESC")
    List<Object[]> countTokensByModel(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 按服务类型统计 token 使用量
     */
    @Query("SELECT t.serviceType, SUM(t.totalTokens), SUM(t.promptTokens), SUM(t.completionTokens), COUNT(t) "
           + "FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "GROUP BY t.serviceType ORDER BY SUM(t.totalTokens) DESC")
    List<Object[]> countTokensByServiceType(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 按提供商统计 token 使用量
     */
    @Query("SELECT t.provider, SUM(t.totalTokens), COUNT(t) "
           + "FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "AND t.provider IS NOT NULL "
           + "GROUP BY t.provider ORDER BY SUM(t.totalTokens) DESC")
    List<Object[]> countTokensByProvider(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 按 API Key 统计 token 使用量
     */
    @Query("SELECT t.apiKeyId, SUM(t.totalTokens), COUNT(t) "
           + "FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "AND t.apiKeyId IS NOT NULL "
           + "GROUP BY t.apiKeyId ORDER BY SUM(t.totalTokens) DESC")
    List<Object[]> countTokensByApiKey(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 按用户统计 token 使用量
     */
    @Query("SELECT t.userId, SUM(t.totalTokens), COUNT(t) "
           + "FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "AND t.userId IS NOT NULL "
           + "GROUP BY t.userId ORDER BY SUM(t.totalTokens) DESC")
    List<Object[]> countTokensByUser(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 按日期统计 token 使用量（日级别）
     */
    @Query("SELECT t.usageDate, SUM(t.totalTokens), SUM(t.promptTokens), SUM(t.completionTokens), COUNT(t) "
           + "FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "GROUP BY t.usageDate ORDER BY t.usageDate")
    List<Object[]> countTokensByDay(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 按小时统计 token 使用量
     */
    @Query("SELECT t.hour, SUM(t.totalTokens), COUNT(t) "
           + "FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "GROUP BY t.hour ORDER BY t.hour")
    List<Object[]> countTokensByHour(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 按周统计 token 使用量（周级别）
     */
    @Query("SELECT t.year, t.weekOfYear, SUM(t.totalTokens), SUM(t.promptTokens), SUM(t.completionTokens), COUNT(t) "
           + "FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "GROUP BY t.year, t.weekOfYear ORDER BY t.year, t.weekOfYear")
    List<Object[]> countTokensByWeek(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 按月统计 token 使用量（月级别）
     */
    @Query("SELECT t.year, t.month, SUM(t.totalTokens), SUM(t.promptTokens), SUM(t.completionTokens), COUNT(t) "
           + "FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "GROUP BY t.year, t.month ORDER BY t.year, t.month")
    List<Object[]> countTokensByMonth(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 按模型和日期统计 token 使用量（用于热力图）
     */
    @Query("SELECT t.modelName, t.usageDate, SUM(t.totalTokens) "
           + "FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "GROUP BY t.modelName, t.usageDate ORDER BY t.modelName, t.usageDate")
    List<Object[]> countTokensByModelAndDay(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 统计成功率
     */
    @Query("SELECT COUNT(t) FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "AND t.isSuccess = true")
    long countSuccessByTimeRange(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 统计失败数
     */
    @Query("SELECT COUNT(t) FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "AND t.isSuccess = false")
    long countFailedByTimeRange(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 统计平均响应时间
     */
    @Query("SELECT COALESCE(AVG(t.responseTimeMs), 0) FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "AND t.responseTimeMs IS NOT NULL")
    double avgResponseTimeByTimeRange(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    // ========== 最近使用记录查询 ==========

    /**
     * 获取最近的使用记录
     */
    @Query("SELECT t FROM TokenUsageEntity t ORDER BY t.occurredAt DESC LIMIT :limit")
    List<TokenUsageEntity> findRecentUsage(@Param("limit") int limit);

    /**
     * 获取指定模型的最近使用记录
     */
    @Query("SELECT t FROM TokenUsageEntity t WHERE t.modelName = :modelName ORDER BY t.occurredAt DESC LIMIT :limit")
    List<TokenUsageEntity> findRecentUsageByModel(
            @Param("modelName") String modelName,
            @Param("limit") int limit);

    // ========== 清理过期数据 ==========

    /**
     * 删除指定时间之前的使用记录
     */
    @Modifying
    @Query("DELETE FROM TokenUsageEntity t WHERE t.occurredAt < :cutoffTime")
    int deleteByOccurredAtBefore(@Param("cutoffTime") LocalDateTime cutoffTime);

    /**
     * 分页取过期行 id（#1663 第 1 条：分片清理）。
     */
    @Query("SELECT t.id FROM TokenUsageEntity t WHERE t.occurredAt < :cutoffTime ORDER BY t.occurredAt ASC")
    List<Long> findIdsByOccurredAtBefore(@Param("cutoffTime") LocalDateTime cutoffTime, Pageable pageable);

    /**
     * 统计指定时间范围内的记录数
     *
     * <p>成功率的分母必须与分子（{@link #countSuccessByTimeRange} / {@link #countFailedByTimeRange}）
     * 同口径，否则历史数据越多比值越趋近 0（#714）。</p>
     */
    @Query("SELECT COUNT(t) FROM TokenUsageEntity t "
            + "WHERE t.occurredAt BETWEEN :startTime AND :endTime")
    long countByTimeRange(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 统计总记录数
     */
    @Query("SELECT COUNT(t) FROM TokenUsageEntity t")
    long countAllUsage();

    /**
     * 统计总 token 使用量
     */
    @Query("SELECT COALESCE(SUM(t.totalTokens), 0) FROM TokenUsageEntity t")
    long sumAllTokens();
    /**
     * 按币种汇总指定时间范围内的成本。
     *
     * <p>只汇总算出了金额的行：没有配价格的用量与 V29 之前落库的历史行 {@code cost_amount} 为
     * {@code NULL}，不参与；币种为空的行同样排除，避免把「未知」当成一个币种混进结果。</p>
     *
     * @return 每行 {@code [currency, totalCost]}，按币种升序
     */
    @Query("SELECT t.costCurrency, SUM(t.costAmount) "
           + "FROM TokenUsageEntity t "
           + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
           + "AND t.costAmount IS NOT NULL AND t.costCurrency IS NOT NULL "
           + "GROUP BY t.costCurrency ORDER BY t.costCurrency")
    List<Object[]> sumCostByCurrencyByTimeRange(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    // ========== 成本预算 / 成本报表聚合（v3.11 B1，左闭右开 [start, end)） ==========

    /**
     * GLOBAL 预算：某币种在 {@code [startTime, endTime)} 内已定价用量的成本合计。
     *
     * <p>不按 api_key_id 过滤，无 apiKey 的历史行也计入；没有用量时返回 0。
     * 币种不一致的成本不参与（不做汇率折算），未定价行 {@code cost_amount IS NULL} 不计入。</p>
     */
    @Query("SELECT COALESCE(SUM(t.costAmount), 0) FROM TokenUsageEntity t "
            + "WHERE t.occurredAt >= :startTime AND t.occurredAt < :endTime "
            + "AND t.costCurrency = :currency AND t.costAmount IS NOT NULL")
    BigDecimal sumCostByCurrencyAndTimeRange(
            @Param("currency") String currency,
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * API_KEY 预算：单个 API Key 某币种在 {@code [startTime, endTime)} 内已定价用量的成本合计。
     */
    @Query("SELECT COALESCE(SUM(t.costAmount), 0) FROM TokenUsageEntity t "
            + "WHERE t.occurredAt >= :startTime AND t.occurredAt < :endTime "
            + "AND t.apiKeyId = :apiKeyId AND t.costCurrency = :currency "
            + "AND t.costAmount IS NOT NULL")
    BigDecimal sumCostByApiKeyIdAndCurrencyAndTimeRange(
            @Param("apiKeyId") String apiKeyId,
            @Param("currency") String currency,
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 成本报表（v3.11 B3）：按币种分组的已定价用量行数、成本合计与 token 合计。
     *
     * <p>时间边界与 {@link #sumCostByCurrencyByTimeRange}、「/api/token-usage/statistics」完全一致，
     * 使用 {@code BETWEEN}（两端闭），这样报表的币种金额能与既有统计卡直接对账，不会因端点那一行
     * 不一致。预算的 {@code [start, end)} 聚合是另一套语义，不在此列。</p>
     *
     * <p>只统计已算出金额的行（{@code cost_amount} 与 {@code cost_currency} 均非空）：
     * 未定价行单独由 {@link #unpricedUsageByTimeRange} 计数，不把「不知道多少钱」混成 0 或一个币种。
     * 币种之间不汇总、不折算汇率，保留原始币种桶。</p>
     *
     * @return 每行 {@code [currency, totalCost, requestCount, totalTokens]}，按币种升序
     */
    @Query("SELECT t.costCurrency, SUM(t.costAmount), COUNT(t), COALESCE(SUM(t.totalTokens), 0) "
            + "FROM TokenUsageEntity t "
            + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
            + "AND t.costAmount IS NOT NULL AND t.costCurrency IS NOT NULL "
            + "GROUP BY t.costCurrency ORDER BY t.costCurrency")
    List<Object[]> costReportByTimeRange(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);

    /**
     * 未定价用量（v3.11 B3）：{@code cost_amount IS NULL OR cost_currency IS NULL} 的行数与 token 合计。
     *
     * <p>时间边界与 {@link #costReportByTimeRange} 相同（{@code BETWEEN} 两端闭）。币种为空但金额非空、
     * 金额为空但币种非空都算「未定价」——报表既不能把它们计入某个币种桶，也不能让它们静默消失，
     * 必须可见地告诉读者「有多少用量没算出成本」。</p>
     *
     * @return 单行 {@code [unpricedRequestCount, unpricedTotalTokens]}
     */
    @Query("SELECT COUNT(t), COALESCE(SUM(t.totalTokens), 0) FROM TokenUsageEntity t "
            + "WHERE t.occurredAt BETWEEN :startTime AND :endTime "
            + "AND (t.costAmount IS NULL OR t.costCurrency IS NULL)")
    List<Object[]> unpricedUsageByTimeRange(
            @Param("startTime") LocalDateTime startTime,
            @Param("endTime") LocalDateTime endTime);
}
