package org.unreal.modelrouter.auth.security.ratelimit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.common.util.ClientIpResolver;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * #1526 方案 B：登录路径的 IP 信任诊断只告警、不改变判定。
 *
 * @author JAiRouter Team
 * @since 3.9.4
 */
@DisplayName("#1526：登录 IP 信任诊断")
class LoginIpTrustDiagnosticsTest {

    private LoginIpTrustDiagnostics diagnostics;

    @BeforeEach
    void setUp() {
        diagnostics = new LoginIpTrustDiagnostics();
    }

    private static ClientIpResolver.ResolvedClientIp resolved(final String peer,
                                                              final boolean peerTrusted,
                                                              final boolean forwardedPresent) {
        return new ClientIpResolver.ResolvedClientIp(peer, !peerTrusted, peer, peerTrusted, forwardedPresent);
    }

    @Test
    @DisplayName("私网对端 + 转发头 + 未配置信任：计数并只告警一次")
    void warnsOnceForUntrustedPrivateProxy() {
        diagnostics.onLoginRequest(resolved("10.0.0.5", false, true));
        diagnostics.onLoginRequest(resolved("10.0.0.5", false, true));

        assertEquals(2, diagnostics.untrustedForwardedLoginCount());
        assertTrue(diagnostics.hasWarned(), "应记录已告警状态，避免热路径刷日志");
    }

    @Test
    @DisplayName("公网对端 + 伪造转发头：不告警（这不是代理配置问题）")
    void ignoresUntrustedPublicPeerWithForgedHeaders() {
        diagnostics.onLoginRequest(resolved("203.0.113.9", false, true));

        assertEquals(0, diagnostics.untrustedForwardedLoginCount());
        assertFalse(diagnostics.hasWarned());
    }

    @Test
    @DisplayName("对端已在信任列表：不告警")
    void ignoresTrustedPeer() {
        diagnostics.onLoginRequest(resolved("10.0.0.5", true, true));

        assertEquals(0, diagnostics.untrustedForwardedLoginCount());
        assertFalse(diagnostics.hasWarned());
    }

    @Test
    @DisplayName("请求不带转发头：不告警")
    void ignoresRequestsWithoutForwardedHeaders() {
        diagnostics.onLoginRequest(resolved("10.0.0.5", false, false));

        assertEquals(0, diagnostics.untrustedForwardedLoginCount());
        assertFalse(diagnostics.hasWarned());
    }

    @Test
    @DisplayName("null 输入：安全忽略")
    void ignoresNull() {
        diagnostics.onLoginRequest(null);

        assertEquals(0, diagnostics.untrustedForwardedLoginCount());
    }
}
