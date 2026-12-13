package org.unreal.modelrouter.router.loadbalancer.impl;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.unreal.modelrouter.monitor.monitoring.collector.MetricsCollector;
import org.unreal.modelrouter.router.cost.ModelPricingService;
import org.unreal.modelrouter.router.cost.ModelPrice;
import org.unreal.modelrouter.router.loadbalancer.LoadBalancer;
import org.unreal.modelrouter.router.model.ModelRouterProperties;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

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
 * <h3>成本口径与可比性</h3>
 * <p>成本是「输入单价 + 输出单价」的等权之和（#1758）：在没有实际 token 配比时这是可解释的
 * 保守假设，真实配比越偏向输出，该口径越低估成本。不同币种之间不做折算，只与字典序最小的
 * 币种比较；其余币种的实例被视为「成本未知」，不参与比价。</p>
 *
 * <h3>为什么无价格实例不剔除</h3>
 * <p>缺 {@code provider}/{@code model}、价格表没有对应行、或调用方根本没启用成本功能时，
 * 该实例被视为「成本未知」，不参与比价。若直接把它们剔除，一旦价格表漏配一个模型就会让
 * 该模型的路由压成单点 —— 成本优化不应改变可用性边界。因此当最低价档只剩一个实例时，
 * 成本未知的实例会作为兜底候选并入委托（#1756）；最低价档有多个实例时不并入，
 * 避免委托策略把请求分到更贵的实例上。全部候选都无价格时整个策略退化为委托策略。</p>
 *
 * <h3>失败语义</h3>
 * <p>查价异常一律降级为「成本未知」（debug 日志），不向上抛：负载均衡处于请求热路径，
 * 价格表不可读不能让请求失败。</p>
 */
public class CostAwareLoadBalancer implements LoadBalancer {

    private static final Logger logger = LoggerFactory.getLogger(CostAwareLoadBalancer.class);

    /** 同一最低价档的成本容忍带：相对最低价的比例（#1757）。 */
    private static final BigDecimal TIER_TOLERANCE_RATIO = new BigDecimal("0.05");

    /** 声明实例所属提供方的标签键。 */
    static final String TAG_PROVIDER = "provider";

    /** 声明实例对应模型名的标签键。 */
    static final String TAG_MODEL = "model";

    private final LoadBalancer delegate;
    private final ModelPricingService pricingService;
    private final MetricsCollector metricsCollector;

    /** 一个实例的价格样本：币种 + 每百万 token 总成本。 */
    private record CostSample(String currency, BigDecimal totalPerMillion) {
    }

    /** 参与比价的实例及其成本。 */
    private record PricedInstance(ModelRouterProperties.ModelInstance instance, BigDecimal totalPerMillion) {
    }

    /**
     * @param delegate       同档成本内的选择策略（不可为 null）
     * @param pricingService 价格表查询服务；可为 {@code null}（此时全部实例成本未知，
     *                       等价于纯委托），用于未启用成本功能的部署
     * @param metricsCollector 指标收集器；可为 {@code null}（测试或未接线时跳过记录）
     */
    public CostAwareLoadBalancer(final LoadBalancer delegate, final ModelPricingService pricingService,
                                 final MetricsCollector metricsCollector) {
        if (delegate == null) {
            throw new IllegalArgumentException("delegate load balancer must not be null");
        }
        this.delegate = delegate;
        this.pricingService = pricingService;
        this.metricsCollector = metricsCollector;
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
            recordSelection(serviceType, instances.get(0));
            return instances.get(0);
        }

        final Map<String, List<PricedInstance>> byCurrency = new LinkedHashMap<>();
        final List<ModelRouterProperties.ModelInstance> unpriced = new ArrayList<>();
        for (ModelRouterProperties.ModelInstance instance : instances) {
            final Optional<CostSample> sample = costSample(instance);
            if (sample.isEmpty()) {
                unpriced.add(instance);
                continue;
            }
            byCurrency.computeIfAbsent(sample.get().currency(), key -> new ArrayList<>())
                    .add(new PricedInstance(instance, sample.get().totalPerMillion()));
        }
        if (byCurrency.isEmpty()) {
            // 全部成本未知：成本维度给不出区分，整份候选交给委托策略。
            recordDelegation(serviceType);
            return delegate.selectInstance(instances, affinityKey, clientIp, serviceType);
        }

