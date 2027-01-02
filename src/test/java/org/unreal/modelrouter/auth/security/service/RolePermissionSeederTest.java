package org.unreal.modelrouter.auth.security.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.auth.security.permission.PermissionCodes;
import org.unreal.modelrouter.auth.security.permission.PermissionRule;
import org.unreal.modelrouter.auth.security.permission.PermissionRuleRegistry;
import org.unreal.modelrouter.persistence.jpa.entity.RolePermissionEntity;
import org.unreal.modelrouter.persistence.jpa.repository.RolePermissionRepository;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RolePermissionSeeder 单元测试（v2.9.8 RBAC Phase 2 / #144 增量收敛）
 *
 * <p>覆盖：表空播种 4 角色模板（数量与排除项）；表非空时的增量收敛契约——
 * 只补种「规则所需 ∩ 模板」的缺失码、不删不改既有行、手工定制角色整角色跳过、
 * 库中一行都没有的内置角色按模板首次播种（#1174）、
 * 幂等、不补种不被任何规则需要的装饰性权限码。</p>
 *
 * <p>被测对象是真实 {@link RolePermissionSeeder} + 真实 {@link PermissionRuleRegistry}
 * + 真实 {@link RolePermissionService} + 手写内存仓库（{@link InMemoryRolePermissionRepository}），
 * 不使用 Mockito。</p>
 *
 * @author JAiRouter Team
 * @since 2.9.8
 */
@DisplayName("RolePermissionSeeder 测试")
class RolePermissionSeederTest {

    private InMemoryRolePermissionRepository repository;
    private RolePermissionRepository rolePermissionRepository;
    private RolePermissionService rolePermissionService;
    private RolePermissionSeeder seeder;

    @BeforeEach
    void setUp() {
        repository = InMemoryRolePermissionRepository.create();
        rolePermissionRepository = repository.proxy();
        rolePermissionService = new RolePermissionService(rolePermissionRepository);
        seeder = new RolePermissionSeeder(rolePermissionRepository, new PermissionRuleRegistry(),
                rolePermissionService);
    }

    @Nested
    @DisplayName("表空播种")
    class SeedWhenEmptyTests {

        @Test
        @DisplayName("表空时种入 7 个角色模板，权限码数量正确")
        void seedsSixRoleTemplatesWithCorrectCounts() {
            seeder.seedIfEmpty();

            Map<String, Long> counts = repository.rows().stream().collect(Collectors.groupingBy(
                    RolePermissionEntity::getRoleName, Collectors.counting()));

            assertEquals(Set.of("ADMIN", "OPERATOR", "USER", "VIEWER", "AUDITOR", "SLA_READONLY", "SLA_OPERATOR"),
                    counts.keySet());
            assertEquals(PermissionCodes.ALL_PERMISSION_CODES.size(), counts.get("ADMIN").intValue());
            // R2-P1-03: + monitoring:exceptions:read/write；#116: + monitoring:config:write, security:audit:write
            // 45 = 44 + monitoring:slowquery:write（#468 新增；OPERATOR 的规则是「所有 :read/:write 码」，
            // 所以新写码会自动进运维角色——与 #454 的 monitoring:metrics:write 同一分工：
            // 运维能重置慢查询统计 / 注册指标，USER/VIEWER 不能）
            // #567（B11）：OPERATOR / USER 都持 lb:config:write ⇒ 必须补 lb:config:read，故 45+1 / 28+1；
            // VIEWER 仍是 27：它是「所有 :read」，但 #567 的 8 个管理面 read 只发给持有对应 manage 的角色，
            // 只读角色不凭空扩权（见 RolePermissionSeeder.MANAGE_PAIRED_READ_CODES）
            // v3.8.6：新增 config:ratelimit:read/write（限流运行时配置）⇒ OPERATOR +2、USER +1（只读）、VIEWER +1
            // v3.8.6：新增 config:cluster:read/write（集群设置）⇒ OPERATOR +2、USER +1、VIEWER +1
            // v3.8.8：新增 monitoring:console:read（管理操作页）⇒ OPERATOR +1、USER +1、VIEWER +1
            // 调用历史双码：callhistory:read 由「全部 :read」规则自动进 OPERATOR（+1 ⇒ 54），
            // callhistory:full-content 只授 ADMIN；VIEWER 保留全局 callhistory:read（用户令：不要移除）⇒ 32
            // #1173：monitoring:config:read 与 write 配对（MANAGE_PAIRED_READ_TO_WRITE）⇒
            // OPERATOR 持 write 故保留 read（+1 ⇒ 55），VIEWER 不持写码故被排除 ⇒ 仍 31
            // #1305：security:audit:write 从运维默认集移除（审计写入/造数端点不给运维）⇒ 55-1 = 54
            // v3.13 B1（#2159）：新增 monitoring:businessmetrics:read（OPERATOR 自动吸收 :read，+1 ⇒ 59）
            // 与 monitoring:businessmetrics:self:read（含 :self:，OPERATOR/VIEWER 排除）
            // v3.13 A1（#2163）：新增 monitoring:alertrules:read/:write（都是 :read/:write，OPERATOR +2 ⇒ 61）
            // v3.13.1 R（#2180）：新增 monitoring:rejectionstats:read（:read，OPERATOR 自动吸收，+1 ⇒ 62）
            // 与 monitoring:rejectionstats:self:read（含 :self:，OPERATOR/VIEWER 排除）
            assertEquals(62L, counts.get("OPERATOR"));
            // 2026-11-20：USER 模板按「控制台里有入口的码」收窄，34 ⇒ 9。
            // 原先持有的 config:*:read 与全局观测码在信息架构治理后已无任何页面可用，
            // 留着只会让权限管理页显示一串用不上的条目（用户裁定：收窄码表与菜单一致）。
            // v3.13 B1（#2159）：USER 显式加业务指标本人读码（9 ⇒ 10）。
            // v3.13.1 R（#2180）：USER 显式加限流拒绝统计本人读码（10 ⇒ 11）。
            assertEquals(11L, counts.get("USER"));
            // #2159：monitoring:businessmetrics:read 为全局 :read，VIEWER 自动吸收 +1 ⇒ 35
            // v3.13 A1（#2163）：monitoring:alertrules:read 为全局 :read，VIEWER 自动吸收 +1 ⇒ 36
            // v3.13.1 R（#2180）：monitoring:rejectionstats:read 为全局 :read，VIEWER 自动吸收 +1 ⇒ 37
            assertEquals(37L, counts.get("VIEWER"));
            // #1174：系统里第一组「不是人」的角色模板。SLA_READONLY = 35 个只读码（不含
            // callhistory:full-content、security:*:manage、system:*）；SLA_OPERATOR 再加 18 个
            // 控制面写码（config 15 个 write + lb:config:write + tracing:config:manage +
            // monitoring:config:write）⇒ 53。两者都不含 system:sla:manage，避免巡检账号自己
            // 给自己续凭据。
            // #1183：AUDITOR 给第三方审计用，最小三码；任何加码都要单独评审
            assertEquals(3L, counts.get("AUDITOR"));
            assertEquals(37L, counts.get("SLA_READONLY"));
            assertEquals(57L, counts.get("SLA_OPERATOR"));
        }

