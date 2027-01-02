package org.unreal.modelrouter.monitor.businessmetrics;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.monitor.callhistory.config.CallHistoryProperties;
import org.unreal.modelrouter.monitor.service.TokenUsageRetentionProperties;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 业务指标统一查询服务（v3.13 B1，issue #2159）。
 *
 * <p>只读：每个真源表一条聚合 SQL，scope 与过滤条件下推到 SQL；时间分桶使用表里预计算的
 * 日期/小时列（服务器时区），避免依赖数据库方言的 {@code date_trunc}。全部方法同步阻塞，
 * 由控制器切到 {@code boundedElastic} 执行。</p>
 */
@Service
public class BusinessMetricsQueryService {

    private static final Set<String> SUPPORTED_CURRENCIES = Set.of("USD", "CNY", "EUR", "JPY", "GBP");
    private static final BigDecimal THOUSAND = BigDecimal.valueOf(1000);
    private static final DateTimeFormatter OUT_FMT = DateTimeFormatter.ISO_LOCAL_DATE_TIME;
    private static final Map<String, String> DIMENSION_COLUMNS = dimensionColumns();

    private final NamedParameterJdbcTemplate jdbc;
    private final BusinessMetricsProperties properties;
    private final CallHistoryProperties callHistoryProperties;
    private final TokenUsageRetentionProperties tokenUsageRetentionProperties;

    public BusinessMetricsQueryService(final JdbcTemplate jdbcTemplate,
                                       final BusinessMetricsProperties properties,
                                       final CallHistoryProperties callHistoryProperties,
                                       final TokenUsageRetentionProperties tokenUsageRetentionProperties) {
        this.jdbc = new NamedParameterJdbcTemplate(jdbcTemplate);
        this.properties = properties;
        this.callHistoryProperties = callHistoryProperties;
        this.tokenUsageRetentionProperties = tokenUsageRetentionProperties;
    }

    /**
     * 查询结果：data 进响应 data 字段，meta 进 RouterResponse.meta。
     */
    public record QueryResult<T>(T data, Map<String, Object> meta) {
    }

    public QueryResult<BusinessMetricsViews.Catalog> catalog() {
        ZoneId serverZone = ZoneId.systemDefault();
        LocalDateTime now = LocalDateTime.now(serverZone);
        List<BusinessMetricsViews.MetricInfo> items = new ArrayList<>();
        for (BusinessMetricDefinition def : BusinessMetricDefinition.values()) {
            items.add(new BusinessMetricsViews.MetricInfo(
                    def.getKey(), def.getName(), def.getUnit(), def.getSource().getTable(),
                    retentionDaysFor(def.getSource()), def.getDimensions(),
                    def.isRequiresCurrency(), def.isDerived(), def.getExpression(), def.getNote()));
        }
        return new QueryResult<>(new BusinessMetricsViews.Catalog(List.copyOf(items)),
                meta(serverZone, null, now, null));
    }

    public QueryResult<BusinessMetricsViews.Summary> summary(final String metricsParam,
                                                             final String fromParam,
                                                             final String toParam,
                                                             final List<String> filterParam,
                                                             final String currencyParam,
                                                             final DataScope scope) {
        return summary(metricsParam, fromParam, toParam, filterParam, currencyParam, null, scope);
    }

    public QueryResult<BusinessMetricsViews.Summary> summary(final String metricsParam,
                                                             final String fromParam,
                                                             final String toParam,
                                                             final List<String> filterParam,
                                                             final String currencyParam,
                                                             final String compareParam,
                                                             final DataScope scope) {
        ZoneId serverZone = ZoneId.systemDefault();
        LocalDateTime now = LocalDateTime.now(serverZone);
        List<BusinessMetricDefinition> metrics = parseMetrics(metricsParam);
        Map<String, String> filters = parseFilters(filterParam);
        String currency = normalizeCurrency(currencyParam, metrics);
        ResolvedWindow window = resolveWindow(fromParam, toParam, metrics, serverZone, now);
        CompareMode compare = parseCompare(compareParam);

        Map<BusinessMetricSource, AggregateRow> rowsBySource = querySummaryRows(metrics, window.effectiveFrom(),
                window.effectiveTo(), filters, scope, currency);
        Map<String, BusinessMetricsViews.MetricValue> out = new LinkedHashMap<>();
        for (BusinessMetricDefinition def : metrics) {
            out.put(def.getKey(), metricValue(def, rowsBySource.get(def.getSource())));
        }
        BusinessMetricsViews.SummaryComparison comparison = null;
        boolean baselineClamped = false;
        boolean baselineUnavailable = false;
        if (compare != null) {
            BaselineWindow baseline = resolveBaseline(window, metrics, now, compare);
            if (baseline.available()) {
                baselineClamped = baseline.clamped();
                Map<BusinessMetricSource, AggregateRow> baselineRows = querySummaryRows(metrics,
                        baseline.effectiveFrom(), baseline.effectiveTo(), filters, scope, currency);
                Map<String, BusinessMetricsViews.ComparedMetric> compared = new LinkedHashMap<>();
                for (BusinessMetricDefinition def : metrics) {
                    BusinessMetricsViews.MetricValue base = metricValue(def, baselineRows.get(def.getSource()));
                    BusinessMetricsViews.MetricValue current = out.get(def.getKey());
                    compared.put(def.getKey(), new BusinessMetricsViews.ComparedMetric(base,
                            changePct(current.value(), base.value())));
                }
                comparison = new BusinessMetricsViews.SummaryComparison(compare.id(), baseline.toRange(), compared);
            } else {
                baselineUnavailable = true;
            }
        }
        BusinessMetricsViews.Summary summary = new BusinessMetricsViews.Summary(
                window.toRange(), currency, out, comparison, baselineClamped, baselineUnavailable);
        return new QueryResult<>(summary, meta(serverZone, window.requestOffset(), now, currency));
    }

