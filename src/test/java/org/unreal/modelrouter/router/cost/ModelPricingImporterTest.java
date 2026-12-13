package org.unreal.modelrouter.router.cost;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 价格导入的行为测试。
 *
 * <p>守四件事：空配置不写库、合法条目按字段透传给 upsert、缺字段/负单价的条目跳过、
 * 单条失败不影响后面的条目（导入不能让启动失败）。</p>
 */
@ExtendWith(MockitoExtension.class)
class ModelPricingImporterTest {

    @Mock
    private ModelPricingService pricingService;

    private ModelPricingProperties properties;

    private ModelPricingImporter importer;

    @BeforeEach
    void setUp() {
        properties = new ModelPricingProperties();
        importer = new ModelPricingImporter(properties, pricingService);
    }

    @Test
    @DisplayName("没配价格时一条都不写")
    void skipsWhenNothingConfigured() {
        properties.setModels(new ArrayList<>());

        importer.importConfiguredPrices();

        verify(pricingService, never()).upsert(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("合法条目按 provider / 模型 / 两个单价 / 币种 / 生效时间透传")
    void importsValidEntry() {
        final LocalDateTime effective = LocalDateTime.of(2026, 1, 1, 0, 0);
        properties.setModels(List.of(entry("openai", "gpt-4o", "2.50", "10.00", "USD", effective)));

        importer.importConfiguredPrices();

        verify(pricingService).upsert(eq("openai"), eq("gpt-4o"),
                eq(new BigDecimal("2.50")), eq(new BigDecimal("10.00")), eq("USD"), eq(effective));
    }

    @Test
    @DisplayName("缺供应商、缺模型名、单价为负的条目一律跳过")
    void skipsUnusableEntries() {
        properties.setModels(List.of(
                entry(null, "gpt-4o", "1.00", "2.00", "USD", null),
                entry("openai", "  ", "1.00", "2.00", "USD", null),
                entry("openai", "gpt-4o", "-1.00", "2.00", "USD", null),
                entry("openai", "gpt-4o", "1.00", null, "USD", null)));

        importer.importConfiguredPrices();

        verify(pricingService, never()).upsert(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("单条导入失败只跳过该条，后面的条目照常导入")
    void continuesAfterSingleFailure() {
        properties.setModels(List.of(
                entry("openai", "gpt-4o", "2.50", "10.00", "USD", null),
                entry("deepseek", "deepseek-chat", "0.27", "1.10", "USD", null)));
        doThrow(new IllegalStateException("duplicate key"))
                .when(pricingService).upsert(eq("openai"), anyString(), any(), any(), anyString(), any());

        importer.importConfiguredPrices();

        verify(pricingService, times(1)).upsert(eq("openai"), eq("gpt-4o"),
                any(), any(), anyString(), any());
        verify(pricingService, times(1)).upsert(eq("deepseek"), eq("deepseek-chat"),
                any(), any(), anyString(), any());
    }

    @Test
    @DisplayName("白名单外币种跳过，不写库")
    void skipsUnsupportedCurrency() {
        properties.setModels(List.of(entry("openai", "gpt-4o", "2.50", "10.00", "RUB", null)));

        importer.importConfiguredPrices();

        verify(pricingService, never()).upsert(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("小写币种归一为大写后导入")
    void normalizesCurrencyCase() {
        properties.setModels(List.of(entry("deepseek", "deepseek-chat", "0.27", "1.10", "cny", null)));

        importer.importConfiguredPrices();

        verify(pricingService).upsert(eq("deepseek"), eq("deepseek-chat"),
                eq(new BigDecimal("0.27")), eq(new BigDecimal("1.10")), eq("CNY"), any());
    }

    private static ModelPricingProperties.PriceEntry entry(final String provider, final String model,
                                                           final String input, final String output,
                                                           final String currency, final LocalDateTime effective) {
        final ModelPricingProperties.PriceEntry entry = new ModelPricingProperties.PriceEntry();
        entry.setProvider(provider);
        entry.setModelName(model);
        entry.setInputPerMillion(input == null ? null : new BigDecimal(input));
        entry.setOutputPerMillion(output == null ? null : new BigDecimal(output));
        entry.setCurrency(currency);
        entry.setEffectiveFrom(effective);
        return entry;
    }
}
