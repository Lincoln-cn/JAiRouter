package org.unreal.modelrouter.auth.security.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.ReactiveAuthenticationManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.method.configuration.EnableReactiveMethodSecurity;
import org.springframework.security.config.web.server.SecurityWebFiltersOrder;
import org.springframework.security.config.web.server.ServerHttpSecurity;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.server.SecurityWebFilterChain;
import org.springframework.security.web.server.authentication.ServerAuthenticationConverter;
import org.springframework.security.web.server.context.NoOpServerSecurityContextRepository;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.reactive.CorsConfigurationSource;
import org.springframework.web.cors.reactive.UrlBasedCorsConfigurationSource;
import org.unreal.modelrouter.common.exceptionhandler.ReactiveGlobalExceptionHandler;
import org.unreal.modelrouter.auth.filter.DefaultAuthenticationConverter;
import org.unreal.modelrouter.auth.filter.IpBlacklistEnforcementFilter;
import org.unreal.modelrouter.auth.filter.SpringSecurityAuthenticationFilter;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.auth.security.authentication.JwtTokenValidator;
import org.unreal.modelrouter.auth.security.config.properties.SecurityProperties;
import org.unreal.modelrouter.auth.security.permission.PermissionAuthorizationManager;
import org.unreal.modelrouter.auth.security.service.ActiveUserTracker;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;
import org.unreal.modelrouter.auth.security.service.SecurityBlacklistService;
import org.unreal.modelrouter.monitor.tracing.config.TracingSecurityConfiguration;

import java.util.Arrays;
import java.util.List;