    public QueryResult<BusinessMetricsViews.Timeseries> timeseries(final String metricsParam,
                                                                   final String fromParam,
                                                                   final String toParam,
                                                                   final List<String> filterParam,
                                                                   final String currencyParam,
                                                                   final String bucketParam,
                                                                   final DataScope scope) {
        return timeseries(metricsParam, fromParam, toParam, filterParam, currencyParam, bucketParam, null, scope);
    }

    public QueryResult<BusinessMetricsViews.Timeseries> timeseries(final String metricsParam,
                                                                   final String fromParam,
                                                                   final String toParam,
                                                                   final List<String> filterParam,
                                                                   final String currencyParam,
                                                                   final String bucketParam,
                                                                   final String compareParam,
                                                                   final DataScope scope) {
        ZoneId serverZone = ZoneId.systemDefault();
        LocalDateTime now = LocalDateTime.now(serverZone);
        List<BusinessMetricDefinition> metrics = parseMetrics(metricsParam);
        Map<String, String> filters = parseFilters(filterParam);
        String currency = normalizeCurrency(currencyParam, metrics);
        ResolvedWindow window = resolveWindow(fromParam, toParam, metrics, serverZone, now);
        if (window.zoneMismatch()) {
            throw invalid("分桶仅支持服务器时区（当前 " + serverZone.getId()
                    + "），请将时间范围换算到服务器时区或不带偏移传入");
        }
        BucketUnit unit = resolveBucket(bucketParam, Duration.between(window.effectiveFrom(), window.effectiveTo()));
        List<LocalDateTime> buckets = bucketStarts(window.effectiveFrom(), window.effectiveTo(), unit);
        CompareMode compare = parseCompare(compareParam);

        Map<BusinessMetricSource, Map<LocalDateTime, AggregateRow>> rowsBySource = queryBucketRows(
                metrics, window.effectiveFrom(), window.effectiveTo(), unit, filters, scope, currency);
        BaselineWindow baseline = null;
        List<LocalDateTime> baselineBuckets = null;
        Map<BusinessMetricSource, Map<LocalDateTime, AggregateRow>> baselineRows = null;
        BusinessMetricsViews.TimeseriesComparison comparison = null;
        boolean baselineClamped = false;
        boolean baselineUnavailable = false;
        if (compare != null) {
            baseline = resolveBaseline(window, metrics, now, compare);
            if (baseline.available()) {
                baselineClamped = baseline.clamped();
                baselineBuckets = bucketStarts(baseline.effectiveFrom(), baseline.effectiveTo(), unit);
                baselineRows = queryBucketRows(metrics, baseline.effectiveFrom(), baseline.effectiveTo(), unit,
                        filters, scope, currency);
                comparison = new BusinessMetricsViews.TimeseriesComparison(compare.id(), baseline.toRange());
            } else {
                baselineUnavailable = true;
            }
        }
        Map<String, List<BusinessMetricsViews.TimeseriesPoint>> series = new LinkedHashMap<>();
        for (BusinessMetricDefinition def : metrics) {
            Map<LocalDateTime, AggregateRow> sourceRows = rowsBySource.get(def.getSource());
            Map<LocalDateTime, AggregateRow> baseSourceRows = baselineRows == null ? null : baselineRows.get(def.getSource());
            List<BusinessMetricsViews.TimeseriesPoint> points = new ArrayList<>(buckets.size());
            for (int i = 0; i < buckets.size(); i++) {
                LocalDateTime bucketStart = buckets.get(i);
                AggregateRow row = sourceRows == null ? null : sourceRows.get(bucketStart);
                BusinessMetricsViews.MetricValue mv = metricValue(def, row);
                Object baselineValue = null;
                Double change = null;
                if (baselineBuckets != null) {
                    LocalDateTime aligned = alignBaselineBucket(bucketStart, i, buckets, baselineBuckets,
                            window, unit, compare);
                    AggregateRow baseRow = baseSourceRows == null || aligned == null ? null : baseSourceRows.get(aligned);
                    BusinessMetricsViews.MetricValue baseMv = metricValue(def, baseRow);
                    baselineValue = baseMv.value();
                    change = changePct(mv.value(), baselineValue);
                }
                points.add(new BusinessMetricsViews.TimeseriesPoint(
                        fmt(bucketStart), fmt(bucketEnd(bucketStart, unit)), mv.value(), mv.sampleCount(),
                        baselineValue, change));
            }
            series.put(def.getKey(), points);
        }
        BusinessMetricsViews.Timeseries result = new BusinessMetricsViews.Timeseries(
                window.toRange(), currency, unit.label(), series, comparison, baselineClamped, baselineUnavailable);
        return new QueryResult<>(result, meta(serverZone, window.requestOffset(), now, currency));
    }

