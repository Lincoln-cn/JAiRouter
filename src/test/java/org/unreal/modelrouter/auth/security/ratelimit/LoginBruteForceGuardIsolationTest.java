package org.unreal.modelrouter.auth.security.ratelimit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.auth.security.audit.ExtendedSecurityAuditService;
import org.unreal.modelrouter.common.exception.ApiException;
import reactor.core.publisher.Mono;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;

/**
 * #1526：登录频控在「IP 不可隔离」时的行为。
 *
 * <p>未配置 {@code trusted-proxies} 而部署在代理之后时，所有登录请求的 clientIp 都是代理地址。
 * 此时「仅 IP」维度如果照常锁定，等于任何 30 次失败就锁住全站登录。判定规则改为：
 * 该维度只在 IP 能区分客户端时参与检查与计数；账号维度不受影响。</p>
 *
 * @author JAiRouter Team
 * @since 3.9.4
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("#1526：登录频控与 IP 可隔离性")
class LoginBruteForceGuardIsolationTest {

    private static final String SHARED_PROXY_IP = "10.0.0.5";

    @Mock
    private ExtendedSecurityAuditService auditService;

    private LoginBruteForceGuard guard;

    @BeforeEach
    void setUp() {
        lenient().when(auditService.auditSecurityEvent(anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Mono.empty());
        guard = new LoginBruteForceGuard(auditService);
    }

    @Test
    @DisplayName("IP 不可隔离：跨用户名 30 次失败不会锁住所有登录")
    void untrustedIpDoesNotLockEveryone() {
        for (int i = 1; i <= 30; i++) {
            guard.recordFailure("user" + i, SHARED_PROXY_IP, false);
        }

        assertDoesNotThrow(() -> guard.checkNotLocked("anyone", SHARED_PROXY_IP, false).block(),
                "共享代理地址上的失败不得让所有客户端一起被锁（否则就是登录 DoS）");
    }

    @Test
    @DisplayName("IP 可隔离：跨用户名 30 次失败仍然锁定该 IP")
    void trustedIpStillLocksAfterThreshold() {
        for (int i = 1; i <= 30; i++) {
            guard.recordFailure("user" + i, SHARED_PROXY_IP, true);
        }

        assertThrows(ApiException.class,
                () -> guard.checkNotLocked("another", SHARED_PROXY_IP, true).block(),
                "IP 能区分客户端时，「防换用户名继续撞」的防线必须保留");
    }

    @Test
    @DisplayName("账号维度不受 IP 可隔离性影响：同一账号 5 次失败即锁定")
    void principalDimensionIsUnaffected() {
        for (int i = 1; i <= 5; i++) {
            guard.recordFailure("alice", SHARED_PROXY_IP, false);
        }

        assertThrows(ApiException.class,
                () -> guard.checkNotLocked("alice", SHARED_PROXY_IP, false).block(),
                "单账号撞库的防护与 IP 是否可信无关");
    }

    @Test
    @DisplayName("同一共享 IP 上不同账号互不牵连（账号维度按 IP+用户名计数）")
    void differentPrincipalsDoNotAffectEachOther() {
        for (int i = 1; i <= 5; i++) {
            guard.recordFailure("alice", SHARED_PROXY_IP, false);
        }

        assertDoesNotThrow(() -> guard.checkNotLocked("bob", SHARED_PROXY_IP, false).block(),
                "共享出口下 alice 被锁不应连带锁住 bob");
    }
}
