package org.unreal.modelrouter.router.adapter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.unreal.modelrouter.router.adapter.config.AdapterDefinitionProperties;
import org.unreal.modelrouter.router.adapter.impl.ClaudeAdapter;
import org.unreal.modelrouter.router.adapter.impl.CohereAdapter;
import org.unreal.modelrouter.router.adapter.impl.ConfigurableAdapter;
import org.unreal.modelrouter.router.adapter.impl.ExtendedAdapter;
import org.unreal.modelrouter.router.adapter.impl.GeminiAdapter;
import org.unreal.modelrouter.router.adapter.impl.GpuStackAdapter;
import org.unreal.modelrouter.router.adapter.impl.LocalAiAdapter;
import org.unreal.modelrouter.router.adapter.impl.NormalOpenAiAdapter;
import org.unreal.modelrouter.router.adapter.impl.OllamaAdapter;
import org.unreal.modelrouter.router.adapter.impl.OllamaConfigurableAdapter;
import org.unreal.modelrouter.router.adapter.impl.VllmAdapter;
import org.unreal.modelrouter.router.adapter.impl.XinferenceAdapter;
import org.unreal.modelrouter.router.adapter.persistence.AdapterDefinitionPersistenceService;
import org.unreal.modelrouter.router.adapter.support.AdapterContext;
import org.unreal.modelrouter.router.adapter.support.RequestProcessingSupport;
import org.unreal.modelrouter.router.adapter.support.ResilienceSupport;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiRequestTransformer;
import org.unreal.modelrouter.router.adapter.transformer.OpenAiResponseTransformer;
import org.unreal.modelrouter.router.model.ModelRouterProperties;
import org.unreal.modelrouter.router.model.ModelServiceRegistry;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * v3.12 V3：视觉输入传输能力只属于选定出口，不因「所有能力」或继承被误开。
 */
@DisplayName("v3.12 V3 适配器视觉传输能力矩阵")
class VisionTransportAdapterCapabilitiesTest {

    private AdapterContext context;
    private RequestProcessingSupport requestSupport;
    private ResilienceSupport resilienceSupport;

    @BeforeEach
    void setUp() {
        context = Mockito.mock(AdapterContext.class);
        requestSupport = Mockito.mock(RequestProcessingSupport.class);
        resilienceSupport = Mockito.mock(ResilienceSupport.class);
        when(context.getObjectMapper()).thenReturn(new ObjectMapper());
    }

    @Test
    @DisplayName("默认构建不声明视觉输入，旧能力也保持默认关闭")
    void defaultCapabilitiesKeepVisionOff() {
        final AdapterCapabilities capabilities = AdapterCapabilities.builder().build();

        assertThat(capabilities.isSupportVisionInput()).isFalse();
        assertThat(capabilities.isSupportChat()).isFalse();
        assertThat(capabilities.isSupportStreaming()).isFalse();
    }

    @Test
    @DisplayName("Builder.visionInput(true) 只打开视觉输入能力")
    void builderCanEnableVisionInput() {
        final AdapterCapabilities capabilities = AdapterCapabilities.builder()
                .visionInput(true)
                .build();

        assertThat(capabilities.isSupportVisionInput()).isTrue();
        assertThat(capabilities.isSupportChat()).isFalse();
        assertThat(capabilities.isSupportEmbedding()).isFalse();
        assertThat(capabilities.isSupportStreaming()).isFalse();
    }

    @Test
    @DisplayName("all() 的能力集合包含视觉输入且保留原有八项能力")
    void allIncludesVisionAndExistingCapabilities() {
        final AdapterCapabilities all = AdapterCapabilities.all();

        assertThat(all.isSupportVisionInput()).isTrue();
        assertThat(all.isSupportChat()).isTrue();
        assertThat(all.isSupportEmbedding()).isTrue();
        assertThat(all.isSupportRerank()).isTrue();
        assertThat(all.isSupportTts()).isTrue();
        assertThat(all.isSupportStt()).isTrue();
        assertThat(all.isSupportImageGenerate()).isTrue();
        assertThat(all.isSupportImageEdit()).isTrue();
        assertThat(all.isSupportStreaming()).isTrue();
    }

