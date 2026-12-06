package org.unreal.modelrouter.common.util;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;

import java.net.InetSocketAddress;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #1526：客户端 IP 能否区分不同客户端的判定。
 *
 * <p>这条判定的用途是让「按 IP 计数/锁定」的调用方知道该维度此刻是否可用：未配置
 * {@code trusted-proxies} 而部署在代理之后时，所有请求解析出的都是代理地址，按它锁定等于锁住全部人。</p>
 *
 * @author JAiRouter Team
 * @since 3.9.4
 */
@DisplayName("#1526：客户端 IP 可隔离性判定")
class ClientIpResolverTrustTest {

    private static final String PRIVATE_PEER = "10.0.0.5";
    private static final String PUBLIC_PEER = "203.0.113.9";
    private static final String CLIENT = "198.51.100.1";

    @AfterEach
    void resetSharedPolicy() {
        ClientIpResolver.setPolicy(TrustedProxyPolicy.empty());
    }

    private static MockServerHttpRequest.BaseBuilder<?> request(final String peer, final String... forwardedFor) {
        final MockServerHttpRequest.BaseBuilder<?> builder = MockServerHttpRequest.get("/api/auth/jwt/login")
                .remoteAddress(new InetSocketAddress(peer, 40000));
        if (forwardedFor.length > 0) {
            builder.header("X-Forwarded-For", String.join(",", forwardedFor));
        }
        return builder;
    }

    @Test
    @DisplayName("直连且不带转发头：对端就是客户端，可隔离")
    void directConnectionIsIsolatable() {
        final ClientIpResolver.ResolvedClientIp resolved =
                ClientIpResolver.resolveWithTrust(request(PRIVATE_PEER).build());

        assertEquals(PRIVATE_PEER, resolved.ip());
        assertTrue(resolved.isolatable(), "直连时对端地址本身就是客户端，可用于隔离");
        assertFalse(resolved.peerTrusted());
        assertFalse(resolved.forwardedHeadersPresent());
    }

    @Test
    @DisplayName("私网对端 + 转发头且未配置信任：判定为不可隔离")
    void untrustedPrivatePeerWithForwardedHeadersIsNotIsolatable() {
        final ClientIpResolver.ResolvedClientIp resolved =
                ClientIpResolver.resolveWithTrust(request(PRIVATE_PEER, CLIENT).build());

        assertEquals(PRIVATE_PEER, resolved.ip(), "对端不可信时必须忽略转发头");
        assertFalse(resolved.isolatable(),
                "私网对端带转发头、又不在信任列表 ⇒ 视为未配置信任的代理，此时 IP 无法区分客户端");
        assertTrue(resolved.forwardedHeadersPresent());
    }

    @Test
    @DisplayName("公网对端 + 转发头且未配置信任：判定为不可隔离（#1573）")
    void untrustedPublicPeerWithForwardedHeadersIsNotIsolatable() {
        final ClientIpResolver.ResolvedClientIp resolved =
                ClientIpResolver.resolveWithTrust(request(PUBLIC_PEER, CLIENT).build());

        assertEquals(PUBLIC_PEER, resolved.ip(), "对端不可信时必须忽略转发头");
        assertFalse(resolved.isolatable(),
                "转发头无法判断是谁写的 ⇒ 客户端只要带上它就能跳过 IP 维度锁定，因此一律按不可隔离处理");
    }

    @Test
    @DisplayName("可信代理 + XFF：采信真实客户端地址，可隔离")
    void trustedProxyYieldsIsolatableClientIp() {
        ClientIpResolver.setPolicy(TrustedProxyPolicy.parse("10.0.0.5"));

        final ClientIpResolver.ResolvedClientIp resolved =
                ClientIpResolver.resolveWithTrust(request(PRIVATE_PEER, CLIENT).build());

        assertEquals(CLIENT, resolved.ip());
        assertTrue(resolved.isolatable());
        assertTrue(resolved.peerTrusted());
    }

    @Test
    @DisplayName("可信代理但没有可采信的转发跳：拿到的是代理自身地址，不可隔离")
    void trustedProxyWithoutForwardedHopIsNotIsolatable() {
        ClientIpResolver.setPolicy(TrustedProxyPolicy.parse("10.0.0.5"));

        final ClientIpResolver.ResolvedClientIp resolved =
                ClientIpResolver.resolveWithTrust(request(PRIVATE_PEER).build());

        assertEquals(PRIVATE_PEER, resolved.ip());
        assertFalse(resolved.isolatable(), "代理自己的地址不能用来区分客户端");
    }

    @Test
    @DisplayName("空 exchange：返回 unknown 且不可隔离")
    void nullExchangeIsNotIsolatable() {
        final ClientIpResolver.ResolvedClientIp resolved = ClientIpResolver.resolveWithTrust((org.springframework.web.server.ServerWebExchange) null);

        assertEquals("unknown", resolved.ip());
        assertFalse(resolved.isolatable());
    }
}
