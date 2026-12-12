package org.unreal.modelrouter.auth.security.config;

import java.util.List;
import java.util.Set;

import org.springframework.util.AntPathMatcher;

/**
 * 统一管理所有需要排除认证和数据脱敏的路径配置。
 *
 * <p>数据脱敏侧的排除面见 {@link #DATA_MASKING_EXCLUDED_PATHS} 上方的注释：自 issue #560
 * 起 {@code /v1/**} 的<b>非流式 JSON</b> 与 <b>SSE</b>（{@code text/event-stream}，
 * 第二阶段起逐帧脱敏）均纳入脱敏；管理台 {@code /api/**}
 * （含 {@code /api/v1/**}）与运维端点继续排除。</p>
 */
public class ExcludedPathsConfig {
    /** Private constructor to prevent instantiation. */
    private ExcludedPathsConfig() {}
    
    /**
     * 需要排除认证的路径集合
     */
    public static final Set<String> AUTH_EXCLUDED_PATHS;
    
    /**
     * 需要排除数据脱敏的路径集合
     */
    public static final Set<String> DATA_MASKING_EXCLUDED_PATHS;
    
    /**
     * 需要排除认证的Ant风格路径模式列表
     */
    public static final List<String> AUTH_EXCLUDED_PATTERNS;

    /**
     * 需要排除数据脱敏的Ant风格路径模式列表
     */
    public static final List<String> DATA_MASKING_EXCLUDED_PATTERNS;

    private static final AntPathMatcher pathMatcher = new AntPathMatcher();

    /**
     * R3-P1：API 文档路径是否排除认证（由 SecurityConfiguration 按 docs-public 设置）。
     * 默认 false —— 文档端点需要认证。
     */
    private static volatile boolean apiDocsAuthExcluded = false;

    /**
     * Prometheus 指标端点是否排除认证（#1653 第 1 条）。
     * 默认 false —— 指标端点必须过认证/授权；仅 {@code jairouter.security.prometheus-public=true} 时开启。
     */
    private static volatile boolean prometheusAuthExcluded = false;

    /**
     * 设置 Prometheus 端点是否免认证。
     *
     * @param excluded true 表示匿名可访问
     */
    public static void setPrometheusAuthExcluded(final boolean excluded) {
        prometheusAuthExcluded = excluded;
    }

    /**
     * 设置 API 文档是否免认证（Swagger / OpenAPI）。
     */
    public static void setApiDocsAuthExcluded(final boolean excluded) {
        apiDocsAuthExcluded = excluded;
    }

    static {
        // 认证排除路径 - 使用Set.of创建不可变集合（Java 9+）
        // R3-P1：Swagger / api-docs 不再默认排除，由 docs-public 开关控制
        //
        // issue #340：此前这里还有 "/actuator/"，而 AUTH_EXCLUDED_PATTERNS 里还有 "/actuator/**"。
        // 两处一起把整个 /actuator/** 从**认证链**里摘掉，可 SecurityConfiguration 又要求
        // hasRole("ADMIN") ⇒ **带 ADMIN JWT 也进不去**（响应体是 AUTH_MISSING，即「认证没建立」）。
        // 现在只排除**匿名放行清单**（与 AnonymousEndpointPaths.HEALTH_AND_OPS 同一份：健康探针 /
        // info；prometheus 自 #1653 起默认不放行，仅在 prometheus-public=true 时单独排除），其余 /actuator/** 走正常认证链，于是管理面 JWT 能真正满足 ROLE_ADMIN。
        // issue #1174（运行态实测补的漏）：SLA 接入的两条端点必须在这里也排除 ——
        // SecurityConfiguration 里的 permitAll() 只管**授权**，而认证是由
        // SpringSecurityAuthenticationFilter 在建链之前完成的：它在
        // ExcludedPathsConfig.isAuthExcluded 为 false 时会先一步写 401
        // （AUTH_MISSING），根本走不到授权判定。单测直接调 service/controller，
        // 不经过 filter，所以这类「permitAll 加了、排除清单没加」的漏只能在
        // 真机请求上暴露（本轮就是这样被发现的）。
        // issue #1278（前端每 30 分钟刷新必然失败并被登出）：刷新端点必须在这里排除 ——
        // 它要用**已过期**的 token 换新 token（前端 frontend/src/utils/request.ts 明确把
        // /auth/jwt/refresh 排除在「带 Authorization 头」之外），凭据在请求体里自证，
        // 不能要求 Authorization 头；否则 SpringSecurityAuthenticationFilter 在建链前就以
        // AUTH_MISSING 写 401，根本走不到 controller 的令牌校验（与 #1174 的教训同源：
        // permitAll 只管授权，认证由 filter 在建链前完成，两处必须同时加）。
        // 令牌自身的校验（验签 + 签发者 + 刷新窗口 + 账号状态 + 未撤销，任一失败 401 且不签发）
        // 由 JwtAuthController.refreshToken 与刷新链完成，见该方法的 javadoc。
        AUTH_EXCLUDED_PATHS = Set.of(
            "/health",
            "/metrics",
            "/api/auth/jwt/login",
            "/api/auth/jwt/validate",
            "/api/auth/jwt/refresh",
            "/api/auth/sla/bootstrap",
            "/api/auth/sla/refresh",
            "/favicon.ico",
            "/.well-known"
        );

        // 认证排除路径模式：匿名放行清单（健康探针 / info） + 控制台静态资源
        AUTH_EXCLUDED_PATTERNS = java.util.stream.Stream
            .concat(AnonymousEndpointPaths.HEALTH_AND_OPS.stream(), java.util.stream.Stream.of("/admin/**"))
            .toList();
        
        // 数据脱敏排除路径（ResponseSanitizationFilter 网关响应过滤器）
        //
        // PII 主战场仍是「聊天调用历史 / 日志 / 追踪记录」中的用户数据，由
        // SanitizationService.sanitizeForStorage 在 SUMMARY 记录链路处理，不经本过滤器。
        // 本过滤器只作用于「未被排除的 HTTP JSON 响应」。
        //
        // issue #560（方案 C 第一阶段）：排除面按「是否改写协议输出」重新划线，取代 v3.1.x
        // 「AI 实时推理路径整体排除」的旧裁决：
        //  1) /v1/**（AI 入口）的**非流式 JSON** 响应纳入脱敏 —— 旧口径下明文 PII 直接到达客户端；
        //  2) /v1/** 的 SSE（text/event-stream）响应自 issue #560 第二阶段起**逐帧脱敏**
        //     （SseResponseSanitizer，response.sanitize-sse 可关），不再属于「不脱敏」面；
        //  3) 管理台 /api/** 全部排除 —— 管理接口返回配置/密钥元数据时不得被掩码破坏（原裁决不变）；
        //  4) 运维端点（/actuator/**、/health、/metrics）、API 文档与静态资源继续排除。
        // issue #1716：条目一律不带尾斜杠，子路径由 isDataMaskExcluded 的分隔符边界判定覆盖。
        DATA_MASKING_EXCLUDED_PATHS = Set.of(
            "/actuator",
            "/health",
            "/metrics",
            "/swagger-ui",
            "/v3/api-docs",
            "/favicon.ico",
            "/.well-known",
            "/static",
            "/css",
            "/js",
            "/images",
            "/admin",
            // 管理台与配置 API：管理控制台需要看到真实配置值（/api/v1/** 也由本前缀覆盖）
            "/api"
        );

        // 数据脱敏排除路径模式（Ant 风格，补充前缀集合未覆盖的形态）
        // /v1/** 自 issue #560 起不再排除：非流式 JSON 整段脱敏，SSE 逐帧脱敏（第二阶段）。
        DATA_MASKING_EXCLUDED_PATTERNS = List.of(
            "/actuator/**",
            "/api/**",
            "/admin/**"
        );
    }
    
