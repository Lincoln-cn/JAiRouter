package org.unreal.modelrouter.router.loadbalancer.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.unreal.modelrouter.router.cost.ModelPrice;
import org.unreal.modelrouter.router.cost.ModelPricingService;
import org.unreal.modelrouter.router.model.ModelRouterProperties;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * #1729：成本感知负载均衡策略。
 *
 * <p>覆盖三条关键语义：① 有价实例中选最低价档；② 无价实例不参与比价但仍在候选内
 * （不因漏配价格导致 404）；③ 成本维度给不出区分时退回委托策略。</p>
 */
@DisplayName("#1729 成本感知负载均衡")
class CostAwareLoadBalancerTest {

    private LeastConnectionsLoadBalancer delegate;
    private ModelPricingService pricing;
    private CostAwareLoadBalancer loadBalancer;

    @BeforeEach
    void setUp() {
        delegate = mock(LeastConnectionsLoadBalancer.class);
        pricing = mock(ModelPricingService.class);
        loadBalancer = new CostAwareLoadBalancer(delegate, pricing, null);
    }

    private static ModelRouterProperties.ModelInstance instance(final String id, final String provider,
                                                              final String model) {
        final ModelRouterProperties.ModelInstance instance = new ModelRouterProperties.ModelInstance();
        instance.setName(id);
        instance.setBaseUrl("http://" + id + ".test");
        if (provider != null) {
            final Map<String, String> tags = new HashMap<>();
            tags.put("provider", provider);
            tags.put("model", model);
            instance.setTags(tags);
        }
        return instance;
    }

    private void price(final String provider, final String model,
                       final String inputPerMillion, final String outputPerMillion) {
        when(pricing.lookupCurrent(eq(provider), eq(model))).thenReturn(Optional.of(
                new ModelPrice(new BigDecimal(inputPerMillion), new BigDecimal(outputPerMillion), "USD")));
    }

