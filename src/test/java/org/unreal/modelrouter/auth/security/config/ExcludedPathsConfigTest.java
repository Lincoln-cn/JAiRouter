package org.unreal.modelrouter.auth.security.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 数据脱敏排除路径契约（v3.2.0 设计裁决，issue #560 修订）.
 *
 * <p>PII 主战场是聊天调用历史/日志/追踪记录，经
 * {@code SanitizationService.sanitizeForStorage} 处理；
 * ResponseSanitizationFilter 只作用于未排除的 HTTP JSON 响应。
 * 自 issue #560（方案 C 第一阶段）起 {@code /v1/**} 的<b>非流式 JSON</b> 不再排除
 * （SSE 仍由内容类型判定跳过），管理面 {@code /api/**}（含 {@code /api/v1/**}）
 * 与运维端点继续排除。</p>
 */
@DisplayName("ExcludedPathsConfig 脱敏排除路径")
class ExcludedPathsConfigTest {

    @ParameterizedTest(name = "[{index}] 管理台路径应排除网关响应脱敏: {0}")
    @ValueSource(strings = {
            "/api/config/quota",
            "/api/config/sanitization",
            "/api/monitoring/quota/usage",
            "/api/auth/api-keys/key-1/quota",
            "/api/call-history/list",
            "/api/security/audit/extended",
            "/admin/index.html"
    })
    void adminPaths_shouldBeExcludedFromGatewayMasking(String path) {
        assertTrue(ExcludedPathsConfig.isDataMaskExcluded(path),
                path + " 不应被网关响应脱敏改写");
    }

    @ParameterizedTest(name = "[{index}] 管理面路径（含 /api/v1）应排除网关响应脱敏: {0}")
    @ValueSource(strings = {
            "/api/v1/chat/completions",
            "/api/v1/embeddings",
            "/api/v1/models"
    })
    void managementPaths_shouldBeExcluded(String path) {
        // issue #560："/v1/" 前缀已撤销，但 /api/v1/** 由 "/api/" 前缀覆盖 ⇒ 管理面仍不得被掩码。
        assertTrue(ExcludedPathsConfig.isDataMaskExcluded(path),
                path + " 属管理面（/api/ 前缀），管理响应不得被网关脱敏改写");
    }

    @ParameterizedTest(name = "[{index}] /v1 非流式路径不再排除网关响应脱敏（issue #560）: {0}")
    @ValueSource(strings = {
            "/v1/chat/completions",
            "/v1/messages",
            "/v1/models"
    })
    void v1NonStreamingPaths_noLongerExcluded(String path) {
        // issue #560 方案 C 第一阶段：/v1/** 的 JSON 响应纳入脱敏；SSE 仍由内容类型判定跳过。
        assertFalse(ExcludedPathsConfig.isDataMaskExcluded(path),
                path + " 必须进入脱敏链路（管理面 /api/v1/** 另由 /api/ 前缀排除）");
    }

    @ParameterizedTest(name = "[{index}] 运维端点应排除: {0}")
    @ValueSource(strings = {
            "/actuator/health",
            "/swagger-ui/index.html",
            "/v3/api-docs",
            "/favicon.ico"
    })
    void opsPaths_shouldBeExcluded(String path) {
        assertTrue(ExcludedPathsConfig.isDataMaskExcluded(path));
    }

    @Test
    @DisplayName("认证排除与脱敏排除语义独立：登录路径认证排除，且脱敏也排除")
    void authLogin_isBothAuthAndMaskExcluded() {
        assertTrue(ExcludedPathsConfig.isAuthExcluded("/api/auth/jwt/login"));
        // /api/ 前缀已覆盖
        assertTrue(ExcludedPathsConfig.isDataMaskExcluded("/api/auth/jwt/login"));
    }

    @Test
    @DisplayName("P1 issue #1278：刷新端点必须留在认证排除清单（防止被误删后前端 30 分钟刷新再次全挂）")
    void authJwtRefresh_mustStayAuthExcluded() {
        assertTrue(ExcludedPathsConfig.isAuthExcluded("/api/auth/jwt/refresh"),
                "/api/auth/jwt/refresh 必须认证排除：刷新凭据是**已过期**的令牌，只能放在请求体里自证，"
                        + "不能要求 Authorization 头（#1174 教训：permitAll 只管授权，认证由过滤器建链前完成，"
                        + "AUTH_EXCLUDED_PATHS 与 permitAll 两处必须同时存在该路径）");
    }

    @Test
    @DisplayName("P1：/ws/** 不得排除认证（监控 WebSocket 需校验 token）")
    void wsPaths_mustNotBeAuthExcluded() {
        assertFalse(ExcludedPathsConfig.isAuthExcluded("/ws/routing-monitor"),
                "/ws/** 应由 Spring Security 认证保护，不得进入认证排除列表");
        assertFalse(ExcludedPathsConfig.isAuthExcluded("/ws/circuit-breaker-monitor"));
    }

    @Test
    @DisplayName("P1：/api/health-status/** 不得排除认证")
    void healthStatusSse_mustNotBeAuthExcluded() {
        assertFalse(ExcludedPathsConfig.isAuthExcluded("/api/health-status/stream"));
    }

    // ------------------------------------------------------------------ issue #340

    @ParameterizedTest(name = "[{index}] 匿名放行清单必须仍排除认证: {0}")
    @ValueSource(strings = {
            "/actuator/health",
            "/actuator/health/liveness",
            "/actuator/health/readiness",
            "/actuator/info"
    })
    void anonymousOpsPaths_stayAuthExcluded(String path) {
        assertTrue(ExcludedPathsConfig.isAuthExcluded(path),
                path + " 必须保持匿名可访问（k8s 探针无凭据）");
    }

    @ParameterizedTest(name = "[{index}] 其余 /actuator/** 不得排除认证: {0}")
    @ValueSource(strings = {
            "/actuator/metrics",
            "/actuator/metrics/status",
            "/actuator/metrics/performance",
            "/actuator/jwt-persistence-health"
    })
    void otherActuatorPaths_mustNotBeAuthExcluded(String path) {
        // issue #340：这些端点此前被**整段**排除在认证之外，而 SecurityConfiguration 又要求
        // ROLE_ADMIN ⇒ 两者互相抵消（带 ADMIN JWT 也是 AUTH_MISSING/401，文档里的 curl 全都跑不通）。
        // 现在它们走正常认证链，管理面 JWT 才能满足 hasRole("ADMIN")。
        assertFalse(ExcludedPathsConfig.isAuthExcluded(path),
                path + " 必须走认证链，否则「要求 ROLE_ADMIN」与「排除认证」会互相抵消（issue #340）");
    }

    @Test
    @DisplayName("设计说明：记录侧脱敏不依赖本过滤器排除列表")
    void recordSideSanitization_isIndependentOfExcludedPaths() {
        // 契约文档化：调用历史 SUMMARY 走 sanitizeForStorage，即使路径被排除也应脱敏
        // （此处仅断言排除列表不会误伤「非 HTTP 记录」场景的概念边界）
        assertFalse(ExcludedPathsConfig.isDataMaskExcluded("call-history:record:summary"));
    }

    // ------------------------------------------------------------------ issue #834

    @ParameterizedTest(name = "[{index}] 精确端点与其子路径仍免认证: {0}")
    @ValueSource(strings = {
            "/health",
            "/health/deep",
            "/metrics",
            "/metrics/prometheus",
            "/.well-known/jwks.json"
    })
    void exactAndChildPaths_stayAuthExcluded(String path) {
        assertTrue(ExcludedPathsConfig.isAuthExcluded(path),
                path + " 是清单里的精确端点或其子路径，必须保持免认证（issue #834）");
    }

    @Test
    @DisplayName("Prometheus 指标端点默认必须走认证链（#1653 第 1 条）")
    void prometheus_isNotAuthExcludedByDefault() {
        ExcludedPathsConfig.setPrometheusAuthExcluded(false);
        assertFalse(ExcludedPathsConfig.isAuthExcluded("/actuator/prometheus"),
                "未显式开启 prometheus-public 时，指标端点不得被排除出认证链");
    }

    @Test
    @DisplayName("显式开启 prometheus-public 后指标端点才免认证（#1653 第 1 条）")
    void prometheus_isAuthExcludedWhenOptedIn() {
        try {
            ExcludedPathsConfig.setPrometheusAuthExcluded(true);
            assertTrue(ExcludedPathsConfig.isAuthExcluded("/actuator/prometheus"));
            // 其它 actuator 端点不受影响
            assertFalse(ExcludedPathsConfig.isAuthExcluded("/actuator/threaddump"));
        } finally {
            ExcludedPathsConfig.setPrometheusAuthExcluded(false);
        }
    }

    @ParameterizedTest(name = "[{index}] 同前缀的其它端点不得被放行: {0}")
    @ValueSource(strings = {
            "/healthz",
            "/health-deep",
            "/healthcheck",
            "/metrics-x",
            "/.well-knownx"
    })
    void prefixLookalikes_mustNotBeAuthExcluded(String path) {
        // issue #834：旧实现用裸 startsWith("/health")，这些路径会被静默排除出认证链。
        assertFalse(ExcludedPathsConfig.isAuthExcluded(path),
                path + " 不是 /health、/metrics 的分隔符子路径，必须走认证链（issue #834）");
    }

    // ------------------------------------------------------------------ issue #1716

    @ParameterizedTest(name = "[{index}] 同前缀路径不得被排除出脱敏面: {0}")
    @ValueSource(strings = {
            "/healthz",
            "/health-deep",
            "/healthcheck",
            "/metrics-x",
            "/metricsx",
            "/.well-knownx",
            "/v3/api-docsy",
            "/administrator",
            "/adminx"
    })
    void prefixLookalikes_mustNotBeDataMaskExcluded(String path) {
        // issue #1716：脱敏侧旧实现用裸 startsWith("/health")，这些路径会被误排除出脱敏面，
        // 响应里的 PII 因而原样返回客户端。判定必须与认证侧同为「精确匹配 + 分隔符边界」。
        assertFalse(ExcludedPathsConfig.isDataMaskExcluded(path),
                path + " 不是清单条目的分隔符子路径，不得被排除出脱敏面（issue #1716）");
    }

    @ParameterizedTest(name = "[{index}] 精确端点与其子路径仍排除脱敏: {0}")
    @ValueSource(strings = {
            "/health",
            "/health/deep",
            "/metrics",
            "/metrics/prometheus",
            "/.well-known/jwks.json",
            "/v3/api-docs",
            "/v3/api-docs/swagger-config",
            "/admin",
            "/admin/dashboard",
            "/swagger-ui/index.html",
            "/actuator/health",
            "/api/v1/models",
            "/static/app.js",
            "/css/app.css",
            "/js/app.js",
            "/images/logo.png",
            "/favicon.ico"
    })
    void exactAndChildPaths_stayDataMaskExcluded(String path) {
        assertTrue(ExcludedPathsConfig.isDataMaskExcluded(path),
                path + " 是清单条目的精确路径或分隔符子路径，必须保持排除脱敏（issue #1716）");
    }
}