        @Test
        @DisplayName("ADMIN 模板等于全量权限码")
        void adminTemplateEqualsAllCodes() {
            assertEquals(PermissionCodes.ALL_PERMISSION_CODES,
                    RolePermissionSeeder.DEFAULT_ROLE_TEMPLATES.get("ADMIN"));
        }

        @Test
        @DisplayName("OPERATOR 排除 system:* / security:*:manage / actuator:*，包含 security:audit:read")
        void operatorExcludesSystemSecurityManageActuator() {
            List<String> codes = codesOf("OPERATOR");

            assertTrue(codes.contains(PermissionCodes.CONFIG_SERVICES_READ));
            assertTrue(codes.contains(PermissionCodes.CONFIG_SERVICES_WRITE));
            assertTrue(codes.contains(PermissionCodes.LB_CONFIG_WRITE));
            assertTrue(codes.contains(PermissionCodes.LB_CONFIG_READ),
                    "#567/B11：OPERATOR 持 lb:config:write，必须同时持 lb:config:read");
            assertTrue(codes.contains(PermissionCodes.SECURITY_AUDIT_READ));
            assertFalse(codes.contains(PermissionCodes.SYSTEM_ACCOUNTS_MANAGE));
            assertFalse(codes.contains(PermissionCodes.SYSTEM_PERMISSIONS_MANAGE));
            assertFalse(codes.contains(PermissionCodes.SECURITY_APIKEYS_MANAGE));
            assertFalse(codes.contains(PermissionCodes.SECURITY_JWTTOKENS_MANAGE));
            assertFalse(codes.contains(PermissionCodes.SECURITY_BLACKLIST_MANAGE));
            assertFalse(codes.stream().anyMatch(c -> c.startsWith("actuator:")),
                    "#1510：/actuator/** 只认 ROLE_ADMIN，不进权限码分配");
            assertTrue(codes.contains(PermissionCodes.CALLHISTORY_READ),
                    "调用历史双码：operator（运维）应能看记录元数据与摘要");
            assertFalse(codes.contains(PermissionCodes.CALLHISTORY_FULL_CONTENT),
                    "调用历史双码：正文解密只授 ADMIN");
            assertFalse(codes.contains(PermissionCodes.TRACING_CONFIG_MANAGE));
            assertFalse(codes.contains(PermissionCodes.AI_PLAYGROUND_USE));
            assertTrue(codes.contains(PermissionCodes.MONITORING_CONFIG_READ),
                    "#1173：运维要能打开监控配置页并看应急操作的影响面");
            assertTrue(codes.contains(PermissionCodes.MONITORING_CONFIG_WRITE),
                    "#1173：运维同时持写码（读写都授，读码不单独扩权）");
            assertTrue(codes.contains(PermissionCodes.MONITORING_ALERTRULES_READ),
                    "#2163：运维持告警规则读码");
            assertTrue(codes.contains(PermissionCodes.MONITORING_ALERTRULES_WRITE),
                    "#2163：运维持告警规则写码");
            assertTrue(codes.contains(PermissionCodes.MONITORING_REJECTIONSTATS_READ),
                    "#2180：运维持限流拒绝统计读码");
            assertFalse(codes.contains(PermissionCodes.MONITORING_REJECTIONSTATS_SELF_READ),
                    "#2180：self 码只给 USER，运维持全局读码");
        }