    @Test
    @DisplayName("COST-001 有价实例中选最低总价，不调用委托策略")
    void picksCheapestTier() {
        price("openai", "gpt-4o", "5.00", "15.00");
        price("openai", "gpt-4o-mini", "0.15", "0.60");
        price("deepseek", "deepseek-chat", "0.27", "1.10");
        final ModelRouterProperties.ModelInstance expensive = instance("a", "openai", "gpt-4o");
        final ModelRouterProperties.ModelInstance cheapest = instance("b", "openai", "gpt-4o-mini");
        final ModelRouterProperties.ModelInstance middle = instance("c", "deepseek", "deepseek-chat");

        final ModelRouterProperties.ModelInstance selected =
                loadBalancer.selectInstance(List.of(expensive, cheapest, middle), "1.2.3.4", "chat");

        assertThat(selected).isSameAs(cheapest);
        verify(delegate, never()).selectInstance(anyList(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("COST-002 同处最低价档时交给委托策略，且只传该档候选")
    void tieDelegatesOnlyTheCheapestTier() {
        price("openai", "gpt-4o-mini", "0.15", "0.60");
        price("deepseek", "deepseek-chat", "0.27", "1.10");
        price("qwen", "qwen-plus", "0.15", "0.60");
        final ModelRouterProperties.ModelInstance first = instance("a", "openai", "gpt-4o-mini");
        final ModelRouterProperties.ModelInstance second = instance("b", "qwen", "qwen-plus");
        final ModelRouterProperties.ModelInstance pricier = instance("c", "deepseek", "deepseek-chat");

        loadBalancer.selectInstance(List.of(first, second, pricier), "ik", "1.2.3.4", "chat");

        verify(delegate).selectInstance(eq(List.of(first, second)), eq("ik"), eq("1.2.3.4"), eq("chat"));
    }

    @Test
    @DisplayName("COST-003 无 provider/model 标签的实例不参与比价，最低价档只剩一个实例时作为兜底并入候选")
    void instancesWithoutTagsAreNotTreatedAsZeroCost() {
        price("openai", "gpt-4o", "5.00", "15.00");
        final ModelRouterProperties.ModelInstance tagged = instance("a", "openai", "gpt-4o");
        final ModelRouterProperties.ModelInstance untagged = instance("b", null, null);
        when(delegate.selectInstance(anyList(), any(), anyString(), anyString())).thenReturn(tagged);

        final ModelRouterProperties.ModelInstance selected =
                loadBalancer.selectInstance(List.of(untagged, tagged), "1.2.3.4", "chat");

        assertThat(selected).isSameAs(tagged);
        verify(delegate).selectInstance(eq(List.of(tagged, untagged)), eq(null), eq("1.2.3.4"), eq("chat"));
    }

    @Test
    @DisplayName("COST-012 最低价与次低价相差在 5% 容忍带内时视为同一档，交给委托策略分散")
    void pricesWithinToleranceShareTheSameTier() {
        price("openai", "gpt-4o-mini", "0.15", "0.60");
        price("deepseek", "deepseek-chat", "0.16", "0.62");
        final ModelRouterProperties.ModelInstance first = instance("a", "openai", "gpt-4o-mini");
        final ModelRouterProperties.ModelInstance second = instance("b", "deepseek", "deepseek-chat");

        loadBalancer.selectInstance(List.of(first, second), "1.2.3.4", "chat");

        verify(delegate).selectInstance(eq(List.of(first, second)), eq(null), eq("1.2.3.4"), eq("chat"));
    }

    @Test
    @DisplayName("COST-013 价差超过容忍带时只选最低价档，不再委托分散")
    void priceGapBeyondToleranceStaysWithTheCheapest() {
        price("openai", "gpt-4o-mini", "0.15", "0.60");
        price("deepseek", "deepseek-chat", "0.27", "1.10");
        final ModelRouterProperties.ModelInstance cheapest = instance("a", "openai", "gpt-4o-mini");
        final ModelRouterProperties.ModelInstance pricier = instance("b", "deepseek", "deepseek-chat");

        final ModelRouterProperties.ModelInstance selected =
                loadBalancer.selectInstance(List.of(cheapest, pricier), "1.2.3.4", "chat");

        assertThat(selected).isSameAs(cheapest);
        verify(delegate, never()).selectInstance(anyList(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("COST-014 不同币种不折算：有价实例出现多种币种时成本维度不参与选择")
    void differentCurrenciesAreNotComparedDirectly() {
        when(pricing.lookupCurrent(eq("openai"), eq("gpt-4o"))).thenReturn(Optional.of(
                new ModelPrice(new BigDecimal("5.00"), new BigDecimal("15.00"), "USD")));
        when(pricing.lookupCurrent(eq("qwen"), eq("qwen-plus"))).thenReturn(Optional.of(
                new ModelPrice(new BigDecimal("0.10"), new BigDecimal("0.20"), "CNY")));
        final ModelRouterProperties.ModelInstance usd = instance("a", "openai", "gpt-4o");
        final ModelRouterProperties.ModelInstance cny = instance("b", "qwen", "qwen-plus");
        when(delegate.selectInstance(anyList(), any(), anyString(), anyString())).thenReturn(usd);

        loadBalancer.selectInstance(List.of(usd, cny), "1.2.3.4", "chat");

        // USD 的 20 与 CNY 的 0.3 不可比：成本维度整体让位，候选不被裁剪也不被排序。
        verify(delegate).selectInstance(eq(List.of(usd, cny)), eq(null), eq("1.2.3.4"), eq("chat"));
    }

    @Test
    @DisplayName("COST-015 价格没有币种时按成本未知处理，不参与比价")
    void missingCurrencyIsTreatedAsUnknownCost() {
        when(pricing.lookupCurrent(anyString(), anyString())).thenReturn(Optional.of(
                new ModelPrice(new BigDecimal("1.00"), new BigDecimal("2.00"), "  ")));
        final ModelRouterProperties.ModelInstance first = instance("a", "openai", "gpt-4o");
        final ModelRouterProperties.ModelInstance second = instance("b", "openai", "gpt-4o");
        when(delegate.selectInstance(anyList(), any(), anyString(), anyString())).thenReturn(second);

        final ModelRouterProperties.ModelInstance selected =
                loadBalancer.selectInstance(List.of(first, second), "1.2.3.4", "chat");

        assertThat(selected).isSameAs(second);
        verify(delegate).selectInstance(eq(List.of(first, second)), eq(null), eq("1.2.3.4"), eq("chat"));
    }

    @Test
    @DisplayName("COST-004 全部实例成本未知时整体退回委托策略，候选不被裁剪")
    void allUnknownDelegatesFullCandidateList() {
        final ModelRouterProperties.ModelInstance one = instance("a", null, null);
        final ModelRouterProperties.ModelInstance two = instance("b", null, null);
        when(delegate.selectInstance(anyList(), any(), anyString(), anyString())).thenReturn(two);

        final ModelRouterProperties.ModelInstance selected =
                loadBalancer.selectInstance(List.of(one, two), "1.2.3.4", "chat");

        assertThat(selected).isSameAs(two);
        verify(delegate).selectInstance(eq(List.of(one, two)), eq(null), eq("1.2.3.4"), eq("chat"));
    }

    @Test
    @DisplayName("COST-005 价格表服务缺失时退化为委托策略，不抛异常")
    void missingPricingServiceDegradesToDelegate() {
        final CostAwareLoadBalancer noPricing =
                new CostAwareLoadBalancer(delegate, null, null);
        final ModelRouterProperties.ModelInstance only = instance("a", "openai", "gpt-4o");
        final ModelRouterProperties.ModelInstance second = instance("b", "openai", "gpt-4o");
        when(delegate.selectInstance(anyList(), any(), anyString(), anyString())).thenReturn(second);

        final ModelRouterProperties.ModelInstance selected =
                noPricing.selectInstance(List.of(only, second), "1.2.3.4", "chat");

        assertThat(selected).isSameAs(second);
    }

    @Test
    @DisplayName("COST-006 查价抛异常按成本未知处理，请求不会被阻断")
    void pricingFailureIsSwallowed() {
        when(pricing.lookupCurrent(anyString(), anyString()))
                .thenThrow(new IllegalStateException("db down"));
        final ModelRouterProperties.ModelInstance one = instance("a", "openai", "gpt-4o");
        final ModelRouterProperties.ModelInstance two = instance("b", "openai", "gpt-4o");
        when(delegate.selectInstance(anyList(), any(), anyString(), anyString())).thenReturn(one);

        final ModelRouterProperties.ModelInstance selected =
                loadBalancer.selectInstance(List.of(one, two), "1.2.3.4", "chat");

        assertThat(selected).isSameAs(one);
        verify(delegate).selectInstance(eq(List.of(one, two)), eq(null), eq("1.2.3.4"), eq("chat"));
    }

    @Test
    @DisplayName("COST-007 单实例直接返回，不查价格表")
    void singleInstanceShortCircuits() {
        final ModelRouterProperties.ModelInstance only = instance("a", "openai", "gpt-4o");

        assertThat(loadBalancer.selectInstance(List.of(only), "1.2.3.4", "chat")).isSameAs(only);
        verify(pricing, never()).lookupCurrent(anyString(), anyString());
    }

    @Test
    @DisplayName("COST-008 空候选列表抛 IllegalArgumentException（与其它策略一致）")
    void emptyInstancesThrows() {
        assertThatThrownBy(() -> loadBalancer.selectInstance(List.of(), "1.2.3.4", "chat"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("No instances available");
    }

    @Nested
    @DisplayName("成本计算细节")
    class CostComputation {

        @Test
        @DisplayName("COST-009 标签键大小写不敏感，值为输入+输出单价之和")
        void tagKeysAreCaseInsensitiveAndCostIsSumOfBothPrices() {
            final ModelRouterProperties.ModelInstance instance = new ModelRouterProperties.ModelInstance();
            final Map<String, String> tags = new HashMap<>();
            tags.put("Provider", "OpenAI");
            tags.put("MODEL", "gpt-4o");
            instance.setTags(tags);
            when(pricing.lookupCurrent("openai", "gpt-4o")).thenReturn(Optional.of(
                    new ModelPrice(new BigDecimal("0.27"), new BigDecimal("1.10"), "USD")));

            assertThat(loadBalancer.totalCostPerMillion(instance))
                    .contains(new BigDecimal("1.37"));
        }

        @Test
        @DisplayName("COST-010 价格表无对应行时成本未知")
        void missingPriceYieldsEmptyCost() {
            when(pricing.lookupCurrent(anyString(), anyString())).thenReturn(Optional.empty());

            assertThat(loadBalancer.totalCostPerMillion(instance("a", "openai", "gpt-4o"))).isEmpty();
        }

        @Test
        @DisplayName("COST-011 委托的调用观测方法全部透传，连接数口径不变")
        void callObservationIsDelegated() {
            final ModelRouterProperties.ModelInstance one = instance("a", "openai", "gpt-4o");

            loadBalancer.recordCall(one);
            loadBalancer.recordCallComplete(one);
            loadBalancer.recordCallFailure(one);
            loadBalancer.recordCallComplete(one, 12L, true);
            loadBalancer.recordCallFailure(one, 34L, "TIMEOUT");

            verify(delegate).recordCall(one);
            verify(delegate).recordCallComplete(one);
            verify(delegate).recordCallFailure(one);
            verify(delegate).recordCallComplete(one, 12L, true);
            verify(delegate).recordCallFailure(one, 34L, "TIMEOUT");
        }
    }
}
