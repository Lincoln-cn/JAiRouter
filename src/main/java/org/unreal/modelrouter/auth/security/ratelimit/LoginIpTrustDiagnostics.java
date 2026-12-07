package org.unreal.modelrouter.auth.security.ratelimit;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.unreal.modelrouter.common.util.ClientIpResolver;
import org.unreal.modelrouter.common.util.IpUtils;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 登录路径的「客户端 IP 是否可信」诊断（#1526 方案 B）。
 *
 * <p>背景：{@link ClientIpResolver} 在 {@code jairouter.security.rate-limit.trusted-proxies}
 * 未配置时不采信任何转发头，直接返回直连对端地址。若部署在反向代理 / ingress 之后，所有登录请求
 * 解析出的都是代理地址，于是：</p>
 * <ul>
 *   <li>「仅 IP」维度的失败计数被所有客户端共享 —— 30 次失败即可锁住全部人的登录（可用性风险）；</li>
 *   <li>审计日志与令牌元数据里的客户端 IP 字段失去区分度。</li>
 * </ul>
 *
 * <p>本类只做<b>诚实暴露</b>：在满足「请求带转发头 + 直连对端是私网/环回 + 对端不在信任列表」
 * 时一次性告警，并计数供运维排查。它不改变任何判定结果；「不可隔离的 IP 不参与锁定」由
 * {@link LoginBruteForceGuard} 按 {@link ClientIpResolver.ResolvedClientIp#isolatable()} 执行。</p>
 *
 * <p>只告警一次的原因：登录是热路径，配置缺失是部署的静态问题，重复告警只会刷日志。</p>
 *
 * @author JAiRouter Team
 * @since 3.9.4
 */
@Slf4j
@Component
public class LoginIpTrustDiagnostics {

    /** 是否已经告警过（一次即可）。 */
    private final AtomicBoolean warned = new AtomicBoolean(false);

    /** 命中「带转发头但直连对端不可信」的登录请求数（供测试与运维观察）。 */
    private final AtomicLong untrustedForwardedLogins = new AtomicLong();

    /**
     * 观察一次登录请求的 IP 推导结果。
     *
     * <p>只有同时满足「直连对端不在信任列表」「请求带 X-Forwarded-For 或 X-Real-IP」
     * 「直连对端是私网/环回地址」才计数并告警；直连的公网客户端伪造转发头不会命中。</p>
     *
     * @param resolved IP 推导结果，可为 null（忽略）
     */
    public void onLoginRequest(final ClientIpResolver.ResolvedClientIp resolved) {
        if (resolved == null || resolved.peerTrusted() || !resolved.forwardedHeadersPresent()) {
            return;
        }
        if (!IpUtils.isPrivateOrLoopback(resolved.peer())) {
            return;
        }
        untrustedForwardedLogins.incrementAndGet();
        if (warned.compareAndSet(false, true)) {
            log.warn("登录请求经代理（{}）转发，但该地址不在 jairouter.security.rate-limit.trusted-proxies 中："
                            + "客户端 IP 会退化为代理地址，「仅 IP」维度的登录频控与审计 IP 字段都无法区分真实用户。"
                            + "请把前置代理的地址或网段加入该配置（例如 10.0.0.0/8 或 ingress 的 Pod 网段）。",
                    resolved.peer());
        }
    }

    /**
     * 是否已经告警过。
     *
     * @return 是否已告警
     */
    public boolean hasWarned() {
        return warned.get();
    }

    /**
     * 命中「带转发头但直连对端不可信」的登录请求数。
     *
     * @return 计数
     */
    public long untrustedForwardedLoginCount() {
        return untrustedForwardedLogins.get();
    }

    /** 仅供测试：重置告警与计数状态。 */
    public void resetForTests() {
        warned.set(false);
        untrustedForwardedLogins.set(0);
    }
}