        @Test
        @DisplayName("USER 模板 = 11 个「有控制台入口」的码（2026-11-20 收窄；#2159 加业务指标本人读；#2180 加限流拒绝统计本人读）")
        void userTemplateMatchesSpec() {
            // USER 在菜单里能看到 15 项：我的用量 / 调用记录 / 慢请求 / 链路 / 异常 / 用量 /
            // 负载均衡监控 / 限流监控 / 熔断监控 / 5 个试验场 / 客户端接入指南。v3.13 B1（#2159）
            // 另给 USER 业务指标本人读码（数据层按 userId + 本人创建的 API Key 过滤）。
            List<String> codes = codesOf("USER");
            assertEquals(Set.of(
                    PermissionCodes.CALLHISTORY_SELF_READ,
                    PermissionCodes.MONITORING_SLOWQUERY_READ,
                    PermissionCodes.TRACING_SEARCH_READ,
                    PermissionCodes.MONITORING_EXCEPTIONS_SELF_READ,
                    PermissionCodes.MONITORING_TOKENUSAGE_SELF_READ,
                    PermissionCodes.MONITORING_BUSINESSMETRICS_SELF_READ,
                    PermissionCodes.MONITORING_REJECTIONSTATS_SELF_READ,
                    PermissionCodes.LB_MONITORING_READ,
                    PermissionCodes.RL_MONITORING_READ,
                    PermissionCodes.CB_MONITORING_READ,
                    PermissionCodes.AI_PLAYGROUND_USE), new HashSet<>(codes),
                    "USER 模板应与控制台入口一一对应");

            assertFalse(codes.contains(PermissionCodes.CALLHISTORY_READ),
                    "#1183：持本人读码时不发全局调用记录读码");
            assertFalse(codes.contains(PermissionCodes.MONITORING_TOKENUSAGE_READ),
                    "#1185：持本人读码时不发全局 Token 用量读码");
            assertFalse(codes.contains(PermissionCodes.MONITORING_EXCEPTIONS_READ),
                    "#1189：异常带上归属后 USER 仍不发全局读码");
            assertFalse(codes.contains(PermissionCodes.OVERVIEW_DASHBOARD_READ),
                    "首页 /dashboard/mine 走 callhistory:self:read，不需要概览全局码");
            assertEquals(0, codes.stream().filter(c -> c.startsWith("config:")).count(),
                    "配置类码对 USER 没有入口，不应发放");
        }

        @Test
        @DisplayName("VIEWER 仅含 :read 权限码（37 个），排除 view/write/manage/use")
        void viewerContainsOnlyReadCodes() {
            List<String> codes = codesOf("VIEWER");

            assertEquals(37, codes.size());
            assertTrue(codes.stream().allMatch(code -> code.endsWith(":read")));
            assertTrue(codes.contains(PermissionCodes.SECURITY_AUDIT_READ));
            assertTrue(codes.contains(PermissionCodes.CALLHISTORY_READ),
                    "用户令（m10072）：全局 callhistory:read 不要移除，VIEWER 保留记录读面");
            assertFalse(codes.contains(PermissionCodes.CALLHISTORY_FULL_CONTENT));
            assertFalse(codes.contains(PermissionCodes.LB_CONFIG_WRITE));
            assertFalse(codes.contains(PermissionCodes.AI_PLAYGROUND_USE));
            assertFalse(codes.contains(PermissionCodes.TRACING_CONFIG_MANAGE));
            // #567/B11 反向：只读角色不持任何写/管理码 ⇒ 也不发管理面的 read 码
            for (String managePairedRead : MANAGE_PAIRED_READ_CODES) {
                assertFalse(codes.contains(managePairedRead),
                        "VIEWER 不持写码，不应获得管理面读码: " + managePairedRead);
            }
        }
    }

    /**
     * #567 / B11 权限语义不变式（不变量级断言，防止后续加码时被无声打破）
     */
    @Nested
    @DisplayName("#567 权限语义不变式（B11）")
    class PermissionSemanticsInvariantTests {

        @Test
        @DisplayName("任何模板只要持有 :write / :manage，就必须同时持有配对的 :read")
        void writeOrManageCodeImpliesPairedReadCode() {
            List<String> violations = new ArrayList<>();
            for (Map.Entry<String, List<String>> entry : RolePermissionSeeder.DEFAULT_ROLE_TEMPLATES.entrySet()) {
                Set<String> held = new LinkedHashSet<>(entry.getValue());
                for (String code : held) {
                    String readCode = pairedReadCodeOf(code);
                    if (readCode == null || !PermissionCodes.ALL_PERMISSION_CODES.contains(readCode)) {
                        continue;
                    }
                    if (!held.contains(readCode)) {
                        violations.add(entry.getKey() + " 持有 " + code + " 却缺少 " + readCode);
                    }
                }
            }
            assertTrue(violations.isEmpty(), "#567/B11 不变式被打破（持写码者必须持读码）: " + violations);
        }

