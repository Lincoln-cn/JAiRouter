package org.unreal.modelrouter.auth.security.permission;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.RequestPath;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.security.authorization.AuthorizationResult;
import org.springframework.security.web.server.authorization.AuthorizationContext;
import org.springframework.web.server.ServerWebExchange;
import org.unreal.modelrouter.auth.security.model.JwtAuthentication;
import reactor.core.publisher.Mono;
import reactor.test.StepVerifier;

import java.util.List;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B2b 渐进补齐：新登记 URL 权限规则的授权/拒绝断言
 *
 * <p>覆盖 PermissionRuleRegistry 中 B2b 批次新增的 18 条规则（12 个路径模式），
 * 每条规则至少包含：
 * <ul>
 *   <li>已认证 + 缺少权限码 → 拒绝（403 语义）</li>
 *   <li>已认证 + 携带正确权限码 → 放行</li>
 * </ul>
 * 部分规则另含未认证 → 拒绝（401 语义）断言。
 *
 * @author JAiRouter Team
 * @since 3.0.2
 */
@DisplayName("B2b PermissionClosure - 新登记 URL 权限规则断言")
class PermissionClosureTest {

    private PermissionAuthorizationManager manager;

    @BeforeEach
    void setUp() {
        manager = new PermissionAuthorizationManager(new PermissionRuleRegistry());
    }

    // ==================== API Key 管理 ====================

    @Nested
    @DisplayName("API Key 管理 /api/auth/api-keys/** → security:apikeys:manage")
    class ApiKeyManagementTests {

