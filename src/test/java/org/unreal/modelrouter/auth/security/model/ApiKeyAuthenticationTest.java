package org.unreal.modelrouter.auth.security.model;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * API Key 权限展开的服务类型白名单（#1454）。
 *
 * <p>缺陷史：{@link ApiKeyAuthentication} 曾把 permissions 里的每个值直接拼成
 * {@code ROLE_<大写>}，库中出现 {@code ADMIN} 就会得到 {@code ROLE_ADMIN}。</p>
 */
@DisplayName("ApiKeyAuthentication 权限展开（#1454）")
class ApiKeyAuthenticationTest {

    private static List<String> authoritiesOf(final List<String> permissions) {
        return new ApiKeyAuthentication("key-1", "sk-1", permissions).getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .toList();
    }

    @Test
    @DisplayName("合法服务类型 → ROLE_<服务类型>")
    void validServiceTypesBecomeRoles() {
        assertEquals(List.of("ROLE_CHAT", "ROLE_EMBEDDING"), authoritiesOf(List.of("chat", "embedding")));
    }

    @Test
    @DisplayName("未登记的权限值不会产生任何 authority")
    void unknownPermissionDoesNotEscalate() {
        List<String> authorities = authoritiesOf(List.of("superuser"));
        assertTrue(authorities.isEmpty(), "未登记权限值必须被丢弃，实际: " + authorities);
    }

    @Test
    @DisplayName("admin 仍按既有口径映射为 ROLE_ADMIN")
    void adminPermissionMapsToRoleAdmin() {
        assertEquals(List.of("ROLE_ADMIN"), authoritiesOf(List.of("admin")));
    }

    @Test
    @DisplayName("混合输入保留服务类型与 admin")
    void mixedInputKeepsOnlyServiceTypes() {
        assertEquals(List.of("ROLE_CHAT", "ROLE_ADMIN"), authoritiesOf(List.of("chat", "admin", "  ")));
    }

    @Test
    @DisplayName("服务类型大小写不敏感，统一为小写枚举值")
    void serviceTypeCaseInsensitive() {
        assertEquals(List.of("ROLE_CHAT"), authoritiesOf(List.of("CHAT")));
    }

    @Test
    @DisplayName("null 与空列表 → 无 authorities")
    void nullAndEmptyGiveNoAuthorities() {
        assertTrue(authoritiesOf(null).isEmpty());
        assertTrue(authoritiesOf(List.of()).isEmpty());
    }
}
