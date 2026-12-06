package org.unreal.modelrouter.auth.security.service;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.unreal.modelrouter.auth.security.config.properties.JwtAccountProperties;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.audit.ExtendedSecurityAuditService;
import org.unreal.modelrouter.common.dto.AuditEventType;
import org.unreal.modelrouter.monitor.monitoring.security.SecurityMetrics;
import org.unreal.modelrouter.persistence.jpa.entity.JwtAccountEntity;
import org.unreal.modelrouter.persistence.jpa.repository.JwtAccountRepository;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "jairouter.security.enabled", havingValue = "true")
public class AccountManager implements UserDetailsService {

    private final SecurityProperties securityProperties;
    private final PasswordEncoder passwordEncoder;
    private final RolePermissionService rolePermissionService;
    private final JwtAccountRepository jwtAccountRepository;
    private final ObjectMapper objectMapper;

    @jakarta.annotation.PostConstruct
    public void init() {
        log.info("=== AccountManager initialized ===");
        log.info("JWT enabled: {}", securityProperties.getJwt().isEnabled());
        log.info("JWT accounts count: {}", 
            securityProperties.getJwt().getAccounts() != null ? securityProperties.getJwt().getAccounts().size() : 0);
    }

    // 审计服务（用于记录认证操作）
    @Autowired(required = false)
    private ExtendedSecurityAuditService auditService;

    /**
     * 固定成本哑哈希（issue #1295）：对一段随机串的 bcrypt（cost 10）编码结果，
     * 不对应任何账户，只用于登录拒绝路径上的「等成本比对」。
     */
    private static final String DUMMY_BCRYPT_HASH =
            "{bcrypt}$2a$10$4jtbnFBXiOFwQJfSfzUBG.5pEIqgwS3ffYitlgQ2bjmkoHH.X1nJ6";

    /**
     * 安全指标（issue #456）。可选依赖：单测里用 {@code new AccountManager(...)} 构造时该字段为 null，
     * 埋点自动跳过，不改变既有构造签名。
     */
    @Autowired(required = false)
    private SecurityMetrics securityMetrics;

    /**
     * 验证用户凭据
     *
     * @param username 用户名
     * @param password 密码
     * @return 如果凭据有效返回true，否则返回false
     */
    public boolean validateCredentials(final String username, final String password) {
        if (!securityProperties.getJwt().isEnabled()) {
            log.warn("JWT认证功能未启用");
            return false;
        }

        // 1. 数据库账户优先（issue #789）。反过来的顺序（YAML 优先）会让控制台的禁用/改密对
        //    YAML 里存在的账户（默认 admin）完全无效：YAML 命中就直接返回，库里的行永远读不到。
        Optional<JwtAccountEntity> dbAccount = jwtAccountRepository.findByUsername(username);
        if (dbAccount.isPresent()) {
            JwtAccountEntity entity = dbAccount.get();
            if (entity.isDeletedAccount()) {
                log.warn("数据库账户已被删除: username={}", username);
                performDummyPasswordCheck(password);
                return false;
            }
            if (Boolean.FALSE.equals(entity.getEnabled())) {
                log.warn("数据库账户已禁用: username={}", username);
                performDummyPasswordCheck(password);
                return false;
            }
            boolean matches = passwordEncoder.matches(password, entity.getPassword());
            log.info("数据库账户密码匹配结果: username={}, matches={}", username, matches);
            return matches;
        }

        // 2. YAML 静态账户兜底（issue #789）：只在库里没有该账户时才读它 —— 它同时是首次启动
        //    的种子来源（JpaDatabaseInitializer#initializeJwtAccounts），不能被当成权威状态。
        List<JwtAccountProperties> accounts = securityProperties.getJwt().getAccounts();
        if (accounts == null || accounts.isEmpty()) {
            log.info("数据库账户未找到，且未配置 YAML JWT 账户: username={}", username);
            performDummyPasswordCheck(password);
            return false;
        }
        log.info("数据库账户未找到，尝试 YAML 账户: username={}, accountsCount={}", username, accounts.size());
        Optional<JwtAccountProperties> yamlAccount = accounts.stream()
                .filter(JwtAccountProperties::isEnabled)
                .filter(account -> account.getUsername().equals(username))
                .findFirst();
        if (yamlAccount.isEmpty()) {
            log.info("数据库与 YAML 配置均未命中账户: username={}", username);
            performDummyPasswordCheck(password);
            return false;
        }
        boolean matches = passwordEncoder.matches(password, yamlAccount.get().getPassword());
        log.info("YAML账户密码匹配结果: username={}, matches={}", username, matches);
        return matches;
    }

