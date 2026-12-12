package org.unreal.modelrouter.monitor.service;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.unreal.modelrouter.monitor.dto.TokenUsageRecordDTO;
import org.unreal.modelrouter.persistence.jpa.entity.TokenUsageEntity;
import org.unreal.modelrouter.persistence.jpa.repository.TokenUsageRepository;
import org.unreal.modelrouter.router.cost.ModelPrice;
import org.unreal.modelrouter.router.cost.ModelPricingService;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 用量写入时的成本归属（成本功能第 2 步）。
 *
 * <p>守三件事：① 配了价格的模型写入时就把金额算定落库；② 没配价格时两列都是
 * {@code null}（未知），不能落成 0 冒充「免费」；③ 用的是用量发生时间而不是「现在」，
 * 这样补录历史区间时按当时的价算。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("用量写入时的成本归属")
class TokenUsageCostRecordingTest {

    private static final String PROVIDER = "openai";
    private static final String MODEL = "gpt-4o";

    @Mock
    private TokenUsageRepository tokenUsageRepository;

    @Mock
    private ModelPricingService modelPricingService;

    @InjectMocks
    private TokenUsageService tokenUsageService;

    @Test
    @DisplayName("配了价格：写入时按单价算定金额与币种")
    void costIsPersistedWhenPriceConfigured() {
        // 输入 1,000,000 token × 2.5 + 输出 500,000 token × 10 = 2.5 + 5 = 7.5
        when(modelPricingService.lookupForRecord(eq(PROVIDER), eq(MODEL), any()))
                .thenReturn(Optional.of(new ModelPrice(
                        new BigDecimal("2.5"), new BigDecimal("10"), "USD")));

        tokenUsageService.recordTokenUsage(record(1_000_000L, 500_000L, null));

        final TokenUsageEntity saved = captured();
        assertNotNull(saved.getCostAmount(), "配了价格的模型必须落库金额");
        assertEquals(0, new BigDecimal("7.5").compareTo(saved.getCostAmount()),
                "金额必须是 7.5，实际 " + saved.getCostAmount());
        assertEquals("USD", saved.getCostCurrency());
    }

    @Test
    @DisplayName("没配价格：金额与币种都留 null，不能落成 0")
    void costIsNullWhenPriceMissing() {
        when(modelPricingService.lookupForRecord(eq(PROVIDER), eq(MODEL), any()))
                .thenReturn(Optional.empty());

        tokenUsageService.recordTokenUsage(record(1_000_000L, 500_000L, null));

        final TokenUsageEntity saved = captured();
        assertNull(saved.getCostAmount(), "没有价格时金额必须是 null（未知），不是 0");
        assertNull(saved.getCostCurrency(), "没有价格时币种必须是 null");
    }

    @Test
    @DisplayName("补录历史：查价收到的是用量发生时间，不是现在")
    void pricingLookupUsesOccurredAt() {
        final LocalDateTime occurredAt = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
        when(modelPricingService.lookupForRecord(PROVIDER, MODEL, occurredAt))
                .thenReturn(Optional.empty());

        tokenUsageService.recordTokenUsage(record(10L, 10L, occurredAt));

        verify(modelPricingService).lookupForRecord(PROVIDER, MODEL, occurredAt);
    }

    private TokenUsageEntity captured() {
        final ArgumentCaptor<TokenUsageEntity> captor = ArgumentCaptor.forClass(TokenUsageEntity.class);
        verify(tokenUsageRepository).save(captor.capture());
        return captor.getValue();
    }

    private TokenUsageRecordDTO record(final Long promptTokens, final Long completionTokens,
                                       final LocalDateTime occurredAt) {
        return TokenUsageRecordDTO.builder()
                .serviceType("chat")
                .modelName(MODEL)
                .provider(PROVIDER)
                .promptTokens(promptTokens)
                .completionTokens(completionTokens)
                .totalTokens(promptTokens + completionTokens)
                .isSuccess(true)
                .occurredAt(occurredAt)
                .build();
    }
}
