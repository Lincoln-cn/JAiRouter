package org.unreal.modelrouter.router.cost;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.router.cost.CostPricingController.PricingUpsertRequest;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * CostPricingController 单元测试：价格表管理端点的校验与委托。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("CostPricingController 测试")
class CostPricingControllerTest {

    @Mock
    private ModelPricingService pricingService;

    private CostPricingController controller() {
        return new CostPricingController(pricingService);
    }

    private static ModelPricingView view(final Long id, final String provider, final String model) {
        return new ModelPricingView(id, provider, model,
                new BigDecimal("3.0"), new BigDecimal("15.0"), "USD",
                LocalDateTime.of(2026, 1, 1, 0, 0), true);
    }

    @Test
    @DisplayName("GET 无过滤条件 → 返回全部价格行")
    void listWithoutFilterReturnsAll() {
        when(pricingService.findPrices(null, null)).thenReturn(List.of(view(1L, "openai", "gpt-4o")));

        final ResponseEntity<RouterResponse<List<ModelPricingView>>> response =
                controller().listPricing(null, null);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(1, response.getBody().getData().size());
        assertEquals("gpt-4o", response.getBody().getData().get(0).modelName());
    }

    @Test
    @DisplayName("GET 带 provider + modelName → 返回该组合的历史")
    void listWithFilterReturnsHistory() {
        when(pricingService.findPrices("openai", "gpt-4o"))
                .thenReturn(List.of(view(2L, "openai", "gpt-4o"), view(1L, "openai", "gpt-4o")));

        final ResponseEntity<RouterResponse<List<ModelPricingView>>> response =
                controller().listPricing("openai", "gpt-4o");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(2, response.getBody().getData().size());
    }

    @Test
    @DisplayName("GET 只给一个过滤条件时按单维过滤，不退化成全量")
    void listWithPartialFilterFiltersByDimension() {
        when(pricingService.findPrices("openai", "  ")).thenReturn(List.of(view(3L, "openai", "gpt-4o")));

        final ResponseEntity<RouterResponse<List<ModelPricingView>>> response =
                controller().listPricing("openai", "  ");

        assertEquals(1, response.getBody().getData().size());
        verify(pricingService).findPrices("openai", "  ");
        verify(pricingService, never()).listAll();
        verify(pricingService, never()).historyOf(anyString(), anyString());
    }