    /**
     * issue #1295：登录拒绝路径上的「等成本哑比对」。
     *
     * <p>原先「账号不存在/已删除/已禁用」的路径不比对任何哈希、亚毫秒返回，
     * 而「账号存在但密码错」要付一次完整 bcrypt（50~100ms）⇒ 响应耗时即可枚举账号，
     * 并与登录爆破防护（{@code LoginBruteForceGuard} 按 IP+username 计数）配合放大爆破效率。
     * 这里在所有不比对真实哈希就拒绝的路径上补一次对固定哑哈希的完整 bcrypt 比对，
     * 使两条路径耗时同量级；比对结果恒为 false，不参与判定。</p>
     */
    private void performDummyPasswordCheck(final String rawPassword) {
        passwordEncoder.matches(rawPassword, DUMMY_BCRYPT_HASH);
    }

    /**
     * 根据用户名查找账户信息
     *
     * @param username 用户名
     * @return 账户信息Optional
     */
    public Optional<JwtAccountProperties> findAccountByUsername(final String username) {
        if (!securityProperties.getJwt().isEnabled()) {
            log.warn("JWT认证功能未启用");
            return Optional.empty();
        }

        List<JwtAccountProperties> accounts = securityProperties.getJwt().getAccounts();
        if (accounts == null || accounts.isEmpty()) {
            return Optional.empty();
        }

        return accounts.stream()
                .filter(JwtAccountProperties::isEnabled)
                .filter(account -> account.getUsername().equals(username))
                .findFirst();
    }

    /**
     * 验证用户名和密码并生成JWT令牌
     */
    public Mono<String> authenticateAndGenerateToken(
            final String username, final String password,
            final SecurityProperties securityProperties) {
        return authenticateAndGenerateToken(username, password, securityProperties, null, null);
    }

    /**
     * 验证用户名和密码并生成JWT令牌（带上下文信息用于审计）
     */
    public Mono<String> authenticateAndGenerateToken(
            final String username, final String password,
            final SecurityProperties securityProperties,
            final String ipAddress, final String userAgent) {
        // issue #456：登录是认证指标的唯一入口 —— 3 参重载也走这里，所以只需在这一处埋点。
        final Timer.Sample sample = securityMetrics != null ? securityMetrics.startAuthenticationTimer() : null;
        if (securityMetrics != null) {
            securityMetrics.recordAuthenticationAttempt();
        }
        // 验证配置中的用户凭据
        // issue #1296：validateCredentials 里是阻塞 JDBC（findByUsername）+ CPU 密集 BCrypt，
        // 不得在 Netty event loop 上同步执行 —— 挪到 boundedElastic
        //（与 JwtAccountStatusVerifier.isActive 同口径）
        return Mono.fromCallable(() -> validateCredentials(username, password))
                .subscribeOn(Schedulers.boundedElastic())
                .filter(valid -> valid)
                .switchIfEmpty(Mono.defer(() -> {
                    // 记录认证失败审计
                    if (auditService != null) {
                        auditService.auditSecurityEvent(AuditEventType.AUTHENTICATION_FAILED.name(),
                            "用户名或密码错误: " + username, username, ipAddress)
                            .onErrorResume(ex -> {
                                log.warn("记录认证失败审计失败: {}", ex.getMessage());
                                return Mono.empty();
                            })
                            .subscribe();
                    }
                    return Mono.error(new RuntimeException("用户名或密码错误"));
                }))
                .map(valid -> generateJwtToken(username, securityProperties))
                .doOnSuccess(token -> {
                    if (securityMetrics != null) {
                        securityMetrics.recordAuthenticationSuccess("password");
                        recordAuthenticationDuration(sample);
                    }
                })
                .doOnError(error -> {
                    if (securityMetrics != null) {
                        securityMetrics.recordAuthenticationFailure("password", error.getMessage());
                        recordAuthenticationDuration(sample);
                    }
                });
    }

    private void recordAuthenticationDuration(final Timer.Sample sample) {
        if (sample != null && securityMetrics != null) {
            securityMetrics.recordAuthenticationDuration(sample);
        }
    }

    /**
     * 直接为已建立的账户签发访问令牌，**不校验密码**（issue #1174）。
     *
     * <p>SLA 服务账号没有密码、也不该有密码：它的凭据是「一次性接入令牌 → 长期 refresh」
     * 两段式（见 {@code SlaAccessService}）。因此这条路径只负责签发，凭据本身的校验发生在
     * 调用方那一侧；把校验塞进这里会让「令牌校验」和「密码校验」两件事纠缠在同一处。</p>
     *
     * <p>签发仍走 {@link #generateJwtToken}，所以 claims 与人类账号完全一致（roles、
     * permissions、issuer、jti 黑名单都生效）—— 权限码仍由
     * {@code RolePermissionService.getPermissionCodesForRoles} 按角色模板查，不存在第二套判权。</p>
     *
     * @param username 账户名（SLA 主体形如 {@code sla:<name>}，需先确保 {@code jwt_accounts} 有该行）
     * @return 访问令牌
     */
    public Mono<String> issueTokenForAccount(final String username) {
        // issue #1296 同口径：generateJwtToken 同样做阻塞 JPA 查询，放 boundedElastic
        return Mono.fromCallable(() -> generateJwtToken(username, securityProperties))
                .subscribeOn(Schedulers.boundedElastic());
    }

