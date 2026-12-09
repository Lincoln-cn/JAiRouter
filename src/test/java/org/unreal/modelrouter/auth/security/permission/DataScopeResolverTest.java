package org.unreal.modelrouter.auth.security.permission;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * 数据范围解析的纵深防御（#1653 第 5 条）.
 *
 * <p>此前「既无全局读码也无本人读码」会被当成不受限 —— 一旦 URL 权限规则漏配，
 * 未授权角色就能读到全量数据。改为显式拒绝，且 WARN 里带主体与两个码，便于定位规则缺口。</p>
 */
class DataScopeResolverTest {

    private static final String GLOBAL = "monitoring:tokenusage:read";
    private static final String SELF = "monitoring:tokenusage:self:read";

    private final ApiKeyService apiKeyService = mock(ApiKeyService.class);
    private final DataScopeResolver resolver = new DataScopeResolver(apiKeyService);

    private static Authentication auth(String... authorities) {
        return new UsernamePasswordAuthenticationToken("alice", "n/a",
                java.util.Arrays.stream(authorities).map(SimpleGrantedAuthority::new).toList());
    }

    @Test
    @DisplayName("持全局读码：不受限")
    void globalCodeIsUnrestricted() {
        assertThat(resolver.resolve(auth(GLOBAL), GLOBAL, SELF).restricted()).isFalse();
    }

    @Test
    @DisplayName("只持本人读码：按 userId 过滤")
    void selfCodeIsRestricted() {
        final DataScope scope = resolver.resolve(auth(SELF), GLOBAL, SELF);
        assertThat(scope.restricted()).isTrue();
        assertThat(scope.userId()).isEqualTo("alice");
    }

    @Test
    @DisplayName("两个码都没有：拒绝而不是放开")
    void neitherCodeIsDenied() {
        assertThatThrownBy(() -> resolver.resolve(auth("other:code"), GLOBAL, SELF))
                .isInstanceOf(AccessDeniedException.class)
                .hasMessageContaining("缺少数据范围权限码");
    }

    @Test
    @DisplayName("ROLE_ADMIN：不受限（与 URL 规则同一口径）")
    void adminIsUnrestricted() {
        assertThat(resolver.resolve(auth("ROLE_ADMIN"), GLOBAL, SELF).restricted()).isFalse();
        assertThat(resolver.resolveWithKeys(auth("ROLE_ADMIN"), GLOBAL, SELF).block().restricted()).isFalse();
    }

    @Test
    @DisplayName("本人读路径补齐密钥集合")
    void selfPathFillsApiKeyIds() {
        final var view = new org.unreal.modelrouter.auth.security.dto.ApiKeyListVO();
        final var key = new org.unreal.modelrouter.auth.security.dto.ApiKeyVO();
        key.setKeyId("key-1");
        key.setCreatedBy("alice");
        view.setItems(List.of(key));
        org.mockito.Mockito.when(apiKeyService.getAllApiKeysVO())
                .thenReturn(reactor.core.publisher.Mono.just(view));

        final DataScope scope = resolver.resolveWithKeys(auth(SELF), GLOBAL, SELF).block();

        assertThat(scope.restricted()).isTrue();
        assertThat(scope.apiKeyIds()).containsExactly("key-1");
    }
}
