package org.unreal.modelrouter.router.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.router.config.TagsHeaderConfigStore;
import org.unreal.modelrouter.router.config.TagsHeaderConfigSyncService;
import org.unreal.modelrouter.router.controller.RoutingConfigController.TagsHeaderUpdateRequest;
import org.unreal.modelrouter.router.model.TagsHeaderProperties;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * RoutingConfigController 单元测试：调用方标签头准入配置（issue #1734）.
 *
 * <p>覆盖点：默认值回显、前缀更新、空串语义（＝不做命名空间隔离）、部分更新、
 * 全空请求体拒绝、空请求体拒绝；以及 #1776 的落库语义（先落库后改内存、失败回滚、
 * 成功后广播集群事件）。</p>
 */
@DisplayName("RoutingConfigController 测试")
class RoutingConfigControllerTest {

    private TagsHeaderProperties properties;
    private TagsHeaderConfigStore store;
    private TagsHeaderConfigSyncService syncService;
    private RoutingConfigController controller;

    @BeforeEach
    void setUp() {
        properties = new TagsHeaderProperties();
        store = mock(TagsHeaderConfigStore.class);
        syncService = mock(TagsHeaderConfigSyncService.class);
        when(store.save(anyBoolean(), anyString(), nullable(String.class)))
                .thenAnswer(invocation -> new TagsHeaderConfigStore.Snapshot(
                        invocation.getArgument(0), invocation.getArgument(1), 1L, invocation.getArgument(2)));
        when(store.loadOutcome()).thenReturn(new TagsHeaderConfigStore.LoadOutcome(
                Optional.empty(), TagsHeaderConfigStore.Source.DEFAULT));
        controller = new RoutingConfigController(properties, store, syncService);
    }

    @Test
    @DisplayName("GET 返回默认值：enabled=true、allowedPrefix=x-")
    void getReturnsDefaults() {
        final ResponseEntity<RouterResponse<Map<String, Object>>> response = controller.getTagsHeaderConfig();

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertNotNull(response.getBody());
        assertTrue(response.getBody().isSuccess());
        final Map<String, Object> data = response.getBody().getData();
        assertNotNull(data);
        assertEquals(Boolean.TRUE, data.get("enabled"));
        assertEquals("x-", data.get("allowedPrefix"));
        assertEquals("default", data.get("source"));
    }

    @Test
    @DisplayName("PUT 更新 allowedPrefix 后配置与回显都生效")
    void putUpdatesAllowedPrefix() {
        final TagsHeaderUpdateRequest request = new TagsHeaderUpdateRequest();
        request.allowedPrefix = "app-";

        final ResponseEntity<RouterResponse<Map<String, Object>>> response =
                controller.updateTagsHeaderConfig(request);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("app-", properties.getAllowedPrefix());
        assertEquals("app-", response.getBody().getData().get("allowedPrefix"));
        assertTrue(properties.isEnabled());
    }

    @Test
    @DisplayName("#1824: GET 在存储有记录时 source=persisted")
    void getReturnsPersistedSource() {
        when(store.loadOutcome()).thenReturn(new TagsHeaderConfigStore.LoadOutcome(
                Optional.of(new TagsHeaderConfigStore.Snapshot(true, "app-", 1L, "admin")),
                TagsHeaderConfigStore.Source.PERSISTED));

        final ResponseEntity<RouterResponse<Map<String, Object>>> response = controller.getTagsHeaderConfig();

        assertEquals("persisted", response.getBody().getData().get("source"));
    }

    @Test
    @DisplayName("#1824: GET 在存储不可读时 source=unreadable，不伪装成 default")
    void getReturnsUnreadableSource() {
        when(store.loadOutcome()).thenReturn(new TagsHeaderConfigStore.LoadOutcome(
                Optional.empty(), TagsHeaderConfigStore.Source.UNREADABLE));

        final ResponseEntity<RouterResponse<Map<String, Object>>> response = controller.getTagsHeaderConfig();

        assertEquals("unreadable", response.getBody().getData().get("source"));
    }

