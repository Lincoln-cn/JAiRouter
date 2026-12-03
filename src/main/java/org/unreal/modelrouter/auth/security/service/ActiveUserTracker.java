package org.unreal.modelrouter.auth.security.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 最近活跃主体追踪器（issue #1404）。
 *
 * <p>仪表盘概览的 {@code security.activeUsers} 读点（
 * {@code DashboardMetricsController.METRIC_SECURITY_ACTIVE_USERS}）此前**没有任何注册点**，
 * {@code getGaugeValue} 恒返回 {@code null}，前端 {@code SystemMetricsPanel.vue:40} 的
 * 「活跃用户」面板长期空白。本类补上这条埋点：认证成功的主体名进缓存，
 * 「最近 5 分钟内有过成功认证的去重主体数」即活跃用户数。</p>
 *
 * <p><b>口径</b>：按<b>主体名</b>（{@code Authentication#getName()}）去重，不是按请求计数 ——
 * 同一账号 / 同一 API Key 连续调一百次仍计 1。窗口为「写入后 5 分钟过期」
 * （{@code expireAfterWrite}），即口径是「最近 5 分钟内至少成功认证过一次的主体数」。</p>
 *
 * <p><b>取值函数</b>用 {@link Cache#estimatedSize()} 而不是精确 size：Caffeine 的
 * {@code estimatedSize()} 是 O(1) 的估算值，已过期但尚未被清理的条目仍可能被计入
 * （因此读数可能略高于真实值），放进 gauge 回调里做精确清理会让每次抓指标都跑一轮
 * 清理。与 {@code CaffeineCacheStore#registerSizeMetric}（#947）同一取舍。</p>
 *
 * <p><b>挂点</b>：{@code CustomReactiveAuthenticationManager#authenticate} 成功出口
 * 统一调用 {@link #touch(String)}，一处覆盖 API Key 与 JWT 两类认证（含 multipart 分支，
 * 它同样经该 manager 认证）。WebSocket 握手（{@code JwtSubProtocolHandshakeInterceptor}）
 * 不经该 manager，不计入本口径。</p>
 *
 * @author JAiRouter Team
 * @since 3.5.4
 */
@Slf4j
@Component
public class ActiveUserTracker {

    /**
     * 注册名与 {@code DashboardMetricsController.METRIC_SECURITY_ACTIVE_USERS} 逐字一致。
     *
     * <p>{@code DashboardMetricsControllerMetricsNameTest#everyMeterConstantMatchesItsRegistrationSource}
     * 会拿读点常量名到本文件里找带引号的字面量，改动任一侧必须同步另一侧（#1371）。</p>
     */
    static final String METRIC_ACTIVE_USERS = "jairouter.security.active.users";

    /** 活跃窗口：写入后 5 分钟过期 */
    static final Duration ACTIVE_WINDOW = Duration.ofMinutes(5);

    private final Cache<String, Long> activePrincipals = Caffeine.newBuilder()
            .expireAfterWrite(ACTIVE_WINDOW)
            .build();

    /** 未装配 {@code MeterRegistry}（如纯单测）时不注册任何 meter，与 CaffeineCacheStore 同型 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MeterRegistry meterRegistry;

    /**
     * 注册「最近 5 分钟活跃主体数」gauge。
     *
     * <p>由 Spring 在依赖注入完成后调用；未装配 {@code MeterRegistry} 时不做任何事。</p>
     */
    @jakarta.annotation.PostConstruct
    void registerActiveUsersMetric() {
        if (meterRegistry == null) {
            return;
        }
        Gauge.builder(METRIC_ACTIVE_USERS, activePrincipals, cache -> (double) cache.estimatedSize())
                .description("最近 5 分钟内至少成功认证过一次的去重主体数（估算值）")
                .register(meterRegistry);
    }

    /**
     * 记录一次成功认证的主体。
     *
     * <p>主体名为空（{@code null} 或空白）时忽略 —— 无法去重的匿名主体不进口径，
     * 也不该把 {@code null} 塞进缓存。</p>
     *
     * @param principalName 认证主体名（API Key 的 keyId 或 JWT 的用户名）
     */
    public void touch(final String principalName) {
        if (principalName == null || principalName.isBlank()) {
            return;
        }
        activePrincipals.put(principalName, System.currentTimeMillis());
    }

    /**
     * 当前活跃主体数（估算值）。
     *
     * <p>供测试与排障直读；对外指标走 {@value #METRIC_ACTIVE_USERS} gauge。</p>
     */
    public long activeUserCount() {
        return activePrincipals.estimatedSize();
    }
}