    public QueryResult<BusinessMetricsViews.Breakdown> breakdown(final String metricsParam,
                                                                 final String fromParam,
                                                                 final String toParam,
                                                                 final List<String> filterParam,
                                                                 final String currencyParam,
                                                                 final String groupByParam,
                                                                 final String sortByParam,
                                                                 final String sortOrderParam,
                                                                 final int page,
                                                                 final int size,
                                                                 final DataScope scope) {
        ZoneId serverZone = ZoneId.systemDefault();
        LocalDateTime now = LocalDateTime.now(serverZone);
        List<BusinessMetricDefinition> metrics = parseMetrics(metricsParam);
        Map<String, String> filters = parseFilters(filterParam);
        String currency = normalizeCurrency(currencyParam, metrics);
        if (groupByParam == null || groupByParam.isBlank()) {
            throw invalid("groupBy 不能为空");
        }
        String groupBy = groupByParam.trim();
        String groupColumn = DIMENSION_COLUMNS.get(groupBy);
        if (groupColumn == null) {
            throw invalid("不支持的 groupBy: " + groupByParam + "（支持 " + String.join("/", DIMENSION_COLUMNS.keySet()) + "）");
        }
        String sortOrder = sortOrderParam == null || sortOrderParam.isBlank()
                ? "desc" : sortOrderParam.trim().toLowerCase(Locale.ROOT);
        if (!"asc".equals(sortOrder) && !"desc".equals(sortOrder)) {
            throw invalid("sortOrder 仅支持 asc 或 desc");
        }
        if (page < 0) {
            throw invalid("page 不能小于 0");
        }
        if (size < 1 || size > 100) {
            throw invalid("size 必须在 1 到 100 之间");
        }
        String sortBy = sortByParam == null || sortByParam.isBlank() ? "value" : sortByParam.trim();
        BusinessMetricDefinition sortDefinition = null;
        if (!"name".equals(sortBy)) {
            if ("value".equals(sortBy)) {
                sortDefinition = metrics.get(0);
            } else {
                sortDefinition = BusinessMetricDefinition.fromKey(sortBy);
                if (sortDefinition == null || !metrics.contains(sortDefinition)) {
                    throw invalid("sortBy 必须为 name、value 或请求过的指标 key: " + sortByParam);
                }
            }
        }
        ResolvedWindow window = resolveWindow(fromParam, toParam, metrics, serverZone, now);

        LinkedHashMap<String, Map<BusinessMetricDefinition, BusinessMetricsViews.MetricValue>> items = new LinkedHashMap<>();
        if (!emptyScope(scope)) {
            boolean costRequested = needsCostColumns(metrics);
            Map<BusinessMetricSource, Map<String, AggregateRow>> rowsBySource = new EnumMap<>(BusinessMetricSource.class);
            LinkedHashSet<String> keys = new LinkedHashSet<>();
            for (BusinessMetricSource source : sourcesOf(metrics)) {
                Map<String, AggregateRow> byGroup = new LinkedHashMap<>();
                for (AggregateRow row : queryAggregates(source, costRequested, window.effectiveFrom(), window.effectiveTo(),
                        null, groupColumn, filters, scope, currency)) {
                    byGroup.put(row.groupKey(), row);
                    keys.add(row.groupKey());
                }
                rowsBySource.put(source, byGroup);
            }
            for (String key : keys) {
                Map<BusinessMetricDefinition, BusinessMetricsViews.MetricValue> values = new LinkedHashMap<>();
                for (BusinessMetricDefinition def : metrics) {
                    Map<String, AggregateRow> sourceRows = rowsBySource.get(def.getSource());
                    values.put(def, metricValue(def, sourceRows == null ? null : sourceRows.get(key)));
                }
                items.put(key, values);
            }
        }

        List<Map.Entry<String, Map<BusinessMetricDefinition, BusinessMetricsViews.MetricValue>>> all =
                new ArrayList<>(items.entrySet());
        final boolean desc = "desc".equals(sortOrder);
        final BusinessMetricDefinition sortDef = sortDefinition;
        all.sort((a, b) -> {
            if (sortDef == null) {
                return compareStrings(a.getKey(), b.getKey(), desc);
            }
            BusinessMetricsViews.MetricValue va = a.getValue() == null ? null : a.getValue().get(sortDef);
            BusinessMetricsViews.MetricValue vb = b.getValue() == null ? null : b.getValue().get(sortDef);
            return compareValues(va == null ? null : va.value(), vb == null ? null : vb.value(), desc);
        });

        int totalElements = all.size();
        int totalPages = totalElements == 0 ? 0 : (totalElements + size - 1) / size;
        long startLong = (long) page * size;
        int fromIndex = (int) Math.min(startLong, totalElements);
        int toIndex = (int) Math.min(startLong + size, totalElements);
        List<BusinessMetricsViews.BreakdownRow> rows = new ArrayList<>(Math.max(0, toIndex - fromIndex));
        for (int i = fromIndex; i < toIndex; i++) {
            Map.Entry<String, Map<BusinessMetricDefinition, BusinessMetricsViews.MetricValue>> entry = all.get(i);
            Map<String, BusinessMetricsViews.MetricValue> values = new LinkedHashMap<>();
            for (BusinessMetricDefinition def : metrics) {
                BusinessMetricsViews.MetricValue mv = entry.getValue() == null ? null : entry.getValue().get(def);
                values.put(def.getKey(), mv == null ? metricValue(def, null) : mv);
            }
            rows.add(new BusinessMetricsViews.BreakdownRow(entry.getKey(), null, values));
        }
        BusinessMetricsViews.Breakdown result = new BusinessMetricsViews.Breakdown(
                window.toRange(), currency, groupBy, rows, totalElements, totalPages, page, size);
        return new QueryResult<>(result, meta(serverZone, window.requestOffset(), now, currency));
    }

    // ------------------------------------------------------------------
    // 参数解析与时间窗口
    // ------------------------------------------------------------------