    @Test
    @DisplayName("POST 缺 provider → 400 且不写库")
    void upsertRejectsMissingProvider() {
        final PricingUpsertRequest request = new PricingUpsertRequest();
        request.modelName = "gpt-4o";
        request.inputPerMillion = BigDecimal.ONE;
        request.outputPerMillion = BigDecimal.ONE;

        final ResponseEntity<RouterResponse<Map<String, Object>>> response =
                controller().upsertPricing(request);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertFalse(response.getBody().isSuccess());
        verify(pricingService, never()).upsert(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("POST 负价 → 400")
    void upsertRejectsNegativePrice() {
        final PricingUpsertRequest request = new PricingUpsertRequest();
        request.provider = "openai";
        request.modelName = "gpt-4o";
        request.inputPerMillion = new BigDecimal("-1");
        request.outputPerMillion = BigDecimal.ONE;

        final ResponseEntity<RouterResponse<Map<String, Object>>> response =
                controller().upsertPricing(request);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        verify(pricingService, never()).upsert(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("POST 缺单价 → 400")
    void upsertRejectsMissingPrice() {
        final PricingUpsertRequest request = new PricingUpsertRequest();
        request.provider = "openai";
        request.modelName = "gpt-4o";
        request.inputPerMillion = BigDecimal.ONE;

        assertEquals(HttpStatus.BAD_REQUEST, controller().upsertPricing(request).getStatusCode());
    }

    @Test
    @DisplayName("POST 请求体为 null → 400")
    void upsertRejectsNullBody() {
        assertEquals(HttpStatus.BAD_REQUEST, controller().upsertPricing(null).getStatusCode());
        verify(pricingService, never()).upsert(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("POST 币种留空按 USD，未给生效时间按现在写入")
    void upsertDefaultsCurrencyAndTrims() {
        final PricingUpsertRequest request = new PricingUpsertRequest();
        request.provider = " openai ";
        request.modelName = " gpt-4o ";
        request.inputPerMillion = new BigDecimal("3.0");
        request.outputPerMillion = new BigDecimal("15.0");
        request.currency = "  ";

        final ResponseEntity<RouterResponse<Map<String, Object>>> response =
                controller().upsertPricing(request);

        final ArgumentCaptor<LocalDateTime> effectiveCaptor = ArgumentCaptor.forClass(LocalDateTime.class);
        assertEquals(HttpStatus.OK, response.getStatusCode());
        verify(pricingService).upsert(eq("openai"), eq("gpt-4o"),
                eq(new BigDecimal("3.0")), eq(new BigDecimal("15.0")),
                eq("USD"), effectiveCaptor.capture());
        // 留空不再落到 1970 基线档：按「现在」新增一条当前生效的档，响应体回显同一时间。
        assertTrue(effectiveCaptor.getValue().isAfter(LocalDateTime.now().minusMinutes(1)));
        assertEquals("USD", response.getBody().getData().get("currency"));
        assertEquals(effectiveCaptor.getValue(), response.getBody().getData().get("effectiveFrom"));
    }

    @Test
    @DisplayName("POST 币种小写被规范为大写")
    void upsertNormalizesCurrencyCase() {
        final PricingUpsertRequest request = new PricingUpsertRequest();
        request.provider = "deepseek";
        request.modelName = "deepseek-chat";
        request.inputPerMillion = new BigDecimal("0.5");
        request.outputPerMillion = new BigDecimal("1.5");
        request.currency = "cny";
        final LocalDateTime effective = LocalDateTime.of(2026, 3, 1, 0, 0);
        request.effectiveFrom = effective;

        final ArgumentCaptor<String> currencyCaptor = ArgumentCaptor.forClass(String.class);
        final ArgumentCaptor<LocalDateTime> effectiveCaptor = ArgumentCaptor.forClass(LocalDateTime.class);

        controller().upsertPricing(request);

        verify(pricingService).upsert(any(), any(), any(), any(),
                currencyCaptor.capture(), effectiveCaptor.capture());
        assertEquals("CNY", currencyCaptor.getValue());
        assertEquals(effective, effectiveCaptor.getValue());
    }

    @Test
    @DisplayName("POST 白名单外币种 → 400 且不写库")
    void upsertRejectsUnsupportedCurrency() {
        final PricingUpsertRequest request = new PricingUpsertRequest();
        request.provider = "openai";
        request.modelName = "gpt-4o";
        request.inputPerMillion = BigDecimal.ONE;
        request.outputPerMillion = BigDecimal.ONE;
        request.currency = "RUB";

        final ResponseEntity<RouterResponse<Map<String, Object>>> response =
                controller().upsertPricing(request);

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertTrue(response.getBody().getMessage().contains("RUB"));
        verify(pricingService, never()).upsert(any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("POST 白名单币种留空 → 按 USD 写入")
    void upsertTreatsBlankCurrencyAsDefault() {
        final PricingUpsertRequest request = new PricingUpsertRequest();
        request.provider = "openai";
        request.modelName = "gpt-4o-mini";
        request.inputPerMillion = BigDecimal.ONE;
        request.outputPerMillion = BigDecimal.ONE;
        request.currency = null;
        request.effectiveFrom = LocalDateTime.of(2026, 6, 1, 0, 0);

        final ArgumentCaptor<String> currencyCaptor = ArgumentCaptor.forClass(String.class);

        controller().upsertPricing(request);

        verify(pricingService).upsert(any(), any(), any(), any(),
                currencyCaptor.capture(), any());
        assertEquals("USD", currencyCaptor.getValue());
    }

    @Test
    @DisplayName("DELETE 行不存在 → 404 并说明 id")
    void deleteMissingRowReturnsNotFound() {
        when(pricingService.delete(7L)).thenReturn(false);

        final ResponseEntity<RouterResponse<Map<String, Object>>> response =
                controller().deletePricing(7L);

        assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
        assertFalse(response.getBody().isSuccess());
        assertTrue(response.getBody().getMessage().contains("7"));
    }

    @Test
    @DisplayName("DELETE 成功 → 200")
    void deleteExistingRowReturnsOk() {
        when(pricingService.delete(3L)).thenReturn(true);

        final ResponseEntity<RouterResponse<Map<String, Object>>> response =
                controller().deletePricing(3L);

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(Boolean.TRUE, response.getBody().getData().get("deleted"));
        assertNull(response.getBody().getErrorCode());
    }
}
