package org.unreal.modelrouter.monitor.tracing.sampler;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.monitor.tracing.config.TracingConfiguration;

@DisplayName("#2139 采样率指标来源")
class SamplingStrategyManagerRateTest {

    @Test
    void exposesConfiguredGlobalSamplingRatio() {
        TracingConfiguration config = new TracingConfiguration();
        config.getSampling().setRatio(0.25);

        SamplingStrategyManager manager = new SamplingStrategyManager(config);

        assertEquals(0.25, manager.getCurrentSamplingRate());
    }

    @Test
    void returnsZeroWhenSamplingConfigMissing() {
        TracingConfiguration config = new TracingConfiguration();
        config.setSampling(null);

        SamplingStrategyManager manager = new SamplingStrategyManager(config);

        assertEquals(0.0, manager.getCurrentSamplingRate());
    }
}