    @Test
    @DisplayName("withVisionInput 返回副本：只替换视觉位，不改变原对象")
    void withVisionInputReturnsIndependentCopy() {
        final AdapterCapabilities original = AdapterCapabilities.builder()
                .chat(true)
                .embedding(true)
                .streaming(true)
                .build();

        final AdapterCapabilities copy = original.withVisionInput(true);

        assertThat(original.isSupportVisionInput()).isFalse();
        assertThat(copy.isSupportVisionInput()).isTrue();
        assertThat(copy.isSupportChat()).isTrue();
        assertThat(copy.isSupportEmbedding()).isTrue();
        assertThat(copy.isSupportRerank()).isFalse();
        assertThat(copy.isSupportStreaming()).isTrue();
        assertThat(copy).isNotSameAs(original);
    }

    @Test
    @DisplayName("withVisionInput(false) 可把 all() 的视觉位复制为关闭")
    void withVisionInputCanCopyFalse() {
        final AdapterCapabilities copy = AdapterCapabilities.all().withVisionInput(false);

        assertThat(copy.isSupportVisionInput()).isFalse();
        assertThat(copy.isSupportChat()).isTrue();
        assertThat(copy.isSupportStreaming()).isTrue();
    }

    @Test
    @DisplayName("NormalOpenAiAdapter 支持视觉传输")
    void normalOpenAiSupportsVision() {
        final NormalOpenAiAdapter adapter = new NormalOpenAiAdapter(context, requestSupport, resilienceSupport,
                Mockito.mock(OpenAiRequestTransformer.class), Mockito.mock(OpenAiResponseTransformer.class));

        assertThat(adapter.supportCapability().isSupportVisionInput()).isTrue();
    }

    @Test
    @DisplayName("LocalAiAdapter 支持视觉传输")
    void localAiSupportsVision() {
        assertThat(new LocalAiAdapter(context, requestSupport, resilienceSupport)
                .supportCapability().isSupportVisionInput()).isTrue();
    }

    @Test
    @DisplayName("GpuStackAdapter 支持视觉传输")
    void gpuStackSupportsVision() {
        assertThat(new GpuStackAdapter(context, requestSupport, resilienceSupport)
                .supportCapability().isSupportVisionInput()).isTrue();
    }

    @Test
    @DisplayName("VllmAdapter 支持视觉传输且保留原有能力")
    void vllmSupportsVision() {
        final AdapterCapabilities capabilities = new VllmAdapter(context, requestSupport, resilienceSupport)
                .supportCapability();

        assertThat(capabilities.isSupportVisionInput()).isTrue();
        assertThat(capabilities.isSupportChat()).isTrue();
        assertThat(capabilities.isSupportEmbedding()).isTrue();
        assertThat(capabilities.isSupportRerank()).isTrue();
    }

    @Test
    @DisplayName("XinferenceAdapter 支持视觉传输")
    void xinferenceSupportsVision() {
        assertThat(new XinferenceAdapter(context, requestSupport, resilienceSupport)
                .supportCapability().isSupportVisionInput()).isTrue();
    }

    @Test
    @DisplayName("ClaudeAdapter 支持视觉传输")
    void claudeSupportsVision() {
        final ClaudeAdapter adapter = new ClaudeAdapter(context, requestSupport, resilienceSupport,
                Mockito.mock(OpenAiRequestTransformer.class), Mockito.mock(OpenAiResponseTransformer.class));

        assertThat(adapter.supportCapability().isSupportVisionInput()).isTrue();
    }

    @Test
    @DisplayName("OllamaAdapter 不支持视觉传输")
    void ollamaDoesNotSupportVision() {
        assertThat(new OllamaAdapter(context, requestSupport, resilienceSupport)
                .supportCapability().isSupportVisionInput()).isFalse();
    }

    @Test
    @DisplayName("GeminiAdapter 不支持视觉传输")
    void geminiDoesNotSupportVision() {
        final GeminiAdapter adapter = new GeminiAdapter(context, requestSupport, resilienceSupport,
                Mockito.mock(OpenAiRequestTransformer.class), Mockito.mock(OpenAiResponseTransformer.class));

        assertThat(adapter.supportCapability().isSupportVisionInput()).isFalse();
        assertThat(adapter.supportCapability().isSupportStreaming()).isTrue();
    }