        @Test
        @DisplayName("8 个新 read 码的增量授权矩阵：只补给已持对应写/管理码的角色")
        void newReadCodesGrantedOnlyWhereWriteCodeHeld() {
            Map<String, Set<String>> expected = Map.of(
                    "ADMIN", Set.copyOf(MANAGE_PAIRED_READ_CODES),
                    "OPERATOR", Set.of(PermissionCodes.LB_CONFIG_READ),
                    // 2026-11-20：USER 模板收窄，lb:config:read / write 都已移除
                    "USER", Set.of(),
                    "VIEWER", Set.of(),
                    "AUDITOR", Set.of(),
                    // #1174：SLA 模板是「巡检面」，只读角色需要看负载均衡策略、链路配置与监控
                    // 配置（这三个 read 的配对写码分别由 SLA_OPERATOR 的 lb:config:write /
                    // tracing:config:manage / monitoring:config:write 覆盖），但都不持有
                    // security:*:manage / system:*:manage —— 巡检账号不该能签发密钥或改账号。
                    "SLA_READONLY", Set.of(PermissionCodes.LB_CONFIG_READ,
                            PermissionCodes.TRACING_CONFIG_READ, PermissionCodes.MONITORING_CONFIG_READ),
                    "SLA_OPERATOR", Set.of(PermissionCodes.LB_CONFIG_READ,
                            PermissionCodes.TRACING_CONFIG_READ, PermissionCodes.MONITORING_CONFIG_READ));

            Map<String, List<String>> templates = RolePermissionSeeder.DEFAULT_ROLE_TEMPLATES;
            assertEquals(expected.keySet(), templates.keySet());
            for (Map.Entry<String, Set<String>> entry : expected.entrySet()) {
                List<String> template = templates.get(entry.getKey());
                for (String code : MANAGE_PAIRED_READ_CODES) {
                    assertEquals(entry.getValue().contains(code), template.contains(code),
                            entry.getKey() + " 对 " + code + " 的授权与预期矩阵不符");
                }
            }
        }
    }

    @Nested
    @DisplayName("#1305 审计写入码不得进入运维默认集")
    class AuditWriteCodeExcludedFromOperatorTests {

        @Test
        @DisplayName("OPERATOR 模板不含 security:audit:write，仍含 security:audit:read")
        void operatorTemplateExcludesAuditWrite() {
            List<String> template = RolePermissionSeeder.DEFAULT_ROLE_TEMPLATES.get("OPERATOR");
            assertFalse(template.contains(PermissionCodes.SECURITY_AUDIT_WRITE),
                    "#1305：审计写入/造数端点（events/batch、test-data/generate）的写码不得进入运维默认集");
            assertTrue(template.contains(PermissionCodes.SECURITY_AUDIT_READ),
                    "运维仍需读审计（security:audit:read 保留）");
        }

        @Test
        @DisplayName("表空播种：落库后 OPERATOR 不持 security:audit:write，ADMIN 不受影响")
        void seededRowsExcludeAuditWriteForOperator() {
            seeder.seedIfEmpty();

            assertFalse(repository.codesOf("OPERATOR").contains(PermissionCodes.SECURITY_AUDIT_WRITE),
                    "#1305：播种后 OPERATOR 不得持有审计写入码");
            assertTrue(repository.codesOf("ADMIN").contains(PermissionCodes.SECURITY_AUDIT_WRITE),
                    "ADMIN 是全量码模板，不受本次收窄影响");
        }

        @Test
        @DisplayName("存量库 OPERATOR 已持有 security:audit:write 时，收敛会回收它（#1185 契约）")
        void legacyOperatorAuditWriteIsReclaimed() {
            repository.seed("OPERATOR",
                    PermissionCodes.SECURITY_AUDIT_READ,
                    PermissionCodes.SECURITY_AUDIT_WRITE,
                    PermissionCodes.CONFIG_SERVICES_READ);

            seeder.seedIfEmpty();

            Set<String> operator = repository.codesOf("OPERATOR");
            assertFalse(operator.contains(PermissionCodes.SECURITY_AUDIT_WRITE),
                    "#1305：存量发放的审计写入码必须被回收，否则升级后的运维仍能写审计");
            assertTrue(operator.contains(PermissionCodes.SECURITY_AUDIT_READ),
                    "审计读码保留");
            assertTrue(operator.contains(PermissionCodes.CONFIG_SERVICES_READ),
                    "撤销清单之外的码不受影响");
        }
    }

    @Nested
    @DisplayName("非空增量收敛（#144）")
    class ReconcileWhenNotEmptyTests {

