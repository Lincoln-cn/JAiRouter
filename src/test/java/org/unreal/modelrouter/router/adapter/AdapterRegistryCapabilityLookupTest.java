package org.unreal.modelrouter.router.adapter;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.unreal.modelrouter.router.adapter.config.AdapterDefinitionProperties;
import org.unreal.modelrouter.router.adapter.impl.ExtendedAdapter;
import org.unreal.modelrouter.router.adapter.persistence.AdapterDefinitionPersistenceService;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiRequestTransformer;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiResponseTransformer;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;

import java.util.HashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * v3.12 V4：按 adapter 取实际传输能力（供 VISION 选路使用）.
 */
@DisplayName("适配器传输能力查询")
class AdapterRegistryCapabilityLookupTest {

    private static AdapterRegistry newRegistry(final ModelRouterProperties properties) {
        final AdapterDefinitionProperties definitions = new AdapterDefinitionProperties();
        definitions.setAdapterDefinitions(new HashMap<>());
        final AdapterDefinitionPersistenceService persistenceService =
                Mockito.mock(AdapterDefinitionPersistenceService.class);
        when(persistenceService.loadAllDefinitions()).thenReturn(new HashMap<>());
        return new AdapterRegistry(properties, mock(ModelServiceRegistry.class),
                mock(AdapterContext.class), mock(RequestProcessingSupport.class),
                mock(ResilienceSupport.class), mock(OpenAiRequestTransformer.class),
                mock(OpenAiResponseTransformer.class), definitions, persistenceService);
    }

    @Test
    @DisplayName("内置适配器矩阵经查询 helper 读取，与真实 supportCapability 一致")
    void builtInAdaptersExposeTheirDeclaredTransportCapabilities() {
        final AdapterRegistry registry = newRegistry(new ModelRouterProperties());

        assertThat(registry.getAdapterCapabilities("normal").isSupportVisionInput()).isTrue();
        assertThat(registry.getAdapterCapabilities("claude").isSupportVisionInput()).isTrue();
        assertThat(registry.getAdapterCapabilities("vllm").isSupportVisionInput()).isTrue();
        assertThat(registry.getAdapterCapabilities("gpustack").isSupportVisionInput()).isTrue();
        assertThat(registry.getAdapterCapabilities("xinference").isSupportVisionInput()).isTrue();
        assertThat(registry.getAdapterCapabilities("localai").isSupportVisionInput()).isTrue();
        assertThat(registry.getAdapterCapabilities("ollama").isSupportVisionInput()).isFalse();
        assertThat(registry.getAdapterCapabilities("gemini").isSupportVisionInput()).isFalse();
        assertThat(registry.getAdapterCapabilities("cohere").isSupportVisionInput()).isFalse();
        assertThat(registry.getAdapterCapabilities("nvidia").isSupportVisionInput()).isTrue();
        assertThat(registry.getAdapterCapabilities("lmstudio").isSupportVisionInput()).isTrue();
        assertThat(registry.getAdapterCapabilities("llamacpp").isSupportVisionInput()).isTrue();
        assertThat(registry.getAdapterCapabilities("strata").isSupportVisionInput()).isTrue();
    }

