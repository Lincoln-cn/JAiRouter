package org.unreal.modelrouter.router.cost;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.PlatformTransactionManager;
import org.unreal.modelrouter.persistence.jpa.entity.ModelPricingEntity;
import org.unreal.modelrouter.persistence.jpa.repository.ModelPricingRepository;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 查价服务的行为测试。
 *
 * <p>守四件事：命中能转成 {@link ModelPrice}、未配置返回空、缓存只查一次库、
 * 查价异常不把异常抛给调用方（成本算不出来不能连累主请求）。</p>
 */
@ExtendWith(MockitoExtension.class)
class ModelPricingServiceTest {

    @Mock
    private ModelPricingRepository pricingRepository;

    @Mock
    private PlatformTransactionManager transactionManager;

    private ModelPricingService service;

    @BeforeEach
    void setUp() {
        service = new ModelPricingService(pricingRepository, transactionManager);
    }

    @Test
    @DisplayName("命中价格时转成模型价格快照")
    void mapsEntityToPrice() {
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        eq("openai"), eq("gpt-4o"), any(LocalDateTime.class)))
                .thenReturn(Optional.of(entity("openai", "gpt-4o", "2.50", "10.00", "USD")));

        final Optional<ModelPrice> price = service.lookupCurrent("openai", "gpt-4o");

        assertThat(price).isPresent();
        assertThat(price.orElseThrow().inputPricePerMillion()).isEqualByComparingTo("2.50");
        assertThat(price.orElseThrow().outputPricePerMillion()).isEqualByComparingTo("10.00");
        assertThat(price.orElseThrow().currency()).isEqualTo("USD");
    }

    @Test
    @DisplayName("未配置价格时返回空，而不是造一个 0 价")
    void returnsEmptyWhenNotConfigured() {
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        any(), any(), any(LocalDateTime.class)))
                .thenReturn(Optional.empty());

        assertThat(service.lookupCurrent("openai", "unknown-model")).isEmpty();
    }

    @Test
    @DisplayName("同一模型重复查价只打一次库（缓存生效）")
    void cachesCurrentPrice() {
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        any(), any(), any(LocalDateTime.class)))
                .thenReturn(Optional.of(entity("openai", "gpt-4o", "2.50", "10.00", "USD")));

        service.lookupCurrent("openai", "gpt-4o");
        service.lookupCurrent("openai", "gpt-4o");

        verify(pricingRepository, times(1))
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        any(), any(), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("invalidate 之后重新查库，价格改动立即生效")
    void invalidateForcesReload() {
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        any(), any(), any(LocalDateTime.class)))
                .thenReturn(Optional.of(entity("openai", "gpt-4o", "2.50", "10.00", "USD")));

        service.lookupCurrent("openai", "gpt-4o");
        service.invalidate("openai", "gpt-4o");
        service.lookupCurrent("openai", "gpt-4o");

        verify(pricingRepository, times(2))
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        any(), any(), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("查库抛异常时降级为空，不把异常抛给调用方")
    void degradesOnRepositoryFailure() {
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        any(), any(), any(LocalDateTime.class)))
                .thenThrow(new IllegalStateException("db down"));

        assertThat(service.lookupCurrent("openai", "gpt-4o")).isEmpty();
    }

    @Test
    @DisplayName("lookupAt 不吃缓存，每次都按传入时间点查库")
    void lookupAtAlwaysQueriesDatabase() {
        final LocalDateTime at = LocalDateTime.of(2025, 1, 1, 0, 0);
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        eq("openai"), eq("gpt-4o"), eq(at)))
                .thenReturn(Optional.of(entity("openai", "gpt-4o", "1.00", "2.00", "USD")));

        service.lookupAt("openai", "gpt-4o", at);
        service.lookupAt("openai", "gpt-4o", at);

        verify(pricingRepository, times(2))
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        eq("openai"), eq("gpt-4o"), eq(at));
    }

    @Test
    @DisplayName("供应商或模型为空时直接返回空，不查库")
    void blankInputSkipsQuery() {
        assertThat(service.lookupCurrent(null, "gpt-4o")).isEmpty();
        assertThat(service.lookupCurrent("openai", "  ")).isEmpty();
        assertThat(service.lookupAt("openai", "gpt-4o", null)).isEmpty();

        verify(pricingRepository, times(0))
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        any(), any(), any());
    }

    private static ModelPricingEntity entity(final String provider, final String model,
                                             final String input, final String output, final String currency) {
        return ModelPricingEntity.builder()
                .id(1L)
                .provider(provider)
                .modelName(model)
                .inputPricePerMillion(new BigDecimal(input))
                .outputPricePerMillion(new BigDecimal(output))
                .currency(currency)
                .effectiveFrom(LocalDateTime.now().minusDays(1))
                .enabled(true)
                .build();
    }
    @Test
    @DisplayName("近实时用量走缓存：连着写两条只查一次库")
    void lookupForRecordUsesCacheForRecentUsage() {
        when(pricingRepository.findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                eq("openai"), eq("gpt-4o"), any(LocalDateTime.class)))
                .thenReturn(Optional.of(entity("openai", "gpt-4o", "2.50", "10.00", "USD")));

        service.lookupForRecord("openai", "gpt-4o", LocalDateTime.now());
        service.lookupForRecord("openai", "gpt-4o", LocalDateTime.now());

        verify(pricingRepository, times(1)).findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                eq("openai"), eq("gpt-4o"), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("补录历史用量：按发生时间直查，不吃「现在」的缓存")
    void lookupForRecordQueriesByTimestampForBackfill() {
        when(pricingRepository.findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                eq("openai"), eq("gpt-4o"), any(LocalDateTime.class)))
                .thenReturn(Optional.of(entity("openai", "gpt-4o", "2.50", "10.00", "USD")));
        final LocalDateTime history = LocalDateTime.now().minusDays(30);

        service.lookupCurrent("openai", "gpt-4o");
        service.lookupForRecord("openai", "gpt-4o", history);

        verify(pricingRepository, times(2)).findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                eq("openai"), eq("gpt-4o"), any(LocalDateTime.class));
        verify(pricingRepository).findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                eq("openai"), eq("gpt-4o"), eq(history));
    }

    @Test
    @DisplayName("写入新价格时插一行，未给生效时间用基线时间")
    void upsertInsertsNewPrice() {
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEffectiveFrom(
                        eq("openai"), eq("gpt-4o"), eq(ModelPricingService.BASELINE_EFFECTIVE_FROM)))
                .thenReturn(Optional.empty());

        service.upsert("openai", "gpt-4o", new BigDecimal("2.50"), new BigDecimal("10.00"), "USD", null);

        final ArgumentCaptor<ModelPricingEntity> captor = ArgumentCaptor.forClass(ModelPricingEntity.class);
        verify(pricingRepository).save(captor.capture());
        final ModelPricingEntity saved = captor.getValue();
        assertThat(saved.getId()).isNull();
        assertThat(saved.getEffectiveFrom()).isEqualTo(ModelPricingService.BASELINE_EFFECTIVE_FROM);
        assertThat(saved.getInputPricePerMillion()).isEqualByComparingTo("2.50");
        assertThat(saved.getCurrency()).isEqualTo("USD");
        assertThat(saved.isEnabled()).isTrue();
    }

    @Test
    @DisplayName("同键重复写入只改价不新增行，并让缓存失效")
    void upsertOverwritesExistingPriceAndInvalidatesCache() {
        final LocalDateTime effective = LocalDateTime.of(2026, 1, 1, 0, 0);
        final ModelPricingEntity existing = ModelPricingEntity.builder()
                .id(7L)
                .provider("openai")
                .modelName("gpt-4o")
                .inputPricePerMillion(new BigDecimal("2.50"))
                .outputPricePerMillion(new BigDecimal("10.00"))
                .currency("USD")
                .effectiveFrom(effective)
                .enabled(true)
                .build();
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEffectiveFrom(
                        eq("openai"), eq("gpt-4o"), eq(effective)))
                .thenReturn(Optional.of(existing));
        service.lookupCurrent("openai", "gpt-4o");

        service.upsert("openai", "gpt-4o", new BigDecimal("9.99"), new BigDecimal("19.99"), "USD", effective);

        final ArgumentCaptor<ModelPricingEntity> captor = ArgumentCaptor.forClass(ModelPricingEntity.class);
        verify(pricingRepository).save(captor.capture());
        assertThat(captor.getValue().getId()).isEqualTo(7L);
        assertThat(captor.getValue().getInputPricePerMillion()).isEqualByComparingTo("9.99");
        assertThat(captor.getValue().getOutputPricePerMillion()).isEqualByComparingTo("19.99");

        // 缓存已被 invalidate：再查一次库
        service.lookupCurrent("openai", "gpt-4o");
        verify(pricingRepository, times(2))
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        any(), any(), any(LocalDateTime.class));
    }


    @Test
    @DisplayName("issue #1816：并发插入撞唯一约束时重查改更新，不把异常抛给调用方")
    void upsertRecoversFromConcurrentInsert() {
        final LocalDateTime effective = ModelPricingService.BASELINE_EFFECTIVE_FROM;
        final ModelPricingEntity createdByPeer = ModelPricingEntity.builder()
                .id(9L)
                .provider("openai")
                .modelName("gpt-4o")
                .inputPricePerMillion(new BigDecimal("1.00"))
                .outputPricePerMillion(new BigDecimal("2.00"))
                .currency("USD")
                .effectiveFrom(effective)
                .enabled(true)
                .build();
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEffectiveFrom(
                        any(), any(), any()))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(createdByPeer));
        when(pricingRepository.save(any()))
                .thenThrow(new DataIntegrityViolationException("uk_model_pricing_provider_model_effective"))
                .thenAnswer(invocation -> invocation.getArgument(0));

        service.upsert("openai", "gpt-4o", new BigDecimal("3.00"), new BigDecimal("4.00"), "USD", null);

        verify(pricingRepository, times(2)).save(any());
        assertThat(createdByPeer.getInputPricePerMillion()).isEqualByComparingTo("3.00");
        assertThat(createdByPeer.getOutputPricePerMillion()).isEqualByComparingTo("4.00");
    }

    @Test
    @DisplayName("issue #1864：提交阶段才抛的唯一约束冲突也会触发重查改更新")
    void upsertRecoversFromCommitTimeConflict() {
        final LocalDateTime effective = ModelPricingService.BASELINE_EFFECTIVE_FROM;
        final ModelPricingEntity createdByPeer = ModelPricingEntity.builder()
                .id(9L)
                .provider("openai")
                .modelName("gpt-4o")
                .inputPricePerMillion(new BigDecimal("1.00"))
                .outputPricePerMillion(new BigDecimal("2.00"))
                .currency("USD")
                .effectiveFrom(effective)
                .enabled(true)
                .build();
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEffectiveFrom(
                        any(), any(), any()))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(createdByPeer));
        when(pricingRepository.save(any())).thenAnswer(invocation -> invocation.getArgument(0));
        doThrow(new DataIntegrityViolationException("uk_model_pricing_provider_model_effective"))
                .doNothing()
                .when(transactionManager).commit(any());

        service.upsert("openai", "gpt-4o", new BigDecimal("3.00"), new BigDecimal("4.00"), "USD", null);

        verify(transactionManager, times(2)).commit(any());
        verify(pricingRepository, times(2)).save(any());
        assertThat(createdByPeer.getInputPricePerMillion()).isEqualByComparingTo("3.00");
        assertThat(createdByPeer.getOutputPricePerMillion()).isEqualByComparingTo("4.00");
    }

    @Test
    @DisplayName("管理面 listAll：实体映射成带 id 与生效时间的视图")
    void listAllMapsEntitiesToViews() {
        final ModelPricingEntity row = ModelPricingEntity.builder()
                .id(11L)
                .provider("openai")
                .modelName("gpt-4o")
                .inputPricePerMillion(new BigDecimal("2.50"))
                .outputPricePerMillion(new BigDecimal("10.00"))
                .currency("USD")
                .effectiveFrom(LocalDateTime.of(2026, 1, 1, 0, 0))
                .enabled(true)
                .build();
        when(pricingRepository.findAllByOrderByProviderAscModelNameAscEffectiveFromDesc())
                .thenReturn(List.of(row));

        final List<ModelPricingView> views = service.listAll();

        assertThat(views).hasSize(1);
        assertThat(views.get(0).id()).isEqualTo(11L);
        assertThat(views.get(0).provider()).isEqualTo("openai");
        assertThat(views.get(0).modelName()).isEqualTo("gpt-4o");
        assertThat(views.get(0).inputPricePerMillion()).isEqualByComparingTo("2.50");
        assertThat(views.get(0).effectiveFrom()).isEqualTo(LocalDateTime.of(2026, 1, 1, 0, 0));
    }

    @Test
    @DisplayName("管理面 historyOf：按 provider + model 查历史")
    void historyOfDelegatesToRepository() {
        when(pricingRepository
                .findByProviderIgnoreCaseAndModelNameIgnoreCaseOrderByEffectiveFromDesc("openai", "gpt-4o"))
                .thenReturn(List.of());

        assertThat(service.historyOf("openai", "gpt-4o")).isEmpty();
        verify(pricingRepository)
                .findByProviderIgnoreCaseAndModelNameIgnoreCaseOrderByEffectiveFromDesc("openai", "gpt-4o");
    }

    @Test
    @DisplayName("删除不存在的行返回 false 且不落删除")
    void deleteMissingRowReturnsFalse() {
        when(pricingRepository.findById(9L)).thenReturn(Optional.empty());

        assertThat(service.delete(9L)).isFalse();
        verify(pricingRepository, never()).delete(any(ModelPricingEntity.class));
    }

    @Test
    @DisplayName("删除存在的行后失效该组合的查价缓存")
    void deleteExistingRowInvalidatesCache() {
        final LocalDateTime effective = LocalDateTime.of(2026, 1, 1, 0, 0);
        final ModelPricingEntity row = ModelPricingEntity.builder()
                .id(5L)
                .provider("openai")
                .modelName("gpt-4o")
                .inputPricePerMillion(new BigDecimal("2.50"))
                .outputPricePerMillion(new BigDecimal("10.00"))
                .currency("USD")
                .effectiveFrom(effective)
                .enabled(true)
                .build();
        when(pricingRepository.findById(5L)).thenReturn(Optional.of(row));
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        eq("openai"), eq("gpt-4o"), any(LocalDateTime.class)))
                .thenReturn(Optional.of(row));
        service.lookupCurrent("openai", "gpt-4o");

        assertThat(service.delete(5L)).isTrue();

        verify(pricingRepository).delete(row);
        service.lookupCurrent("openai", "gpt-4o");
        verify(pricingRepository, times(2))
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        any(), any(), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("写入时币种留空按 USD")
    void upsertDefaultsBlankCurrencyToUsd() {
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEffectiveFrom(
                        eq("openai"), eq("gpt-4o"), eq(ModelPricingService.BASELINE_EFFECTIVE_FROM)))
                .thenReturn(Optional.empty());

        service.upsert("openai", "gpt-4o", new BigDecimal("1"), new BigDecimal("2"), "   ", null);

        final ArgumentCaptor<ModelPricingEntity> captor = ArgumentCaptor.forClass(ModelPricingEntity.class);
        verify(pricingRepository).save(captor.capture());
        assertThat(captor.getValue().getCurrency()).isEqualTo("USD");
    }

    @Test
    @DisplayName("写入时币种去空白并转大写，避免统计按大小写分成两桶")
    void upsertNormalizesCurrencyCase() {
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEffectiveFrom(
                        eq("deepseek"), eq("deepseek-chat"), eq(ModelPricingService.BASELINE_EFFECTIVE_FROM)))
                .thenReturn(Optional.empty());

        service.upsert("deepseek", "deepseek-chat",
                new BigDecimal("0.5"), new BigDecimal("1.5"), "  cny  ", null);

        final ArgumentCaptor<ModelPricingEntity> captor = ArgumentCaptor.forClass(ModelPricingEntity.class);
        verify(pricingRepository).save(captor.capture());
        assertThat(captor.getValue().getCurrency()).isEqualTo("CNY");
    }

    @Test
    @DisplayName("issue #1815：lookupCurrent 先 trim 再查库，空白差异不分裂缓存桶")
    void lookupCurrentTrimsInput() {
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        any(), any(), any()))
                .thenReturn(Optional.empty());

        assertThat(service.lookupCurrent(" openai ", " gpt-4 ")).isEmpty();
        // 第二次用不带空白的入参：若缓存键没归一，会再打一次库
        assertThat(service.lookupCurrent("openai", "gpt-4")).isEmpty();

        verify(pricingRepository, times(1))
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        eq("openai"), eq("gpt-4"), any());
    }

    @Test
    @DisplayName("issue #1815：upsert 拒绝白名单外的币种")
    void upsertRejectsUnsupportedCurrency() {
        assertThatThrownBy(() -> service.upsert("openai", "gpt-4",
                new BigDecimal("1"), new BigDecimal("2"), "XYZ", null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不支持的币种");
        verify(pricingRepository, never()).save(any());
    }

    @Test
    @DisplayName("issue #1815：upsert 写入前 trim provider/model，避免产生带空白的第二行")
    void upsertTrimsProviderAndModel() {
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEffectiveFrom(any(), any(), any()))
                .thenReturn(Optional.empty());

        service.upsert(" openai ", " gpt-4 ", new BigDecimal("1"), new BigDecimal("2"), " usd ", null);

        final ArgumentCaptor<ModelPricingEntity> captor = ArgumentCaptor.forClass(ModelPricingEntity.class);
        verify(pricingRepository).save(captor.capture());
        assertThat(captor.getValue().getProvider()).isEqualTo("openai");
        assertThat(captor.getValue().getModelName()).isEqualTo("gpt-4");
        assertThat(captor.getValue().getCurrency()).isEqualTo("USD");
    }

    @Test
    @DisplayName("findPrices：只给 provider 时按供应商过滤，不退化成全量")
    void findPricesByProviderOnly() {
        when(pricingRepository.findByProviderIgnoreCaseOrderByModelNameAscEffectiveFromDesc("openai"))
                .thenReturn(List.of(entity("openai", "gpt-4o", "2.50", "10.00", "USD")));

        final List<ModelPricingView> views = service.findPrices("openai", null);

        assertThat(views).hasSize(1);
        verify(pricingRepository, never()).findAllByOrderByProviderAscModelNameAscEffectiveFromDesc();
    }

    @Test
    @DisplayName("findPrices：只给 modelName 时按模型过滤，不退化成全量")
    void findPricesByModelOnly() {
        when(pricingRepository.findByModelNameIgnoreCaseOrderByProviderAscEffectiveFromDesc("gpt-4o"))
                .thenReturn(List.of(entity("openai", "gpt-4o", "2.50", "10.00", "USD")));

        final List<ModelPricingView> views = service.findPrices(null, "gpt-4o");

        assertThat(views).hasSize(1);
        verify(pricingRepository, never()).findAllByOrderByProviderAscModelNameAscEffectiveFromDesc();
    }

    @Test
    @DisplayName("findPrices：两个条件都为空才返回全量")
    void findPricesWithoutFilterReturnsAll() {
        when(pricingRepository.findAllByOrderByProviderAscModelNameAscEffectiveFromDesc())
                .thenReturn(List.of(entity("openai", "gpt-4o", "2.50", "10.00", "USD")));

        assertThat(service.findPrices("  ", null)).hasSize(1);

        verify(pricingRepository).findAllByOrderByProviderAscModelNameAscEffectiveFromDesc();
    }

    @Test
    @DisplayName("查价异常不缓存「无价格」，恢复后下一次查价立刻能读到（#1813）")
    void lookupFailureIsNotCached() {
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        eq("openai"), eq("gpt-4o"), any(LocalDateTime.class)))
                .thenThrow(new IllegalStateException("db down"))
                .thenReturn(Optional.of(entity("openai", "gpt-4o", "2.50", "10.00", "USD")));

        assertThat(service.lookupCurrent("openai", "gpt-4o")).isEmpty();
        assertThat(service.lookupCurrent("openai", "gpt-4o")).isPresent();
    }

    @Test
    @DisplayName("upsert 写库失败也先失效缓存，不会留下与库不一致的旧价（#1812）")
    void upsertInvalidatesCacheBeforeSave() {
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        eq("openai"), eq("gpt-4o"), any(LocalDateTime.class)))
                .thenReturn(Optional.of(entity("openai", "gpt-4o", "2.50", "10.00", "USD")));
        assertThat(service.lookupCurrent("openai", "gpt-4o")).isPresent();

        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEffectiveFrom(
                        eq("openai"), eq("gpt-4o"), eq(ModelPricingService.BASELINE_EFFECTIVE_FROM)))
                .thenReturn(Optional.empty());
        when(pricingRepository.save(any(ModelPricingEntity.class)))
                .thenThrow(new IllegalStateException("db down"));

        assertThatThrownBy(() -> service.upsert(
                "openai", "gpt-4o", new BigDecimal("1"), new BigDecimal("2"), "USD", null))
                .isInstanceOf(IllegalStateException.class);

        // 缓存已先被失效：这次查价必须重新打库，而不是命中残留的旧值
        assertThat(service.lookupCurrent("openai", "gpt-4o")).isPresent();
        verify(pricingRepository, times(2))
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        eq("openai"), eq("gpt-4o"), any(LocalDateTime.class));
    }

    @Test
    @DisplayName("delete 删除失败也先失效缓存，不会把已删价格留在缓存里（#1812）")
    void deleteInvalidatesCacheBeforeRepositoryDelete() {
        final ModelPricingEntity row = entity("openai", "gpt-4o", "2.50", "10.00", "USD");
        when(pricingRepository
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        eq("openai"), eq("gpt-4o"), any(LocalDateTime.class)))
                .thenReturn(Optional.of(row));
        assertThat(service.lookupCurrent("openai", "gpt-4o")).isPresent();

        when(pricingRepository.findById(7L)).thenReturn(Optional.of(row));
        doThrow(new IllegalStateException("db down")).when(pricingRepository).delete(row);

        assertThatThrownBy(() -> service.delete(7L)).isInstanceOf(IllegalStateException.class);

        assertThat(service.lookupCurrent("openai", "gpt-4o")).isPresent();
        verify(pricingRepository, times(2))
                .findFirstByProviderIgnoreCaseAndModelNameIgnoreCaseAndEnabledTrueAndEffectiveFromLessThanEqualOrderByEffectiveFromDesc(
                        eq("openai"), eq("gpt-4o"), any(LocalDateTime.class));
    }

}
