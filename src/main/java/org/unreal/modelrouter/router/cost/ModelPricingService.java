package org.unreal.modelrouter.router.cost;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.unreal.modelrouter.persistence.jpa.entity.ModelPricingEntity;
import org.unreal.modelrouter.persistence.jpa.repository.ModelPricingRepository;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 模型查价服务。
 *
 * <p>两个入口的差别很关键：</p>
 * <ul>
 *   <li>{@link #lookupCurrent} —— 现在生效的价，带 60 秒缓存。写入路径（记录用量时算成本）
 *       走这里，避免每次调用都查库。</li>
 *   <li>{@link #lookupAt} —— 指定时间点的价，<b>不缓存</b>。回算历史成本时用，缓存会把
 *       「按当时的价」变成「按缓存里的价」。</li>
 * </ul>
 *
 * <p>降级语义：查价失败（库不可用、价格行脏数据）一律返回 {@link Optional#empty()} 并打
 * warn —— 成本算不出来不能连累主请求。</p>
 *
 * @author JAiRouter Team
 */
@Slf4j
@Service
public class ModelPricingService {

    /** 价格缓存有效期。价格是低频变更的配置，60 秒的滞后可以接受。 */
    private static final Duration CACHE_TTL = Duration.ofSeconds(60);

    /** 判定「这次写入是否就是现在」的窗口：此窗口内走缓存，之外按时间点直查。 */
    private static final Duration RECENT_WINDOW = Duration.ofSeconds(60);

    /**
     * 导入配置时未指定生效时间所用的基线：语义是「这条价格从很早以前就有效」，
     * 重复启动不会因为「现在」不同而不断新增行。改价请显式给出新的 {@code effectiveFrom}。
     */
    static final LocalDateTime BASELINE_EFFECTIVE_FROM = LocalDateTime.of(1970, 1, 1, 0, 0);

    private static final int CACHE_MAX_SIZE = 2048;

    private final ModelPricingRepository pricingRepository;

    /**
     * 写入事务模板（REQUIRES_NEW）。
     *
     * <p>#1864：原先 {@code @Transactional} 方法内 catch {@link DataIntegrityViolationException}
     * 捕不到 —— 新实体只 persist、冲突在方法返回后的提交 flush 时才抛（同仓 #1453 判据）。
     * 改为 REQUIRES_NEW 模板后提交点落在调用之内，重试分支才能生效。</p>
     */
    private final TransactionTemplate transactionTemplate;

    private final Cache<String, Optional<ModelPrice>> currentPriceCache = Caffeine.newBuilder()
            .expireAfterWrite(CACHE_TTL)
            .maximumSize(CACHE_MAX_SIZE)
            .build();

    public ModelPricingService(final ModelPricingRepository pricingRepository,
                               final PlatformTransactionManager transactionManager) {
        this.pricingRepository = pricingRepository;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.transactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * 查询某模型现在生效的价格（带缓存）。
     *
     * @param provider  供应商
     * @param modelName 模型名
     * @return 生效价格；未配置或查询失败时为空
     */
    public Optional<ModelPrice> lookupCurrent(final String provider, final String modelName) {
        if (isBlank(provider) || isBlank(modelName)) {
            return Optional.empty();
        }
        // issue #1815：与 findPrices() 保持一致，前后空白不参与缓存键与数据库匹配，
        // 否则 "openai " 与 "openai" 会各占一个缓存桶，并绕过大小写不敏感的库查询。
        final String normalizedProvider = provider.trim();
        final String normalizedModel = modelName.trim();
        final String key = cacheKey(normalizedProvider, normalizedModel);
        try {
            return currentPriceCache.get(key,
                    ignored -> queryPriceOrThrow(normalizedProvider, normalizedModel, LocalDateTime.now()));
        } catch (RuntimeException ex) {
            // 查询失败不写缓存：否则一次 DB 抖动会把「无价格」缓存 60 秒，期间全部成本被记成未定价（#1813）。
            log.warn("查询模型价格失败，本次按「无价格」处理且不缓存：provider={}, model={}, error={}",
                    normalizedProvider, normalizedModel, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 查询某模型在指定时间点生效的价格（不缓存）。
     *
     * @param provider  供应商
     * @param modelName 模型名
     * @param at        时间点
     * @return 生效价格；未配置、时间点为空或查询失败时为空
     */
    public Optional<ModelPrice> lookupAt(final String provider, final String modelName, final LocalDateTime at) {
        if (isBlank(provider) || isBlank(modelName) || at == null) {
            return Optional.empty();
        }
        return queryPrice(provider.trim(), modelName.trim(), at);
    }

    /**
     * 写入或更新一条价格。
     *
     * <p>以 {@code provider + modelName + effectiveFrom} 为唯一键：同一个键重复导入只覆盖价格，
     * 不新增行；要「改价而不改历史」必须换一个 {@code effectiveFrom}。
     *</p>
     *
     * <p>币种在此统一归一（去空白、转大写，留空按 USD），所有写入路径（管理端点、yml 导入）
     * 都经过这里，保证同一币种不会因为大小写不同而在统计里分成两桶。</p>
     *
     * @param provider             供应商
     * @param modelName            模型名
     * @param inputPricePerMillion 输入单价（每百万 token）
     * @param outputPricePerMillion 输出单价（每百万 token）
     * @param currency             币种；留空或空白按 USD
     * @param effectiveFrom        生效时间；为 {@code null} 时用基线时间
     */
    public void upsert(final String provider, final String modelName,
                       final BigDecimal inputPricePerMillion,
                       final BigDecimal outputPricePerMillion,
                       final String currency, final LocalDateTime effectiveFrom) {
        final String normalizedProvider = provider.trim();
        final String normalizedModel = modelName.trim();
        final String normalizedCurrency = normalizeCurrency(currency);
        if (!PricingCurrencies.isSupported(normalizedCurrency)) {
            throw new IllegalArgumentException("不支持的币种: " + currency
                    + "（支持 " + PricingCurrencies.SUPPORTED + "）");
        }
        final LocalDateTime effective = effectiveFrom != null ? effectiveFrom : BASELINE_EFFECTIVE_FROM;
        final ModelPricingEntity entity = pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEffectiveFrom(
                        normalizedProvider, normalizedModel, effective)
                .orElseGet(() -> ModelPricingEntity.builder()
                        .provider(normalizedProvider)
                        .modelName(normalizedModel)
                        .effectiveFrom(effective)
                        .enabled(true)
                        .build());
        entity.setInputPricePerMillion(inputPricePerMillion);
        entity.setOutputPricePerMillion(outputPricePerMillion);
        entity.setCurrency(normalizedCurrency);
        entity.setEnabled(true);
        // 先失效再写：写库失败时缓存已清，下一次读会重新查库拿到真实值（#1812）；
        // 反过来（先写后失效）在写失败时会留下与库不一致的旧缓存。
        invalidate(normalizedProvider, normalizedModel);
        // issue #1816：「先查后插」在并发下会同时落到 insert，撞上唯一约束
        // uk_model_pricing_provider_model_effective。撞键说明另一条请求刚建好同一行，
        // 重查一次改成更新即可；重查仍为空才把原异常抛出去（真异常不能吞）。
        // #1864：唯一键冲突在提交 flush 时才抛，必须让提交点落在 try 内（REQUIRES_NEW 模板）。
        try {
            transactionTemplate.executeWithoutResult(status -> pricingRepository.save(entity));
        } catch (DataIntegrityViolationException conflict) {
            transactionTemplate.executeWithoutResult(status -> {
                final ModelPricingEntity existing = pricingRepository
                        .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEffectiveFrom(
                                normalizedProvider, normalizedModel, effective)
                        .orElseThrow(() -> conflict);
                existing.setInputPricePerMillion(inputPricePerMillion);
                existing.setOutputPricePerMillion(outputPricePerMillion);
                existing.setCurrency(normalizedCurrency);
                existing.setEnabled(true);
                pricingRepository.save(existing);
            });
        }
        invalidate(normalizedProvider, normalizedModel);
    }

    /**
     * 归一币种：去空白、转大写；留空按 {@link PricingCurrencies#DEFAULT}。
     *
     * @param currency 原始币种
     * @return 归一后的币种，永不为 {@code null}
     */
    public static String normalizeCurrency(final String currency) {
        return PricingCurrencies.normalize(currency);
    }

    /**
     * 记录用量时的查价入口。
     *
     * <p>绝大多数写入的 {@code at} 就是「刚才」，走带缓存的 {@link #lookupCurrent} 避免每条用量
     * 都打一次库；只有补录历史区间（{@code at} 明显早于现在）才按时间点直查，保证按当时的价算。
     *
     * @param provider  供应商
     * @param modelName 模型名
     * @param at        用量发生时间；为空时按现在处理
     * @return 生效价格；未配置时为空
     */
    public Optional<ModelPrice> lookupForRecord(final String provider, final String modelName,
                                              final LocalDateTime at) {
        if (at == null) {
            return lookupCurrent(provider, modelName);
        }
        final Duration distance = Duration.between(at, LocalDateTime.now()).abs();
        if (distance.compareTo(RECENT_WINDOW) <= 0) {
            return lookupCurrent(provider, modelName);
        }
        return lookupAt(provider, modelName, at);
    }

    /**
     * 清掉某模型的价格缓存。价格被修改后调用，让改动立即生效。
     *
     * @param provider  供应商
     * @param modelName 模型名
     */
    public void invalidate(final String provider, final String modelName) {
        if (isBlank(provider) || isBlank(modelName)) {
            return;
        }
        currentPriceCache.invalidate(cacheKey(provider.trim(), modelName.trim()));
    }

    /**
     * 清空全部价格缓存。
     */
    /**
     * 管理面：全部价格行（按供应商、模型、生效时间倒序）。
     *
     * @return 价格行视图列表
     */
    public List<ModelPricingView> listAll() {
        return pricingRepository.findAllByOrderByProviderAscModelNameAscEffectiveFromDesc()
                .stream()
                .map(ModelPricingView::of)
                .toList();
    }

    /**
     * 管理面：按可选条件查询价格行。
     *
     * <p>provider 与 modelName 都给出时查该组合的历史；只给一个时按单维过滤
     * （不会因为另一维为空而退化成「返回全部」）；都不给时返回全部。</p>
     *
     * @param provider  供应商，可为空
     * @param modelName 模型名，可为空
     * @return 价格行视图列表
     */
    public List<ModelPricingView> findPrices(final String provider, final String modelName) {
        final boolean hasProvider = !isBlank(provider);
        final boolean hasModel = !isBlank(modelName);
        if (hasProvider && hasModel) {
            return historyOf(provider.trim(), modelName.trim());
        }
        if (hasProvider) {
            return pricingRepository
                    .findByProviderIgnoreCaseOrderByModelNameAscEffectiveFromDesc(provider.trim())
                    .stream()
                    .map(ModelPricingView::of)
                    .toList();
        }
        if (hasModel) {
            return pricingRepository
                    .findByModelNameIgnoreCaseOrderByProviderAscEffectiveFromDesc(modelName.trim())
                    .stream()
                    .map(ModelPricingView::of)
                    .toList();
        }
        return listAll();
    }

    /**
     * 管理面：某供应商某模型的价格历史。
     *
     * @param provider  供应商
     * @param modelName 模型名
     * @return 价格行视图列表
     */
    public List<ModelPricingView> historyOf(final String provider, final String modelName) {
        return pricingRepository
                .findByProviderIgnoreCaseAndModelNameIgnoreCaseOrderByEffectiveFromDesc(provider, modelName)
                .stream()
                .map(ModelPricingView::of)
                .toList();
    }

    /**
     * 管理面：删除一行价格。
     *
     * <p>删除后立即失效该供应商+模型的查价缓存，否则被删价格还能在缓存里活 60 秒。</p>
     *
     * @param id 行 id
     * @return 是否真的删掉了一行
     */
    @Transactional
    public boolean delete(final long id) {
        final Optional<ModelPricingEntity> entity = pricingRepository.findById(id);
        if (entity.isEmpty()) {
            return false;
        }
        final ModelPricingEntity row = entity.get();
        // 同 upsert：先失效再删，删除失败也不留「已删价格仍在缓存里」的旧值（#1812）。
        invalidate(row.getProvider(), row.getModelName());
        pricingRepository.delete(row);
        log.info("删除价格行 id={} provider={} model={}", id, row.getProvider(), row.getModelName());
        return true;
    }

    public void invalidateAll() {
        currentPriceCache.invalidateAll();
    }

    /**
     * 直查（不缓存，异常降级为空）：供 {@link #lookupAt} 等按时间点查询使用。
     */
    private Optional<ModelPrice> queryPrice(final String provider, final String modelName, final LocalDateTime at) {
        try {
            return queryPriceOrThrow(provider, modelName, at);
        } catch (RuntimeException ex) {
            log.warn("查询模型价格失败，按「无价格」处理：provider={}, model={}, at={}, error={}",
                    provider, modelName, at, ex.getMessage());
            return Optional.empty();
        }
    }

    /**
     * 查库；失败时抛出，让调用方决定是否缓存（{@link #lookupCurrent} 用它保证异常结果不进缓存）。
     */
    private Optional<ModelPrice> queryPriceOrThrow(final String provider, final String modelName,
                                                   final LocalDateTime at) {
        return pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        provider, modelName, at)
                .flatMap(entity -> Optional.ofNullable(toPrice(entity)));
    }

    private static ModelPrice toPrice(final ModelPricingEntity entity) {
        if (entity.getInputPricePerMillion() == null || entity.getOutputPricePerMillion() == null) {
            // 列是 NOT NULL，能读到 null 只可能是脏数据；宁可当「无价格」也不算出 0
            log.warn("价格行缺少单价，按「无价格」处理：id={}, provider={}, model={}",
                    entity.getId(), entity.getProvider(), entity.getModelName());
            return null;
        }
        return new ModelPrice(
                entity.getInputPricePerMillion(),
                entity.getOutputPricePerMillion(),
                entity.getCurrency());
    }

    private static String cacheKey(final String provider, final String modelName) {
        return (provider.trim() + '\u0000' + modelName.trim()).toLowerCase(Locale.ROOT);
    }

    private static boolean isBlank(final String value) {
        return value == null || value.trim().isEmpty();
    }
}