        @Test
        @DisplayName("角色为模板的陈旧子集时，只补种规则所需且缺失的权限码，既有行不删不改")
        void staleSubsetBackfillsOnlyMissingRuleRequiredCodes() {
            // OPERATOR 旧部署快照：只持有 2 个早期码（均为模板子集）
            repository.seed("OPERATOR", PermissionCodes.CONFIG_SERVICES_READ, PermissionCodes.CONFIG_SERVICES_WRITE);
            repository.seed("USER", PermissionCodes.CALLHISTORY_SELF_READ);
            // #1174 后「库里一行都没有的角色」会按模板首次播种，为了让本用例只考察
            // 「陈旧子集的增量补种」，其余内置角色先各持一个所有模板共有的基线码。
            seedBaselineForRoles("ADMIN", "VIEWER", "SLA_READONLY", "SLA_OPERATOR");
            Map<String, Long> idsBefore = repository.idByKey();

            seeder.seedIfEmpty();

            Set<String> insertedKeys = repository.insertedKeys();
            // 既有行必须原样保留（同 id、同 (role,code)，未被删除/更新）
            for (Map.Entry<String, Long> entry : idsBefore.entrySet()) {
                assertEquals(entry.getValue(), repository.idByKey().get(entry.getKey()),
                        "既有行 " + entry.getKey() + " 不得被删除或修改");
            }
            assertEquals(idsBefore.size() + insertedKeys.size(), repository.rows().size(),
                    "只允许新增，不允许删改");

            // 补种的必须是「规则需要 ∩ 该角色模板」且原先缺失的码
            Set<String> required = requiredByRealRules();
            for (String key : insertedKeys) {
                String role = key.substring(0, key.indexOf('|'));
                String code = key.substring(key.indexOf('|') + 1);
                Set<String> template = new LinkedHashSet<>(
                        RolePermissionSeeder.DEFAULT_ROLE_TEMPLATES.get(role));
                assertTrue(template.contains(code), "补种码必须在 " + role + " 模板内: " + code);
                assertTrue(required.contains(code), "补种码必须被某条规则需要: " + code);
                assertFalse(idsBefore.containsKey(key), "不得重复插入既有码: " + key);
            }
            // 真实缺口（issue #144 实测）必须被补上
            Set<String> operatorCodes = repository.codesOf("OPERATOR");
            assertTrue(operatorCodes.contains(PermissionCodes.CONFIG_CACHE_READ));
            assertTrue(operatorCodes.contains(PermissionCodes.CONFIG_CACHE_WRITE));
            assertTrue(operatorCodes.contains(PermissionCodes.CONFIG_QUOTA_READ));
            assertTrue(operatorCodes.contains(PermissionCodes.MONITORING_QUOTA_READ));
            assertTrue(operatorCodes.contains(PermissionCodes.MONITORING_EXCEPTIONS_READ));
            assertTrue(operatorCodes.contains(PermissionCodes.MONITORING_EXCEPTIONS_WRITE));
            assertTrue(operatorCodes.contains(PermissionCodes.MONITORING_CONFIG_WRITE));
            // #1305：security:audit:write 已从 OPERATOR 模板移除，补种不会、也不得把它种进去
            assertFalse(operatorCodes.contains(PermissionCodes.SECURITY_AUDIT_WRITE),
                    "#1305：审计写入码不得进入运维默认集");
            // USER 的模板内规则所需码也应补齐（收窄后取模板内的慢查询读码）
            assertTrue(repository.codesOf("USER").contains(PermissionCodes.MONITORING_SLOWQUERY_READ));
        }

        @Test
        @DisplayName("存量库 USER 仍持有已撤销的全局码时，收敛会把它们回收（#1185）")
        void revokedGlobalCodesAreReclaimed() {
            repository.seed("USER",
                    PermissionCodes.MONITORING_TOKENUSAGE_READ,
                    PermissionCodes.MONITORING_EXCEPTIONS_READ,
                    PermissionCodes.CONFIG_CACHE_READ);

            seeder.seedIfEmpty();

            Set<String> user = repository.codesOf("USER");
            assertFalse(user.contains(PermissionCodes.MONITORING_TOKENUSAGE_READ),
                    "#1185：全局 Token 用量读码必须被回收，否则 USER 仍看得到全平台用量");
            assertFalse(user.contains(PermissionCodes.MONITORING_EXCEPTIONS_READ),
                    "#1185：异常读码必须被回收（该模块无归属字段，无法按本人过滤）");
            assertTrue(user.contains(PermissionCodes.MONITORING_TOKENUSAGE_SELF_READ),
                    "回收后应按新模板补上本人读码");
            assertTrue(user.contains(PermissionCodes.MONITORING_EXCEPTIONS_SELF_READ),
                    "#1189：异常本人读码随模板补种");
            assertFalse(user.contains(PermissionCodes.CONFIG_CACHE_READ),
                    "2026-11-20：config:cache:read 对 USER 已无入口，一并回收");
            assertTrue(user.contains(PermissionCodes.CALLHISTORY_SELF_READ), "模板内既有码不受影响");
        }

        @Test
        @DisplayName("回收只针对撤销清单里的角色与码，手工定制码与其他角色不动")
        void revocationIsNarrowlyScoped() {
            repository.seed("USER", PermissionCodes.MONITORING_TOKENUSAGE_READ);
            repository.seed("OPERATOR", PermissionCodes.MONITORING_EXCEPTIONS_READ,
                    PermissionCodes.SECURITY_AUDIT_WRITE);

            seeder.seedIfEmpty();

            Set<String> user = repository.codesOf("USER");
            assertFalse(user.contains(PermissionCodes.MONITORING_TOKENUSAGE_READ));
            assertTrue(repository.codesOf("OPERATOR").contains(PermissionCodes.MONITORING_EXCEPTIONS_READ),
                    "OPERATOR 的撤销清单只有 security:audit:write，其异常读码（模板内）不得被回收");
            // #1305：存量库已发放给运维的审计写入码必须被回收（仅该码，其余不动）
            assertFalse(repository.codesOf("OPERATOR").contains(PermissionCodes.SECURITY_AUDIT_WRITE),
                    "#1305：存量库 OPERATOR 的 security:audit:write 必须被回收");
        }

        @Test
        @DisplayName("手工定制角色持有的普通撤销码不被自动回收（#1809）")
        void customizedRoleKeepsRetiredCodes() {
            repository.seed("USER", PermissionCodes.CONFIG_PRICING_READ, "custom:user:extra");

            seeder.seedIfEmpty();

            Set<String> user = repository.codesOf("USER");
            assertTrue(user.contains(PermissionCodes.CONFIG_PRICING_READ),
                    "#1809：定制角色的已撤销码不得被无条件删除");
            assertTrue(user.contains("custom:user:extra"), "手工定制码必须保留");
        }

