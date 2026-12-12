package org.unreal.modelrouter.router.cost;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 价格配置的绑定守卫。
 *
 * <p>守的是「文档/yaml 里写的键真的能绑到字段」：键名一旦改成 {@code input-price-per-million}
 * 之类的写法，这里会立刻红，而不是等到线上把所有成本算成 NULL。</p>
 */
class ModelPricingConfigBindingTest {

    @Test
    @DisplayName("jairouter.cost.pricing.models[*] 的示例键能全部绑定到字段")
    void bindsDocumentedExampleKeys() {
        final Map<String, Object> source = new HashMap<>();
        source.put("jairouter.cost.pricing.models[0].provider", "openai");
        source.put("jairouter.cost.pricing.models[0].model-name", "gpt-4o");
        source.put("jairouter.cost.pricing.models[0].input-per-million", "2.50");
        source.put("jairouter.cost.pricing.models[0].output-per-million", "10.00");
        source.put("jairouter.cost.pricing.models[0].currency", "USD");
        source.put("jairouter.cost.pricing.models[0].effective-from", "2026-01-01T00:00:00");

        final Binder binder = new Binder(new MapConfigurationPropertySource(source));
        final ModelPricingProperties bound = binder
                .bind("jairouter.cost.pricing", Bindable.of(ModelPricingProperties.class))
                .orElseGet(ModelPricingProperties::new);

        assertThat(bound.getModels()).hasSize(1);
        final ModelPricingProperties.PriceEntry entry = bound.getModels().get(0);
        assertThat(entry.getProvider()).isEqualTo("openai");
        assertThat(entry.getModelName()).isEqualTo("gpt-4o");
        assertThat(entry.getInputPerMillion()).isEqualByComparingTo(new BigDecimal("2.50"));
        assertThat(entry.getOutputPerMillion()).isEqualByComparingTo(new BigDecimal("10.00"));
        assertThat(entry.getCurrency()).isEqualTo("USD");
        assertThat(entry.getEffectiveFrom()).isEqualTo(LocalDateTime.of(2026, 1, 1, 0, 0));
    }

    @Test
    @DisplayName("不配时条目列表为空且币种有默认值，导入器据此跳过")
    void defaultsAreEmpty() {
        final ModelPricingProperties properties = new ModelPricingProperties();

        assertThat(properties.getModels()).isEmpty();
        assertThat(new ModelPricingProperties.PriceEntry().getCurrency()).isEqualTo("USD");
    }
}
