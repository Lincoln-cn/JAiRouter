package org.unreal.modelrouter.auth.security.permission;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.web.util.pattern.PathPattern;
import org.springframework.web.util.pattern.PathPatternParser;

import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * URL 权限规则注册表（v2.9.8 RBAC 数据驱动 URL 权限矩阵）
 *
 * <p>登记权限码对应的 URL 规则：将原 SecurityConfiguration 硬编码 URL 矩阵
 * （/api/security/jwt/accounts、/api/call-history、/api/config/call-history、
 * /api/config/tracing/security）+ 26 个同步返回 controller 的权限语义映射为
 * {method, pathPattern, permissionCode} 规则，供 {@link PermissionAuthorizationManager} 使用。
 *
 * <p>规则匹配为"首条命中"：路径模式越具体的规则应登记在越前面。
 * 未登记规则的 /api/** 端点按 {@link RbacUnmatchedPolicy} 姿态判定
 * （Phase 3 默认 {@code DENY_ALL}，豁免清单见 {@link RbacExemptEndpoints}）。
 *
 * @author JAiRouter Team
 * @since 2.9.8
 */
@Slf4j
@Component
public class PermissionRuleRegistry {

    /** 预编译后的规则条目 */
    private final List<RuleEntry> entries;

    public PermissionRuleRegistry() {
        PathPatternParser parser = new PathPatternParser();
        this.entries = buildDefaultRules().stream()
                .map(rule -> new RuleEntry(rule, parser.parse(rule.pathPattern())))
                .collect(Collectors.toList());
        log.info("PermissionRuleRegistry 初始化完成，共登记 {} 条 URL 权限规则", entries.size());
    }

    /**
     * 查找匹配指定方法与路径的权限规则
     *
     * @param method 请求方法
     * @param path   请求路径
     * @return 命中的规则（无匹配返回 Optional.empty）
     */
    public Optional<PermissionRule> findRule(final HttpMethod method, final String path) {
        for (RuleEntry entry : entries) {
            if (entry.rule().matches(method, entry.pattern(), path)) {
                return Optional.of(entry.rule());
            }
        }
        return Optional.empty();
    }

    /**
     * 返回全部登记规则（供管理 API / 调试使用）
     *
     * @return 规则列表
     */
    public List<PermissionRule> getRules() {
        return entries.stream().map(RuleEntry::rule).collect(Collectors.toList());
    }