        @Test
        @DisplayName("安全敏感撤销码即使角色被手工定制也强制回收（#1305 不回归）")
        void mandatoryRetiredCodeIsRevokedOnCustomizedRole() {
            repository.seed("OPERATOR", PermissionCodes.SECURITY_AUDIT_WRITE, "custom:ops:extra");

            seeder.seedIfEmpty();

            Set<String> operator = repository.codesOf("OPERATOR");
            assertFalse(operator.contains(PermissionCodes.SECURITY_AUDIT_WRITE),
                    "#1305：审计写入码无论是否定制都必须回收");
            assertTrue(operator.contains("custom:ops:extra"), "其余手工定制码不随之删除");
        }

        @Test
        @DisplayName("角色持有模板外权限码（手工定制）时，该角色完全不被触碰")
        void customizedRoleIsLeftUntouched() {
            repository.seed("OPERATOR",
                    PermissionCodes.CONFIG_SERVICES_READ,
                    "custom:hand:rolled");
            Set<String> before = repository.codesOf("OPERATOR");

            seeder.seedIfEmpty();

            assertEquals(before, repository.codesOf("OPERATOR"),
                    "手工定制角色的权限集合必须原样保留");
            assertTrue(repository.insertedKeys().stream()
                            .noneMatch(key -> key.startsWith("OPERATOR|")),
                    "手工定制角色不得插入任何行");
            assertTrue(repository.rows().stream()
                    .noneMatch(row -> "OPERATOR".equals(row.getRoleName())
                            && !before.contains(row.getPermissionCode())),
                    "OPERATOR 不得出现新行");
        }

        @Test
        @DisplayName("模板外权限码导致整角色跳过：即使同时缺失规则所需码也不补")
        void customizedRoleSkipsEvenWhenRuleCodesMissing() {
            repository.seed("OPERATOR", "custom:hand:rolled");

            seeder.seedIfEmpty();

            assertTrue(repository.codesOf("OPERATOR").equals(Set.of("custom:hand:rolled")),
                    "只持有模板外码的角色必须保持原样，不得补齐规则所需码");
        }

        @Test
        @DisplayName("重复收敛幂等：第二次执行不再插入任何行")
        void reconcileIsIdempotent() {
            repository.seed("OPERATOR", PermissionCodes.CONFIG_SERVICES_READ);

            seeder.seedIfEmpty();
            int afterFirst = repository.rows().size();
            int batchesAfterFirst = repository.saveAllBatches();
            assertTrue(afterFirst > 1, "首次收敛应补种缺失码");

            seeder.seedIfEmpty();

            assertEquals(afterFirst, repository.rows().size(), "第二次收敛不得新增行");
            assertEquals(batchesAfterFirst, repository.saveAllBatches(),
                    "第二次收敛不应再调用 saveAll");
        }

        @Test
        @DisplayName("模板内但不被任何规则需要的装饰性权限码，不得被补种")
        void decorativeTemplateCodeNotBackfilled() {
            Set<String> required = requiredByRealRules();
            List<String> userTemplate = RolePermissionSeeder.DEFAULT_ROLE_TEMPLATES.get("USER");
            List<String> decorative = userTemplate.stream()
                    .filter(code -> !required.contains(code))
                    .collect(Collectors.toList());
            assertFalse(decorative.isEmpty(), "前置条件：USER 模板存在不被任何规则需要的装饰性码");

            // 只保留一个模板内码，使装饰性码和规则所需码都处于缺失状态
            repository.seed("USER", PermissionCodes.CALLHISTORY_SELF_READ);
            seedBaselineForRoles("ADMIN", "OPERATOR", "VIEWER", "SLA_READONLY", "SLA_OPERATOR");

            seeder.seedIfEmpty();

            Set<String> inserted = repository.insertedCodes();
            for (String code : decorative) {
                assertFalse(repository.codesOf("USER").contains(code),
                        "装饰性权限码不得被补种: " + code);
            }
            // 对照：规则所需且模板内的缺失码必须被补种
            Set<String> userTemplateSet = new LinkedHashSet<>(userTemplate);
            List<String> expected = userTemplate.stream()
                    .filter(required::contains)
                    .filter(code -> !code.equals(PermissionCodes.CALLHISTORY_SELF_READ))
                    .collect(Collectors.toList());
            for (String code : expected) {
                assertTrue(repository.codesOf("USER").contains(code),
                        "规则所需的模板内码必须被补种: " + code);
            }
            assertTrue(userTemplateSet.containsAll(repository.codesOf("USER")));
            assertFalse(inserted.contains(PermissionCodes.AI_PLAYGROUND_USE));
            assertFalse(inserted.contains(PermissionCodes.CB_HISTORY_READ));
        }