    /**
     * 访问令牌的有效期（分钟），供 SLA 等非交互式调用方安排续期节奏（issue #1174）。
     *
     * @return {@code jwt.expiration-minutes} 的当前值
     */
    public long accessTokenExpirationMinutes() {
        return securityProperties.getJwt().getExpirationMinutes();
    }

    /**
     * 生成JWT令牌
     */
    private String generateJwtToken(final String username, final SecurityProperties securityProperties) {
        // 获取用户详情
        UserDetails userDetails = loadUserByUsername(username);

        // 获取用户角色
        List<String> roles = userDetails.getAuthorities().stream()
                .map(org.springframework.security.core.GrantedAuthority::getAuthority)
                .collect(Collectors.toList());

        // v2.9.8 RBAC: 按角色从 role_permissions 表查询权限码，写入 permissions claim
        List<String> permissions = rolePermissionService.getPermissionCodesForRoles(roles);

        // 设置过期时间
        Date now = new Date();
        Date expiration = new Date(now.getTime() 
        + securityProperties.getJwt().getExpirationMinutes() * 60 * 1000L);

        // 创建签名密钥（使用JJWT 0.12.x API）
        SecretKey signingKey = Keys.hmacShaKeyFor(
                securityProperties.getJwt().getSecret().getBytes(StandardCharsets.UTF_8));

        // 构建JWT令牌（使用JJWT 0.12.x API）
        return Jwts.builder()
                .subject(userDetails.getUsername())
                .claim("roles", roles)
                .claim("permissions", permissions)
                .issuer(securityProperties.getJwt().getIssuer())
                // issue #1521：与 DefaultJwtTokenValidator 保持一致，签发端统一写 aud
                .audience().add(securityProperties.getJwt().getAudience()).and()
                .issuedAt(now)
                .expiration(expiration)
                .id(UUID.randomUUID().toString()) // 设置JTI用于黑名单管理
                .signWith(signingKey)
                .compact();
    }

    @Override
    public UserDetails loadUserByUsername(final String username) throws UsernameNotFoundException {
        if (!securityProperties.getJwt().isEnabled()) {
            throw new UsernameNotFoundException("JWT认证功能未启用");
        }

        // 1. 数据库账户优先（issue #789）：库里已有该账户时，禁用/删除/改角色都以库里的行为准，
        //    否则签出的令牌会带着 YAML 侧的角色，与登录时的判定不一致。
        Optional<JwtAccountEntity> dbAccount = jwtAccountRepository.findByUsername(username);
        if (dbAccount.isPresent()) {
            JwtAccountEntity entity = dbAccount.get();
            if (entity.isDeletedAccount() || Boolean.FALSE.equals(entity.getEnabled())) {
                throw new UsernameNotFoundException("用户不存在或已被禁用: " + username);
            }
            return User.builder()
                    .username(entity.getUsername())
                    .password(entity.getPassword())
                    .authorities(buildAuthorities(parseRoles(entity.getRoles())))
                    .build();
        }

        // 2. YAML 静态账户兜底（仅当库里没有该账户）
        List<JwtAccountProperties> accounts = securityProperties.getJwt().getAccounts();
        if (accounts != null) {
            Optional<JwtAccountProperties> yamlAccount = accounts.stream()
                    .filter(account -> account.getUsername().equals(username) && account.isEnabled())
                    .findFirst();
            if (yamlAccount.isPresent()) {
                JwtAccountProperties account = yamlAccount.get();
                return User.builder()
                        .username(account.getUsername())
                        .password(account.getPassword())
                        .authorities(buildAuthorities(account.getRoles()))
                        .build();
            }
        }

        throw new UsernameNotFoundException("用户不存在或已被禁用: " + username);
    }

    /**
     * 解析数据库账户的角色 JSON 字符串（如 ["ADMIN", "USER"]）
     *
     * <p>解析失败时降级为空列表，避免因角色数据异常导致登录失败。
     *
     * @param rolesJson 角色 JSON 字符串
     * @return 角色列表（可能为空）
     */
    private List<String> parseRoles(final String rolesJson) {
        if (rolesJson == null || rolesJson.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readerForListOf(String.class).readValue(rolesJson);
        } catch (JacksonException e) {
            log.warn("解析数据库账户角色失败，按无角色处理: {}", e.getMessage());
            return List.of();
        }
    }

    /**
     * 将角色列表转为大写并封装为授权对象（与 YAML 账户逻辑一致）
     *
     * @param roles 角色列表（可为空）
     * @return 授权列表
     */
    private List<SimpleGrantedAuthority> buildAuthorities(final List<String> roles) {
        return roles.stream()
                .filter(role -> role != null && !role.isBlank())
                .map(role -> role.toUpperCase())
                .map(SimpleGrantedAuthority::new)
                .collect(Collectors.toList());
    }
}