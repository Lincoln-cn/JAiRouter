package org.unreal.modelrouter.router.loadbalancer.impl;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.unreal.modelrouter.router.cost.ModelPricingService;
import org.unreal.modelrouter.router.cost.ModelPrice;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancer;
import org.unreal.modelrouter.router.model.ModelRouterProperties;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 成本感知负载均衡策略（issue #1729，v3.9.5+）。
 *
 * <p>在候选实例中优先选择「每百万 token 成本」最低的那一档，同一档内交给装饰的
 * 委托策略（默认 {@link LeastConnectionsLoadBalancer}）决定，从而同时保留
 * 成本优先与等成本时的负载分散。</p>
 *
 * <h3>成本从哪里来</h3>
 * <p>实例的 {@code tags} 里读 {@code provider} 与 {@code model} 两个键
 * （键名大小写不敏感），再用 {@link ModelPricingService#lookupCurrent(String, String)}
 * 查价格表；成本 = 输入单价 + 输出单价（按每百万 token 计，两者等权）。
 * 语义与 {@code X-JAiRouter-Tags} 的准入规则一致：客户端无法用请求头注入
 * {@code provider}/{@code model}（issue #1734 起 header 侧只接受 {@code x-} 前缀），
 * 因此成本维度只能由管理员在 {@code services.yml} 里声明。</p>
 *
 * <h3>为什么无价格实例不剔除</h3>
 * <p>缺 {@code provider}/{@code model}、价格表没有对应行、或调用方根本没启用成本功能时，
 * 该实例被视为「成本未知」，排在所有有价格实例之后<b>但仍在候选内</b>。
 * 若直接把它们剔除，一旦价格表漏配一个模型就会让该模型的路由 404 —— 成本优化不应
 * 改变可用性边界。全部候选都无价格时整个策略退化为委托策略的选择结果。</p>
 *
 * <h3>失败语义</h3>
 * <p>查价异常一律降级为「成本未知」（debug 日志），不向上抛：负载均衡处于请求热路径，
 * 价格表不可读不能让请求失败。</p>
 */
public class CostAwareLoadBalancer implements LoadBalancer {

    private static final Logger logger = LoggerFactory.getLogger(CostAwareLoadBalancer.class);

    /** 声明实例所属提供方的标签键。 */
    static final String TAG_PROVIDER = "provider";

    /** 声明实例对应模型名的标签键。 */
    static final String TAG_MODEL = "model";

    private final LoadBalancer delegate;
    private final ModelPricingService pricingService;

    /**
     * @param delegate       同档成本内的选择策略（不可为 null）
     * @param pricingService 价格表查询服务；可为 {@code null}（此时全部实例成本未知，
     *                       等价于纯委托），用于未启用成本功能的部署
     */
    public CostAwareLoadBalancer(final LoadBalancer delegate, final ModelPricingService pricingService) {
        if (delegate == null) {
            throw new IllegalArgumentException("delegate load balancer must not be null");
        }
        this.delegate = delegate;
        this.pricingService = pricingService;
    }

    @Override
    public ModelRouterProperties.ModelInstance selectInstance(
            final List<ModelRouterProperties.ModelInstance> instances,
            final String clientIp) {
        return selectInstance(instances, clientIp, "unknown");
    }

    @Override
    public ModelRouterProperties.ModelInstance selectInstance(
            final List<ModelRouterProperties.ModelInstance> instances,
            final String clientIp, final String serviceType) {
        return selectInstance(instances, null, clientIp, serviceType);
    }

    @Override
    public ModelRouterProperties.ModelInstance selectInstance(
            final List<ModelRouterProperties.ModelInstance> instances,
            final String affinityKey, final String clientIp, final String serviceType) {
        if (instances == null || instances.isEmpty()) {
            logger.warn("No instances available for cost-aware selection");
            throw new IllegalArgumentException("No instances available");
        }
        if (instances.size() == 1) {
            return instances.get(0);
        }

        final List<ModelRouterProperties.ModelInstance> cheapest = cheapestTier(instances);
        if (cheapest.isEmpty() || cheapest.size() == instances.size()) {
            // 全部成本未知，或全部同价 —— 成本维度给不出区分，交给委托策略。
            return delegate.selectInstance(instances, affinityKey, clientIp, serviceType);
        }
        if (cheapest.size() == 1) {
            return cheapest.get(0);
        }
        logger.debug("成本感知：{} 个实例同处最低价档，委托 {} 选择",
                cheapest.size(), delegate.getClass().getSimpleName());
        return delegate.selectInstance(cheapest, affinityKey, clientIp, serviceType);
    }

    /**
     * 取最低成本那一档的实例。
     *
     * <p>无价格实例不参与比价：只要存在任意一个有价实例，无价实例就不会进入返回集合
     * （等价于排在有价实例之后、且不会被选中）。</p>
     */
    private List<ModelRouterProperties.ModelInstance> cheapestTier(
            final List<ModelRouterProperties.ModelInstance> instances) {
        BigDecimal lowest = null;
        final List<ModelRouterProperties.ModelInstance> tier = new ArrayList<>();
        for (ModelRouterProperties.ModelInstance instance : instances) {
            final Optional<BigDecimal> cost = totalCostPerMillion(instance);
            if (cost.isEmpty()) {
                continue;
            }
            final BigDecimal value = cost.get();
            if (lowest == null || value.compareTo(lowest) < 0) {
                lowest = value;
                tier.clear();
                tier.add(instance);
            } else if (value.compareTo(lowest) == 0) {
                tier.add(instance);
            }
        }
        return tier;
    }

    /**
     * 实例的每百万 token 总成本（输入单价 + 输出单价）。
     *
     * @return 缺少 {@code provider}/{@code model} 标签、价格表无对应行、或查询异常时返回空
     */
    Optional<BigDecimal> totalCostPerMillion(final ModelRouterProperties.ModelInstance instance) {
        if (instance == null || pricingService == null) {
            return Optional.empty();
        }
        final Map<String, String> tags = instance.getTags();
        if (tags == null || tags.isEmpty()) {
            return Optional.empty();
        }
        final String provider = tagValue(tags, TAG_PROVIDER);
        final String model = tagValue(tags, TAG_MODEL);
        if (provider == null || model == null) {
            return Optional.empty();
        }
        try {
            final Optional<ModelPrice> price = pricingService.lookupCurrent(provider, model);
            if (price.isEmpty()) {
                return Optional.empty();
            }
            return Optional.of(price.get().inputPricePerMillion()
                    .add(price.get().outputPricePerMillion()));
        } catch (RuntimeException e) {
            logger.debug("成本感知：查询价格失败（provider={}, model={}），按成本未知处理: {}",
                    provider, model, e.getMessage());
            return Optional.empty();
        }
    }

    private static String tagValue(final Map<String, String> tags, final String key) {
        for (Map.Entry<String, String> entry : tags.entrySet()) {
            if (entry.getKey() != null && key.equalsIgnoreCase(entry.getKey().trim())) {
                final String value = entry.getValue() == null ? null : entry.getValue().trim();
                return value == null || value.isEmpty() ? null : value.toLowerCase(Locale.ROOT);
            }
        }
        return null;
    }

    /* ---------------- 调用观测：全部委托，保持 connectionCounts 口径一致 ---------------- */

    @Override
    public void recordCall(final ModelRouterProperties.ModelInstance instance) {
        delegate.recordCall(instance);
    }

    @Override
    public void recordCallComplete(final ModelRouterProperties.ModelInstance instance) {
        delegate.recordCallComplete(instance);
    }

    @Override
    public void recordCallFailure(final ModelRouterProperties.ModelInstance instance) {
        delegate.recordCallFailure(instance);
    }

    @Override
    public void recordCallComplete(final ModelRouterProperties.ModelInstance instance,
                                   final long durationMs, final boolean success) {
        delegate.recordCallComplete(instance, durationMs, success);
    }

    @Override
    public void recordCallFailure(final ModelRouterProperties.ModelInstance instance,
                                  final long durationMs, final String errorCode) {
        delegate.recordCallFailure(instance, durationMs, errorCode);
    }
}