    private List<BusinessMetricDefinition> parseMetrics(final String raw) {
        if (raw == null || raw.isBlank()) {
            throw invalid("metrics 不能为空");
        }
        LinkedHashSet<BusinessMetricDefinition> set = new LinkedHashSet<>();
        for (String part : raw.split(",", -1)) {
            String key = part.trim();
            if (key.isEmpty()) {
                throw invalid("metrics 含空项: " + raw);
            }
            BusinessMetricDefinition def = BusinessMetricDefinition.fromKey(key);
            if (def == null) {
                throw invalid("未知指标: " + key);
            }
            set.add(def);
        }
        if (set.isEmpty()) {
            throw invalid("metrics 不能为空");
        }
        if (properties.getMaxMetrics() > 0 && set.size() > properties.getMaxMetrics()) {
            throw invalid("一次最多查询 " + properties.getMaxMetrics() + " 个指标");
        }
        return new ArrayList<>(set);
    }

    private static Map<String, String> parseFilters(final List<String> filterParam) {
        Map<String, String> filters = new LinkedHashMap<>();
        if (filterParam == null) {
            return filters;
        }
        for (String raw : filterParam) {
            if (raw == null || raw.isBlank()) {
                throw invalid("filter 不能为空");
            }
            int idx = raw.indexOf(':');
            if (idx <= 0 || idx == raw.length() - 1) {
                throw invalid("filter 必须形如 维度名:值: " + raw);
            }
            String key = raw.substring(0, idx).trim();
            String value = raw.substring(idx + 1).trim();
            if (key.isEmpty() || value.isEmpty()) {
                throw invalid("filter 必须形如 维度名:值: " + raw);
            }
            if (!DIMENSION_COLUMNS.containsKey(key)) {
                throw invalid("不支持的 filter 字段: " + key + "（支持 " + String.join("/", DIMENSION_COLUMNS.keySet()) + "）");
            }
            if (filters.containsKey(key)) {
                throw invalid("filter 字段重复: " + key);
            }
            filters.put(key, value);
        }
        return filters;
    }

    private static String normalizeCurrency(final String raw, final List<BusinessMetricDefinition> metrics) {
        String currency = null;
        if (raw != null && !raw.isBlank()) {
            currency = raw.trim().toUpperCase(Locale.ROOT);
            if (!SUPPORTED_CURRENCIES.contains(currency)) {
                throw invalid("currency 仅支持 USD/CNY/EUR/JPY/GBP 之一");
            }
        }
        boolean costRequested = metrics.stream().anyMatch(BusinessMetricDefinition::isRequiresCurrency);
        if (costRequested && currency == null) {
            throw invalid("成本类指标必须指定 currency 参数");
        }
        return currency;
    }

    private ResolvedWindow resolveWindow(final String fromRaw,
                                         final String toRaw,
                                         final List<BusinessMetricDefinition> metrics,
                                         final ZoneId serverZone,
                                         final LocalDateTime now) {
        ParsedTime fromParsed = parseTime(fromRaw, serverZone);
        ParsedTime toParsed = parseTime(toRaw, serverZone);
        LocalDateTime to = toParsed == null ? now : toParsed.local();
        LocalDateTime from = fromParsed == null ? to.minusHours(24) : fromParsed.local();
        if (!from.isBefore(to)) {
            throw invalid("from 必须早于 to");
        }
        Duration span = Duration.between(from, to);
        int maxRangeDays = properties.getMaxRangeDays();
        if (maxRangeDays > 0 && span.compareTo(Duration.ofDays(maxRangeDays)) > 0) {
            throw invalid("查询跨度超过上限 " + maxRangeDays + " 天");
        }
        int retentionDays = retentionDays(metrics);
        LocalDateTime retentionStart = now.minusDays(retentionDays);
        LocalDateTime effectiveFrom = from.isBefore(retentionStart) ? retentionStart : from;
        LocalDateTime effectiveTo = to.isAfter(now) ? now : to;
        if (!effectiveFrom.isBefore(effectiveTo)) {
            throw invalid("查询范围不在数据保留期内（保留期 " + retentionDays + " 天）");
        }
        boolean clamped = !effectiveFrom.equals(from) || !effectiveTo.equals(to);
        ZoneOffset requestOffset = fromParsed != null && fromParsed.offset() != null
                ? fromParsed.offset() : (toParsed == null ? null : toParsed.offset());
        boolean zoneMismatch = (fromParsed != null && fromParsed.offsetMismatch())
                || (toParsed != null && toParsed.offsetMismatch());
        return new ResolvedWindow(from, to, effectiveFrom, effectiveTo, clamped, requestOffset, zoneMismatch);
    }

