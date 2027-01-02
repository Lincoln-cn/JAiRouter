package org.unreal.modelrouter.monitor.businessmetrics;

/**
 * 业务指标的真源数据表（v3.13 B1，issue #2159）。
 *
 * <p>每个来源对应一张已存在的记录表；保留期分别取自
 * {@code jairouter.call-history.retention-days} 与
 * {@code jairouter.monitoring.token-usage.retention-days}，避免在查询层硬编码。</p>
 */
public enum BusinessMetricSource {

    /** LLM 调用记录（api_call_history）。 */
    CALL_HISTORY("api_call_history"),

    /** Token 用量记录（token_usage）。 */
    TOKEN_USAGE("token_usage");

    private final String table;

    BusinessMetricSource(final String table) {
        this.table = table;
    }

    public String getTable() {
        return table;
    }
}
