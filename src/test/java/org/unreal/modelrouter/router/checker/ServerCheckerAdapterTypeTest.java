package org.unreal.modelrouter.router.checker;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.router.model.ModelRouterProperties;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 健康检查指标里使用的适配器类型解析（ServerChecker#resolveAdapterType）测试.
 */
@DisplayName("健康检查适配器类型解析")
class ServerCheckerAdapterTypeTest {

    @Test
    @DisplayName("显式 adapter 配置优先于 baseUrl 关键词猜测")
    void explicitAdapterWinsOverBaseUrlGuess() {
        assertEquals("nvidia", ServerChecker.resolveAdapterType(instance("nvidia", "http://10.0.0.5:8000/v1")));
        assertEquals("strata", ServerChecker.resolveAdapterType(instance("strata", "http://ollama.local:8000/v1")));
        assertEquals("gpustack", ServerChecker.resolveAdapterType(instance("gpustack", "http://vllm.local:8000/v1")));
    }

    @Test
    @DisplayName("空白 adapter 回退到 baseUrl 推断，并覆盖新适配器关键词")
    void infersNewAdaptersFromBaseUrl() {
        assertEquals("ollama", ServerChecker.resolveAdapterType(instance("", "http://ollama.local:11434")));
        assertEquals("nvidia", ServerChecker.resolveAdapterType(instance(null, "https://NVIDIA.com/v1")));
        assertEquals("lmstudio", ServerChecker.resolveAdapterType(instance(null, "http://localhost:1234/v1?lmstudio=1")));
        assertEquals("lmstudio", ServerChecker.resolveAdapterType(instance("   ", "http://lm-studio.local:1234/v1")));
        assertEquals("llamacpp", ServerChecker.resolveAdapterType(instance(null, "http://llamacpp.local:8080/v1")));
        assertEquals("llamacpp", ServerChecker.resolveAdapterType(instance(null, "http://llama-server:8080/v1")));
        assertEquals("strata", ServerChecker.resolveAdapterType(instance(null, "http://strata.local:8000/v1")));
        assertEquals("normal", ServerChecker.resolveAdapterType(instance(null, "http://127.0.0.1:8000/v1")));
        assertEquals("normal", ServerChecker.resolveAdapterType(instance(null, null)));
    }

    private static ModelRouterProperties.ModelInstance instance(final String adapter, final String baseUrl) {
        final ModelRouterProperties.ModelInstance instance = new ModelRouterProperties.ModelInstance();
        instance.setAdapter(adapter);
        instance.setBaseUrl(baseUrl);
        return instance;
    }
}
