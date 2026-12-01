package org.unreal.modelrouter.monitor.callhistory;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.unreal.modelrouter.auth.security.dto.ApiKeyListVO;
import org.unreal.modelrouter.auth.security.permission.DataScope;
import org.unreal.modelrouter.auth.security.permission.DataScopeResolver;
import org.unreal.modelrouter.auth.security.permission.PermissionCodes;
import org.unreal.modelrouter.auth.security.service.ApiKeyService;
import reactor.core.publisher.Mono;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1304：{@code /api/call-history/count} 必须按数据范围计数。
 *
 * <p>真实 {@link DataScopeResolver}，mock 计数服务并捕获传入的 scope ——
 * 受限用户拿受限 scope，全局权限用户拿 unrestricted。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("#1304 调用计数数据范围")
class ApiCallHistoryCountDataScopeTest {

    @Mock
    private ApiCallHistoryService callHistoryService;

    @Mock
    private ApiKeyService apiKeyService;

    private ApiCallHistoryController controller;

    private static Authentication auth(String name, String authority) {
        return new UsernamePasswordAuthenticationToken(name, "n/a", List.of(new SimpleGrantedAuthority(authority)));
    }

    @BeforeEach
    void setUp() {
        controller = new ApiCallHistoryController(callHistoryService, null, null, new DataScopeResolver(apiKeyService));
        when(apiKeyService.getAllApiKeysVO()).thenReturn(Mono.just(new ApiKeyListVO()));
    }

    @Test
    @DisplayName("受限用户：/count 只统计自己范围内的调用")
    void countScopedForRestrictedUser() {
        when(callHistoryService.count(any())).thenReturn(1L);

        Map<String, Object> data = controller
                .count(auth("bob", PermissionCodes.CALLHISTORY_SELF_READ))
                .block().getBody().getData();

        ArgumentCaptor<DataScope> captor = ArgumentCaptor.forClass(DataScope.class);
        verify(callHistoryService).count(captor.capture());
        assertTrue(captor.getValue().restricted(), "传给 count 的 scope 不得是 unrestricted");
        assertEquals("bob", captor.getValue().userId());
        assertEquals(1L, ((Number) data.get("count")).longValue());
    }

    @Test
    @DisplayName("全局权限用户：/count 是全量")
    void countFullForUnrestrictedUser() {
        when(callHistoryService.count(any())).thenReturn(9L);

        Map<String, Object> data = controller
                .count(auth("admin", PermissionCodes.CALLHISTORY_READ))
                .block().getBody().getData();

        ArgumentCaptor<DataScope> captor = ArgumentCaptor.forClass(DataScope.class);
        verify(callHistoryService).count(captor.capture());
        assertFalse(captor.getValue().restricted(), "全局权限用户应拿 unrestricted scope");
        assertEquals(9L, ((Number) data.get("count")).longValue());
    }
}
