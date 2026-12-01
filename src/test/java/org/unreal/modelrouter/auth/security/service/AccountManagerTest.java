package org.unreal.modelrouter.auth.security.service;

import tools.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import org.unreal.modelrouter.auth.security.config.properties.JwtAccountProperties;
import org.unreal.modelrouter.auth.security.config.properties.JwtConfig;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.monitor.monitoring.security.SecurityMetrics;
import org.unreal.modelrouter.persistence.jpa.entity.JwtAccountEntity;
import org.unreal.modelrouter.persistence.jpa.repository.JwtAccountRepository;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * AccountManager 单元测试
 *
 * <p>覆盖 YAML 静态账户优先 + DB 账户兜底的登录认证逻辑：
 * <ul>
 *   <li>YAML 账户登录（现有行为回归）</li>
 *   <li>YAML 未命中时回退到 jwt_accounts 表的 DB 账户</li>
 *   <li>DB 账户角色 JSON 反序列化与禁用/密码错误处理</li>
 * </ul>
 *
 * @author JAiRouter Team
 */
@DisplayName("AccountManager 登录认证测试")
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class AccountManagerTest {

    private static final String TEST_SECRET = "test-secret-key-for-jwt-validation-min-32-chars";
    private static final String TEST_ISSUER = "jairouter-test";

    @Mock
    private SecurityProperties securityProperties;

    @Mock
    private JwtConfig jwtConfig;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private RolePermissionService rolePermissionService;

    @Mock
    private JwtAccountRepository jwtAccountRepository;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    @InjectMocks
    private AccountManager accountManager;

    private SecretKey signingKey;

    @BeforeEach
    void setUp() {
        signingKey = Keys.hmacShaKeyFor(TEST_SECRET.getBytes(StandardCharsets.UTF_8));
        when(securityProperties.getJwt()).thenReturn(jwtConfig);
        when(jwtConfig.isEnabled()).thenReturn(true);
        when(jwtConfig.getSecret()).thenReturn(TEST_SECRET);
        when(jwtConfig.getIssuer()).thenReturn(TEST_ISSUER);
        when(jwtConfig.getExpirationMinutes()).thenReturn(30L);
    }

    // ==================== validateCredentials 凭据验证测试 ====================

    @Nested
    @DisplayName("validateCredentials 凭据验证")
    class ValidateCredentialsTests {

        @Test
        @DisplayName("库里没有该账户时凭 YAML 账户登录成功（回归：YAML 仍是兜底）")
        void yamlAccountLoginSucceeds() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of(
                    yamlAccount("admin", "{noop}secret", true, List.of("ADMIN"))));
            when(jwtAccountRepository.findByUsername("admin")).thenReturn(Optional.empty());
            when(passwordEncoder.matches("secret", "{noop}secret")).thenReturn(true);

            // When
            boolean result = accountManager.validateCredentials("admin", "secret");

            // Then
            assertTrue(result);
            // issue #789：顺序反过来了 —— 先查库，库里没有才看 YAML
            verify(jwtAccountRepository).findByUsername("admin");
        }

        @Test
        @DisplayName("YAML 未命中 + DB 账户存在且密码正确 → 登录成功，JWT 含 DB 角色对应 permissions")
        void yamlMissDbAccountLoginSucceedsWithPermissions() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of(
                    yamlAccount("yamluser", "{noop}pw", true, List.of("ADMIN"))));
            JwtAccountEntity entity =
                    dbAccount("dbuser", "{bcrypt}encoded", "[\"OPERATOR\",\"user\"]", true);
            when(jwtAccountRepository.findByUsername("dbuser")).thenReturn(Optional.of(entity));
            when(passwordEncoder.matches("dbpw", "{bcrypt}encoded")).thenReturn(true);
            when(rolePermissionService.getPermissionCodesForRoles(any()))
                    .thenReturn(List.of("CALL_HISTORY_READ"));

            // When
            assertTrue(accountManager.validateCredentials("dbuser", "dbpw"));
            Mono<String> tokenMono =
                    accountManager.authenticateAndGenerateToken("dbuser", "dbpw", securityProperties);

            // Then
            StepVerifier.create(tokenMono)
                    .assertNext(token -> {
                        Claims claims = parseClaims(token);
                        assertEquals(List.of("OPERATOR", "USER"), claims.get("roles", List.class));
                        assertEquals(List.of("CALL_HISTORY_READ"),
                                claims.get("permissions", List.class));
                    })
                    .verifyComplete();
        }

        @Test
        @DisplayName("DB 账户密码错误 → 登录失败")
        void dbAccountWrongPasswordFails() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of());
            JwtAccountEntity entity =
                    dbAccount("dbuser", "{bcrypt}encoded", "[\"OPERATOR\"]", true);
            when(jwtAccountRepository.findByUsername("dbuser")).thenReturn(Optional.of(entity));
            when(passwordEncoder.matches("wrong", "{bcrypt}encoded")).thenReturn(false);

            // When
            boolean result = accountManager.validateCredentials("dbuser", "wrong");

            // Then
            assertFalse(result);
            // issue #1295：存在账户但密码错的路径调用了 matches（与不存在账户路径配对，
            // 两条路径都有一次完整哈希比对 ⇒ 耗时不可用于枚举账号）
            verify(passwordEncoder).matches("wrong", "{bcrypt}encoded");
        }

        @Test
        @DisplayName("DB 账户禁用（enabled=false）→ 登录失败")
        void dbAccountDisabledFails() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of());
            JwtAccountEntity entity =
                    dbAccount("dbuser", "{bcrypt}encoded", "[\"OPERATOR\"]", false);
            when(jwtAccountRepository.findByUsername("dbuser")).thenReturn(Optional.of(entity));

            // When
            boolean result = accountManager.validateCredentials("dbuser", "pw");

            // Then
            assertFalse(result);
            // issue #1295：禁用账户的拒绝路径也要付出一次等成本哈希比对（防时序枚举），
            // 但比对对象必须是哑哈希，绝不能碰账户真实哈希（密码校验不得因禁用而提前分叉）
            verify(passwordEncoder, never()).matches(anyString(), eq("{bcrypt}encoded"));
            verify(passwordEncoder).matches(eq("pw"), anyString());
        }

        @Test
        @DisplayName("YAML 与 DB 均无该用户 → 登录失败")
        void noAccountInYamlOrDbFails() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of());
            when(jwtAccountRepository.findByUsername("ghost")).thenReturn(Optional.empty());

            // When
            boolean result = accountManager.validateCredentials("ghost", "pw");

            // Then
            assertFalse(result);
            // issue #1295：不存在的用户名也必须做一次哈希比对（哑哈希），
            // 与 dbAccountWrongPasswordFails 的 matches 断言配对 = 两条路径都调用了 matches
            verify(passwordEncoder).matches(eq("pw"), anyString());
        }

        @Test
        @DisplayName("issue #1295：YAML 里有别人、但无此用户 → 同样做等成本哈希比对（防时序枚举）")
        void missingAccountStillPerformsPasswordCheck() {
            // Given：YAML 配置非空但不含 ghost —— 覆盖「YAML 未命中」拒绝路径
            when(jwtConfig.getAccounts()).thenReturn(List.of(
                    yamlAccount("someone", "{noop}pw", true, List.of("USER"))));
            when(jwtAccountRepository.findByUsername("ghost")).thenReturn(Optional.empty());

            // When
            boolean result = accountManager.validateCredentials("ghost", "pw");

            // Then
            assertFalse(result);
            verify(passwordEncoder).matches(eq("pw"), anyString());
        }

        @Test
        @DisplayName("同名账户以 DB 行为准：YAML 口令不再生效（issue #789）")
        void dbAccountTakesPriorityOverYaml() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of(
                    yamlAccount("admin", "{noop}yamlpw", true, List.of("ADMIN"))));
            when(jwtAccountRepository.findByUsername("admin"))
                    .thenReturn(Optional.of(dbAccount("admin", "{bcrypt}dbpw", "[\"ADMIN\"]", true)));
            when(passwordEncoder.matches("yamlpw", "{bcrypt}dbpw")).thenReturn(false);

            // When
            boolean result = accountManager.validateCredentials("admin", "yamlpw");

            // Then
            assertFalse(result);
            verify(passwordEncoder).matches("yamlpw", "{bcrypt}dbpw");
        }

        @Test
        @DisplayName("DB 账户 enabled 为 null 时按启用处理（与 JwtAccountService 约定一致）")
        void dbAccountNullEnabledTreatedAsEnabled() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of());
            JwtAccountEntity entity =
                    dbAccount("dbuser", "{bcrypt}encoded", "[\"OPERATOR\"]", null);
            when(jwtAccountRepository.findByUsername("dbuser")).thenReturn(Optional.of(entity));
            when(passwordEncoder.matches("pw", "{bcrypt}encoded")).thenReturn(true);

            // When
            boolean result = accountManager.validateCredentials("dbuser", "pw");

            // Then
            assertTrue(result);
        }
    }

    // ==================== loadUserByUsername 用户加载测试 ====================

    @Nested
    @DisplayName("loadUserByUsername 用户加载")
    class LoadUserByUsernameTests {

        @Test
        @DisplayName("DB 账户角色 JSON 反序列化正确并转为大写")
        void dbRolesDeserializedCorrectly() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of());
            JwtAccountEntity entity =
                    dbAccount("dbuser", "{bcrypt}encoded", "[\"OPERATOR\",\"user\"]", true);
            when(jwtAccountRepository.findByUsername("dbuser")).thenReturn(Optional.of(entity));

            // When
            UserDetails details = accountManager.loadUserByUsername("dbuser");

            // Then
            assertEquals("dbuser", details.getUsername());
            assertEquals("{bcrypt}encoded", details.getPassword());
            assertEquals(List.of("OPERATOR", "USER"), authorities(details));
        }

        @Test
        @DisplayName("DB 账户角色 JSON 非法 → 降级为空角色，不抛异常")
        void dbInvalidRolesDegradeGracefully() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of());
            JwtAccountEntity entity =
                    dbAccount("dbuser", "{bcrypt}encoded", "not-a-json", true);
            when(jwtAccountRepository.findByUsername("dbuser")).thenReturn(Optional.of(entity));

            // When
            UserDetails details = accountManager.loadUserByUsername("dbuser");

            // Then
            assertNotNull(details);
            assertTrue(details.getAuthorities().isEmpty());
        }

        @Test
        @DisplayName("DB 账户角色为 null → 空角色，不抛异常")
        void dbNullRolesDegradeGracefully() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of());
            JwtAccountEntity entity =
                    dbAccount("dbuser", "{bcrypt}encoded", null, true);
            when(jwtAccountRepository.findByUsername("dbuser")).thenReturn(Optional.of(entity));

            // When
            UserDetails details = accountManager.loadUserByUsername("dbuser");

            // Then
            assertNotNull(details);
            assertTrue(details.getAuthorities().isEmpty());
        }

        @Test
        @DisplayName("DB 账户禁用 → 抛出 UsernameNotFoundException")
        void dbDisabledThrows() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of());
            JwtAccountEntity entity =
                    dbAccount("dbuser", "{bcrypt}encoded", "[\"OPERATOR\"]", false);
            when(jwtAccountRepository.findByUsername("dbuser")).thenReturn(Optional.of(entity));

            // When & Then
            assertThrows(UsernameNotFoundException.class,
                    () -> accountManager.loadUserByUsername("dbuser"));
        }

        @Test
        @DisplayName("YAML 与 DB 均无该用户 → 抛出 UsernameNotFoundException")
        void noAccountThrows() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of());
            when(jwtAccountRepository.findByUsername("ghost")).thenReturn(Optional.empty());

            // When & Then
            assertThrows(UsernameNotFoundException.class,
                    () -> accountManager.loadUserByUsername("ghost"));
        }

        @Test
        @DisplayName("同名账户的角色与口令取自 DB 行（issue #789）")
        void dbAccountTakesPriority() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of(
                    yamlAccount("admin", "{noop}secret", true, List.of("ADMIN"))));
            JwtAccountEntity entity =
                    dbAccount("admin", "{bcrypt}encoded", "[\"OPERATOR\"]", true);
            when(jwtAccountRepository.findByUsername("admin")).thenReturn(Optional.of(entity));

            // When
            UserDetails details = accountManager.loadUserByUsername("admin");

            // Then
            assertEquals("{bcrypt}encoded", details.getPassword());
            assertEquals(List.of("OPERATOR"), authorities(details));
        }
    }

    @Nested
    @DisplayName("安全指标接线（issue #456）")
    class SecurityMetricsWiringTests {

        @Test
        @DisplayName("登录成功 → attempts / successes{auth_type=password} / duration 都增长")
        void loginSuccessRecordsMetrics() {
            when(jwtConfig.getAccounts()).thenReturn(List.of(
                    yamlAccount("admin", "{noop}secret", true, List.of("ADMIN"))));
            when(passwordEncoder.matches("secret", "{noop}secret")).thenReturn(true);
            when(rolePermissionService.getPermissionCodesForRoles(any())).thenReturn(List.of());

            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            ReflectionTestUtils.setField(accountManager, "securityMetrics", new SecurityMetrics(registry));

            StepVerifier.create(accountManager.authenticateAndGenerateToken("admin", "secret", securityProperties))
                    .expectNextCount(1)
                    .verifyComplete();

            assertEquals(1.0, registry.get("jairouter.security.authentication.attempts").counter().count());
            assertEquals(1.0, registry.get("jairouter.security.authentication.successes")
                    .tag("auth_type", "password").counter().count());
            assertEquals(1L, registry.get("jairouter.security.authentication.duration").timer().count(),
                    "计时器必须被 stop 一次，否则 duration 指标永远是 0");
        }

        @Test
        @DisplayName("登录失败 → attempts 增长、failures{auth_type=password} 增长、successes 不增长")
        void loginFailureRecordsMetrics() {
            when(jwtConfig.getAccounts()).thenReturn(List.of(
                    yamlAccount("admin", "{noop}secret", true, List.of("ADMIN"))));
            when(passwordEncoder.matches("wrong", "{noop}secret")).thenReturn(false);
            when(jwtAccountRepository.findByUsername(anyString())).thenReturn(Optional.empty());

            SimpleMeterRegistry registry = new SimpleMeterRegistry();
            ReflectionTestUtils.setField(accountManager, "securityMetrics", new SecurityMetrics(registry));

            StepVerifier.create(accountManager.authenticateAndGenerateToken("admin", "wrong", securityProperties))
                    .expectError()
                    .verify();

            assertEquals(1.0, registry.get("jairouter.security.authentication.attempts").counter().count());
            assertEquals(1.0, registry.get("jairouter.security.authentication.failures")
                    .tag("auth_type", "password").counter().count());
            // 成功计数器根本没被注册过 ⇒ 不存在，而不是"值为 0"
            assertNull(registry.find("jairouter.security.authentication.successes")
                    .tag("auth_type", "password").counter());
        }
    }

    @Nested
    @DisplayName("#789 控制台的禁用/删除必须对 YAML 账户生效")
    class DbAuthorityOverYamlTests {

        @Test
        @DisplayName("YAML 里启用的 admin 被库中禁用后，登录失败")
        void disabledDbRowRevokesEnabledYamlAccount() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of(
                    yamlAccount("admin", "{noop}secret", true, List.of("ADMIN"))));
            when(jwtAccountRepository.findByUsername("admin"))
                    .thenReturn(Optional.of(dbAccount("admin", "{bcrypt}encoded", "[\"ADMIN\"]", false)));

            // When
            boolean result = accountManager.validateCredentials("admin", "secret");

            // Then
            assertFalse(result);
            // 不得退回 YAML 比对：一旦回退，控制台的禁用就被绕过了
            verify(passwordEncoder, never()).matches("secret", "{noop}secret");
        }

        @Test
        @DisplayName("YAML 里启用的 admin 被库中删除（deleted=true）后，登录失败")
        void deletedDbRowRevokesEnabledYamlAccount() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of(
                    yamlAccount("admin", "{noop}secret", true, List.of("ADMIN"))));
            JwtAccountEntity entity = dbAccount("admin", "{bcrypt}encoded", "[\"ADMIN\"]", true);
            entity.setDeleted(Boolean.TRUE);
            when(jwtAccountRepository.findByUsername("admin")).thenReturn(Optional.of(entity));

            // When
            boolean result = accountManager.validateCredentials("admin", "secret");

            // Then
            assertFalse(result);
        }

        @Test
        @DisplayName("库中禁用后，loadUserByUsername 不得回落到 YAML")
        void disabledDbRowBlocksLoadUserByUsername() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of(
                    yamlAccount("admin", "{noop}secret", true, List.of("ADMIN"))));
            when(jwtAccountRepository.findByUsername("admin"))
                    .thenReturn(Optional.of(dbAccount("admin", "{bcrypt}encoded", "[\"ADMIN\"]", false)));

            // When & Then
            assertThrows(UsernameNotFoundException.class, () -> accountManager.loadUserByUsername("admin"));
        }

        @Test
        @DisplayName("库中删除后，loadUserByUsername 抛用户名不存在")
        void deletedDbRowBlocksLoadUserByUsername() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of(
                    yamlAccount("admin", "{noop}secret", true, List.of("ADMIN"))));
            JwtAccountEntity entity = dbAccount("admin", "{bcrypt}encoded", "[\"ADMIN\"]", true);
            entity.setDeleted(Boolean.TRUE);
            when(jwtAccountRepository.findByUsername("admin")).thenReturn(Optional.of(entity));

            // When & Then
            assertThrows(UsernameNotFoundException.class, () -> accountManager.loadUserByUsername("admin"));
        }

        @Test
        @DisplayName("库里没有该账户时 YAML 作兜底仍可登录")
        void yamlAccountStillWorksWithoutDbRow() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of(
                    yamlAccount("legacyadmin", "{noop}secret", true, List.of("ADMIN"))));
            when(jwtAccountRepository.findByUsername("legacyadmin")).thenReturn(Optional.empty());
            when(passwordEncoder.matches("secret", "{noop}secret")).thenReturn(true);

            // When
            boolean result = accountManager.validateCredentials("legacyadmin", "secret");

            // Then
            assertTrue(result);
        }
    }

    // ==================== issue #1296：登录校验不得阻塞调用方 event loop ====================

    @Nested
    @DisplayName("登录校验的线程调度（issue #1296）")
    class NonBlockingSchedulingTests {

        @Test
        @DisplayName("密码比对（阻塞 JPA + BCrypt）必须发生在 boundedElastic 线程，而非调用线程")
        void credentialCheckRunsOnBoundedElasticNotCallerThread() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of());
            JwtAccountEntity entity = dbAccount("dbuser", "{bcrypt}encoded", "[\"OPERATOR\"]", true);
            when(jwtAccountRepository.findByUsername("dbuser")).thenReturn(Optional.of(entity));
            when(rolePermissionService.getPermissionCodesForRoles(any())).thenReturn(List.of("MODEL_INVOKE"));

            // 记录 passwordEncoder.matches 真正执行时所在的线程（真实执行点，不是返回值）
            List<String> observedThreads = new ArrayList<>();
            when(passwordEncoder.matches(anyString(), anyString())).thenAnswer(invocation -> {
                observedThreads.add(Thread.currentThread().getName());
                return true;
            });
            String callerThread = Thread.currentThread().getName();

            // When
            StepVerifier.create(accountManager.authenticateAndGenerateToken("dbuser", "pw", securityProperties))
                    .assertNext(token -> assertNotNull(token))
                    .verifyComplete();

            // Then：比对不在调用线程（Netty event loop）执行，而在 boundedElastic 线程池
            assertEquals(1, observedThreads.size(), "密码应恰好比对一次: " + observedThreads);
            String workerThread = observedThreads.get(0);
            assertNotEquals(callerThread, workerThread,
                    "密码比对不得发生在调用线程（Netty event loop 上的同步 JPA+BCrypt 会阻塞请求线程），实际: "
                            + workerThread);
            assertTrue(workerThread.contains("boundedElastic"),
                    "密码比对应在 boundedElastic 调度器执行，实际: " + workerThread);
        }

        @Test
        @DisplayName("失败路径同样不阻塞：凭据比对在 boundedElastic 执行后才产出认证错误")
        void failedCheckAlsoRunsOnBoundedElastic() {
            // Given
            when(jwtConfig.getAccounts()).thenReturn(List.of());
            JwtAccountEntity entity = dbAccount("dbuser", "{bcrypt}encoded", "[\"OPERATOR\"]", true);
            when(jwtAccountRepository.findByUsername("dbuser")).thenReturn(Optional.of(entity));
            when(rolePermissionService.getPermissionCodesForRoles(any())).thenReturn(List.of("MODEL_INVOKE"));

            List<String> observedThreads = new ArrayList<>();
            when(passwordEncoder.matches(anyString(), anyString())).thenAnswer(invocation -> {
                observedThreads.add(Thread.currentThread().getName());
                return false;
            });
            String callerThread = Thread.currentThread().getName();

            // When
            StepVerifier.create(accountManager.authenticateAndGenerateToken("dbuser", "bad", securityProperties))
                    .expectError()
                    .verify();

            // Then
            assertEquals(1, observedThreads.size(), "密码应恰好比对一次: " + observedThreads);
            assertNotEquals(callerThread, observedThreads.get(0),
                    "失败路径的密码比对也不得发生在调用线程，实际: " + observedThreads);
            assertTrue(observedThreads.get(0).contains("boundedElastic"),
                    "失败路径的密码比对应在 boundedElastic 调度器执行，实际: " + observedThreads);
        }
    }

    private JwtAccountProperties yamlAccount(final String username, final String password,
                                             final boolean enabled, final List<String> roles) {
        JwtAccountProperties account = new JwtAccountProperties();
        account.setUsername(username);
        account.setPassword(password);
        account.setEnabled(enabled);
        account.setRoles(roles);
        return account;
    }

    private JwtAccountEntity dbAccount(final String username, final String password,
                                       final String rolesJson, final Boolean enabled) {
        return JwtAccountEntity.builder()
                .id(1L)
                .username(username)
                .password(password)
                .roles(rolesJson)
                .enabled(enabled)
                .build();
    }

    private List<String> authorities(final UserDetails details) {
        return details.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .toList();
    }

    private Claims parseClaims(final String token) {
        return Jwts.parser()
                .verifyWith(signingKey)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }
}