        @Test
        @DisplayName("GET /api/auth/api-keys - 无 security:apikeys:manage → 拒绝(403)")
        void listApiKeysWithoutPermissionDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/auth/api-keys");
            JwtAuthentication auth = authenticated("user", List.of("USER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/auth/api-keys - 携带 security:apikeys:manage → 放行")
        void listApiKeysWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/auth/api-keys");
            JwtAuthentication auth = authenticated(
                    "admin", List.of("ADMIN"), List.of(PermissionCodes.SECURITY_APIKEYS_MANAGE));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("POST /api/auth/api-keys - 无权限 → 拒绝")
        void createApiKeyWithoutPermissionDenied() {
            AuthorizationContext ctx = context(HttpMethod.POST, "/api/auth/api-keys");
            JwtAuthentication auth = authenticated("operator", List.of("OPERATOR"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("DELETE /api/auth/api-keys/123 - 无 token → 拒绝(401)")
        void deleteApiKeyUnauthenticatedDenied() {
            AuthorizationContext ctx = context(HttpMethod.DELETE, "/api/auth/api-keys/123");

            StepVerifier.create(manager.authorize(Mono.empty(), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }
    }

    // ==================== 安全审计扩展 ====================

    @Nested
    @DisplayName("安全审计扩展 /api/security/audit/extended/** → security:audit:read")
    class ExtendedAuditTests {

        @Test
        @DisplayName("GET /api/security/audit/extended/jwt-tokens - 无 security:audit:read → 拒绝(403)")
        void auditQueryWithoutPermissionDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/security/audit/extended/jwt-tokens");
            JwtAuthentication auth = authenticated("user", List.of("USER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/security/audit/extended/jwt-tokens - 携带 security:audit:read → 放行")
        void auditQueryWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/security/audit/extended/jwt-tokens");
            JwtAuthentication auth = authenticated(
                    "operator", List.of("OPERATOR"), List.of(PermissionCodes.SECURITY_AUDIT_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/security/audit/extended/api-keys - 无 token → 拒绝(401)")
        void auditQueryUnauthenticatedDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/security/audit/extended/api-keys");

            StepVerifier.create(manager.authorize(Mono.empty(), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }
    }

    // ==================== 慢查询分析 ====================

    @Nested
    @DisplayName("慢查询分析 /api/monitoring/slow-queries/** → monitoring:slowquery:read")
    class SlowQueryTests {

        @Test
        @DisplayName("GET /api/monitoring/slow-queries/stats - 无 monitoring:slowquery:read → 拒绝(403)")
        void slowQueryWithoutPermissionDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/slow-queries/stats");
            JwtAuthentication auth = authenticated("viewer", List.of("VIEWER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/monitoring/slow-queries/stats - 携带 monitoring:slowquery:read → 放行")
        void slowQueryWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/slow-queries/stats");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.MONITORING_SLOWQUERY_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        // issue #468：写侧此前**没有规则**，只能靠 RbacUnmatchedPolicy 的默认 DENY_ALL 兜住。
        // 现在 DELETE 有显式绑定，因此"只读码能不能重置统计"从"默认拒绝的副产品"变成"一条可授的权限"。

        @Test
        @DisplayName("DELETE /api/monitoring/slow-queries/stats - 只有 read 码 → 拒绝(403)")
        void slowQueryResetWithReadOnlyDenied() {
            AuthorizationContext ctx = context(HttpMethod.DELETE, "/api/monitoring/slow-queries/stats");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.MONITORING_SLOWQUERY_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("DELETE /api/monitoring/slow-queries/stats - 携带 write 码 → 放行")
        void slowQueryResetWithWriteGranted() {
            AuthorizationContext ctx = context(HttpMethod.DELETE, "/api/monitoring/slow-queries/stats");
            JwtAuthentication auth = authenticated(
                    "operator", List.of("OPERATOR"),
                    List.of(PermissionCodes.MONITORING_SLOWQUERY_READ,
                            PermissionCodes.MONITORING_SLOWQUERY_WRITE));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }
    }

    // ==================== 模型统计 ====================

    @Nested
    @DisplayName("模型统计 /api/models/stats/** → monitoring:modelstats:read")
    class ModelStatsTests {

        @Test
        @DisplayName("GET /api/models/stats - 无 monitoring:modelstats:read → 拒绝(403)")
        void modelStatsWithoutPermissionDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/models/stats");
            JwtAuthentication auth = authenticated("viewer", List.of("VIEWER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/models/stats - 携带 monitoring:modelstats:read → 放行")
        void modelStatsWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/models/stats");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.MONITORING_MODELSTATS_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }
    }

    // ==================== 配置版本管理 ====================

    @Nested
    @DisplayName("配置版本管理 /api/config/version/** → config:versions:read/write")
    class ConfigVersionTests {

        @Test
        @DisplayName("GET /api/config/version/history - 无 config:versions:read → 拒绝(403)")
        void versionReadWithoutPermissionDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/config/version/history");
            JwtAuthentication auth = authenticated("user", List.of("USER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/config/version/history - 携带 config:versions:read → 放行")
        void versionReadWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/config/version/history");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.CONFIG_VERSIONS_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("POST /api/config/version/rollback - 仅 config:versions:read 无 write → 拒绝")
        void versionWriteWithOnlyReadDenied() {
            AuthorizationContext ctx = context(HttpMethod.POST, "/api/config/version/rollback/1");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.CONFIG_VERSIONS_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("POST /api/config/version/rollback - 携带 config:versions:write → 放行")
        void versionWriteWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.POST, "/api/config/version/rollback/1");
            JwtAuthentication auth = authenticated(
                    "operator", List.of("OPERATOR"), List.of(PermissionCodes.CONFIG_VERSIONS_WRITE));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }
    }

    // ==================== 状态持久化管理 ====================

    @Nested
    @DisplayName("状态持久化管理 /api/state-persistence/** → config:persistence:read/write")
    class StatePersistenceTests {

        @Test
        @DisplayName("GET /api/state-persistence/status - 无 config:persistence:read → 拒绝(403)")
        void persistenceReadWithoutPermissionDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/state-persistence/status");
            JwtAuthentication auth = authenticated("user", List.of("USER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/state-persistence/status - 携带 config:persistence:read → 放行")
        void persistenceReadWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/state-persistence/status");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.CONFIG_PERSISTENCE_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("POST /api/state-persistence/recovery/all - 仅 read 无 write → 拒绝")
        void persistenceWriteWithOnlyReadDenied() {
            AuthorizationContext ctx = context(HttpMethod.POST, "/api/state-persistence/recovery/all");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.CONFIG_PERSISTENCE_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("POST /api/state-persistence/recovery/all - 携带 config:persistence:write → 放行")
        void persistenceWriteWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.POST, "/api/state-persistence/recovery/all");
            JwtAuthentication auth = authenticated(
                    "operator", List.of("OPERATOR"), List.of(PermissionCodes.CONFIG_PERSISTENCE_WRITE));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }
    }

    // ==================== 追踪仪表盘 ====================

    @Nested
    @DisplayName("追踪仪表盘 /api/tracing/actuator/** → tracing:dashboard:read / tracing:config:manage")
    class TracingDashboardTests {

        @Test
        @DisplayName("GET /api/tracing/actuator/status - 无 tracing:dashboard:read → 拒绝(403)")
        void tracingStatusWithoutPermissionDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/tracing/actuator/status");
            JwtAuthentication auth = authenticated("user", List.of("USER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/tracing/actuator/status - 携带 tracing:dashboard:read → 放行")
        void tracingStatusWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/tracing/actuator/status");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.TRACING_DASHBOARD_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("PUT /api/tracing/actuator/config - 仅 tracing:dashboard:read 无 config:manage → 拒绝")
        void tracingConfigWriteWithOnlyReadDenied() {
            AuthorizationContext ctx = context(HttpMethod.PUT, "/api/tracing/actuator/config");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.TRACING_DASHBOARD_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("PUT /api/tracing/actuator/config - ADMIN 放行（tracing:config:manage 超集）")
        void tracingConfigWriteAdminGranted() {
            AuthorizationContext ctx = context(HttpMethod.PUT, "/api/tracing/actuator/config");
            JwtAuthentication auth = authenticated("admin", List.of("ADMIN"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }
    }

    // ==================== 追踪性能 ====================

    @Nested
    @DisplayName("追踪性能 /api/tracing/performance/** → tracing:dashboard:read / tracing:config:manage")
    class TracingPerformanceTests {

        @Test
        @DisplayName("GET /api/tracing/performance/stats - 无 tracing:dashboard:read → 拒绝(403)")
        void perfStatsWithoutPermissionDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/tracing/performance/stats");
            JwtAuthentication auth = authenticated("user", List.of("USER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/tracing/performance/stats - 携带 tracing:dashboard:read → 放行")
        void perfStatsWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/tracing/performance/stats");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.TRACING_DASHBOARD_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("POST /api/tracing/performance/optimize - 仅 read 无 config:manage → 拒绝")
        void perfOptimizeWithOnlyReadDenied() {
            AuthorizationContext ctx = context(HttpMethod.POST, "/api/tracing/performance/optimize");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.TRACING_DASHBOARD_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }
    }

    // ==================== 追踪检索 ====================

    @Nested
    @DisplayName("追踪检索 /api/tracing/query/** → tracing:search:read / tracing:config:manage")
    class TracingSearchTests {

        @Test
        @DisplayName("GET /api/tracing/query/search - 无 tracing:search:read → 拒绝(403)")
        void tracingSearchWithoutPermissionDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/tracing/query/search");
            JwtAuthentication auth = authenticated("user", List.of("USER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/tracing/query/search - 携带 tracing:search:read → 放行")
        void tracingSearchWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/tracing/query/search");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.TRACING_SEARCH_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("POST /api/tracing/query/export - 携带 tracing:search:read → 放行")
        void tracingExportWithOnlyReadGranted() {
            // 导出是读库生成导出件（PermissionRule.post 精确规则排在 write 前缀之前），
            // 2026-11-16 起只读角色也能导出；清理类端点仍归 tracing:config:manage（见下一条）。
            AuthorizationContext ctx = context(HttpMethod.POST, "/api/tracing/query/export");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.TRACING_SEARCH_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("POST /api/tracing/query/cleanup - 仅 read 无 config:manage → 拒绝")
        void tracingCleanupWithOnlyReadDenied() {
            AuthorizationContext ctx = context(HttpMethod.POST, "/api/tracing/query/cleanup");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.TRACING_SEARCH_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/tracing/query/trace/abc-123 - 携带 tracing:search:read → 放行")
        void traceDetailWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/tracing/query/trace/abc-123");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.TRACING_SEARCH_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }
    }

    // ==================== 概览仪表盘 ====================

    @Nested
    @DisplayName("概览仪表盘 /api/dashboard/** → overview:dashboard:read")
    class DashboardOverviewTests {

        @Test
        @DisplayName("GET /api/dashboard/metrics - 无 overview:dashboard:read → 拒绝(403)")
        void dashboardWithoutPermissionDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/dashboard/metrics");
            JwtAuthentication auth = authenticated("user", List.of("USER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/dashboard/metrics - 携带 overview:dashboard:read → 放行")
        void dashboardWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/dashboard/metrics");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.OVERVIEW_DASHBOARD_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/dashboard/metrics - ADMIN 直通放行")
        void dashboardAdminBypassGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/dashboard/metrics");
            JwtAuthentication auth = authenticated("admin", List.of("ADMIN"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/dashboard/metrics - 无 token → 拒绝(401)")
        void dashboardUnauthenticatedDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/dashboard/metrics");

            StepVerifier.create(manager.authorize(Mono.empty(), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }
    }

    // ==================== 回退行为不变验证 ====================

    // ==================== 配额配置管理 ====================

    @Nested
    @DisplayName("配额配置管理 /api/config/quota/** → config:quota:read/write")
    class QuotaConfigTests {

        @Test
        @DisplayName("GET /api/config/quota - 无 config:quota:read → 拒绝(403)")
        void quotaReadWithoutPermissionDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/config/quota");
            JwtAuthentication auth = authenticated("user", List.of("USER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/config/quota - 携带 config:quota:read → 放行")
        void quotaReadWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/config/quota");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.CONFIG_QUOTA_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("PUT /api/config/quota - 仅 config:quota:read 无 write → 拒绝")
        void quotaWriteWithOnlyReadDenied() {
            AuthorizationContext ctx = context(HttpMethod.PUT, "/api/config/quota");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.CONFIG_QUOTA_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("PUT /api/config/quota - 携带 config:quota:write → 放行")
        void quotaWriteWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.PUT, "/api/config/quota");
            JwtAuthentication auth = authenticated(
                    "operator", List.of("OPERATOR"), List.of(PermissionCodes.CONFIG_QUOTA_WRITE));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }
    }

    // ==================== 配额监控 ====================

    @Nested
    @DisplayName("配额监控 /api/monitoring/quota/** → monitoring:quota:read")
    class QuotaMonitoringTests {

        @Test
        @DisplayName("GET /api/monitoring/quota/status - 无 monitoring:quota:read → 拒绝(403)")
        void quotaStatusWithoutPermissionDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/quota/status");
            JwtAuthentication auth = authenticated("viewer", List.of("VIEWER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/monitoring/quota/status - 携带 monitoring:quota:read → 放行")
        void quotaStatusWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/quota/status");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.MONITORING_QUOTA_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/monitoring/quota/usage - 无 monitoring:quota:read → 拒绝(403)")
        void quotaUsageWithoutPermissionDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/quota/usage");
            JwtAuthentication auth = authenticated("viewer", List.of("VIEWER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/monitoring/quota/usage - 携带 monitoring:quota:read → 放行")
        void quotaUsageWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/quota/usage");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.MONITORING_QUOTA_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }
    }

    // ==================== v3.11-B 成本预算：复用配额前缀权限（无新增权限码） ====================

    @Nested
    @DisplayName("成本预算 API 权限：/api/config/quota/budgets/** 继承 config:quota:read/write；/api/monitoring/quota/budgets/** 继承 monitoring:quota:read")
    class CostBudgetPermissionTests {

        @Test
        @DisplayName("GET /api/config/quota/budgets - 无 config:quota:read → 拒绝")
        void budgetListWithoutPermissionDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/config/quota/budgets");
            JwtAuthentication auth = authenticated("user", List.of("USER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/config/quota/budgets - 携带 config:quota:read → 放行")
        void budgetListWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/config/quota/budgets");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.CONFIG_QUOTA_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("POST /api/config/quota/budgets - 仅 config:quota:read → 拒绝")
        void budgetCreateWithOnlyReadDenied() {
            AuthorizationContext ctx = context(HttpMethod.POST, "/api/config/quota/budgets");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.CONFIG_QUOTA_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("POST /api/config/quota/budgets - 携带 config:quota:write → 放行")
        void budgetCreateWithWriteGranted() {
            AuthorizationContext ctx = context(HttpMethod.POST, "/api/config/quota/budgets");
            JwtAuthentication auth = authenticated(
                    "operator", List.of("OPERATOR"), List.of(PermissionCodes.CONFIG_QUOTA_WRITE));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("PUT /api/config/quota/budgets/7 - 携带 config:quota:write → 放行")
        void budgetUpdateWithWriteGranted() {
            AuthorizationContext ctx = context(HttpMethod.PUT, "/api/config/quota/budgets/7");
            JwtAuthentication auth = authenticated(
                    "operator", List.of("OPERATOR"), List.of(PermissionCodes.CONFIG_QUOTA_WRITE));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("DELETE /api/config/quota/budgets/7 - 仅 config:quota:read → 拒绝")
        void budgetDeleteWithOnlyReadDenied() {
            AuthorizationContext ctx = context(HttpMethod.DELETE, "/api/config/quota/budgets/7");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.CONFIG_QUOTA_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/monitoring/quota/budgets - 无 monitoring:quota:read → 拒绝")
        void budgetStatusWithoutPermissionDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/quota/budgets");
            JwtAuthentication auth = authenticated("viewer", List.of("VIEWER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/monitoring/quota/budgets/3 - 携带 monitoring:quota:read → 放行")
        void budgetStatusWithPermissionGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/quota/budgets/3");
            JwtAuthentication auth = authenticated(
                    "user", List.of("USER"), List.of(PermissionCodes.MONITORING_QUOTA_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }
    }

    @Nested
    @DisplayName("业务指标权限（#2159，v3.13 B1）")
    class BusinessMetricsPermissionTests {

        @Test
        @DisplayName("GET /api/monitoring/business-metrics/summary - 持全局读码 → 放行")
        void globalReadCodeGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/business-metrics/summary");
            JwtAuthentication auth = authenticated("admin", List.of("ADMIN"),
                    List.of(PermissionCodes.MONITORING_BUSINESSMETRICS_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/monitoring/business-metrics/timeseries - 持本人读码 → 放行")
        void selfReadCodeGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/business-metrics/timeseries");
            JwtAuthentication auth = authenticated("user", List.of("USER"),
                    List.of(PermissionCodes.MONITORING_BUSINESSMETRICS_SELF_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/monitoring/business-metrics/breakdown - 无任何读码 → 拒绝")
        void withoutCodeDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/business-metrics/breakdown");
            JwtAuthentication auth = authenticated("viewer", List.of("VIEWER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/monitoring/business-metrics/summary - 仅持通用 monitoring:metrics:read → 拒绝（不被通配规则遮蔽）")
        void genericMonitoringCodeDoesNotGrantBusinessMetrics() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/business-metrics/summary");
            JwtAuthentication auth = authenticated("operator", List.of("OPERATOR"),
                    List.of(PermissionCodes.MONITORING_METRICS_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }
    }

    @Nested
    @DisplayName("自定义告警规则权限（#2163，v3.13 A1）")
    class AlertRulePermissionTests {

        @Test
        @DisplayName("GET /api/monitoring/alert-rules - 持读码 → 放行（含列表基础路径）")
        void listGrantedWithReadCode() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/alert-rules");
            JwtAuthentication auth = authenticated("operator", List.of("OPERATOR"),
                    List.of(PermissionCodes.MONITORING_ALERTRULES_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/monitoring/alert-rules/metrics - 持读码 → 放行")
        void metricsCatalogGrantedWithReadCode() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/alert-rules/metrics");
            JwtAuthentication auth = authenticated("viewer", List.of("VIEWER"),
                    List.of(PermissionCodes.MONITORING_ALERTRULES_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("POST /api/monitoring/alert-rules - 持写码 → 放行")
        void createGrantedWithWriteCode() {
            AuthorizationContext ctx = context(HttpMethod.POST, "/api/monitoring/alert-rules");
            JwtAuthentication auth = authenticated("operator", List.of("OPERATOR"),
                    List.of(PermissionCodes.MONITORING_ALERTRULES_WRITE));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("POST /api/monitoring/alert-rules/1/enable - 持写码 → 放行")
        void enableGrantedWithWriteCode() {
            AuthorizationContext ctx = context(HttpMethod.POST, "/api/monitoring/alert-rules/1/enable");
            JwtAuthentication auth = authenticated("operator", List.of("OPERATOR"),
                    List.of(PermissionCodes.MONITORING_ALERTRULES_WRITE));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/monitoring/alert-rules - 仅持通用 monitoring:metrics:read → 拒绝（不被通配规则遮蔽）")
        void genericMonitoringCodeDoesNotGrantAlertRules() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/alert-rules");
            JwtAuthentication auth = authenticated("operator", List.of("OPERATOR"),
                    List.of(PermissionCodes.MONITORING_METRICS_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("DELETE /api/monitoring/alert-rules/1 - 无写码 → 拒绝")
        void deleteWithoutCodeDenied() {
            AuthorizationContext ctx = context(HttpMethod.DELETE, "/api/monitoring/alert-rules/1");
            JwtAuthentication auth = authenticated("viewer", List.of("VIEWER"),
                    List.of(PermissionCodes.MONITORING_ALERTRULES_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }
    }

    @Nested
    @DisplayName("限流拒绝统计权限（#2180，v3.13.1 R）")
    class RejectionStatsPermissionTests {

        @Test
        @DisplayName("GET /api/monitoring/rejection-stats/summary - 持全局读码 → 放行")
        void summaryGlobalReadCodeGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/rejection-stats/summary");
            JwtAuthentication auth = authenticated("admin", List.of("ADMIN"),
                    List.of(PermissionCodes.MONITORING_REJECTIONSTATS_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/monitoring/rejection-stats/timeseries - 持本人读码 → 放行")
        void timeseriesSelfReadCodeGranted() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/rejection-stats/timeseries");
            JwtAuthentication auth = authenticated("user", List.of("USER"),
                    List.of(PermissionCodes.MONITORING_REJECTIONSTATS_SELF_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/monitoring/rejection-stats/breakdown - 无任何读码 → 拒绝")
        void breakdownWithoutCodeDenied() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/rejection-stats/breakdown");
            JwtAuthentication auth = authenticated("viewer", List.of("VIEWER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/monitoring/rejection-stats/summary - 仅持通用 monitoring:metrics:read → 拒绝（不被通配规则遮蔽）")
        void genericMonitoringCodeDoesNotGrantRejectionStats() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/rejection-stats/summary");
            JwtAuthentication auth = authenticated("operator", List.of("OPERATOR"),
                    List.of(PermissionCodes.MONITORING_METRICS_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("GET /api/monitoring/rejection-stats/breakdown - 仅持告警规则读码 → 拒绝（按码隔离）")
        void alertRulesReadCodeDoesNotGrantRejectionStats() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/monitoring/rejection-stats/breakdown");
            JwtAuthentication auth = authenticated("operator", List.of("OPERATOR"),
                    List.of(PermissionCodes.MONITORING_ALERTRULES_READ));

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }
    }

    // ==================== 回退行为验证 ====================

    @Nested
    @DisplayName("回退行为验证（#128 Phase 3 默认 DENY_ALL）")
    class FallbackBehaviorTests {

        @Test
        @DisplayName("Phase 3 默认 DENY_ALL：未登记路径 + 已认证非管理员 -> 拒绝")
        void unregisteredPathDeniedByDefault() {
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/some-unregistered-path");
            JwtAuthentication auth = authenticated("user", List.of("USER"), List.of());

            StepVerifier.create(manager.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(decision -> !decision.isGranted())
                    .verifyComplete();
        }

        @Test
        @DisplayName("AUTHENTICATED 姿态：未登记路径 + 已认证 -> 放行（遗留回退可恢复）")
        void unregisteredPathStillAuthenticatedFallbackInLegacyMode() {
            PermissionAuthorizationManager legacy = new PermissionAuthorizationManager(
                    new PermissionRuleRegistry(), RbacUnmatchedPolicy.AUTHENTICATED);
            AuthorizationContext ctx = context(HttpMethod.GET, "/api/some-unregistered-path");
            JwtAuthentication auth = authenticated("user", List.of("USER"), List.of());

            StepVerifier.create(legacy.authorize(Mono.just(auth), ctx))
                    .expectNextMatches(AuthorizationResult::isGranted)
                    .verifyComplete();
        }
    }

    // ==================== 辅助方法 ====================

    /** 构造已认证（authenticated=true）的 JwtAuthentication */
    private static JwtAuthentication authenticated(final String subject,
                                                   final List<String> roles,
                                                   final List<String> permissions) {
        JwtAuthentication auth = new JwtAuthentication(subject, "token", roles, permissions);
        auth.setAuthenticated(true);
        return auth;
    }

    private static AuthorizationContext context(final HttpMethod method, final String path) {
        ServerWebExchange exchange = mock(ServerWebExchange.class);
        ServerHttpRequest request = mock(ServerHttpRequest.class);
        RequestPath requestPath = mock(RequestPath.class);
        when(exchange.getRequest()).thenReturn(request);
        when(request.getMethod()).thenReturn(method);
        when(request.getPath()).thenReturn(requestPath);
        when(requestPath.value()).thenReturn(path);
        return new AuthorizationContext(exchange);
    }
}