    @Test
    @DisplayName("#1824: PUT 是 synchronized，避免同副本并发读改写交错")
    void putIsSynchronized() throws NoSuchMethodException {
        final Method method = RoutingConfigController.class.getMethod(
                "updateTagsHeaderConfig", TagsHeaderUpdateRequest.class);

        assertTrue(Modifier.isSynchronized(method.getModifiers()));
    }

    @Test
    @DisplayName("PUT 空串 allowedPrefix 表示不隔离，必须原样生效而不是被当成缺省")
    void putEmptyPrefixMeansNoIsolation() {
        final TagsHeaderUpdateRequest request = new TagsHeaderUpdateRequest();
        request.allowedPrefix = "";

        final ResponseEntity<RouterResponse<Map<String, Object>>> response =
                controller.updateTagsHeaderConfig(request);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals("", properties.getAllowedPrefix());
        assertEquals("", response.getBody().getData().get("allowedPrefix"));
    }

    @Test
    @DisplayName("PUT 前缀带空白时被 trim")
    void putPrefixTrimmed() {
        final TagsHeaderUpdateRequest request = new TagsHeaderUpdateRequest();
        request.allowedPrefix = "  X-Internal-  ";

        controller.updateTagsHeaderConfig(request);

        assertEquals("X-Internal-", properties.getAllowedPrefix());
    }

    @Test
    @DisplayName("PUT 只改 enabled 时不动前缀")
    void putEnabledOnlyKeepsPrefix() {
        properties.setAllowedPrefix("app-");
        final TagsHeaderUpdateRequest request = new TagsHeaderUpdateRequest();
        request.enabled = false;

        final ResponseEntity<RouterResponse<Map<String, Object>>> response =
                controller.updateTagsHeaderConfig(request);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertFalse(properties.isEnabled());
        assertEquals("app-", properties.getAllowedPrefix());
        assertEquals(Boolean.FALSE, response.getBody().getData().get("enabled"));
    }

    @Test
    @DisplayName("PUT 两个字段都为 null 时返回 400 且配置不变")
    void putAllNullRejected() {
        final ResponseEntity<RouterResponse<Map<String, Object>>> response =
                controller.updateTagsHeaderConfig(new TagsHeaderUpdateRequest());

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertFalse(response.getBody().isSuccess());
        assertEquals("x-", properties.getAllowedPrefix());
        assertTrue(properties.isEnabled());
    }

    @Test
    @DisplayName("PUT 请求体为 null 时返回 400")
    void putNullBodyRejected() {
        final ResponseEntity<RouterResponse<Map<String, Object>>> response =
                controller.updateTagsHeaderConfig(null);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertFalse(response.getBody().isSuccess());
        assertEquals("x-", properties.getAllowedPrefix());
    }

    @Test
    @DisplayName("PUT 先落库再改内存，成功后广播集群事件")
    void putPersistsThenAppliesAndPublishes() {
        final TagsHeaderUpdateRequest request = new TagsHeaderUpdateRequest();
        request.allowedPrefix = "app-";
        request.enabled = false;

        final ResponseEntity<RouterResponse<Map<String, Object>>> response =
                controller.updateTagsHeaderConfig(request);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        verify(store).save(false, "app-", "unknown");
        verify(syncService).publishChanged();
        assertFalse(properties.isEnabled());
        assertEquals("app-", properties.getAllowedPrefix());
    }

    @Test
    @DisplayName("落库失败时返回 500、内存值不变、不广播")
    void putSaveFailureLeavesMemoryUntouched() {
        doThrow(new RuntimeException("store down"))
                .when(store).save(anyBoolean(), anyString(), any());
        final TagsHeaderUpdateRequest request = new TagsHeaderUpdateRequest();
        request.allowedPrefix = "app-";

        final ResponseEntity<RouterResponse<Map<String, Object>>> response =
                controller.updateTagsHeaderConfig(request);

        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
        assertFalse(response.getBody().isSuccess());
        assertEquals("x-", properties.getAllowedPrefix());
        verify(syncService, never()).publishChanged();
    }
}