    @Test
    @DisplayName("新增 OpenAI 兼容内置适配器已登记，能力按各自上游端点收敛")
    void newOpenAiCompatibleAdaptersAreRegisteredAsBuiltIns() {
        final AdapterRegistry registry = newRegistry(new ModelRouterProperties());

        assertThat(registry.getBuiltinAdapterNames())
                .contains("nvidia", "lmstudio", "llamacpp", "strata");
        assertThat(registry.isBuiltinAdapter("nvidia")).isTrue();
        assertThat(registry.isBuiltinAdapter("lmstudio")).isTrue();
        assertThat(registry.isBuiltinAdapter("llamacpp")).isTrue();
        assertThat(registry.isBuiltinAdapter("strata")).isTrue();

        final AdapterCapabilities nvidia = registry.getAdapterCapabilities("nvidia");
        assertThat(nvidia.isSupportChat()).isTrue();
        assertThat(nvidia.isSupportEmbedding()).isTrue();
        assertThat(nvidia.isSupportImageGenerate()).isTrue();
        assertThat(nvidia.isSupportRerank()).isFalse();
        assertThat(nvidia.isSupportImageEdit()).isFalse();

        final AdapterCapabilities lmStudio = registry.getAdapterCapabilities("lmstudio");
        assertThat(lmStudio.isSupportChat()).isTrue();
        assertThat(lmStudio.isSupportEmbedding()).isTrue();
        assertThat(lmStudio.isSupportImageGenerate()).isFalse();
        assertThat(lmStudio.isSupportRerank()).isFalse();

        final AdapterCapabilities llamaCpp = registry.getAdapterCapabilities("llamacpp");
        assertThat(llamaCpp.isSupportRerank()).isTrue();
        assertThat(llamaCpp.isSupportEmbedding()).isTrue();
        assertThat(llamaCpp.isSupportImageGenerate()).isFalse();

        final AdapterCapabilities strata = registry.getAdapterCapabilities("strata");
        assertThat(strata.isSupportChat()).isTrue();
        assertThat(strata.isSupportImageGenerate()).isTrue();
        assertThat(strata.isSupportEmbedding()).isFalse();
        assertThat(strata.isSupportRerank()).isFalse();
    }

    @Test
    @DisplayName("名称大小写不敏感，未注册 / null / 非标准 ServiceCapability 返回 null")
    void lookupIsCaseInsensitiveAndHandlesPlainAdapters() {
        final AdapterRegistry registry = newRegistry(new ModelRouterProperties());
        final AdapterCapabilities capabilities = AdapterCapabilities.builder().chat(true).build();
        final BaseAdapter base = mock(BaseAdapter.class);
        when(base.supportCapability()).thenReturn(capabilities);
        registry.registerAdapter("Custom-Base", base);
        registry.registerAdapter("plain", mock(ServiceCapability.class));

        assertThat(registry.getAdapterCapabilities("CUSTOM-BASE")).isSameAs(capabilities);
        assertThat(registry.getAdapterCapabilities("plain")).isNull();
        assertThat(registry.getAdapterCapabilities("missing")).isNull();
        assertThat(registry.getAdapterCapabilities((String) null)).isNull();
    }

    @Test
    @DisplayName("ExtendedAdapter 走覆盖后的实际能力，仍继承父适配器图片传输硬前提")
    void extendedAdapterUsesOverriddenCapabilitiesWithParentVisionTransport() {
        final AdapterRegistry registry = newRegistry(new ModelRouterProperties());
        final BaseAdapter parent = mock(BaseAdapter.class);
        when(parent.supportCapability()).thenReturn(
                AdapterCapabilities.builder().chat(true).visionInput(true).build());
        final ExtendedAdapter extended = new ExtendedAdapter(parent, "child",
                AdapterCapabilities.builder().chat(true).visionInput(false).build(),
                null, null, null);
        registry.registerAdapter("child", extended);

        assertThat(registry.getAdapterCapabilities("child").isSupportVisionInput()).isTrue();
    }

    @Test
    @DisplayName("按服务类型与实例解析时沿用实例级 → 服务级 → 全局回退")
    void resolveByServiceAndInstanceFollowsAdapterNameResolution() {
        final ModelRouterProperties properties = new ModelRouterProperties();
        properties.setAdapter("normal");
        final AdapterRegistry registry = newRegistry(properties);
        final ModelRouterProperties.ModelInstance plain = new ModelRouterProperties.ModelInstance();
        final ModelRouterProperties.ModelInstance ollama = new ModelRouterProperties.ModelInstance();
        ollama.setAdapter("ollama");
        final ModelRouterProperties.ModelInstance missing = new ModelRouterProperties.ModelInstance();
        missing.setAdapter("missing");

        assertThat(registry.getAdapterCapabilities(ModelServiceRegistry.ServiceType.chat, plain)
                .isSupportVisionInput()).isTrue();
        assertThat(registry.getAdapterCapabilities(ModelServiceRegistry.ServiceType.chat, ollama)
                .isSupportVisionInput()).isFalse();
        assertThat(registry.getAdapterCapabilities(ModelServiceRegistry.ServiceType.chat, missing)).isNull();
    }
}