        // #1758：跨币种不折算。有价实例出现多种币种时无法排出成本高低，
        // 成本维度整体不参与选择，整份候选交给委托策略 —— 避免用某个币种作武断基准。
        if (byCurrency.size() > 1) {
            logger.debug("成本感知：有价实例存在 {} 种币种，无法折算，成本维度不参与选择", byCurrency.size());
            recordDelegation(serviceType);
            return delegate.selectInstance(instances, affinityKey, clientIp, serviceType);
        }
        final List<PricedInstance> comparable = byCurrency.values().iterator().next();

        final BigDecimal lowest = comparable.stream()
                .map(PricedInstance::totalPerMillion)
                .min(BigDecimal::compareTo)
                .orElseThrow();
        // #1757：最低价与档内第二低价相差不超过 5% 时视为同一档，交给委托策略分散；
        // 价差更大时仍只选最低价档，成本优先的意图不被稀释。
        final BigDecimal ceiling = lowest.add(lowest.multiply(TIER_TOLERANCE_RATIO));
        final List<ModelRouterProperties.ModelInstance> tier = comparable.stream()
                .filter(priced -> priced.totalPerMillion().compareTo(ceiling) <= 0)
                .map(PricedInstance::instance)
                .collect(Collectors.toList());

        final List<ModelRouterProperties.ModelInstance> candidates;
        if (tier.size() == 1 && !unpriced.isEmpty()) {
            // #1756：最低价档只剩一个实例时，把成本未知的实例并入候选兜底；
            // 档内有多个实例时不并入，避免委托策略把请求分到更贵的实例上。
            candidates = new ArrayList<>(tier);
            candidates.addAll(unpriced);
            logger.debug("成本感知：最低价档只有 1 个实例，并入 {} 个成本未知实例兜底", unpriced.size());
        } else {
            candidates = tier;
        }
        if (candidates.size() == 1) {
            recordSelection(serviceType, candidates.get(0));
            return candidates.get(0);
        }
        logger.debug("成本感知：{} 个实例同处最低价档，委托 {} 选择",
                candidates.size(), delegate.getClass().getSimpleName());
        recordDelegation(serviceType);
        return delegate.selectInstance(candidates, affinityKey, clientIp, serviceType);
    }

    /**
     * 记录「由成本档直选」的选择（#1768）：计数归到配置策略 {@code cost_aware} 名下，
     * 而不是被委托策略名下。
     */
    private void recordSelection(final String serviceType, final ModelRouterProperties.ModelInstance instance) {
        if (metricsCollector == null) {
            return;
        }
        try {
            metricsCollector.recordLoadBalancer(serviceType, "cost_aware", instance.getName());
        } catch (RuntimeException e) {
            logger.debug("成本感知：记录选择指标失败: {}", e.getMessage());
        }
    }

    /**
     * 记录一次委托（#1768）：委托本身的选择由被委托策略计数，这里只留「配置 A、生效 B」的信号。
     */
    private void recordDelegation(final String serviceType) {
        if (metricsCollector == null) {
            return;
        }
        try {
            metricsCollector.recordLoadBalancerDelegation(serviceType, "cost_aware", delegateName());
        } catch (RuntimeException e) {
            logger.debug("成本感知：记录委托指标失败: {}", e.getMessage());
        }
    }

    /** 被委托策略的 snake_case 名字（如 {@code least_connections}）。 */
    private String delegateName() {
        return delegate.getClass().getSimpleName()
                .replace("LoadBalancer", "")
                .replaceAll("([a-z])([A-Z])", "$1_$2")
                .toLowerCase(Locale.ROOT);
    }

    /**
     * 实例的每百万 token 总成本（输入单价 + 输出单价）。
     *
     * @return 缺少 {@code provider}/{@code model} 标签、价格表无对应行、或查询异常时返回空
     */
    Optional<BigDecimal> totalCostPerMillion(final ModelRouterProperties.ModelInstance instance) {
        return costSample(instance).map(CostSample::totalPerMillion);
    }

    /**
     * 查询实例的价格样本。
     *
     * @return 缺少 {@code provider}/{@code model} 标签、价格表无对应行、币种缺失、或查询异常时返回空
     */
    private Optional<CostSample> costSample(final ModelRouterProperties.ModelInstance instance) {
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
            final String currency = price.get().currency();
            if (currency == null || currency.isBlank()) {
                // 没有币种就无法判断实例之间是否可比，按成本未知处理。
                return Optional.empty();
            }
            return Optional.of(new CostSample(currency.trim().toUpperCase(Locale.ROOT),
                    price.get().inputPricePerMillion().add(price.get().outputPricePerMillion())));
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