    private static List<PermissionRule> buildDefaultRules() {
        return List.of(
                // ===== security 模块（原硬编码 ADMIN 规则迁移） =====
                // 账户管理（JwtAccountController，同步）→ 读走 system:accounts:read、写走 system:accounts:manage
                // （#567：此前 GET 也要求管理码，等于「看一眼账户列表」必须拿到写权限；现在按方法语义拆开）
                PermissionRule.get("/api/security/jwt/accounts/**", PermissionCodes.SYSTEM_ACCOUNTS_READ),
                PermissionRule.write("/api/security/jwt/accounts/**", PermissionCodes.SYSTEM_ACCOUNTS_MANAGE),
                // 黑名单（SecurityBlacklistController）→ GET（list/stats/{id}/check）读、POST/DELETE 写
                PermissionRule.get("/api/security/blacklist/**", PermissionCodes.SECURITY_BLACKLIST_READ),
                PermissionRule.write("/api/security/blacklist/**", PermissionCodes.SECURITY_BLACKLIST_MANAGE),
                // v2.9.8 Phase 2: 权限管理 API（PermissionManagementController）→ 读 :read、写（PUT 角色权限）:manage
                PermissionRule.get("/api/security/permissions/**", PermissionCodes.SYSTEM_PERMISSIONS_READ),
                PermissionRule.write("/api/security/permissions/**", PermissionCodes.SYSTEM_PERMISSIONS_MANAGE),
                // issue #1174: SLA 接入管理（SlaAdminController）→ 读走 system:sla:read、写走 system:sla:manage。
                // 不借用 system:accounts:* —— 「谁能管人账号」与「谁能给外部巡检工具发凭据」是两件事，
                // 后者的凭据能读到调用历史与配置面，误授的代价更大。
                PermissionRule.get("/api/security/sla/**", PermissionCodes.SYSTEM_SLA_READ),
                PermissionRule.write("/api/security/sla/**", PermissionCodes.SYSTEM_SLA_MANAGE),
                // issue #1176: 登录保护（LoginGuardController）→ 查询走 security:loginguard:read，
                // 改阈值与手动解锁走 security:loginguard:manage。两个端点都会写审计，
                // 但审计归属由控制器内的事件类型决定，不影响这里的权限判定。
                PermissionRule.get("/api/security/login-guard/**", PermissionCodes.SECURITY_LOGINGUARD_READ),
                PermissionRule.write("/api/security/login-guard/**", PermissionCodes.SECURITY_LOGINGUARD_MANAGE),

                // ===== 调用历史（原硬编码 ADMIN 规则迁移） =====
                // issue #514：这里原来是 any(...)（空方法集 = 所有方法），于是「查看」权限码
                // 同时放行了 POST /record（写入一条调用记录）与 DELETE /cleanup（删除历史）。
                // 现在只给 GET 一条规则：写/删**不匹配任何规则**，由 RbacUnmatchedPolicy 裁决
                // （默认 DENY_ALL ⇒ 仅 ROLE_ADMIN 直通；POST /record 走 RbacExemptEndpoints 摄取豁免）。
                // FULL 级别正文是否解密由 controller 按 callhistory:full-content 逐主体裁剪，
                // 所以这条前缀规则只挂 callhistory:read，不参与正文判定。
                PermissionRule.getAny("/api/call-history/**", PermissionCodes.CALLHISTORY_READ,
                        PermissionCodes.CALLHISTORY_SELF_READ),
                PermissionRule.get("/api/config/call-history/**", PermissionCodes.CONFIG_CALLHISTORY_READ),
                PermissionRule.write("/api/config/call-history/**", PermissionCodes.CONFIG_CALLHISTORY_WRITE),

                // ===== 追踪安全配置（原硬编码 ADMIN 规则迁移） =====
                // #567：GET（敏感字段清单 / 访问历史 / 概览）收敛到 tracing:config:read；
                // POST/DELETE（改敏感字段、清访问缓存、轮换密钥、清理加密数据）仍要 tracing:config:manage。
                PermissionRule.get("/api/config/tracing/security/**", PermissionCodes.TRACING_CONFIG_READ),
                PermissionRule.write("/api/config/tracing/security/**", PermissionCodes.TRACING_CONFIG_MANAGE),

                // ===== 服务子路径规则（v2.9.x 旧路径，保留给外部脚本；前端已改用 /api/config/**） =====
                // frontend/src/api/service.ts 仍定义了 getServiceRateLimitConfig / updateServiceRateLimitConfig，
                // 但全前端零引用 —— 下线这两条规则前先确认没有外部调用方。
                PermissionRule.get("/api/services/*/circuitbreaker/**", PermissionCodes.CONFIG_CIRCUITBREAKER_READ),
                PermissionRule.write("/api/services/*/circuitbreaker/**", PermissionCodes.CONFIG_CIRCUITBREAKER_WRITE),
                PermissionRule.get("/api/services/*/ratelimit/**", PermissionCodes.RL_MONITORING_READ),
                // #1241：写集必须用 :write 码。此前这里挂的是 RL_MONITORING_READ，任何持该码的主体
                // （USER / AUDITOR / SLA_READONLY 三种模板都有）都能关掉某个服务类型的全局限流并落库。
                // GET 保持读码是刻意的：只读不构成越权，改它会破坏按 rl:monitoring:read 读该路径的客户端。
                PermissionRule.write("/api/services/*/ratelimit/**", PermissionCodes.CONFIG_RATELIMIT_WRITE),

                // ===== 实例配置（/api/config/instance 仍活跃） =====
                PermissionRule.get("/api/config/instance/**", PermissionCodes.CONFIG_INSTANCES_READ),
                PermissionRule.write("/api/config/instance/**", PermissionCodes.CONFIG_INSTANCES_WRITE),

                // ===== 服务类型管理（ServiceTypeController，#116）→ 与实例配置同码 =====
                // issue #468 复核过"要不要改成 config:services:*"，结论是**保持现状**，理由两条：
                // 1) 这个前缀是**共享读面**：概览页（api/dashboard.ts）与服务管理页（api/service.ts）
                //    都读 GET /api/config/type/**，绑到任一页的 :read 都会让另一页的角色配置变玄学；
                // 2) 内置角色下改与不改**没有差别**（ADMIN/OPERATOR/VIEWER 两类码都有或都没有），
                //    只有自定义角色会被静默改权 —— 那属于独立的权限设计变更，不该随一条 UX 修复顺带做。
                // 前端页内门控按"端点实际要求的码"挂（ServiceManagement 的写按钮挂 config:instances:write），
                // 因此按钮显隐与后端裁决始终一致。
                PermissionRule.get("/api/config/type/**", PermissionCodes.CONFIG_INSTANCES_READ),
                PermissionRule.write("/api/config/type/**", PermissionCodes.CONFIG_INSTANCES_WRITE),

                // ===== 熔断器配置 =====
                PermissionRule.get("/api/config/circuit-breaker/**", PermissionCodes.CONFIG_CIRCUITBREAKER_READ),
                PermissionRule.write("/api/config/circuit-breaker/**", PermissionCodes.CONFIG_CIRCUITBREAKER_WRITE),

                // ===== 适配器配置 =====
                PermissionRule.get("/api/config/adapter/**", PermissionCodes.CONFIG_ADAPTERS_READ),
                PermissionRule.write("/api/config/adapter/**", PermissionCodes.CONFIG_ADAPTERS_WRITE),

                // ===== 规则 / 资源池配置 =====
                PermissionRule.get("/api/config/rules/**", PermissionCodes.CONFIG_RULES_READ),
                PermissionRule.write("/api/config/rules/**", PermissionCodes.CONFIG_RULES_WRITE),
                PermissionRule.get("/api/config/pools/**", PermissionCodes.CONFIG_POOLS_READ),
                PermissionRule.write("/api/config/pools/**", PermissionCodes.CONFIG_POOLS_WRITE),

                // ===== 监控（Token 用量 / 熔断监控 / 限流监控 / 路由监控 / 指标） =====
                PermissionRule.getAny("/api/token-usage/**", PermissionCodes.MONITORING_TOKENUSAGE_READ,
                        PermissionCodes.MONITORING_TOKENUSAGE_SELF_READ),
                PermissionRule.get("/api/v1/circuit-breaker-monitor/**", PermissionCodes.CB_MONITORING_READ),
                PermissionRule.write("/api/v1/circuit-breaker-monitor/**", PermissionCodes.CONFIG_CIRCUITBREAKER_WRITE),
                // #1263：该前缀下只有 GET（RateLimitMonitorController 的 status/metrics/summary/prometheus-info），
                // 原先用 any() 让任意方法都挂只读码 —— 将来加写端点会自动继承它。#514 同族。
                PermissionRule.get("/api/rate-limiter/**", PermissionCodes.RL_MONITORING_READ),
                PermissionRule.get("/api/v1/routing-monitor/**", PermissionCodes.MONITORING_ROUTING_READ),
                PermissionRule.write("/api/v1/routing-monitor/**", PermissionCodes.LB_CONFIG_WRITE),
                PermissionRule.get("/api/monitoring/metrics/**", PermissionCodes.MONITORING_METRICS_READ),
                // issue #454：这一前缀此前只有 GET 规则，于是 10 个写端点（注册/更新/删除/清理/校验）
                // 只能靠 RbacUnmatchedPolicy 的默认 DENY_ALL（仅 ROLE_ADMIN）兜住 —— 不是显式设计。
                // 现在补显式写规则，让"谁能注册指标"成为一条可授的权限，而不是「默认拒绝」的副产品。
                PermissionRule.write("/api/monitoring/metrics/**", PermissionCodes.MONITORING_METRICS_WRITE),

                // ===== 负载均衡 =====
                // #567：/config/**（全局配置 + 按服务类型的策略配置）属于「配置读取」，用 lb:config:read；
                // /status、/strategies、/stats 仍是监控读（lb:monitoring:read）。
                // 具体路径必须先于下面那条宽泛 GET 登记（首条命中优先）。
                PermissionRule.get("/api/loadbalancer/config/**", PermissionCodes.LB_CONFIG_READ),
                PermissionRule.get("/api/loadbalancer/**", PermissionCodes.LB_MONITORING_READ),
                PermissionRule.write("/api/loadbalancer/**", PermissionCodes.LB_CONFIG_WRITE),

                // ===== 响应缓存配置（v2.9.10） =====
                // #1779：语义缓存状态（GET /api/config/cache/semantic）同样只读配置面，
                // 之前只有 /response 的读规则，语义缓存状态落到了「无规则即放行」。
                PermissionRule.get("/api/config/cache/response", PermissionCodes.CONFIG_CACHE_READ),
                PermissionRule.get("/api/config/cache/semantic", PermissionCodes.CONFIG_CACHE_READ),
                PermissionRule.write("/api/config/cache/**", PermissionCodes.CONFIG_CACHE_WRITE),
                PermissionRule.get("/api/config/routing/**", PermissionCodes.CONFIG_ROUTING_READ),
                PermissionRule.write("/api/config/routing/**", PermissionCodes.CONFIG_ROUTING_WRITE),
                PermissionRule.get("/api/config/cost/**", PermissionCodes.CONFIG_PRICING_READ),
                PermissionRule.write("/api/config/cost/**", PermissionCodes.CONFIG_PRICING_WRITE),

                // ===== B2b 渐进补齐：API Key 管理（ApiKeyManagementController → 菜单「安全管理-API Key」） =====
                // #567：GET（列表/详情/导出/配额）走 security:apikeys:read，写与轮换仍走 :manage。
                // 注意：该 controller 每个方法另有 @PreAuthorize("hasRole('ADMIN')")，所以 URL 规则放宽到
                // read 码并不会真的让非 ADMIN 读到 —— 方法级注解是第二道闸，属既有设计。
                PermissionRule.get("/api/auth/api-keys/**", PermissionCodes.SECURITY_APIKEYS_READ),
                PermissionRule.write("/api/auth/api-keys/**", PermissionCodes.SECURITY_APIKEYS_MANAGE),

                // ===== B2b 渐进补齐：安全审计扩展（ExtendedSecurityAuditController → 菜单「安全管理-审计日志」） =====
                // 审计日志页的主查询与导出都走 POST /api/security/audit/extended/query（POST 传查询体、
                // 只读语义）。若让前缀的 write 规则接管，只持 :read 的角色（VIEWER）打开页面后
                // 列表必然 403 —— 第六轮运行态冒烟后撤掉前端父路由角色限制时才暴露出来。
                // 顺序要紧：更具体的 POST 规则必须排在 write 规则之前。
                PermissionRule.post("/api/security/audit/extended/query", PermissionCodes.SECURITY_AUDIT_READ),
                PermissionRule.get("/api/security/audit/extended/**", PermissionCodes.SECURITY_AUDIT_READ),
                PermissionRule.write("/api/security/audit/extended/**", PermissionCodes.SECURITY_AUDIT_WRITE),

                // ===== B2b 渐进补齐：慢查询分析（SlowQueryAnalysisController → 菜单「监控-慢查询」） =====
                // issue #468：此前这一前缀只登记了 GET 规则，而页面上的「重置全部慢查询统计」是
                // DELETE /api/monitoring/slow-queries/stats ⇒ 命不中任何规则，只能靠
                // RbacUnmatchedPolicy 的默认 DENY_ALL 兜住（实测 403，但那是「未匹配」的副产品）。
                // 现在补显式写规则，让"谁能重置慢查询统计"成为一条可授的权限（与 #454 对
                // /api/monitoring/metrics/** 的处置同款）。
                PermissionRule.get("/api/monitoring/slow-queries/**", PermissionCodes.MONITORING_SLOWQUERY_READ),
                PermissionRule.write("/api/monitoring/slow-queries/**", PermissionCodes.MONITORING_SLOWQUERY_WRITE),

                // ===== B2b 渐进补齐：模型统计（ModelStatsController → 菜单「监控-模型统计」） =====
                PermissionRule.get("/api/models/stats/**", PermissionCodes.MONITORING_MODELSTATS_READ),

                // ===== B2b 渐进补齐：配置版本管理（ConfigurationVersionController → 菜单「配置-版本管理」） =====
                PermissionRule.get("/api/config/version/**", PermissionCodes.CONFIG_VERSIONS_READ),
                PermissionRule.write("/api/config/version/**", PermissionCodes.CONFIG_VERSIONS_WRITE),

                // ===== B2b 渐进补齐：状态持久化管理（StatePersistenceManagementController → 菜单「配置-状态持久化」） =====
                PermissionRule.get("/api/state-persistence/**", PermissionCodes.CONFIG_PERSISTENCE_READ),
                PermissionRule.write("/api/state-persistence/**", PermissionCodes.CONFIG_PERSISTENCE_WRITE),

                // ===== B2b 渐进补齐：追踪仪表盘（TracingController + TracingPerformanceController → 菜单「追踪-仪表盘/性能」） =====
                PermissionRule.get("/api/tracing/actuator/**", PermissionCodes.TRACING_DASHBOARD_READ),
                PermissionRule.write("/api/tracing/actuator/**", PermissionCodes.TRACING_CONFIG_MANAGE),
                PermissionRule.get("/api/tracing/performance/**", PermissionCodes.TRACING_DASHBOARD_READ),
                PermissionRule.write("/api/tracing/performance/**", PermissionCodes.TRACING_CONFIG_MANAGE),

                // ===== B2b 渐进补齐：追踪检索（TracingQueryController → 菜单「追踪-查询/搜索」） =====
                // #1154：控制台管理操作页单独授权，必须先于 /api/tracing/query/** 命中
        PermissionRule.get("/api/tracing/query/console-operations", PermissionCodes.MONITORING_CONSOLE_READ),
        PermissionRule.get("/api/tracing/query/**", PermissionCodes.TRACING_SEARCH_READ),
                // POST /export 只读（读库生成导出件、不落库），与 GET 同挂 :search:read；
                // 精确规则必须先于下面的 write 命中，否则只读角色点「导出」会 403。
                PermissionRule.post("/api/tracing/query/export", PermissionCodes.TRACING_SEARCH_READ),
                PermissionRule.write("/api/tracing/query/**", PermissionCodes.TRACING_CONFIG_MANAGE),

                // ===== B2b 渐进补齐：概览仪表盘（DashboardMetricsController → 菜单「概览」） =====
                PermissionRule.get("/api/dashboard/**", PermissionCodes.OVERVIEW_DASHBOARD_READ),

                // ===== 配额配置管理（QuotaConfigController） =====
                PermissionRule.get("/api/config/quota/**", PermissionCodes.CONFIG_QUOTA_READ),
                PermissionRule.write("/api/config/quota/**", PermissionCodes.CONFIG_QUOTA_WRITE),

                // ===== 限流配置管理（RatelimitConfigController，#1113 配套 Web 开关） =====
                PermissionRule.get("/api/config/ratelimit/**", PermissionCodes.CONFIG_RATELIMIT_READ),
                PermissionRule.write("/api/config/ratelimit/**", PermissionCodes.CONFIG_RATELIMIT_WRITE),
                // #1368：全局限流器（按 scope 分桶，默认按服务类型）的查询与热更新
                PermissionRule.get("/api/config/ratelimit-global", PermissionCodes.CONFIG_RATELIMIT_READ),
                PermissionRule.write("/api/config/ratelimit-global", PermissionCodes.CONFIG_RATELIMIT_WRITE),

                // ===== 集群设置（ClusterConfigController，#1132 / #1136 / #1137） =====
                PermissionRule.get("/api/config/cluster/**", PermissionCodes.CONFIG_CLUSTER_READ),
                PermissionRule.write("/api/config/cluster/**", PermissionCodes.CONFIG_CLUSTER_WRITE),
                // 集群成员状态（ClusterStatusController，#1136）：只读
                PermissionRule.get("/api/cluster/**", PermissionCodes.CONFIG_CLUSTER_READ),

                // ===== 健康探针设置（HealthConfigController） =====
                PermissionRule.get("/api/config/health/**", PermissionCodes.CONFIG_HEALTH_READ),
                PermissionRule.write("/api/config/health/**", PermissionCodes.CONFIG_HEALTH_WRITE),

                // ===== 配额监控（QuotaMonitoringController） =====
                PermissionRule.get("/api/monitoring/quota/**", PermissionCodes.MONITORING_QUOTA_READ),

                // ===== 监控配置/运维端点（MonitoringController，#116） =====
                // 注意：必须登记在 metrics/slow-queries/quota 的更具体 GET 规则之后（首条命中优先），
                // 以免改写已生效的 monitoring:metrics|slowquery|quota:read 绑定。
                // ===== 控制台页面访问统计（B4，2026-11-18） =====
                // 上报端点：任何已认证用户都能上报「自己看了哪一页」——只看自己的 userId、不记 IP。
                // 汇总端点：需要 security:audit:read（审计读取），仅管理员/审计员可见。
                // 两条都必须排在下一条 /api/monitoring/** 通配之前（首条命中优先）。
                PermissionRule.authenticated("/api/monitoring/ui-access", HttpMethod.POST),
                PermissionRule.get("/api/monitoring/ui-access/summary", PermissionCodes.SECURITY_AUDIT_READ),

                // 应急操作的影响面预览（#1173）是只读端点，但读的是「配置/运维面」的现状，
                // 与页面门槛同用 monitoring:config:read；必须排在下一条通配 GET 之前。
                PermissionRule.get("/api/monitoring/emergency/preview", PermissionCodes.MONITORING_CONFIG_READ),
                // ===== 业务指标统一查询（v3.13 B1，issue #2159） =====
                // 必须排在下一条 /api/monitoring/** 通配 GET 之前（首条命中优先），否则会被
                // monitoring:metrics:read 遮蔽，self 码永远到不了数据层。
                PermissionRule.getAny("/api/monitoring/business-metrics/**",
                        PermissionCodes.MONITORING_BUSINESSMETRICS_READ,
                        PermissionCodes.MONITORING_BUSINESSMETRICS_SELF_READ),
                // ===== 自定义告警规则管理（v3.13 A1，issue #2163） =====
                // 必须排在下一条 /api/monitoring/** 通配 GET 之前（首条命中优先），否则会被
                // monitoring:metrics:read 遮蔽。
                PermissionRule.get("/api/monitoring/alert-rules/**", PermissionCodes.MONITORING_ALERTRULES_READ),
                PermissionRule.write("/api/monitoring/alert-rules/**", PermissionCodes.MONITORING_ALERTRULES_WRITE),
                // ===== 限流拒绝统计（v3.13.1 R，issue #2180） =====
                // 必须排在下一条 /api/monitoring/** 通配 GET 之前（首条命中优先），否则会被
                // monitoring:metrics:read 遮蔽，self 码永远到不了数据层。
                PermissionRule.getAny("/api/monitoring/rejection-stats/**",
                        PermissionCodes.MONITORING_REJECTIONSTATS_READ,
                        PermissionCodes.MONITORING_REJECTIONSTATS_SELF_READ),
                PermissionRule.get("/api/monitoring/**", PermissionCodes.MONITORING_METRICS_READ),
                PermissionRule.write("/api/monitoring/**", PermissionCodes.MONITORING_CONFIG_WRITE),

                // ===== R2-P1-03：异常管理（原未登记，任意登录用户可访问） =====
                PermissionRule.getAny("/api/exceptions/**", PermissionCodes.MONITORING_EXCEPTIONS_READ,
                        PermissionCodes.MONITORING_EXCEPTIONS_SELF_READ),
                PermissionRule.write("/api/exceptions/**", PermissionCodes.MONITORING_EXCEPTIONS_WRITE),

                // ===== R2-P1-03：配置校验/来源指南 =====
                PermissionRule.get("/api/config/sources", PermissionCodes.CONFIG_VALIDATION_READ),
                PermissionRule.get("/api/config/environment-variables", PermissionCodes.CONFIG_VALIDATION_READ),
                PermissionRule.get("/api/config/validation-rules", PermissionCodes.CONFIG_VALIDATION_READ),

                // ===== PII / 脱敏配置管理（SanitizationConfigController） =====
                // #567：GET（当前配置 / 规则清单）走 security:sanitization:read；
                // POST /test 与 POST /scope/preview 只是拿当前规则/scope 做只读试算（不落库、不改配置），
                // 同样挂 :read —— 只读角色点「试脱敏」「预览」不该 403。精确规则必须先于下面的 write 命中。
                PermissionRule.get("/api/config/sanitization/**", PermissionCodes.SECURITY_SANITIZATION_READ),
                PermissionRule.post("/api/config/sanitization/test", PermissionCodes.SECURITY_SANITIZATION_READ),
                PermissionRule.post("/api/config/sanitization/scope/preview", PermissionCodes.SECURITY_SANITIZATION_READ),
                PermissionRule.write("/api/config/sanitization/**", PermissionCodes.SECURITY_SANITIZATION_MANAGE),

                // ===== #128 Phase 2: JWT 令牌运维端点（方法级 @PreAuthorize 均为 hasRole('ADMIN')） =====
                // 登记规则使覆盖自检不再报缺口，且与 ApiKeyManagementController 同风格（URL 规则 + 方法级双保险）。
                // 注意：GET /api/auth/jwt/tokens（自助列表）与 POST /api/auth/jwt/revoke（自助撤销）不在此列，
                // 它们在 RbacExemptEndpoints 豁免清单中（方法级 @PreAuthorize 约束属主）。
                // 具体路径必须登记在任何更宽泛模式之前（首条命中优先）。
                // #567：这三个 GET 原先挂的是 manage 码（「用写码读」的错配），现改挂对应 :read；
                // 写端点（cleanup / revoke/batch）仍要 security:jwttokens:manage。
                PermissionRule.get("/api/auth/jwt/blacklist/stats", PermissionCodes.SECURITY_BLACKLIST_READ),
                PermissionRule.get("/api/auth/jwt/cleanup/stats", PermissionCodes.SECURITY_JWTTOKENS_READ),
                PermissionRule.write("/api/auth/jwt/cleanup", PermissionCodes.SECURITY_JWTTOKENS_MANAGE),
                PermissionRule.write("/api/auth/jwt/revoke/batch", PermissionCodes.SECURITY_JWTTOKENS_MANAGE),
                PermissionRule.get("/api/auth/jwt/tokens/{tokenId}", PermissionCodes.SECURITY_JWTTOKENS_READ)
        );
    }

    /** 规则 + 预编译路径模式 */
    private record RuleEntry(PermissionRule rule, PathPattern pattern) {
    }
}
