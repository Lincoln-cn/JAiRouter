package org.unreal.modelrouter.router.cache;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import org.unreal.modelrouter.config.core.ResponseCacheProperties;
import org.unreal.modelrouter.router.handler.ServiceEndpoint;
import org.unreal.modelrouter.router.handler.ServiceRequestHandler;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 语义缓存「显式开启才生效」的门测试（issue #1288）.
 *
 * <p>缺陷：语义缓存的开关 {@code jairouter.semantic-cache.enabled} 此前默认 {@code true}，
 * 而它只能在精确缓存（{@code jairouter.response-cache.enabled}）开启时才有机会被调用
 * （{@code ResponseCacheResolver.prepareKey} 先过精确缓存的门）——于是运维只开精确缓存时，
 * SimHash 近似复用被静默连带开启。本类用真实属性绑定（{@link EnableConfigurationProperties}
 * 绑定默认值，不手动 {@code new} 后赋值）守住「默认不启用」。</p>
 *
 * <p>可观测行为走 {@code ResponseCacheResolver.prepareKey}：语义缓存不参与时它不写
 * {@code SEMANTIC_*} 属性（语义读写路径整体短路）。{@code prepareKey} 是
 * {@code org.unreal.modelrouter.router.handler} 包的包私有方法，而本类按要求放在
 * {@code router.cache} 包，故经反射调用。</p>
 */
class SemanticCacheEnableGateTest {

    private static final String CALLER_ID = "key-1";

    /**
     * 绑定配置类：把真实配置面按 Spring Boot 的属性绑定规则注册（未设置的键取 Java 默认值）.
     */
    @EnableConfigurationProperties({SemanticCacheProperties.class, ResponseCacheProperties.class})
    static class BindingConfig {
    }

    private ApplicationContextRunner runner(final String... propertyValues) {
        return new ApplicationContextRunner()
                .withUserConfiguration(BindingConfig.class)
                .withPropertyValues(propertyValues);
    }

    @Test
    @DisplayName("只开精确缓存：语义缓存默认不启用，prepareKey 不写任何语义 scope 属性")
    void exactCacheOnlyDoesNotEnableSemanticCache() {
        runner("jairouter.response-cache.enabled=true").run(ctx -> {
            final SemanticCacheProperties semanticProps = ctx.getBean(SemanticCacheProperties.class);
            final ResponseCacheProperties responseProps = ctx.getBean(ResponseCacheProperties.class);

            // 真实绑定的默认值：不设置任何 jairouter.semantic-cache.* 时必须是 false
            assertThat(semanticProps.isEnabled())
                    .as("语义缓存开关的绑定默认值必须是 false（显式开启才生效）")
                    .isFalse();
            assertThat(responseProps.isEnabled()).isTrue();

            final SemanticCacheService semanticService =
                    new SemanticCacheService(semanticProps, new SimpleMeterRegistry());
            assertThat(semanticService.isEnabled()).isFalse();

            final MockServerWebExchange exchange = chatExchange();
            prepareKey(newResolver(responseCacheService(responseProps), semanticService), exchange);

            assertThat(exchange.getRequest().getAttributes())
                    .as("精确缓存参与：缓存键照常生成")
                    .containsKey(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE);
            assertThat(exchange.getRequest().getAttributes())
                    .as("语义缓存不参与：语义 scope 属性一律不产生")
                    .doesNotContainKeys(
                            ServiceRequestHandler.SEMANTIC_TEXT_ATTRIBUTE,
                            ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE,
                            ServiceRequestHandler.SEMANTIC_PUBLIC_SCOPE_ATTRIBUTE,
                            ServiceRequestHandler.SEMANTIC_STREAM_ATTRIBUTE);
        });
    }

    @Test
    @DisplayName("显式开启语义缓存：isEnabled 为 true，prepareKey 写入语义 scope 属性，读写真实参与")
    void explicitSemanticEnableTurnsItOn() {
        runner("jairouter.response-cache.enabled=true",
                "jairouter.semantic-cache.enabled=true").run(ctx -> {
            final SemanticCacheProperties semanticProps = ctx.getBean(SemanticCacheProperties.class);
            final ResponseCacheProperties responseProps = ctx.getBean(ResponseCacheProperties.class);

            final SemanticCacheService semanticService =
                    new SemanticCacheService(semanticProps, new SimpleMeterRegistry());
            assertThat(semanticService.isEnabled()).isTrue();

            final MockServerWebExchange exchange = chatExchange();
            prepareKey(newResolver(responseCacheService(responseProps), semanticService), exchange);

            final Map<String, Object> attributes = exchange.getRequest().getAttributes();
            assertThat(attributes)
                    .as("显式开启后语义比对文本与 L2 scope 必须落属性")
                    .containsKey(ServiceRequestHandler.SEMANTIC_TEXT_ATTRIBUTE)
                    .containsKey(ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE);
            assertThat(attributes.get(ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE))
                    .isEqualTo(SemanticCacheScope.tenant(CALLER_ID, null, "qwen3:4b"));

            // 读写路径真实参与（不是只有开关 getter 变化）
            final String scope = SemanticCacheScope.tenant(CALLER_ID, null, "qwen3:4b");
            semanticService.put(scope, "请介绍一下这个产品的功能特性", "answer");
            assertThat(semanticService.find(scope, "请介绍一下这个产品的功能特性")).contains("answer");
        });
    }