    @Test
    @DisplayName("CohereAdapter 不支持视觉传输")
    void cohereDoesNotSupportVision() {
        assertThat(new CohereAdapter(context, requestSupport, resilienceSupport)
                .supportCapability().isSupportVisionInput()).isFalse();
    }

    @Test
    @DisplayName("extend 且配置了 capability 覆盖时仍继承父的视觉传输能力，其余能力按覆盖值")
    void extendedAdapterInheritsVisionFromParentWhileKeepingOverrides() {
        final ServiceCapability parent = new NormalOpenAiAdapter(context, requestSupport, resilienceSupport,
                Mockito.mock(OpenAiRequestTransformer.class), Mockito.mock(OpenAiResponseTransformer.class));
        final AdapterCapabilities overridden = AdapterCapabilities.builder()
                .chat(true)
                .imageGenerate(true)
                .streaming(false)
                .build();
        final ExtendedAdapter child = new ExtendedAdapter(parent, "child", overridden,
                "Authorization", "Bearer ", Map.of());

        final AdapterCapabilities effective = child.supportCapability();

        assertThat(effective.isSupportVisionInput()).isTrue();
        assertThat(effective.isSupportChat()).isTrue();
        assertThat(effective.isSupportImageGenerate()).isTrue();
        assertThat(effective.isSupportEmbedding()).isFalse();
        assertThat(effective.isSupportStreaming()).isFalse();
        assertThat(overridden.isSupportVisionInput()).isFalse();
    }

    @Test
    @DisplayName("extend 父不支持视觉时，即使有 capability 覆盖也不能自行开启")
    void extendedAdapterCannotEnableVisionWhenParentDoesNotSupportIt() {
        final ServiceCapability parent = new OllamaAdapter(context, requestSupport, resilienceSupport);
        final ExtendedAdapter child = new ExtendedAdapter(parent, "child",
                AdapterCapabilities.builder().chat(true).build(),
                "Authorization", "Bearer ", Map.of());

        assertThat(child.supportCapability().isSupportVisionInput()).isFalse();
        assertThat(child.supportCapability().isSupportChat()).isTrue();
    }

    @Test
    @DisplayName("两层 extend 不覆盖能力时，视觉能力沿父链传递")
    void nestedExtendedAdapterWithoutOverridesInheritsFromRoot() {
        final ServiceCapability root = new VllmAdapter(context, requestSupport, resilienceSupport);
        final ExtendedAdapter middle = new ExtendedAdapter(root, "middle", null,
                "Authorization", "Bearer ", Map.of());
        final ExtendedAdapter leaf = new ExtendedAdapter(middle, "leaf", null,
                "Authorization", "Bearer ", Map.of());

        assertThat(leaf.supportCapability().isSupportVisionInput()).isTrue();
    }

    private AdapterRegistry newRegistry(final Map<String, AdapterDefinitionProperties.AdapterDefinition> definitions) {
        final AdapterDefinitionProperties properties = new AdapterDefinitionProperties();
        properties.setAdapterDefinitions(definitions);
        final AdapterDefinitionPersistenceService persistence =
                Mockito.mock(AdapterDefinitionPersistenceService.class);
        when(persistence.loadAllDefinitions()).thenReturn(new HashMap<>());
        return new AdapterRegistry(
                new ModelRouterProperties(),
                Mockito.mock(ModelServiceRegistry.class),
                context,
                requestSupport,
                resilienceSupport,
                Mockito.mock(OpenAiRequestTransformer.class),
                Mockito.mock(OpenAiResponseTransformer.class),
                properties,
                persistence);
    }

    private static AdapterDefinitionProperties.AdapterDefinition definition(final String type) {
        final AdapterDefinitionProperties.AdapterDefinition definition =
                new AdapterDefinitionProperties.AdapterDefinition();
        definition.setType(type);
        return definition;
    }