/**
 * Spring Security配置类
 * 配置WebFlux安全过滤器链和认证管理器
 *
 * <p>整类限定在**响应式 Web 应用**下装配：本类要消费 {@code ServerHttpSecurity}，
 * 而它只在 WebFlux 启动时才由自动装配提供。此前缺少该条件，导致以
 * {@code --spring.main.web-application-type=none} 启动（迁移 Job 用的就是这个方式）时
 * 上下文刷新失败、迁移从不执行（issue #195）。
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
@EnableReactiveMethodSecurity
@ConditionalOnProperty(name = "jairouter.security.enabled", havingValue = "true")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.REACTIVE)
public class SecurityConfiguration {

    private final SecurityProperties securityProperties;
    private final ApiKeyService apiKeyService;
    private final PermissionAuthorizationManager permissionAuthorizationManager;
    private JwtTokenValidator jwtTokenValidator;

    private final ApplicationContext applicationContext;

    @Autowired(required = false)
    private TracingSecurityConfiguration.TracingSecurityFilterChainCustomizer tracingCustomizer;

    /**
     * 允许跨源访问的来源（逗号分隔的完整 origin）。为空表示不启用跨源支持（历史默认行为）。
     *
     * <p>issue #818：此前 {@code cors.disable()} 把跨源能力整体关掉，且预检 {@code OPTIONS}
     * 也要过认证，于是「前端另起端口直连后端」这种部署方式必然 401。这里保留默认关闭，
     * 只在显式配置来源时开启，并放行预检。</p>
     */
    @Value("${jairouter.security.cors.allowed-origins:}")
    private String corsAllowedOrigins = "";

    /**
     * Prometheus 指标端点是否匿名可访问（#1653 第 1 条）。默认 false。
     *
     * <p>默认下 {@code /actuator/prometheus} 走 {@code /actuator/**} 的 ADMIN 规则，
     * 抓取方需携带管理端凭据；显式设 true 才恢复旧的匿名行为。</p>
     */
    @Value("${jairouter.security.prometheus-public:false}")
    private boolean prometheusPublic = false;

    // 使用setter注入JwtTokenValidator，使其成为可选依赖
    @Autowired(required = false)
    public void setJwtTokenValidator(final JwtTokenValidator jwtTokenValidator) {
        this.jwtTokenValidator = jwtTokenValidator;
    }

    /**
     * 配置安全过滤器链
     * 定义哪些路径需要认证，哪些可以匿名访问，实现基于角色的访问控制（RBAC）
     */
    @Bean
    public SecurityWebFilterChain securityWebFilterChain(
            final ServerHttpSecurity http,
            final ReactiveAuthenticationManager authenticationManager,
            final ServerAuthenticationConverter serverAuthenticationConverter,
            final SecurityBlacklistService securityBlacklistService,
            final SecurityAuditService securityAuditService) {

        log.info("配置Spring Security WebFlux过滤器链");

        // 直接创建认证过滤器实例，避免注册为 @Bean 导致被 Spring Security 自动发现
        // 和 addFilterBefore() 重复添加，引发请求体被多次消费的问题
        SpringSecurityAuthenticationFilter securityFilter =
                new SpringSecurityAuthenticationFilter(securityProperties,
                        serverAuthenticationConverter, authenticationManager, securityAuditService);

        // 如果启用了追踪功能，则添加追踪过滤器
        ServerHttpSecurity customizedHttp = http;
        if (tracingCustomizer != null) {
            customizedHttp = tracingCustomizer.customize(http);
            log.info("已集成追踪过滤器到安全过滤器链");
        }

        // 配置授权规则 - 实现基于角色的访问控制（RBAC）
        final java.util.concurrent.atomic.AtomicReference<ServerHttpSecurity.AuthorizeExchangeSpec> specRef =
                new java.util.concurrent.atomic.AtomicReference<>();
        customizedHttp
                // CSRF 关闭：本服务为无状态 API 网关（Bearer/API Key，NoOpSecurityContextRepository），
                // 不依赖 Cookie 会话，CSRF 不适用。若未来引入 Cookie 会话需重新评估并启用 CSRF。
                .csrf(ServerHttpSecurity.CsrfSpec::disable)
                // issue #818：未配置来源时保持历史行为（整链关闭 CORS，靠控制器级 @CrossOrigin）；
                // 配置了 jairouter.security.cors.allowed-origins 才启用跨源支持。
                .cors(cors -> {
                    final List<String> allowedOrigins = parseCorsAllowedOrigins();
                    if (allowedOrigins.isEmpty()) {
                        cors.disable();
                    } else {
                        cors.configurationSource(corsConfigurationSource(allowedOrigins));
                    }
                })
                // 禁用表单登录
                .formLogin(ServerHttpSecurity.FormLoginSpec::disable)
                // 禁用HTTP Basic认证
                .httpBasic(ServerHttpSecurity.HttpBasicSpec::disable)
                // 禁用默认的logout
                .logout(ServerHttpSecurity.LogoutSpec::disable)
                // 使用无状态的安全上下文（不使用Session）
                .securityContextRepository(NoOpServerSecurityContextRepository.getInstance())
                // 配置异常处理
                .exceptionHandling(exceptions -> exceptions
                        .authenticationEntryPoint((exchange, ex) -> {
                            // 直接使用ReactiveGlobalExceptionHandler处理认证异常
                            ReactiveGlobalExceptionHandler exceptionHandler =
                                    applicationContext.getBean(ReactiveGlobalExceptionHandler.class);
                            return exceptionHandler.handle(exchange, ex);
                        })
                )
                // 配置授权规则 - 实现基于角色的访问控制（RBAC）
                .authorizeExchange(specRef::set);
        ServerHttpSecurity.AuthorizeExchangeSpec authorizeExchangeSpec = specRef.get();

        // 配置公共路径
        // R3-P1：API 文档默认需认证；仅 jairouter.security.docs-public=true 时匿名
        final boolean docsPublic = ApiDocsAccessPolicy.isPublic(securityProperties.isDocsPublic());
        ExcludedPathsConfig.setApiDocsAuthExcluded(docsPublic);
        // #1653 第 1 条：Prometheus 指标端点默认不再匿名
        ExcludedPathsConfig.setPrometheusAuthExcluded(prometheusPublic);

        authorizeExchangeSpec
                // 健康检查端点允许匿名访问。必须含 /actuator/health/** —— K8s 清单里的探针打的是
                // /actuator/health/liveness、/actuator/health/readiness 这类**子路径**，只写精确路径
                // 会让它们落进下面 /actuator/** 的 ADMIN 规则，pod 永远不就绪（issue #203）。
                .pathMatchers(AnonymousEndpointPaths.HEALTH_AND_OPS.toArray(new String[0])).permitAll();

        if (prometheusPublic) {
            authorizeExchangeSpec.pathMatchers(AnonymousEndpointPaths.PROMETHEUS).permitAll();
        }

        // issue #818：开启跨源后必须放行预检 —— 预检请求不带凭据头，
        // 若继续走认证过滤器只会得到一个 401（浏览器侧表现为 CORS 失败）。
        if (!parseCorsAllowedOrigins().isEmpty()) {
            authorizeExchangeSpec
                    .pathMatchers(org.springframework.http.HttpMethod.OPTIONS, "/**").permitAll();
        }

        if (docsPublic) {
            authorizeExchangeSpec.pathMatchers("/swagger-ui/**", "/v3/api-docs/**", "/webjars/**").permitAll();
        } else {
            authorizeExchangeSpec.pathMatchers("/swagger-ui/**", "/v3/api-docs/**", "/webjars/**").authenticated();
        }

        authorizeExchangeSpec
                // Web管理界面静态资源允许匿名访问（前端会处理认证）
                .pathMatchers("/admin/**").permitAll()
                // favicon.ico 允许匿名访问
                .pathMatchers("/favicon.ico").permitAll()
                // 健康状态 SSE / 监控 WebSocket：均需认证
                // WS 通过 query token（DefaultAuthenticationConverter）校验（浏览器无法带自定义头）
                .pathMatchers("/api/health-status/**").authenticated()
                .pathMatchers("/ws/**").authenticated()
                // JWT登录端点允许匿名访问
                .pathMatchers(org.springframework.http.HttpMethod.POST, "/api/auth/jwt/login").permitAll()
                // JWT验证端点允许匿名访问（用于验证令牌有效性）
                .pathMatchers(org.springframework.http.HttpMethod.POST, "/api/auth/jwt/validate").permitAll()
                // issue #1278: 刷新端点必须匿名放行 —— 调用方手上是**已过期**的 token
                // （要用它换新 token），Authorization 头里的凭据本来就不可用；令牌自证与
                // 全部校验（验签/签发者/刷新窗口/账号状态/未撤销，任一失败 401 且不签发）
                // 在 JwtAuthController.refreshToken 与刷新链内完成。同 #1174 的教训：
                // permitAll 只管授权，认证由 filter 在建链前完成，AUTH_EXCLUDED_PATHS 里
                // 也必须有同一路径。
                .pathMatchers(org.springframework.http.HttpMethod.POST, "/api/auth/jwt/refresh").permitAll()
                // issue #1174: SLA 接入的两条端点必须匿名 —— 调用方手上只有一次性接入令牌或
                // 长期刷新凭据，都还没有被认证层识别的网关凭据，`/api/**` 的权限矩阵进不来。
                // 令牌/凭据本身的校验（一次性、TTL、来源 IP、吊销、账号启用）在 SlaAccessService
                // 里做，审计事件由同一处写。管理端 /api/security/sla/** 不在放行之列。
                .pathMatchers(org.springframework.http.HttpMethod.POST, "/api/auth/sla/bootstrap").permitAll()
                .pathMatchers(org.springframework.http.HttpMethod.POST, "/api/auth/sla/refresh").permitAll()
                // v2.9.8-fix: ModelCallStatsController.hasAdminPermission() stub 恒 true，
                // /api/model-stats/** 全量改为 URL 规则 hasRole('ADMIN')（DELETE /clear 为管理员操作）
                .pathMatchers("/api/model-stats/**").hasRole("ADMIN")
                // AI服务端点需要认证（API Key权限由适配器层按服务类型控制）
                .pathMatchers("/v1/**").authenticated()
                // v2.9.8 RBAC: /api/** 采用数据驱动 URL 权限矩阵（PermissionRuleRegistry +
                // PermissionAuthorizationManager），同步返回 controller 的权限全靠 URL 规则。
                // #128 阶段 2/3：未命中规则时不再一律回退 authenticated —— 命中 RbacExemptEndpoints
                // 的端点仅需认证（显式豁免、逐条带理由），其余由 RbacUnmatchedPolicy 决定，
                // 默认 DENY_ALL（仅 ROLE_ADMIN 直通）。可用 jairouter.security.rbac.unmatched-policy
                // 回退到 DENY_WRITES（阶段 2）或 AUTHENTICATED（改动前的 fail-open）。
                .pathMatchers("/api/**").access(permissionAuthorizationManager)
                // 监控端点需要管理员权限（除了已明确允许的健康检查端点）
                .pathMatchers("/actuator/**").hasRole("ADMIN")
                // 其他所有请求需要认证
                .anyExchange().authenticated();

        // 完成配置并添加过滤器
        // 注意：securityFilter 不要同时注册为 @Bean（WebFilter），否则 Spring Security 会
        // 自动发现并添加一次，addFilterBefore 又添加一次，导致认证过滤器执行多次、请求体被多次消费。
        return customizedHttp
                .addFilterBefore(securityFilter, SecurityWebFiltersOrder.AUTHENTICATION)
                // issue #1342：IP 黑名单拦截（开关默认关闭），挂在 AUTHORIZATION 之后 =
                // 认证成功、授权通过之后、进入路由之前。开关关闭时该过滤器不做任何判定、不查库，
                // 行为与历史版本完全一致；开启后来源 IP 命中 IP 名单才 403 + 审计。
                // DEVICE 维度仅记录、不参与拦截（设备标识可伪造），见 SecurityBlacklistService javadoc。
                .addFilterAfter(new IpBlacklistEnforcementFilter(
                                securityProperties, securityBlacklistService, securityAuditService),
                        SecurityWebFiltersOrder.AUTHORIZATION)
                .build();
    }

    /**
     * 配置响应式认证管理器
     * 处理不同类型的认证请求
     *
     * <p>issue #1404：活跃主体追踪器经方法参数注入（{@code @Bean} 方法参数由 Spring 解析），
     * 不改本类构造器签名；它被认证成功出口调用，见
     * {@code CustomReactiveAuthenticationManager#recordActiveUser}。</p>
     */
    @Bean
    public ReactiveAuthenticationManager reactiveAuthenticationManager(
            final ActiveUserTracker activeUserTracker) {
        log.info("创建响应式认证管理器");
        return new CustomReactiveAuthenticationManager(
                apiKeyService,
                jwtTokenValidator,
                securityProperties,
                activeUserTracker
        );
    }

    /**
     * 配置认证管理器
     */
    @Bean
    public AuthenticationManager authenticationManager(final PasswordEncoder passwordEncoder) {
        // 动态获取UserDetailsService以避免循环依赖
        UserDetailsService userDetailsService = applicationContext.getBean(UserDetailsService.class);
        log.info("=== AuthenticationManager created with UserDetailsService: {} ===", 
            userDetailsService.getClass().getName());

        return new org.springframework.security.authentication.ProviderManager(
                List.of(
                        new DaoAuthenticationProvider(userDetailsService) {{
                            setPasswordEncoder(passwordEncoder);
                        }}
                )
        );
    }

    /**
     * 配置认证转换器
     */
    @Bean
    public ServerAuthenticationConverter serverAuthenticationConverter() {
        return new DefaultAuthenticationConverter(securityProperties);
    }
    /**
     * 解析 {@code jairouter.security.cors.allowed-origins}：逗号分隔、忽略空白。
     *
     * @return 允许的来源列表；未配置时为空列表（表示不启用跨源支持）
     */
    List<String> parseCorsAllowedOrigins() {
        if (corsAllowedOrigins == null || corsAllowedOrigins.isBlank()) {
            return List.of();
        }
        return Arrays.stream(corsAllowedOrigins.split(","))
                .map(String::trim)
                .filter(origin -> !origin.isEmpty())
                .toList();
    }

    /**
     * 构造跨源配置：只允许显式列出的来源，方法覆盖本服务的 HTTP 面，
     * 并暴露限流/配额相关的响应头供浏览器端读取。
     *
     * @param allowedOrigins 允许的来源
     * @return 绑定到 {@code /**} 的配置源
     */
    CorsConfigurationSource corsConfigurationSource(final List<String> allowedOrigins) {
        final CorsConfiguration config = new CorsConfiguration();
        config.setAllowedOrigins(allowedOrigins);
        config.setAllowedMethods(List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"));
        config.setAllowedHeaders(List.of("*"));
        config.setExposedHeaders(List.of(
                "X-Quota-Limit", "X-Quota-Remaining", "X-Quota-Window",
                "X-RateLimit-Limit", "X-RateLimit-Remaining", "X-RateLimit-Reset",
                "Retry-After"));
        // 网关凭据走自定义头而不是 Cookie，因此不需要 allowCredentials
        config.setAllowCredentials(false);
        config.setMaxAge(3600L);
        final UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", config);
        return source;
    }
}