        @Test
        @DisplayName("库里一行都没有的角色按模板首次播种（新增内置角色对存量库生效）")
        void roleWithNoRowsIsSeededFromTemplate() {
            // #1174：存量库中不存在新内置角色（SLA_READONLY / SLA_OPERATOR）的行时，
            // 只跳过会让该角色权限集合为空 —— 登录成功但处处 403。故改为按模板播种。
            repository.seed("OPERATOR", PermissionCodes.CONFIG_SERVICES_READ);

            seeder.seedIfEmpty();

            assertTrue(repository.codesOf("USER").contains(PermissionCodes.CALLHISTORY_SELF_READ),
                    "无行角色应按模板播种完整权限集合");
            assertTrue(repository.rows().stream()
                            .anyMatch(row -> "SLA_READONLY".equals(row.getRoleName())),
                    "新增内置角色必须对存量库生效");
            assertTrue(repository.codesOf("SLA_OPERATOR").contains(PermissionCodes.CONFIG_RULES_WRITE),
                    "SLA_OPERATOR 应含配置写码");
            // 既有角色的行不被删改（OPERATOR 仍持有 seed 进去的那条；补种只增不删）
            assertTrue(repository.codesOf("OPERATOR").contains(PermissionCodes.CONFIG_SERVICES_READ),
                    "既有角色的原有行不得被删除");
        }

        @Test
        @DisplayName("收敛写入后权限缓存失效：启动窗口内已查询过的角色能读到新码")
        void invalidateCacheAfterReconcile() {
            repository.seed("OPERATOR", PermissionCodes.CONFIG_SERVICES_READ);
            // 先查询一次，把「陈旧子集」写入 Caffeine 缓存
            List<String> cached = rolePermissionService.getPermissionCodesForRoles(List.of("OPERATOR"));
            assertEquals(List.of(PermissionCodes.CONFIG_SERVICES_READ), cached);

            seeder.seedIfEmpty();

            List<String> refreshed = rolePermissionService.getPermissionCodesForRoles(List.of("OPERATOR"));
            assertTrue(refreshed.contains(PermissionCodes.CONFIG_CACHE_READ),
                    "补种后必须通过缓存失效读到新权限码，而不是 5 分钟内的陈旧缓存");
            // #1305：security:audit:write 已从 OPERATOR 模板移除，刷新后的集合同样不得含它
            assertFalse(refreshed.contains(PermissionCodes.SECURITY_AUDIT_WRITE),
                    "#1305：审计写入码不得进入运维默认集");
        }
    }

    /**
     * 给若干内置角色各播一条所有模板共有的基线码（overview:dashboard:read）。
     *
     * <p>#1174 之后「库中一行都没有的内置角色」会按模板整表播种；旧用例只 seed 一两个角色时，
     * 其余角色的整表播种会污染「只补规则所需」的断言。补齐前提而不是放宽断言。</p>
     */
    private void seedBaselineForRoles(String... roles) {
        for (String role : roles) {
            // 2026-11-20：USER 模板收窄后不再含 overview:dashboard:read，基线码改取各模板首码
            List<String> template = RolePermissionSeeder.DEFAULT_ROLE_TEMPLATES.get(role);
            assertFalse(template.isEmpty(), role + " 模板不应为空");
            repository.seed(role, template.get(0));
        }
    }

    /**
     * #567 新增的 8 个「管理面 read」码。
     * {@code RolePermissionSeeder.MANAGE_PAIRED_READ_CODES} 是私有的，测试内复制一份（集合内容由下面两条
     * 不变式测试与 {@link PermissionCodes} 双向约束，不会无声漂移）。
     */
    private static final Set<String> MANAGE_PAIRED_READ_CODES = Set.of(
            PermissionCodes.LB_CONFIG_READ,
            PermissionCodes.TRACING_CONFIG_READ,
            PermissionCodes.SECURITY_APIKEYS_READ,
            PermissionCodes.SECURITY_JWTTOKENS_READ,
            PermissionCodes.SECURITY_BLACKLIST_READ,
            PermissionCodes.SECURITY_SANITIZATION_READ,
            PermissionCodes.SYSTEM_ACCOUNTS_READ,
            PermissionCodes.SYSTEM_PERMISSIONS_READ);

    /**
     * 若 {@code code} 形如 {@code x:write} / {@code x:manage} 且存在配对的 {@code x:read}，返回该 read 码；
     * 否则返回 {@code null}（例：{@code callhistory:full-content} 没有配对 read 码）。
     */
    private static String pairedReadCodeOf(final String code) {
        String suffix;
        if (code.endsWith(":write")) {
            suffix = ":write";
        } else if (code.endsWith(":manage")) {
            suffix = ":manage";
        } else {
            return null;
        }
        return code.substring(0, code.length() - suffix.length()) + ":read";
    }