    private static AdapterCapabilities capabilitiesOf(final ServiceCapability adapter) {
        if (adapter instanceof BaseAdapter baseAdapter) {
            return baseAdapter.supportCapability();
        }
        if (adapter instanceof ExtendedAdapter extendedAdapter) {
            return extendedAdapter.supportCapability();
        }
        throw new IllegalArgumentException("No capability accessor for " + adapter.getClass());
    }

    @Test
    @DisplayName("可配置 openai-compatible 适配器声明视觉传输，即使配置只打开基础能力")
    void configurableOpenAiCompatibleGetsVisionTransport() {
        final AdapterDefinitionProperties.AdapterDefinition definition = definition("openai-compatible");
        definition.getCapabilities().setChat(true);
        definition.getCapabilities().setStreaming(true);
        final AdapterRegistry registry = newRegistry(Map.of("custom-openai", definition));

        final ServiceCapability adapter = registry.getAdapterByName("custom-openai");

        assertThat(adapter).isInstanceOf(ConfigurableAdapter.class);
        assertThat(capabilitiesOf(adapter).isSupportVisionInput()).isTrue();
        assertThat(capabilitiesOf(adapter).isSupportChat()).isTrue();
    }

    @Test
    @DisplayName("可配置 ollama-compatible 适配器保持不支持视觉传输")
    void configurableOllamaCompatibleDoesNotGetVisionTransport() {
        final AdapterDefinitionProperties.AdapterDefinition definition = definition("ollama-compatible");
        definition.getCapabilities().setChat(true);
        final AdapterRegistry registry = newRegistry(Map.of("custom-ollama", definition));

        final ServiceCapability adapter = registry.getAdapterByName("custom-ollama");

        assertThat(adapter).isInstanceOf(OllamaConfigurableAdapter.class);
        assertThat(capabilitiesOf(adapter).isSupportVisionInput()).isFalse();
    }

    @Test
    @DisplayName("Registry 创建的 extend 继承父 openai-compatible 的视觉传输并保留覆盖能力")
    void registryExtendedAdapterInheritsVisionFromOpenAiCompatibleParent() {
        final AdapterDefinitionProperties.AdapterDefinition parent = definition("openai-compatible");
        parent.getCapabilities().setChat(true);
        final AdapterDefinitionProperties.AdapterDefinition child = definition("extend");
        child.setParent("parent-openai");
        child.getCapabilities().setChat(true);
        child.getCapabilities().setRerank(true);
        final Map<String, AdapterDefinitionProperties.AdapterDefinition> definitions = new HashMap<>();
        definitions.put("parent-openai", parent);
        definitions.put("child-openai", child);
        final AdapterRegistry registry = newRegistry(definitions);

        final ServiceCapability adapter = registry.getAdapterByName("child-openai");

        assertThat(adapter).isInstanceOf(ExtendedAdapter.class);
        assertThat(capabilitiesOf(adapter).isSupportVisionInput()).isTrue();
        assertThat(capabilitiesOf(adapter).isSupportChat()).isTrue();
        assertThat(capabilitiesOf(adapter).isSupportRerank()).isTrue();
        assertThat(capabilitiesOf(adapter).isSupportEmbedding()).isFalse();
    }

    @Test
    @DisplayName("Registry 创建的 extend 对 ollama-compatible 父保持视觉不支持")
    void registryExtendedAdapterDoesNotInheritVisionFromOllamaParent() {
        final AdapterDefinitionProperties.AdapterDefinition parent = definition("ollama-compatible");
        parent.getCapabilities().setChat(true);
        final AdapterDefinitionProperties.AdapterDefinition child = definition("extend");
        child.setParent("parent-ollama");
        child.getCapabilities().setChat(true);
        final Map<String, AdapterDefinitionProperties.AdapterDefinition> definitions = new HashMap<>();
        definitions.put("parent-ollama", parent);
        definitions.put("child-ollama", child);
        final AdapterRegistry registry = newRegistry(definitions);

        final ServiceCapability adapter = registry.getAdapterByName("child-ollama");

        assertThat(adapter).isInstanceOf(ExtendedAdapter.class);
        assertThat(capabilitiesOf(adapter).isSupportVisionInput()).isFalse();
    }
}
