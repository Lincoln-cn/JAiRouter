package org.unreal.modelrouter.router.adapter.request;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.unreal.modelrouter.router.cache.SemanticCacheScope;
import org.unreal.modelrouter.router.handler.ServiceRequestHandler;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 非流式写侧语义缓存作用域解析（#1574 / #1576）.
 *
 * <p>写侧作用域必须与读侧同源：读侧在 {@code ResponseCacheResolver.prepareKey} 里把租户
 * 作用域（含客户端自报的 {@code user} 段）与公共池作用域写进请求 attribute。此前非流式写侧
 * 就地构造 {@code tenant(callerId, null, model)}，导致 L2 的 user 段恒为空、永不命中读侧
 * 写入的键；同时公共池作用域被忽略，非流式请求永远写不进 L3。</p>
 */
@DisplayName("非流式写侧语义缓存作用域解析测试")
class SemanticWriteScopeTest {

    private static final String CALLER_ID = "key-1";
    private static final String MODEL = "qwen3:4b";

    private static ServerHttpRequest requestWith(final Map<String, Object> attributes) {
        final ServerHttpRequest request = mock(ServerHttpRequest.class);
        when(request.getAttributes()).thenReturn(new HashMap<>(attributes));
        return request;
    }

    @Test
    @DisplayName("公共池作用域存在时优先写 L3")
    void prefersPublicScope() {
        final Map<String, Object> attributes = new HashMap<>();
        attributes.put(ServiceRequestHandler.SEMANTIC_PUBLIC_SCOPE_ATTRIBUTE, "p|qwen3:4b");
        attributes.put(ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE,
                SemanticCacheScope.tenant(CALLER_ID, "alice", MODEL));

        assertThat(NonStreamingRequestProcessor.resolveSemanticWriteScope(
                requestWith(attributes), CALLER_ID, MODEL)).isEqualTo("p|qwen3:4b");
    }

    @Test
    @DisplayName("无公共池作用域时沿用读侧租户作用域（user 段与读侧一致）")
    void usesTenantScopeFromAttributes() {
        final String tenantScope = SemanticCacheScope.tenant(CALLER_ID, "alice", MODEL);
        final Map<String, Object> attributes = new HashMap<>();
        attributes.put(ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE, tenantScope);

        assertThat(NonStreamingRequestProcessor.resolveSemanticWriteScope(
                requestWith(attributes), CALLER_ID, MODEL)).isEqualTo(tenantScope);
    }

    @Test
    @DisplayName("属性缺失时回落到租户作用域（单副本行为不变）")
    void fallsBackToTenantScope() {
        assertThat(NonStreamingRequestProcessor.resolveSemanticWriteScope(
                requestWith(Map.of()), CALLER_ID, MODEL))
                .isEqualTo(SemanticCacheScope.tenant(CALLER_ID, null, MODEL));
    }

    @Test
    @DisplayName("空白属性不参与，视为缺失")
    void ignoresBlankAttributes() {
        final Map<String, Object> attributes = new HashMap<>();
        attributes.put(ServiceRequestHandler.SEMANTIC_PUBLIC_SCOPE_ATTRIBUTE, "  ");
        attributes.put(ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE, "");

        assertThat(NonStreamingRequestProcessor.resolveSemanticWriteScope(
                requestWith(attributes), CALLER_ID, MODEL))
                .isEqualTo(SemanticCacheScope.tenant(CALLER_ID, null, MODEL));
    }
}