    /**
     * 检查路径是否在认证排除列表中
     * 
     * @param path 要检查的路径
     * @return 如果路径应排除认证则返回true，否则返回false
     */
    public static boolean isAuthExcluded(final String path) {
        // R3-P1：文档路径仅在 docs-public=true 时免认证
        if (apiDocsAuthExcluded && isApiDocsPath(path)) {
            return true;
        }
        if (prometheusAuthExcluded && AnonymousEndpointPaths.PROMETHEUS.equals(path)) {
            return true;
        }
        // issue #834：只做「精确匹配 + 分隔符边界的子路径」，不再做裸前缀匹配。
        // 旧实现的 path.startsWith("/health") 会把 /healthz、/health-detail 这类同前缀端点
        // 一并排除出认证链（静默匿名），而这条清单里的 /health、/metrics 本就是精确端点。
        if (AUTH_EXCLUDED_PATHS.stream().anyMatch(excludedPath -> matchesExactOrChild(path, excludedPath))) {
            return true;
        }

        // 检查Ant路径模式匹配
        return AUTH_EXCLUDED_PATTERNS.stream().anyMatch(pattern ->
            pathMatcher.match(pattern, path));
    }

    /**
     * 路径是否等于 {@code excludedPath}，或是它以 {@code /} 分隔的子路径。
     *
     * <p>判据是「分隔符边界」：{@code /health} 命中 {@code /health} 与 {@code /health/deep}，
     * 但不命中 {@code /healthz}、{@code /health-detail}。issue #834 之前这里用的是裸
     * {@code startsWith}，于是任何以 {@code /health} 开头的新端点都会被静默排除在认证链之外
     * （当前没有现实端点被误命中，属设计脆弱）。</p>
     *
     * <p>issue #1716 起数据脱敏侧（{@link #isDataMaskExcluded(String)}）也复用本方法，
     * 两侧对同一条清单给出相同判定。</p>
     */
    private static boolean matchesExactOrChild(final String path, final String excludedPath) {
        return path.equals(excludedPath) || path.startsWith(excludedPath + "/");
    }

    private static boolean isApiDocsPath(final String path) {
        if (path == null) {
            return false;
        }
        return path.startsWith("/swagger-ui") || path.startsWith("/v3/api-docs")
                || path.startsWith("/webjars/") || path.startsWith("/webjars");
    }
    
    /**
     * 检查路径是否在数据脱敏排除列表中
     * 
     * @param path 要检查的路径
     * @return 如果路径应排除数据脱敏则返回true，否则返回false
     */
    public static boolean isDataMaskExcluded(final String path) {
        // issue #1716：与 isAuthExcluded 统一为「精确匹配 + 分隔符边界」。
        // 旧实现是裸 path.startsWith("/health")，会顺带把 /healthz、/health-detail 这类同前缀
        // 端点一并排除出脱敏面（静默返回明文）；而清单里的 /health、/metrics 本就是精确端点。
        if (DATA_MASKING_EXCLUDED_PATHS.stream().anyMatch(excludedPath -> matchesExactOrChild(path, excludedPath))) {
            return true;
        }

        // 检查Ant路径模式匹配
        return DATA_MASKING_EXCLUDED_PATTERNS.stream().anyMatch(pattern ->
            pathMatcher.match(pattern, path));
    }
}