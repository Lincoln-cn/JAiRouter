package org.unreal.modelrouter.auth.security.permission;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * URL 权限规则的顺序守卫（#1653 第 10 条）。
 *
 * <p>{@code PermissionRuleRegistry#findRule} 按登记顺序返回<b>第一条</b>匹配的规则。因此一条
 * 更宽的规则若登记在更具体的规则之前，具体规则永远不会被命中 —— 权限判定会悄悄落到宽规则的码上，
 * 而不是报错。当前登记表没有这种重叠，但后续新增规则很容易踩到。</p>
 *
 * <p>判据：为每条规则生成一个「只应命中它本身」的样例路径，再用 {@code findRule} 查回；
 * 查回的规则必须仍是它自己（按 pathPattern 比对）。若被更早的规则抢先命中，本测试即红。</p>
 */
@DisplayName("PermissionRuleRegistry 规则顺序守卫（#1653 第 10 条）")
class PermissionRuleOrderingGuardTest {

    private static final Pattern PATH_VARIABLE = Pattern.compile("\\{[^}]+}");

    @Test
    @DisplayName("每条规则用自身样例路径查询时，命中的必须是它自己（不被更早的宽规则遮蔽）")
    void rules_areNotShadowedByEarlierRules() {
        final PermissionRuleRegistry registry = new PermissionRuleRegistry();

        for (PermissionRule rule : registry.getRules()) {
            final HttpMethod method = methodOf(rule);
            final String samplePath = samplePathOf(rule.pathPattern());

            final Optional<PermissionRule> matched = registry.findRule(method, samplePath);
            assertTrue(matched.isPresent(),
                    "规则 " + rule.pathPattern() + " 的样例路径 " + samplePath + " 未命中任何规则");

            assertEquals(rule.pathPattern(), matched.get().pathPattern(),
                    "规则 " + rule.pathPattern() + "（" + method + "）被更早的规则 "
                            + matched.get().pathPattern() + " 遮蔽：样例路径 " + samplePath
                            + " 会按 " + matched.get().permissionCode() + " 判定，而不是 " + rule.permissionCode());
        }
    }

    private static HttpMethod methodOf(final PermissionRule rule) {
        final Set<HttpMethod> methods = rule.methods();
        return methods.isEmpty() ? HttpMethod.GET : methods.iterator().next();
    }

    private static String samplePathOf(final String pattern) {
        final String withoutVariables = PATH_VARIABLE.matcher(pattern).replaceAll("1");
        if (withoutVariables.endsWith("/**")) {
            return withoutVariables.substring(0, withoutVariables.length() - 3) + "/guard-probe";
        }
        return withoutVariables;
    }
}
