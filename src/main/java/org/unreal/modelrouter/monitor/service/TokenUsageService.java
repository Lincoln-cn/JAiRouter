package org.unreal.modelrouter.monitor.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.unreal.modelrouter.monitor.dto.CostReportDTO;
import org.unreal.modelrouter.monitor.dto.TokenUsageRecordDTO;
import org.unreal.modelrouter.monitor.dto.TokenUsageStatisticsDTO;
import org.unreal.modelrouter.persistence.jpa.entity.TokenUsageEntity;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.persistence.jpa.repository.TokenUsageRepository;
import org.unreal.modelrouter.router.cost.CostCalculator;
import org.unreal.modelrouter.router.cost.ModelPrice;
import org.unreal.modelrouter.router.cost.ModelPricingService;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.stream.Collectors;
import java.util.TreeMap;
import java.util.LinkedHashMap;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Token 使用量统计服务
 * 提供 Token 使用量的记录、查询和统计功能
 *
 * <p>成本口径（v3.11 主题 B）：成本报表与成本预算都以已经落库的 {@code token_usage} 为权威来源，
 * 只统计金额与币种均有值的已定价用量；不同币种分别汇总，不做换算、也不加总成一个跨币种金额。</p>
 *
 * <p>用量记账是 best-effort：{@link #recordTokenUsage} 捕获异常后只记录错误日志，不向调用方抛出，
 * 也不重试；记账失败的成本与用量不会进入报表或预算的已用金额。</p>
 *
 * @author JAiRouter Team
 * @since 1.9.5
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TokenUsageService {

    /**
     * 「本人」视图一次最多聚合多少行。
     *
     * <p>受限统计走内存聚合（复用既有全局 SQL 会需要十几组带 owner 条件的重载查询），
     * 因此给一个上限，防止极长时间范围把内存打满；超出部分按时间倒序截断（取最近的）。</p>
     */
    private static final int MAX_SCOPED_ROWS = 20_000;

    /** 受限视图分页读取的页大小（测试可注入）。 */
    private int scopedPageSize = 1000;

    /** 受限视图一次最多聚合的行数（测试可注入）。 */
    private int maxScopedRows = MAX_SCOPED_ROWS;

    private final TokenUsageRepository tokenUsageRepository;

    private final ModelPricingService modelPricingService;

    /**
     * 记录 Token 使用量
     *
     * <p>#1873：不再在事务方法内吞异常 —— 去掉方法级事务，由 repository.save 自己的事务边界
     * 负责回滚，外层 catch 只做「记录失败不连累主请求」的容错。</p>
     *
     * <p>成本口径（v3.11 主题 B）：金额与币种按 {@code occurredAt} 当天生效的价格算定后
     * 随用量一起落库，之后调价不会回算已落库的历史成本。未配置价格时两者为 {@code null}，
     * 表示「未定价」而不是「成本为 0」。</p>
     *
     * <p>可靠性：本方法 best-effort，捕获所有记录异常后只写 error 日志，不重试也不向调用方
     * 抛出；因此创建预算前已经落库的本窗口用量会计入，而记账失败的请求不会体现在成本报表
     * 或预算的已用金额中。</p>
     *
     * @param record Token 使用量记录
     */
    public void recordTokenUsage(TokenUsageRecordDTO record) {
        try {
            final LocalDateTime occurredAt = record.getOccurredAt() != null
                    ? record.getOccurredAt() : LocalDateTime.now();
            // 成本在这里按「用量发生那一刻生效的价格」算定并存下来，查询时不再回算：
            // 之后调整价格不会改写已落库的历史成本。没配价格的模型算出 null（未知），
            // 与 0（真的免费）区分开。
            final ModelPrice price = modelPricingService
                    .lookupForRecord(record.getProvider(), record.getModelName(), occurredAt)
                    .orElse(null);
            final BigDecimal cost = CostCalculator.compute(
                    record.getPromptTokens(), record.getCompletionTokens(), price);

            TokenUsageEntity entity = TokenUsageEntity.builder()
                    .traceId(record.getTraceId())
                    .serviceType(record.getServiceType())
                    .modelName(record.getModelName())
                    .provider(record.getProvider())
                    .instanceName(record.getInstanceName())
                    .instanceUrl(record.getInstanceUrl())
                    .promptTokens(record.getPromptTokens() != null ? record.getPromptTokens() : 0L)
                    .completionTokens(record.getCompletionTokens() != null ? record.getCompletionTokens() : 0L)
                    .totalTokens(record.getTotalTokens() != null ? record.getTotalTokens() : 0L)
                    .apiKeyId(record.getApiKeyId())
                    .userId(record.getUserId())
                    .clientIp(record.getClientIp())
                    .isSuccess(record.getIsSuccess())
                    .errorCode(record.getErrorCode())
                    .errorMessage(record.getErrorMessage())
                    .responseTimeMs(record.getResponseTimeMs())
                    .occurredAt(occurredAt)
                    .costAmount(cost)
                    .costCurrency(cost == null ? null : price.currency())
                    .estimated(record.getEstimated() != null && record.getEstimated())
                    .metadata(record.getMetadata())
                    .build();

            tokenUsageRepository.save(entity);
            log.debug("Token usage recorded: model={}, totalTokens={}, serviceType={}",
                    record.getModelName(), record.getTotalTokens(), record.getServiceType());
        } catch (Exception e) {
            log.error("Failed to record token usage", e);
        }
    }

    /**
     * 批量记录 Token 使用量
     *
     * @param records Token 使用量记录列表
     */
    public void recordTokenUsageBatch(List<TokenUsageRecordDTO> records) {
        for (TokenUsageRecordDTO record : records) {
            recordTokenUsage(record);
        }
    }

    /**
     * 获取 Token 使用量统计信息
     *
     * @param startTime 开始时间
     * @param endTime   结束时间
     * @return 统计信息 DTO
     */
    @Transactional(readOnly = true)
    public TokenUsageStatisticsDTO getTokenUsageStatistics(LocalDateTime startTime, LocalDateTime endTime) {
        // 设置默认时间范围
        LocalDateTime effectiveStartTime = startTime != null ? startTime : LocalDateTime.now().minusDays(7);
        LocalDateTime effectiveEndTime = endTime != null ? endTime : LocalDateTime.now();

        // 构建统计 DTO
        TokenUsageStatisticsDTO dto = TokenUsageStatisticsDTO.builder()
                .startTime(effectiveStartTime)
                .endTime(effectiveEndTime)
                .build();

        // 基本统计
        // 分母与分子同口径：都用请求的时间范围，避免历史数据把成功率稀释（#714）
        dto.setTotalRequests(tokenUsageRepository.countByTimeRange(effectiveStartTime, effectiveEndTime));
        dto.setTotalTokens(tokenUsageRepository.countTotalTokensByTimeRange(effectiveStartTime, effectiveEndTime));
        dto.setSuccessfulRequests(tokenUsageRepository.countSuccessByTimeRange(effectiveStartTime, effectiveEndTime));
        dto.setFailedRequests(tokenUsageRepository.countFailedByTimeRange(effectiveStartTime, effectiveEndTime));
        dto.setAvgResponseTimeMs(tokenUsageRepository.avgResponseTimeByTimeRange(effectiveStartTime, effectiveEndTime));

        // 计算输入输出 token（需要单独查询）
        List<Object[]> tokenDetails =
                tokenUsageRepository.countTokensByServiceType(effectiveStartTime, effectiveEndTime);
        long totalPrompt = 0L;
        long totalCompletion = 0L;
        for (Object[] row : tokenDetails) {
            totalPrompt += (Long) row[2];
            totalCompletion += (Long) row[3];
        }
        dto.setTotalPromptTokens(totalPrompt);
        dto.setTotalCompletionTokens(totalCompletion);

        // 计算成功率
        if (dto.getTotalRequests() > 0) {
            dto.setSuccessRate((double) dto.getSuccessfulRequests() / dto.getTotalRequests() * 100);
        } else {
            dto.setSuccessRate(0.0);
        }

        // 按模型统计
        List<Object[]> byModel = tokenUsageRepository.countTokensByModel(effectiveStartTime, effectiveEndTime);
        List<TokenUsageStatisticsDTO.ModelTokenStats> modelStats = new ArrayList<>();
        for (Object[] row : byModel) {
            String modelName = (String) row[0];
            Long totalTokens = (Long) row[1];
            Long promptTokens = (Long) row[2];
            Long completionTokens = (Long) row[3];
            Long requestCount = (Long) row[4];
            Double avgTokensPerRequest = requestCount > 0 ? (double) totalTokens / requestCount : 0.0;

            modelStats.add(new TokenUsageStatisticsDTO.ModelTokenStats(
                    modelName, totalTokens, promptTokens, completionTokens, requestCount, avgTokensPerRequest));
        }
        dto.setByModel(modelStats);

        // 按服务类型统计
        List<Object[]> byServiceType =
                tokenUsageRepository.countTokensByServiceType(effectiveStartTime, effectiveEndTime);
        List<TokenUsageStatisticsDTO.ServiceTypeStats> serviceTypeStats = new ArrayList<>();
        for (Object[] row : byServiceType) {
            String serviceType = (String) row[0];
            Long totalTokens = (Long) row[1];
            Long promptTokens = (Long) row[2];
            Long completionTokens = (Long) row[3];
            Long requestCount = (Long) row[4];

            serviceTypeStats.add(new TokenUsageStatisticsDTO.ServiceTypeStats(
                    serviceType, totalTokens, promptTokens, completionTokens, requestCount));
        }
        dto.setByServiceType(serviceTypeStats);

        // 按提供商统计
        List<Object[]> byProvider = tokenUsageRepository.countTokensByProvider(effectiveStartTime, effectiveEndTime);
        List<TokenUsageStatisticsDTO.ProviderStats> providerStats = new ArrayList<>();
        for (Object[] row : byProvider) {
            String provider = (String) row[0];
            Long totalTokens = (Long) row[1];
            Long requestCount = (Long) row[2];

            providerStats.add(new TokenUsageStatisticsDTO.ProviderStats(provider, totalTokens, requestCount));
        }
        dto.setByProvider(providerStats);

        // 按日期统计
        List<Object[]> byDay = tokenUsageRepository.countTokensByDay(effectiveStartTime, effectiveEndTime);
        List<TokenUsageStatisticsDTO.DailyStats> dailyStats = new ArrayList<>();
        for (Object[] row : byDay) {
            String date = (String) row[0];
            Long totalTokens = (Long) row[1];
            Long promptTokens = (Long) row[2];
            Long completionTokens = (Long) row[3];
            Long requestCount = (Long) row[4];

            dailyStats.add(new TokenUsageStatisticsDTO.DailyStats(
                    date, totalTokens, promptTokens, completionTokens, requestCount));
        }
        dto.setByDay(dailyStats);

        // 按周统计
        List<Object[]> byWeek = tokenUsageRepository.countTokensByWeek(effectiveStartTime, effectiveEndTime);
        List<TokenUsageStatisticsDTO.WeeklyStats> weeklyStats = new ArrayList<>();
        for (Object[] row : byWeek) {
            Integer year = (Integer) row[0];
            Integer week = (Integer) row[1];
            Long totalTokens = (Long) row[2];
            Long promptTokens = (Long) row[3];
            Long completionTokens = (Long) row[4];
            Long requestCount = (Long) row[5];
            String weekLabel = year + "-W" + String.format("%02d", week);

            weeklyStats.add(new TokenUsageStatisticsDTO.WeeklyStats(
                    year, week, totalTokens, promptTokens, completionTokens, requestCount, weekLabel));
        }
        dto.setByWeek(weeklyStats);

        // 按月统计
        List<Object[]> byMonth = tokenUsageRepository.countTokensByMonth(effectiveStartTime, effectiveEndTime);
        List<TokenUsageStatisticsDTO.MonthlyStats> monthlyStats = new ArrayList<>();
        for (Object[] row : byMonth) {
            Integer year = (Integer) row[0];
            Integer month = (Integer) row[1];
            Long totalTokens = (Long) row[2];
            Long promptTokens = (Long) row[3];
            Long completionTokens = (Long) row[4];
            Long requestCount = (Long) row[5];
            String monthLabel = year + "-" + String.format("%02d", month);

            monthlyStats.add(new TokenUsageStatisticsDTO.MonthlyStats(
                    year, month, totalTokens, promptTokens, completionTokens, requestCount, monthLabel));
        }
        dto.setByMonth(monthlyStats);

        // 按小时统计
        List<Object[]> byHour = tokenUsageRepository.countTokensByHour(effectiveStartTime, effectiveEndTime);
        List<TokenUsageStatisticsDTO.HourlyStats> hourlyStats = new ArrayList<>();
        for (Object[] row : byHour) {
            Integer hour = (Integer) row[0];
            Long totalTokens = (Long) row[1];
            Long requestCount = (Long) row[2];
            String hourLabel = String.format("%02d:00", hour);

            hourlyStats.add(new TokenUsageStatisticsDTO.HourlyStats(hour, totalTokens, requestCount, hourLabel));
        }
        dto.setByHour(hourlyStats);

        // 按 API Key 统计（可选）
        List<Object[]> byApiKey = tokenUsageRepository.countTokensByApiKey(effectiveStartTime, effectiveEndTime);
        List<TokenUsageStatisticsDTO.ApiKeyStats> apiKeyStats = new ArrayList<>();
        for (Object[] row : byApiKey) {
            String apiKeyId = (String) row[0];
            Long totalTokens = (Long) row[1];
            Long requestCount = (Long) row[2];

            apiKeyStats.add(new TokenUsageStatisticsDTO.ApiKeyStats(apiKeyId, totalTokens, requestCount));
        }
        dto.setByApiKey(apiKeyStats);

        // 按用户统计（可选）
        List<Object[]> byUser = tokenUsageRepository.countTokensByUser(effectiveStartTime, effectiveEndTime);
        List<TokenUsageStatisticsDTO.UserStats> userStats = new ArrayList<>();
        for (Object[] row : byUser) {
            String userId = (String) row[0];
            Long totalTokens = (Long) row[1];
            Long requestCount = (Long) row[2];

            userStats.add(new TokenUsageStatisticsDTO.UserStats(userId, totalTokens, requestCount));
        }
        dto.setByUser(userStats);

        // 按币种汇总成本：只有配了价格的模型才有金额，历史行与未配价的用量是 NULL，不计入
        List<Object[]> byCurrency =
                tokenUsageRepository.sumCostByCurrencyByTimeRange(effectiveStartTime, effectiveEndTime);
        List<TokenUsageStatisticsDTO.CostByCurrencyStats> costStats = new ArrayList<>();
        if (byCurrency != null) {
            for (Object[] row : byCurrency) {
                String currency = (String) row[0];
                BigDecimal totalCost = row[1] instanceof BigDecimal
                        ? (BigDecimal) row[1] : BigDecimal.ZERO;
                costStats.add(new TokenUsageStatisticsDTO.CostByCurrencyStats(currency, totalCost));
            }
        }
        dto.setByCostCurrency(costStats);

        return dto;
    }

    /**
     * 获取成本报表（全局口径，v3.11 B3 · #2058）。
     *
     * <p>时间窗边界与 {@link #getTokenUsageStatistics(LocalDateTime, LocalDateTime)} 一致
     * （仓库查询使用 {@code BETWEEN}，两端闭），缺省为最近 7 天。按币种分别汇总金额、
     * 记录条数与 token 数，不做跨币种换算或合计；金额或币种缺失的用量进入未定价计数，
     * 不混入任何币种桶。</p>
     *
     * <p>全局视图不受 {@link #MAX_SCOPED_ROWS} 限制，{@code truncated} 恒为 {@code false}。</p>
     *
     * @param startTime 开始时间，空则取最近 7 天
     * @param endTime   结束时间，空则取当前
     * @return 成本报表 DTO
     */
    @Transactional(readOnly = true)
    public CostReportDTO getCostReport(final LocalDateTime startTime, final LocalDateTime endTime) {
        final LocalDateTime effectiveStartTime = startTime != null ? startTime : LocalDateTime.now().minusDays(7);
        final LocalDateTime effectiveEndTime = endTime != null ? endTime : LocalDateTime.now();

        final List<CostReportDTO.CurrencyCost> byCurrency = new ArrayList<>();
        final List<Object[]> pricedRows = tokenUsageRepository
                .costReportByTimeRange(effectiveStartTime, effectiveEndTime);
        if (pricedRows != null) {
            for (Object[] row : pricedRows) {
                byCurrency.add(CostReportDTO.CurrencyCost.builder()
                        .currency((String) row[0])
                        .totalCost(toAmount(row[1]))
                        .requestCount(toLong(row[2]))
                        .totalTokens(toLong(row[3]))
                        .build());
            }
        }

        long unpricedRequests = 0L;
        long unpricedTokens = 0L;
        final List<Object[]> unpricedRows = tokenUsageRepository
                .unpricedUsageByTimeRange(effectiveStartTime, effectiveEndTime);
        if (unpricedRows != null) {
            for (Object[] row : unpricedRows) {
                unpricedRequests += toLong(row[0]);
                unpricedTokens += toLong(row[1]);
            }
        }

        return CostReportDTO.builder()
                .startTime(effectiveStartTime)
                .endTime(effectiveEndTime)
                .byCurrency(byCurrency)
                .unpricedRequestCount(unpricedRequests)
                .unpricedTotalTokens(unpricedTokens)
                .truncated(false)
                .build();
    }

    /**
     * 获取成本报表（按数据面范围，v3.11 B3 · #2058）。
     *
     * <p>持全局读码（或 {@code null} scope）走 SQL 聚合；只持「本人读」码时只聚合
     * {@link #readScopedRows} 取到的本人那一批受限页行（与统计共用同一过滤与
     * {@code MAX_SCOPED_ROWS} 上限），不发起全表查询。命中上限时再多探一条：
     * 只有确实存在下一条本人用量才把 {@code truncated} 置为 true（恰好等于上限不算截断）。</p>
     *
     * <p>受限视图仍按原始币种分别汇总金额、记录条数与 token，不换汇也不跨币种合计；
     * 金额或币种任一缺失的行进入未定价计数，不混入任何币种桶。</p>
     *
     * @param startTime 开始时间，空则取最近 7 天
     * @param endTime   结束时间，空则取当前
     * @param scope     数据面范围
     * @return 成本报表 DTO
     */
    @Transactional(readOnly = true)
    public CostReportDTO getCostReport(final LocalDateTime startTime, final LocalDateTime endTime,
                                       final DataScope scope) {
        if (scope == null || !scope.restricted()) {
            return getCostReport(startTime, endTime);
        }
        final LocalDateTime effectiveStartTime = startTime != null ? startTime : LocalDateTime.now().minusDays(7);
        final LocalDateTime effectiveEndTime = endTime != null ? endTime : LocalDateTime.now();
        final List<TokenUsageEntity> rows = readScopedRows(
                effectiveStartTime, effectiveEndTime, scope, maxScopedRows);
        boolean truncated = false;
        if (maxScopedRows > 0 && rows.size() >= maxScopedRows) {
            // 读取页按 maxRows 截满时，后续行的偏移量恰好是 maxRows：PageRequest.of(page=maxRows,size=1)
            // 等价于 offset=maxRows、limit=1，只多取一行用于区分「恰好等于上限」与「真的更多」。
            final List<TokenUsageEntity> probe = fetchScopedPage(
                    effectiveStartTime, effectiveEndTime, scope, PageRequest.of(maxScopedRows, 1));
            truncated = probe != null && !probe.isEmpty();
        }
        return aggregateRestrictedCostReport(effectiveStartTime, effectiveEndTime, rows, truncated);
    }

    private CostReportDTO aggregateRestrictedCostReport(final LocalDateTime startTime,
                                                        final LocalDateTime endTime,
                                                        final List<TokenUsageEntity> rows,
                                                        final boolean truncated) {
        final Map<String, BigDecimal> costs = new TreeMap<>();
        final Map<String, Long> requests = new TreeMap<>();
        final Map<String, Long> tokens = new TreeMap<>();
        long unpricedRequests = 0L;
        long unpricedTokens = 0L;
        for (TokenUsageEntity row : rows) {
            final long rowTokens = row.getTotalTokens() != null ? row.getTotalTokens() : 0L;
            if (row.getCostAmount() != null && row.getCostCurrency() != null) {
                final String currency = row.getCostCurrency();
                costs.merge(currency, row.getCostAmount(), BigDecimal::add);
                requests.merge(currency, 1L, Long::sum);
                tokens.merge(currency, rowTokens, Long::sum);
            } else {
                unpricedRequests++;
                unpricedTokens += rowTokens;
            }
        }
        final List<CostReportDTO.CurrencyCost> byCurrency = new ArrayList<>();
        for (String currency : costs.keySet()) {
            byCurrency.add(CostReportDTO.CurrencyCost.builder()
                    .currency(currency)
                    .totalCost(costs.get(currency))
                    .requestCount(requests.get(currency))
                    .totalTokens(tokens.get(currency))
                    .build());
        }
        return CostReportDTO.builder()
                .startTime(startTime)
                .endTime(endTime)
                .byCurrency(byCurrency)
                .unpricedRequestCount(unpricedRequests)
                .unpricedTotalTokens(unpricedTokens)
                .truncated(truncated)
                .build();
    }

    private static BigDecimal toAmount(final Object value) {
        if (value instanceof BigDecimal decimal) {
            return decimal;
        }
        if (value instanceof Number number) {
            return new BigDecimal(number.toString());
        }
        return BigDecimal.ZERO;
    }

    private static long toLong(final Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return 0L;
    }

    /**
     * 获取最近的使用记录
     *
     * @param limit 最大数量
     * @return 使用记录列表
     */
    /**
     * 按数据面范围取统计（issue #1185）。
     *
     * <p>持全局码（{@code monitoring:tokenusage:read}）走原来的 SQL 聚合；只持「本人读」码
     * （{@code monitoring:tokenusage:self:read}）时按 {@link DataScope#owns} 过滤后在内存聚合，
     * 口径与全局版一致（成功率分母用请求数、平均响应只统计有响应时间的行）。</p>
     *
     * @param startTime 开始时间，空则取最近 7 天
     * @param endTime   结束时间，空则取当前
     * @param scope     数据面范围，{@code null} 或不限行时等价于全局统计
     * @return 统计信息 DTO
     */
    @Transactional(readOnly = true)
    public TokenUsageStatisticsDTO getTokenUsageStatistics(final LocalDateTime startTime,
                                                           final LocalDateTime endTime,
                                                           final DataScope scope) {
        if (scope == null || !scope.restricted()) {
            return getTokenUsageStatistics(startTime, endTime);
        }
        final LocalDateTime effectiveStartTime = startTime != null ? startTime : LocalDateTime.now().minusDays(7);
        final LocalDateTime effectiveEndTime = endTime != null ? endTime : LocalDateTime.now();
        final List<TokenUsageEntity> rows = readScopedRows(
                effectiveStartTime, effectiveEndTime, scope, maxScopedRows);
        return aggregateRestricted(effectiveStartTime, effectiveEndTime, rows);
    }

    /**
     * 按数据面范围取最近使用记录。
     */
    @Transactional(readOnly = true)
    public List<TokenUsageEntity> getRecentUsage(final int limit, final DataScope scope) {
        if (scope == null || !scope.restricted()) {
            return getRecentUsage(limit);
        }
        final int capped = Math.min(Math.max(limit, 1), 100);
        final LocalDateTime since = LocalDateTime.now().minusDays(90);
        return readScopedRows(since, LocalDateTime.now(), scope, capped);
    }

    /**
     * 受限视图的分页读取（issue #1811）。
     *
     * <p>过滤条件下推到 SQL，按页读取直到凑够 {@code maxRows} 或数据读完 —— 不再把租户全量
     * 用量拉进内存再过滤（原实现的 OOM 风险就在这一步）。命中上限时保留最近
     * {@code maxRows} 行并打 warn，口径与原来的「按时间倒序截断」一致。</p>
     */
    private List<TokenUsageEntity> readScopedRows(final LocalDateTime startTime,
                                                  final LocalDateTime endTime,
                                                  final DataScope scope,
                                                  final int maxRows) {
        final List<TokenUsageEntity> rows = new ArrayList<>();
        if (scope == null || !scope.restricted() || maxRows <= 0) {
            return rows;
        }
        int page = 0;
        while (rows.size() < maxRows) {
            final int size = Math.min(scopedPageSize, maxRows - rows.size());
            final List<TokenUsageEntity> chunk = fetchScopedPage(
                    startTime, endTime, scope, PageRequest.of(page++, size));
            if (chunk == null || chunk.isEmpty()) {
                break;
            }
            rows.addAll(chunk);
            if (chunk.size() < size) {
                break;
            }
        }
        if (rows.size() >= maxRows) {
            log.warn("受限用量视图命中上限 {} 行（{} ~ {}），结果按最近用量截断；可缩小时间范围查询",
                    maxRows, startTime, endTime);
        }
        return rows;
    }

    private List<TokenUsageEntity> fetchScopedPage(final LocalDateTime startTime,
                                                   final LocalDateTime endTime,
                                                   final DataScope scope,
                                                   final Pageable pageable) {
        if (scope.filterByUser() && scope.filterByKeys()) {
            return tokenUsageRepository.findByTimeRangeAndScope(startTime, endTime,
                    scope.userId(), scope.apiKeyIds(), pageable);
        }
        if (scope.filterByUser()) {
            return tokenUsageRepository.findByTimeRangeAndUserId(startTime, endTime,
                    scope.userId(), pageable);
        }
        if (scope.filterByKeys()) {
            return tokenUsageRepository.findByTimeRangeAndApiKeyIds(startTime, endTime,
                    scope.apiKeyIds(), pageable);
        }
        // restricted 但既无 userId 也无密钥 ⇒ owns 恒 false
        return List.of();
    }

    /**
     * 内存聚合（受限视图）。维度口径与全局 SQL 版保持同名字段一致。
     */
    private TokenUsageStatisticsDTO aggregateRestricted(final LocalDateTime startTime,
                                                        final LocalDateTime endTime,
                                                        final List<TokenUsageEntity> rows) {
        final TokenUsageStatisticsDTO dto = TokenUsageStatisticsDTO.builder()
                .startTime(startTime)
                .endTime(endTime)
                .build();
        final long totalRequests = rows.size();
        final long successful = rows.stream().filter(row -> Boolean.TRUE.equals(row.getIsSuccess())).count();
        final long failed = rows.stream().filter(row -> Boolean.FALSE.equals(row.getIsSuccess())).count();
        final long totalTokens = rows.stream().mapToLong(row -> zeroIfNull(row.getTotalTokens())).sum();
        final long totalPrompt = rows.stream().mapToLong(row -> zeroIfNull(row.getPromptTokens())).sum();
        final long totalCompletion = rows.stream().mapToLong(row -> zeroIfNull(row.getCompletionTokens())).sum();
        final double avgResponse = rows.stream()
                .filter(row -> row.getResponseTimeMs() != null)
                .mapToLong(TokenUsageEntity::getResponseTimeMs)
                .average()
                .orElse(0.0);
        dto.setTotalRequests(totalRequests);
        dto.setSuccessfulRequests(successful);
        dto.setFailedRequests(failed);
        dto.setTotalTokens(totalTokens);
        dto.setTotalPromptTokens(totalPrompt);
        dto.setTotalCompletionTokens(totalCompletion);
        dto.setAvgResponseTimeMs(avgResponse);
        dto.setSuccessRate(totalRequests > 0 ? (double) successful / totalRequests * 100 : 0.0);

        dto.setByModel(rows.stream()
                .collect(Collectors.groupingBy(row -> nullToEmpty(row.getModelName()), LinkedHashMap::new,
                        Collectors.toList()))
                .entrySet().stream()
                .map(entry -> {
                    final List<TokenUsageEntity> group = entry.getValue();
                    final long tokens = group.stream().mapToLong(row -> zeroIfNull(row.getTotalTokens())).sum();
                    final long count = group.size();
                    return new TokenUsageStatisticsDTO.ModelTokenStats(entry.getKey(), tokens,
                            group.stream().mapToLong(row -> zeroIfNull(row.getPromptTokens())).sum(),
                            group.stream().mapToLong(row -> zeroIfNull(row.getCompletionTokens())).sum(),
                            count, count > 0 ? (double) tokens / count : 0.0);
                })
                .sorted(Comparator.comparing(TokenUsageStatisticsDTO.ModelTokenStats::getTotalTokens,
                        Comparator.nullsLast(Comparator.reverseOrder())))
                .collect(Collectors.toList()));

        dto.setByServiceType(rows.stream()
                .collect(Collectors.groupingBy(row -> nullToEmpty(row.getServiceType()), LinkedHashMap::new,
                        Collectors.toList()))
                .entrySet().stream()
                .map(entry -> new TokenUsageStatisticsDTO.ServiceTypeStats(entry.getKey(),
                        entry.getValue().stream().mapToLong(row -> zeroIfNull(row.getTotalTokens())).sum(),
                        entry.getValue().stream().mapToLong(row -> zeroIfNull(row.getPromptTokens())).sum(),
                        entry.getValue().stream().mapToLong(row -> zeroIfNull(row.getCompletionTokens())).sum(),
                        (long) entry.getValue().size()))
                .collect(Collectors.toList()));

        dto.setByProvider(rows.stream()
                .collect(Collectors.groupingBy(row -> nullToEmpty(row.getProvider()), LinkedHashMap::new,
                        Collectors.toList()))
                .entrySet().stream()
                .map(entry -> new TokenUsageStatisticsDTO.ProviderStats(entry.getKey(),
                        entry.getValue().stream().mapToLong(row -> zeroIfNull(row.getTotalTokens())).sum(),
                        (long) entry.getValue().size()))
                .collect(Collectors.toList()));

        dto.setByDay(rows.stream()
                .collect(Collectors.groupingBy(row -> nullToEmpty(row.getUsageDate()), TreeMap::new,
                        Collectors.toList()))
                .entrySet().stream()
                .map(entry -> new TokenUsageStatisticsDTO.DailyStats(entry.getKey(),
                        entry.getValue().stream().mapToLong(row -> zeroIfNull(row.getTotalTokens())).sum(),
                        entry.getValue().stream().mapToLong(row -> zeroIfNull(row.getPromptTokens())).sum(),
                        entry.getValue().stream().mapToLong(row -> zeroIfNull(row.getCompletionTokens())).sum(),
                        (long) entry.getValue().size()))
                .collect(Collectors.toList()));

        dto.setByWeek(rows.stream()
                // issue #1817：键补零后按字典序排序，否则 2026-9 排在 2026-10 之后；
                // year/week 为 NULL 的历史行无法归周，跳过，不再形成 "null-null" 桶。
                .filter(row -> row.getYear() != null && row.getWeekOfYear() != null)
                .collect(Collectors.groupingBy(
                        row -> String.format("%04d-W%02d", row.getYear(), row.getWeekOfYear()), TreeMap::new,
                        Collectors.toList()))
                .entrySet().stream()
                .map(entry -> {
                    final TokenUsageEntity sample = entry.getValue().get(0);
                    return new TokenUsageStatisticsDTO.WeeklyStats(sample.getYear(), sample.getWeekOfYear(),
                            entry.getValue().stream().mapToLong(row -> zeroIfNull(row.getTotalTokens())).sum(),
                            entry.getValue().stream().mapToLong(row -> zeroIfNull(row.getPromptTokens())).sum(),
                            entry.getValue().stream().mapToLong(row -> zeroIfNull(row.getCompletionTokens())).sum(),
                            (long) entry.getValue().size(),
                            String.format("%d-W%02d", sample.getYear(), sample.getWeekOfYear()));
                })
                .collect(Collectors.toList()));

        dto.setByMonth(rows.stream()
                .filter(row -> row.getYear() != null && row.getMonth() != null)
                .collect(Collectors.groupingBy(
                        row -> String.format("%04d-%02d", row.getYear(), row.getMonth()), TreeMap::new,
                        Collectors.toList()))
                .entrySet().stream()
                .map(entry -> {
                    final TokenUsageEntity sample = entry.getValue().get(0);
                    return new TokenUsageStatisticsDTO.MonthlyStats(sample.getYear(), sample.getMonth(),
                            entry.getValue().stream().mapToLong(row -> zeroIfNull(row.getTotalTokens())).sum(),
                            entry.getValue().stream().mapToLong(row -> zeroIfNull(row.getPromptTokens())).sum(),
                            entry.getValue().stream().mapToLong(row -> zeroIfNull(row.getCompletionTokens())).sum(),
                            (long) entry.getValue().size(),
                            String.format("%d-%02d", sample.getYear(), sample.getMonth()));
                })
                .collect(Collectors.toList()));

        dto.setByHour(rows.stream()
                .collect(Collectors.groupingBy(row -> row.getHour() == null ? -1 : row.getHour(),
                        TreeMap::new, Collectors.toList()))
                .entrySet().stream()
                .map(entry -> new TokenUsageStatisticsDTO.HourlyStats(entry.getKey(),
                        entry.getValue().stream().mapToLong(row -> zeroIfNull(row.getTotalTokens())).sum(),
                        (long) entry.getValue().size(),
                        entry.getKey() < 0 ? "-" : String.format("%02d:00", entry.getKey())))
                .collect(Collectors.toList()));

        dto.setByApiKey(rows.stream()
                .collect(Collectors.groupingBy(row -> nullToEmpty(row.getApiKeyId()), LinkedHashMap::new,
                        Collectors.toList()))
                .entrySet().stream()
                .map(entry -> new TokenUsageStatisticsDTO.ApiKeyStats(entry.getKey(),
                        entry.getValue().stream().mapToLong(row -> zeroIfNull(row.getTotalTokens())).sum(),
                        (long) entry.getValue().size()))
                .collect(Collectors.toList()));

        dto.setByUser(rows.stream()
                .collect(Collectors.groupingBy(row -> nullToEmpty(row.getUserId()), LinkedHashMap::new,
                        Collectors.toList()))
                .entrySet().stream()
                .map(entry -> new TokenUsageStatisticsDTO.UserStats(entry.getKey(),
                        entry.getValue().stream().mapToLong(row -> zeroIfNull(row.getTotalTokens())).sum(),
                        (long) entry.getValue().size()))
                .collect(Collectors.toList()));

        // 按币种汇总成本：与全局 SQL 版同口径 —— 只有算得出成本的用量才计入，
        // 未定价行与历史行的 cost_amount / cost_currency 为 NULL，不计入。
        final Map<String, BigDecimal> costByCurrency = new LinkedHashMap<>();
        for (TokenUsageEntity row : rows) {
            if (row.getCostAmount() != null && row.getCostCurrency() != null) {
                costByCurrency.merge(row.getCostCurrency(), row.getCostAmount(), BigDecimal::add);
            }
        }
        dto.setByCostCurrency(costByCurrency.entrySet().stream()
                .map(entry -> new TokenUsageStatisticsDTO.CostByCurrencyStats(entry.getKey(), entry.getValue()))
                .collect(Collectors.toList()));

        return dto;
    }

    private static long zeroIfNull(final Long value) {
        return value == null ? 0L : value;
    }

    private static String nullToEmpty(final String value) {
        return value == null ? "" : value;
    }

    @Transactional(readOnly = true)
    public List<TokenUsageEntity> getRecentUsage(int limit) {
        // #1874：负数 limit 会进入 JPQL LIMIT 导致 PostgreSQL 报错；全局路径与受限路径同口径夹取。
        return tokenUsageRepository.findRecentUsage(Math.min(Math.max(limit, 1), 100));
    }

    /**
     * 获取指定模型的最近使用记录
     *
     * @param modelName 模型名称
     * @param limit     最大数量
     * @return 使用记录列表
     */
    @Transactional(readOnly = true)
    public List<TokenUsageEntity> getRecentUsageByModel(String modelName, int limit) {
        return tokenUsageRepository.findRecentUsageByModel(modelName, Math.min(Math.max(limit, 1), 100));
    }

    /**
     * 删除过期使用记录
     *
     * @param cutoffTime 截止时间
     * @return 删除的数量
     */
    private static final int CLEANUP_BATCH_SIZE = 1000;
    private static final int CLEANUP_MAX_ROWS_PER_RUN = 200_000;

    /**
     * 删除过期使用记录（分片删除，每批 {@value #CLEANUP_BATCH_SIZE} 行）。
     *
     * <p>#1663 第 1 条：避免单条大 DELETE 造成长事务与长时间行锁；
     * 每批由仓库的短事务提交，达到单轮上限后剩下的留到下一轮。</p>
     *
     * @param cutoffTime 截止时间
     * @return 删除的数量
     */
    public int deleteOldUsageRecords(LocalDateTime cutoffTime) {
        log.info("删除截止时间 {} 之前的 Token 使用记录", cutoffTime);
        int total = 0;
        while (total < CLEANUP_MAX_ROWS_PER_RUN) {
            List<Long> ids = tokenUsageRepository.findIdsByOccurredAtBefore(
                    cutoffTime, PageRequest.of(0, CLEANUP_BATCH_SIZE));
            if (ids.isEmpty()) {
                break;
            }
            tokenUsageRepository.deleteAllByIdInBatch(ids);
            total += ids.size();
            if (ids.size() < CLEANUP_BATCH_SIZE) {
                break;
            }
        }
        if (total >= CLEANUP_MAX_ROWS_PER_RUN) {
            log.warn("Token 使用记录清理达到单轮上限 {} 条，剩余留到下一轮", CLEANUP_MAX_ROWS_PER_RUN);
        }
        log.info("删除 Token 使用记录 {} 条", total);
        return total;
    }

    /**
     * 获取模型使用量排名
     *
     * @param startTime 开始时间
     * @param endTime   结束时间
     * @param limit     最大数量
     * @return 模型使用量排名
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> getTopModels(LocalDateTime startTime, LocalDateTime endTime, int limit) {
        List<Object[]> results = tokenUsageRepository.countTokensByModel(startTime, endTime);
        List<Map<String, Object>> topModels = new ArrayList<>();

        for (int i = 0; i < Math.min(limit, results.size()); i++) {
            Object[] row = results.get(i);
            Map<String, Object> modelInfo = new HashMap<>();
            modelInfo.put("rank", i + 1);
            modelInfo.put("modelName", row[0]);
            modelInfo.put("totalTokens", row[1]);
            modelInfo.put("promptTokens", row[2]);
            modelInfo.put("completionTokens", row[3]);
            modelInfo.put("requestCount", row[4]);
            topModels.add(modelInfo);
        }

        return topModels;
    }

    /**
     * 获取服务类型使用量排名
     *
     * @param startTime 开始时间
     * @param endTime   结束时间
     * @param limit     最大数量
     * @return 服务类型使用量排名
     */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> getTopServiceTypes(LocalDateTime startTime, LocalDateTime endTime, int limit) {
        List<Object[]> results = tokenUsageRepository.countTokensByServiceType(startTime, endTime);
        List<Map<String, Object>> topServiceTypes = new ArrayList<>();

        for (int i = 0; i < Math.min(limit, results.size()); i++) {
            Object[] row = results.get(i);
            Map<String, Object> serviceInfo = new HashMap<>();
            serviceInfo.put("rank", i + 1);
            serviceInfo.put("serviceType", row[0]);
            serviceInfo.put("totalTokens", row[1]);
            serviceInfo.put("promptTokens", row[2]);
            serviceInfo.put("completionTokens", row[3]);
            serviceInfo.put("requestCount", row[4]);
            topServiceTypes.add(serviceInfo);
        }

        return topServiceTypes;
    }
}