    private static ParsedTime parseTime(final String raw, final ZoneId serverZone) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = raw.trim();
        try {
            OffsetDateTime odt = OffsetDateTime.parse(text);
            ZoneOffset offset = odt.getOffset();
            boolean mismatch = !offset.equals(serverZone.getRules().getOffset(odt.toInstant()));
            return new ParsedTime(LocalDateTime.ofInstant(odt.toInstant(), serverZone), offset, mismatch);
        } catch (DateTimeParseException ignored) {
            // 继续尝试无偏移的本地时间
        }
        try {
            return new ParsedTime(LocalDateTime.parse(text), null, false);
        } catch (DateTimeParseException e) {
            throw invalid("时间参数必须为 ISO-8601 格式（带或不带时区偏移）: " + raw);
        }
    }

    private BucketUnit resolveBucket(final String raw, final Duration span) {
        String bucket = raw == null || raw.isBlank() ? "auto" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (bucket) {
            case "auto" -> span.compareTo(Duration.ofDays(2)) <= 0 ? BucketUnit.HOUR : BucketUnit.DAY;
            case "hour" -> {
                if (span.compareTo(Duration.ofDays(7)) > 0) {
                    throw invalid("bucket=hour 仅支持 7 天以内的时间范围");
                }
                yield BucketUnit.HOUR;
            }
            case "day" -> BucketUnit.DAY;
            default -> throw invalid("bucket 仅支持 auto/hour/day: " + raw);
        };
    }

    private static CompareMode parseCompare(final String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "prev_period" -> CompareMode.PREV_PERIOD;
            case "prev_year" -> CompareMode.PREV_YEAR;
            default -> throw invalid("compare 仅支持 prev_period 或 prev_year: " + raw);
        };
    }

    private BaselineWindow resolveBaseline(final ResolvedWindow window,
                                           final List<BusinessMetricDefinition> metrics,
                                           final LocalDateTime now,
                                           final CompareMode compare) {
        LocalDateTime candidateFrom;
        LocalDateTime candidateTo;
        if (compare == CompareMode.PREV_PERIOD) {
            Duration length = Duration.between(window.effectiveFrom(), window.effectiveTo());
            candidateFrom = window.effectiveFrom().minus(length);
            candidateTo = window.effectiveFrom();
        } else {
            candidateFrom = window.effectiveFrom().minusYears(1);
            candidateTo = window.effectiveTo().minusYears(1);
        }
        LocalDateTime retentionStart = now.minusDays(retentionDays(metrics));
        LocalDateTime effectiveFrom = candidateFrom.isBefore(retentionStart) ? retentionStart : candidateFrom;
        LocalDateTime effectiveTo = candidateTo.isAfter(now) ? now : candidateTo;
        boolean available = effectiveFrom.isBefore(effectiveTo);
        boolean clamped = !effectiveFrom.equals(candidateFrom) || !effectiveTo.equals(candidateTo);
        return new BaselineWindow(candidateFrom, candidateTo, effectiveFrom, effectiveTo, clamped, available);
    }

    private static LocalDateTime alignBaselineBucket(final LocalDateTime bucketStart,
                                                     final int index,
                                                     final List<LocalDateTime> buckets,
                                                     final List<LocalDateTime> baselineBuckets,
                                                     final ResolvedWindow window,
                                                     final BucketUnit unit,
                                                     final CompareMode compare) {
        if (compare == CompareMode.PREV_PERIOD && baselineBuckets.size() == buckets.size()) {
            return baselineBuckets.get(index);
        }
        if (compare == CompareMode.PREV_PERIOD) {
            LocalDateTime shifted = bucketStart.minus(Duration.between(window.effectiveFrom(), window.effectiveTo()));
            LocalDateTime aligned = truncate(shifted, unit);
            return baselineBuckets.contains(aligned) ? aligned : null;
        }
        LocalDateTime aligned = truncate(bucketStart.minusYears(1), unit);
        return baselineBuckets.contains(aligned) ? aligned : null;
    }

    private Map<BusinessMetricSource, AggregateRow> querySummaryRows(final List<BusinessMetricDefinition> metrics,
                                                                    final LocalDateTime start,
                                                                    final LocalDateTime end,
                                                                    final Map<String, String> filters,
                                                                    final DataScope scope,
                                                                    final String currency) {
        Map<BusinessMetricSource, AggregateRow> rowsBySource = new EnumMap<>(BusinessMetricSource.class);
        if (emptyScope(scope)) {
            return rowsBySource;
        }
        boolean costRequested = needsCostColumns(metrics);
        for (BusinessMetricSource source : sourcesOf(metrics)) {
            List<AggregateRow> rows = queryAggregates(source, costRequested, start, end,
                    null, null, filters, scope, currency);
            rowsBySource.put(source, rows.isEmpty() ? AggregateRow.EMPTY : rows.get(0));
        }
        return rowsBySource;
    }

    private Map<BusinessMetricSource, Map<LocalDateTime, AggregateRow>> queryBucketRows(
            final List<BusinessMetricDefinition> metrics,
            final LocalDateTime start,
            final LocalDateTime end,
            final BucketUnit unit,
            final Map<String, String> filters,
            final DataScope scope,
            final String currency) {
        Map<BusinessMetricSource, Map<LocalDateTime, AggregateRow>> rowsBySource = new EnumMap<>(BusinessMetricSource.class);
        if (emptyScope(scope)) {
            return rowsBySource;
        }
        boolean costRequested = needsCostColumns(metrics);
        for (BusinessMetricSource source : sourcesOf(metrics)) {
            Map<LocalDateTime, AggregateRow> byBucket = new LinkedHashMap<>();
            for (AggregateRow row : queryAggregates(source, costRequested, start, end, unit, null, filters, scope, currency)) {
                if (row.bucketStart() != null) {
                    byBucket.put(row.bucketStart(), row);
                }
            }
            rowsBySource.put(source, byBucket);
        }
        return rowsBySource;
    }

    private static Double changePct(final Object current, final Object baseline) {
        if (!(current instanceof Number cur) || !(baseline instanceof Number base)) {
            return null;
        }
        BigDecimal baseValue = new BigDecimal(base.toString());
        if (baseValue.signum() == 0) {
            return null;
        }
        BigDecimal currentValue = new BigDecimal(cur.toString());
        return currentValue.subtract(baseValue).multiply(BigDecimal.valueOf(100))
                .divide(baseValue.abs(), 4, RoundingMode.HALF_UP).doubleValue();
    }

    private int retentionDays(final List<BusinessMetricDefinition> metrics) {
        int retentionDays = Integer.MAX_VALUE;
        for (BusinessMetricDefinition def : metrics) {
            retentionDays = Math.min(retentionDays, retentionDaysFor(def.getSource()));
        }
        return retentionDays <= 0 ? 0 : retentionDays;
    }

    private static List<LocalDateTime> bucketStarts(final LocalDateTime from, final LocalDateTime to, final BucketUnit unit) {
        LocalDateTime current = truncate(from, unit);
        LocalDateTime last = truncate(to.minusNanos(1), unit);
        List<LocalDateTime> buckets = new ArrayList<>();
        while (!current.isAfter(last)) {
            buckets.add(current);
            current = bucketEnd(current, unit);
        }
        return buckets;
    }

    private static LocalDateTime truncate(final LocalDateTime dt, final BucketUnit unit) {
        return unit == BucketUnit.HOUR ? dt.truncatedTo(ChronoUnit.HOURS) : dt.truncatedTo(ChronoUnit.DAYS);
    }

    private static LocalDateTime bucketEnd(final LocalDateTime start, final BucketUnit unit) {
        return unit == BucketUnit.HOUR ? start.plusHours(1) : start.plusDays(1);
    }

    // ------------------------------------------------------------------
    // SQL 聚合
    // ------------------------------------------------------------------

    private List<AggregateRow> queryAggregates(final BusinessMetricSource source,
                                               final boolean costRequested,
                                               final LocalDateTime start,
                                               final LocalDateTime end,
                                               final BucketUnit bucketUnit,
                                               final String groupColumn,
                                               final Map<String, String> filters,
                                               final DataScope scope,
                                               final String currency) {
        StringBuilder sql = new StringBuilder("SELECT ");
        List<String> groupCols = new ArrayList<>();
        MapSqlParameterSource params = new MapSqlParameterSource();
        params.addValue("start", start);
        params.addValue("end", end);
        if (groupColumn != null) {
            sql.append(groupColumn).append(" AS g0, ");
            groupCols.add(groupColumn);
        }
        String dateCol;
        String hourCol;
        String timeCol;
        if (source == BusinessMetricSource.CALL_HISTORY) {
            dateCol = "request_date";
            hourCol = "request_hour";
            timeCol = "created_at";
        } else {
            dateCol = "usage_date";
            hourCol = "hour_num";
            timeCol = "occurred_at";
        }
        if (bucketUnit == BucketUnit.HOUR) {
            sql.append(dateCol).append(" AS b0, ").append(hourCol).append(" AS b1, ");
            groupCols.add(dateCol);
            groupCols.add(hourCol);
        } else if (bucketUnit == BucketUnit.DAY) {
            sql.append(dateCol).append(" AS b0, ");
            groupCols.add(dateCol);
        }
        if (source == BusinessMetricSource.CALL_HISTORY) {
            sql.append("COUNT(*) AS cnt, ");
            sql.append("COALESCE(SUM(CASE WHEN is_success THEN 1 ELSE 0 END), 0) AS success_cnt, ");
            sql.append("COALESCE(SUM(CASE WHEN NOT is_success THEN 1 ELSE 0 END), 0) AS error_cnt, ");
            sql.append("COUNT(response_time_ms) AS lat_cnt, ");
            sql.append("COALESCE(SUM(response_time_ms), 0) AS lat_sum ");
        } else {
            sql.append("COUNT(*) AS cnt, ");
            sql.append("COUNT(prompt_tokens) AS prompt_cnt, COALESCE(SUM(prompt_tokens), 0) AS prompt_sum, ");
            sql.append("COUNT(completion_tokens) AS completion_cnt, COALESCE(SUM(completion_tokens), 0) AS completion_sum, ");
            sql.append("COUNT(total_tokens) AS total_cnt, COALESCE(SUM(total_tokens), 0) AS total_sum ");
            if (costRequested) {
                params.addValue("currency", currency);
                sql.append(", COALESCE(SUM(CASE WHEN cost_currency = :currency AND cost_amount IS NOT NULL THEN 1 ELSE 0 END), 0) AS cost_cnt ");
                sql.append(", COALESCE(SUM(CASE WHEN cost_currency = :currency AND cost_amount IS NOT NULL THEN cost_amount ELSE 0 END), 0) AS cost_sum ");
                sql.append(", COALESCE(SUM(CASE WHEN cost_currency = :currency AND cost_amount IS NOT NULL THEN total_tokens ELSE 0 END), 0) AS cost_tokens_sum ");
            }
        }
        sql.append(" FROM ").append(source.getTable())
                .append(" WHERE ").append(timeCol).append(" >= :start AND ").append(timeCol).append(" < :end");
        appendScope(sql, params, scope);
        int filterIndex = 0;
        for (Map.Entry<String, String> entry : filters.entrySet()) {
            String paramName = "filter" + filterIndex++;
            sql.append(" AND ").append(DIMENSION_COLUMNS.get(entry.getKey())).append(" = :").append(paramName);
            params.addValue(paramName, entry.getValue());
        }
        if (!groupCols.isEmpty()) {
            sql.append(" GROUP BY ").append(String.join(", ", groupCols))
                    .append(" ORDER BY ").append(String.join(", ", groupCols));
        }
        boolean hasCostColumns = costRequested && source == BusinessMetricSource.TOKEN_USAGE;
        RowMapper<AggregateRow> mapper = (rs, rowNum) ->
                mapAggregateRow(rs, source, groupColumn != null, bucketUnit, hasCostColumns);
        return jdbc.query(sql.toString(), params, mapper);
    }

    private static void appendScope(final StringBuilder sql, final MapSqlParameterSource params, final DataScope scope) {
        if (scope == null || !scope.restricted()) {
            return;
        }
        boolean byUser = scope.filterByUser();
        boolean byKeys = scope.filterByKeys();
        if (byUser && byKeys) {
            params.addValue("scopeUser", scope.userId());
            params.addValue("scopeKeys", scope.apiKeyIds());
            sql.append(" AND (user_id = :scopeUser OR api_key_id IN (:scopeKeys))");
        } else if (byUser) {
            params.addValue("scopeUser", scope.userId());
            sql.append(" AND user_id = :scopeUser");
        } else if (byKeys) {
            params.addValue("scopeKeys", scope.apiKeyIds());
            sql.append(" AND api_key_id IN (:scopeKeys)");
        } else {
            sql.append(" AND 1 = 0");
        }
    }

    private static boolean emptyScope(final DataScope scope) {
        return scope != null && scope.restricted() && !scope.filterByUser() && !scope.filterByKeys();
    }

    private static AggregateRow mapAggregateRow(final ResultSet rs,
                                                final BusinessMetricSource source,
                                                final boolean grouped,
                                                final BucketUnit bucketUnit,
                                                final boolean costColumns) throws SQLException {
        String groupKey = grouped ? rs.getString("g0") : null;
        LocalDateTime bucketStart = null;
        if (bucketUnit == BucketUnit.HOUR) {
            String date = rs.getString("b0");
            if (date != null) {
                bucketStart = LocalDateTime.of(LocalDate.parse(date), LocalTime.of(rs.getInt("b1"), 0));
            }
        } else if (bucketUnit == BucketUnit.DAY) {
            String date = rs.getString("b0");
            if (date != null) {
                bucketStart = LocalDate.parse(date).atStartOfDay();
            }
        }
        long cnt = rs.getLong("cnt");
        if (source == BusinessMetricSource.CALL_HISTORY) {
            return new AggregateRow(groupKey, bucketStart, cnt,
                    rs.getLong("success_cnt"), rs.getLong("error_cnt"),
                    rs.getLong("lat_cnt"), zeroIfNull(rs.getBigDecimal("lat_sum")),
                    0, BigDecimal.ZERO, 0, BigDecimal.ZERO, 0, BigDecimal.ZERO,
                    0, BigDecimal.ZERO, BigDecimal.ZERO);
        }
        long costCnt = 0;
        BigDecimal costSum = BigDecimal.ZERO;
        BigDecimal costTokensSum = BigDecimal.ZERO;
        if (costColumns) {
            costCnt = rs.getLong("cost_cnt");
            costSum = zeroIfNull(rs.getBigDecimal("cost_sum"));
            costTokensSum = zeroIfNull(rs.getBigDecimal("cost_tokens_sum"));
        }
        return new AggregateRow(groupKey, bucketStart, cnt, 0, 0,
                0, BigDecimal.ZERO,
                rs.getLong("prompt_cnt"), zeroIfNull(rs.getBigDecimal("prompt_sum")),
                rs.getLong("completion_cnt"), zeroIfNull(rs.getBigDecimal("completion_sum")),
                rs.getLong("total_cnt"), zeroIfNull(rs.getBigDecimal("total_sum")),
                costCnt, costSum, costTokensSum);
    }

    private static BigDecimal zeroIfNull(final BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    // ------------------------------------------------------------------
    // 指标计算与排序
    // ------------------------------------------------------------------

    private static BusinessMetricsViews.MetricValue metricValue(final BusinessMetricDefinition def, final AggregateRow row) {
        if (row == null || row.cnt() == 0) {
            return new BusinessMetricsViews.MetricValue(null, 0, def.getUnit());
        }
        Object value = switch (def) {
            case REQUEST_COUNT -> row.cnt();
            case ERROR_COUNT -> row.errorCnt();
            case SUCCESS_RATE -> rate(row.successCnt(), row.cnt());
            case ERROR_RATE -> rate(row.errorCnt(), row.cnt());
            case LATENCY_AVG_MS -> row.latCnt() == 0 ? null
                    : row.latSum().divide(BigDecimal.valueOf(row.latCnt()), 2, RoundingMode.HALF_UP).doubleValue();
            case PROMPT_TOKENS -> row.promptCnt() == 0 ? null : row.promptSum().longValue();
            case COMPLETION_TOKENS -> row.completionCnt() == 0 ? null : row.completionSum().longValue();
            case TOTAL_TOKENS -> row.totalCnt() == 0 ? null : row.totalSum().longValue();
            case COST_AMOUNT -> row.costCnt() == 0 ? null : row.costSum().setScale(8, RoundingMode.HALF_UP);
            case COST_PER_REQUEST -> row.costCnt() == 0 ? null
                    : row.costSum().divide(BigDecimal.valueOf(row.costCnt()), 8, RoundingMode.HALF_UP);
            case COST_PER_1K_TOKENS -> row.costCnt() == 0 || row.costTokensSum().signum() == 0 ? null
                    : row.costSum().multiply(THOUSAND).divide(row.costTokensSum(), 8, RoundingMode.HALF_UP);
        };
        return new BusinessMetricsViews.MetricValue(value, sampleCount(def, row), def.getUnit());
    }

    /**
     * 样本数 = 真正参与该指标聚合的非空行数（design §4.1「sampleCount 为该桶中真源样本行数」）：
     * 延迟只计有耗时的行，成本只计指定币种且金额非空的行，token 只计非空值行。
     */
    private static long sampleCount(final BusinessMetricDefinition def, final AggregateRow row) {
        return switch (def) {
            case REQUEST_COUNT, SUCCESS_RATE, ERROR_RATE, ERROR_COUNT -> row.cnt();
            case LATENCY_AVG_MS -> row.latCnt();
            case PROMPT_TOKENS -> row.promptCnt();
            case COMPLETION_TOKENS -> row.completionCnt();
            case TOTAL_TOKENS -> row.totalCnt();
            case COST_AMOUNT, COST_PER_REQUEST, COST_PER_1K_TOKENS -> row.costCnt();
        };
    }

    private static Double rate(final long part, final long total) {
        if (total == 0) {
            return null;
        }
        return BigDecimal.valueOf(part).multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(total), 4, RoundingMode.HALF_UP).doubleValue();
    }

    private static int compareStrings(final String a, final String b, final boolean desc) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            return 1;
        }
        if (b == null) {
            return -1;
        }
        int c = a.compareTo(b);
        return desc ? -c : c;
    }

    private static int compareValues(final Object a, final Object b, final boolean desc) {
        if (a == null && b == null) {
            return 0;
        }
        if (a == null) {
            return 1;
        }
        if (b == null) {
            return -1;
        }
        int c;
        if (a instanceof Number na && b instanceof Number nb) {
            c = new BigDecimal(na.toString()).compareTo(new BigDecimal(nb.toString()));
        } else {
            c = String.valueOf(a).compareTo(String.valueOf(b));
        }
        return desc ? -c : c;
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private int retentionDaysFor(final BusinessMetricSource source) {
        return source == BusinessMetricSource.CALL_HISTORY
                ? callHistoryProperties.getRetentionDays()
                : tokenUsageRetentionProperties.getRetentionDays();
    }

    private static List<BusinessMetricSource> sourcesOf(final List<BusinessMetricDefinition> metrics) {
        Set<BusinessMetricSource> needed = java.util.EnumSet.noneOf(BusinessMetricSource.class);
        for (BusinessMetricDefinition def : metrics) {
            needed.add(def.getSource());
        }
        return new ArrayList<>(needed);
    }

    private static boolean needsCostColumns(final List<BusinessMetricDefinition> metrics) {
        for (BusinessMetricDefinition def : metrics) {
            if (def.isRequiresCurrency()) {
                return true;
            }
        }
        return false;
    }

    private static Map<String, Object> meta(final ZoneId serverZone,
                                            final ZoneOffset requestOffset,
                                            final LocalDateTime now,
                                            final String currency) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("timezone", requestOffset != null ? requestOffset.getId() : serverZone.getId());
        meta.put("serverTimezone", serverZone.getId());
        meta.put("generatedAt", fmt(now));
        if (currency != null) {
            meta.put("currency", currency);
        }
        return meta;
    }

    private static String fmt(final LocalDateTime dt) {
        return dt.format(OUT_FMT);
    }

    private static Map<String, String> dimensionColumns() {
        Map<String, String> columns = new LinkedHashMap<>();
        columns.put("serviceType", "service_type");
        columns.put("model", "model_name");
        columns.put("provider", "provider");
        columns.put("apiKeyId", "api_key_id");
        columns.put("userId", "user_id");
        return Collections.unmodifiableMap(columns);
    }

    private static ApiException invalid(final String message) {
        return ApiException.of(ErrorCode.INVALID_PARAM.code(), message);
    }

    private enum BucketUnit {
        HOUR("hour"), DAY("day");

        private final String label;

        BucketUnit(final String label) {
            this.label = label;
        }

        String label() {
            return label;
        }
    }

    private enum CompareMode {
        PREV_PERIOD("prev_period"), PREV_YEAR("prev_year");

        private final String id;

        CompareMode(final String id) {
            this.id = id;
        }

        String id() {
            return id;
        }
    }

    private record ParsedTime(LocalDateTime local, ZoneOffset offset, boolean offsetMismatch) {
    }

    private record ResolvedWindow(LocalDateTime from,
                                  LocalDateTime to,
                                  LocalDateTime effectiveFrom,
                                  LocalDateTime effectiveTo,
                                  boolean clamped,
                                  ZoneOffset requestOffset,
                                  boolean zoneMismatch) {

        private BusinessMetricsViews.Range toRange() {
            return new BusinessMetricsViews.Range(fmt(from), fmt(to), fmt(effectiveFrom), fmt(effectiveTo), clamped);
        }
    }

    private record BaselineWindow(LocalDateTime from,
                                  LocalDateTime to,
                                  LocalDateTime effectiveFrom,
                                  LocalDateTime effectiveTo,
                                  boolean clamped,
                                  boolean available) {

        private BusinessMetricsViews.Range toRange() {
            return new BusinessMetricsViews.Range(fmt(from), fmt(to), fmt(effectiveFrom), fmt(effectiveTo), clamped);
        }
    }

    private record AggregateRow(String groupKey,
                                LocalDateTime bucketStart,
                                long cnt,
                                long successCnt,
                                long errorCnt,
                                long latCnt,
                                BigDecimal latSum,
                                long promptCnt,
                                BigDecimal promptSum,
                                long completionCnt,
                                BigDecimal completionSum,
                                long totalCnt,
                                BigDecimal totalSum,
                                long costCnt,
                                BigDecimal costSum,
                                BigDecimal costTokensSum) {

        private static final AggregateRow EMPTY = new AggregateRow(null, null, 0, 0, 0,
                0, BigDecimal.ZERO, 0, BigDecimal.ZERO, 0, BigDecimal.ZERO, 0, BigDecimal.ZERO,
                0, BigDecimal.ZERO, BigDecimal.ZERO);
    }
}