    private Set<String> requiredByRealRules() {
        return new PermissionRuleRegistry().getRules().stream()
                .flatMap(rule -> rule.permissionCodes().stream())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private List<String> codesOf(final String role) {
        seeder.seedIfEmpty();
        return new ArrayList<>(repository.codesOf(role));
    }

    private static List<String> configReadCodes() {
        return PermissionCodes.ALL_PERMISSION_CODES.stream()
                .filter(code -> code.startsWith("config:") && code.endsWith(":read"))
                .collect(Collectors.toList());
    }

    /**
     * USER 口径里「所有 monitoring:*:read」的集合。
     *
     * <p>#1173 起要排除 {@code monitoring:config:read}：它守的是监控配置页与应急操作影响面，
     * 属于运维面（与 {@link #MANAGE_PAIRED_READ_CODES} 同一条反方向规则 —— 不持写码的角色
     * 不凭空拿管理面读码）。不排除的话，USER 会被要求持有它，页面门槛又按它过滤，
     * 等于把「监控配置」露出给普通用户。</p>
     */
    private static List<String> monitoringReadCodes() {
        return PermissionCodes.ALL_PERMISSION_CODES.stream()
                .filter(code -> code.startsWith("monitoring:") && code.endsWith(":read"))
                .filter(code -> !PermissionCodes.MONITORING_CONFIG_READ.equals(code))
                // #1183：本人读码（tokenusage/exceptions:self:read）零权限面给 USER 的替代，不参与全局读断言
                .filter(code -> !code.contains(":self:"))
                // #1183：tokenusage / exceptions 的全局读码对 USER 收窄成「本人读」，
                // 其它 monitoring 读码仍是全局的，所以这两个不能进「USER 必须持有」的期望
                .filter(code -> !PermissionCodes.MONITORING_TOKENUSAGE_READ.equals(code))
                .filter(code -> !PermissionCodes.MONITORING_EXCEPTIONS_READ.equals(code))
                .collect(Collectors.toList());
    }

    /**
     * 手写内存角色-权限仓库（真实现，不用 Mockito）。
     * 动态代理实现 {@link RolePermissionRepository}，避免为 JpaRepository 编写样板。
     */
    private static final class InMemoryRolePermissionRepository implements InvocationHandler {

        private final List<RolePermissionEntity> rows = new ArrayList<>();
        private final List<List<RolePermissionEntity>> saveAllBatches = new ArrayList<>();
        private long nextId = 1L;

        static InMemoryRolePermissionRepository create() {
            return new InMemoryRolePermissionRepository();
        }

        RolePermissionRepository proxy() {
            return (RolePermissionRepository) Proxy.newProxyInstance(
                    RolePermissionRepository.class.getClassLoader(),
                    new Class<?>[]{RolePermissionRepository.class},
                    this);
        }

        /** 直接写入一行（模拟历史快照），返回 (role|code) → id 以便断言不删不改。 */
        void seed(final String role, final String... codes) {
            for (String code : codes) {
                rows.add(RolePermissionEntity.builder()
                        .id(nextId++)
                        .roleName(role)
                        .permissionCode(code)
                        .build());
            }
        }

        List<RolePermissionEntity> rows() {
            return new ArrayList<>(rows);
        }

        Set<String> codesOf(final String role) {
            return rows.stream()
                    .filter(row -> role.equals(row.getRoleName()))
                    .map(RolePermissionEntity::getPermissionCode)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        }

        Map<String, Long> idByKey() {
            return rows.stream().collect(Collectors.toMap(
                    row -> row.getRoleName() + "|" + row.getPermissionCode(),
                    RolePermissionEntity::getId,
                    (a, b) -> a));
        }

        /** saveAll 新插入的 (role|code) 键快照。 */
        Set<String> insertedKeys() {
            return saveAllBatches.stream()
                    .flatMap(List::stream)
                    .map(row -> row.getRoleName() + "|" + row.getPermissionCode())
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        }

        /** saveAll 新插入的 permissionCode 快照。 */
        Set<String> insertedCodes() {
            return saveAllBatches.stream()
                    .flatMap(List::stream)
                    .map(RolePermissionEntity::getPermissionCode)
                    .collect(Collectors.toCollection(LinkedHashSet::new));
        }

        int saveAllBatches() {
            return saveAllBatches.size();
        }

        @Override
        public Object invoke(final Object proxy, final Method method, final Object[] args) {
            final String name = method.getName();
            switch (name) {
                case "toString":
                    return "InMemoryRolePermissionRepository(rows=" + rows.size() + ")";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                case "count":
                    return (long) rows.size();
                case "findByRoleName":
                    return rows.stream()
                            .filter(row -> Objects.equals(args[0], row.getRoleName()))
                            .collect(Collectors.toList());
                case "findByRoleNameIn": {
                    Collection<String> names = (Collection<String>) args[0];
                    return rows.stream()
                            .filter(row -> names.contains(row.getRoleName()))
                            .collect(Collectors.toList());
                }
                case "findAll":
                    return rows();
                case "saveAll": {
                    List<RolePermissionEntity> batch = new ArrayList<>();
                    for (Object item : (Iterable<?>) args[0]) {
                        RolePermissionEntity entity = (RolePermissionEntity) item;
                        String key = entity.getRoleName() + "|" + entity.getPermissionCode();
                        boolean duplicate = rows.stream().anyMatch(row ->
                                Objects.equals(row.getRoleName(), entity.getRoleName())
                                        && Objects.equals(row.getPermissionCode(), entity.getPermissionCode()));
                        if (duplicate) {
                            throw new IllegalStateException("唯一约束冲突: " + key);
                        }
                        if (entity.getId() == null) {
                            entity.setId(nextId++);
                        }
                        rows.add(entity);
                        batch.add(entity);
                    }
                    saveAllBatches.add(batch);
                    return batch;
                }
                case "deleteByRoleName":
                    rows.removeIf(row -> Objects.equals(args[0], row.getRoleName()));
                    return null;
                case "deleteByRoleNameAndPermissionCode": {
                    int before = rows.size();
                    rows.removeIf(row -> Objects.equals(args[0], row.getRoleName())
                            && Objects.equals(args[1], row.getPermissionCode()));
                    return (long) (before - rows.size());
                }
                default:
                    throw new UnsupportedOperationException("测试假实现未覆盖的仓库方法: " + name);
            }
        }
    }
}