    @Test
    @DisplayName("#1575：精确缓存关闭但语义缓存开启时，语义比对文本与 L2 scope 照常写入")
    void exactCacheDisabledStillWritesSemanticAttributes() {
        runner("jairouter.semantic-cache.enabled=true").run(ctx -> {
            final SemanticCacheProperties semanticProps = ctx.getBean(SemanticCacheProperties.class);
            final ResponseCacheProperties responseProps = ctx.getBean(ResponseCacheProperties.class);

            assertThat(responseProps.isEnabled()).isFalse();
            assertThat(responseProps.isEnabled()).isFalse();

            final SemanticCacheService semanticService =
                    new SemanticCacheService(semanticProps, new SimpleMeterRegistry());

            final MockServerWebExchange exchange = chatExchange();
            prepareKey(newResolver(responseCacheService(responseProps), semanticService), exchange);

            final Map<String, Object> attributes = exchange.getRequest().getAttributes();
            assertThat(attributes)
                    .as("语义缓存与精确缓存是两套独立开关（#1575）：文本与 L2 scope 必须写入")
                    .containsKey(ServiceRequestHandler.SEMANTIC_TEXT_ATTRIBUTE)
                    .containsKey(ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE)
                    .containsKey(ServiceRequestHandler.SEMANTIC_STREAM_ATTRIBUTE);
            assertThat(attributes)
                    .as("精确缓存确实关着：精确缓存键不产生")
                    .doesNotContainKey(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE);
        });
    }

    @Test
    @DisplayName("tenant-scope-enabled=false 与整体关闭等价（L2/L3 同门）")
    void tenantScopeDisabledMeansSemanticOff() {
        runner("jairouter.response-cache.enabled=true",
                "jairouter.semantic-cache.enabled=true",
                "jairouter.semantic-cache.tenant-scope-enabled=false").run(ctx -> {
            final SemanticCacheProperties semanticProps = ctx.getBean(SemanticCacheProperties.class);
            final ResponseCacheProperties responseProps = ctx.getBean(ResponseCacheProperties.class);

            final SemanticCacheService semanticService =
                    new SemanticCacheService(semanticProps, new SimpleMeterRegistry());
            assertThat(semanticService.isEnabled()).isFalse();

            final MockServerWebExchange exchange = chatExchange();
            prepareKey(newResolver(responseCacheService(responseProps), semanticService), exchange);

            assertThat(exchange.getRequest().getAttributes())
                    .containsKey(ServiceRequestHandler.CACHE_KEY_ATTRIBUTE);
            assertThat(exchange.getRequest().getAttributes())
                    .as("tenant-scope-enabled=false 时语义 scope 属性不产生（L3 读写同门，一并关闭）")
                    .doesNotContainKeys(
                            ServiceRequestHandler.SEMANTIC_TEXT_ATTRIBUTE,
                            ServiceRequestHandler.SEMANTIC_TENANT_SCOPE_ATTRIBUTE,
                            ServiceRequestHandler.SEMANTIC_PUBLIC_SCOPE_ATTRIBUTE,
                            ServiceRequestHandler.SEMANTIC_STREAM_ATTRIBUTE);
        });
    }

    /** 构造一次 chat 请求交换对象，请求 DTO 放进 Controller 写入的 attribute. */
    private static MockServerWebExchange chatExchange() {
        final MockServerHttpRequest request = MockServerHttpRequest.post("/v1/chat/completions").build();
        final MockServerWebExchange exchange = MockServerWebExchange.from(request);
        exchange.getAttributes().put(ServiceRequestHandler.REQUEST_DTO_ATTRIBUTE,
                Map.of("model", "qwen3:4b",
                        "messages", List.of(Map.of("role", "user", "content", "法国的首都是哪里"))));
        return exchange;
    }

    /**
     * 精确缓存门面的门由真实绑定值驱动（mock 只替代存储依赖，不替代开关语义）.
     */
    private static ResponseCacheService responseCacheService(final ResponseCacheProperties properties) {
        final ResponseCacheService service = Mockito.mock(ResponseCacheService.class);
        Mockito.when(service.isEnabled()).thenAnswer(invocation -> properties.isEnabled());
        Mockito.when(service.buildKey(Mockito.any(), Mockito.any(), Mockito.any())).thenReturn("cache-key");
        return service;
    }

    /** 反射构造包私有的 {@code ResponseCacheResolver}（五参构造器）. */
    private static Object newResolver(final ResponseCacheService responseCacheService,
                                      final SemanticCacheService semanticCacheService) {
        try {
            final Class<?> resolverClass = Class.forName("org.unreal.modelrouter.router.handler.ResponseCacheResolver");
            final Constructor<?> constructor = resolverClass.getDeclaredConstructor(
                    ResponseCacheService.class, ObjectMapper.class, SemanticCacheService.class,
                    SemanticAdmissionPolicy.class, SemanticCacheAuditService.class);
            constructor.setAccessible(true);
            return constructor.newInstance(responseCacheService, new ObjectMapper(),
                    semanticCacheService, null, null);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("反射构造 ResponseCacheResolver 失败", ex);
        }
    }

    /** 反射调用包私有的 {@code prepareKey}. */
    private static void prepareKey(final Object resolver, final ServerWebExchange exchange) {
        try {
            final Method method = resolver.getClass().getDeclaredMethod("prepareKey",
                    ServerWebExchange.class, ServerHttpRequest.class, String.class, ServiceEndpoint.class);
            method.setAccessible(true);
            method.invoke(resolver, exchange, exchange.getRequest(), CALLER_ID, ServiceEndpoint.CHAT);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("反射调用 prepareKey 失败", ex);
        }
    }
}
