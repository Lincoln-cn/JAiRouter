package org.unreal.modelrouter.router.cost;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.common.controller.response.RouterResponse;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 模型价格表管理端点（成本与业务指标分析的配置面）。
 *
 * <p>对应 {@link ModelPricingService#upsert} 的写入语义：唯一键是
 * <b>provider + modelName + effectiveFrom</b>。也就是说改价有两种写法 ——
 * 用同一个 {@code effectiveFrom} 覆写当前档，或用一个更晚的 {@code effectiveFrom}
 * 追加新档。两者对历史成本的影响完全不同（后者不追溯），因此 {@code effectiveFrom}
 * 留空时按「现在」写入，即新增一条当前生效的档；要改历史请显式给出时间。</p>
 *
 * <p>写权限由 URL 规则 {@code /api/config/cost/**} 绑定到 {@code config:pricing:write}。</p>
 */
@RestController
@RequestMapping("/api/config/cost")
@Tag(name = "成本价格配置", description = "模型价格表的查询、写入与删除")
public class CostPricingController {

    private final ModelPricingService pricingService;

    public CostPricingController(final ModelPricingService pricingService) {
        this.pricingService = pricingService;
    }

    /**
     * 查询价格行：不带过滤条件时返回全部，带 provider + modelName 时返回该组合的价格历史。
     */
    @GetMapping("/pricing")
    @Operation(summary = "查询模型价格行",
            description = "provider 与 modelName 同时给出时返回该组合的价格历史；只给一个时按单维过滤；都不给时返回全部")
    public ResponseEntity<RouterResponse<List<ModelPricingView>>> listPricing(
            @RequestParam(required = false) final String provider,
            @RequestParam(required = false) final String modelName) {
        return ResponseEntity.ok(RouterResponse.success(pricingService.findPrices(provider, modelName)));
    }

    /**
     * 写入价格行：唯一键已存在则覆写，否则追加。
     */
    @PostMapping("/pricing")
    @Operation(summary = "写入模型价格行",
            description = "唯一键 = provider + modelName + effectiveFrom；同键覆写、不同键追加历史")
    public ResponseEntity<RouterResponse<Map<String, Object>>> upsertPricing(
            @RequestBody final PricingUpsertRequest request) {
        final String validationError = validate(request);
        if (validationError != null) {
            return ResponseEntity.badRequest()
                    .body(RouterResponse.error(validationError, ErrorCode.INVALID_REQUEST.code()));
        }
        final LocalDateTime effectiveFrom = request.effectiveFrom != null
                ? request.effectiveFrom
                : LocalDateTime.now();
        final String currency = ModelPricingService.normalizeCurrency(request.currency);
        pricingService.upsert(
                request.provider.trim(),
                request.modelName.trim(),
                request.inputPerMillion,
                request.outputPerMillion,
                currency,
                effectiveFrom);

        final Map<String, Object> body = new LinkedHashMap<>();
        body.put("provider", request.provider.trim());
        body.put("modelName", request.modelName.trim());
        body.put("currency", currency);
        body.put("effectiveFrom", effectiveFrom);
        return ResponseEntity.ok(RouterResponse.success(body, "价格已保存"));
    }

    /**
     * 删除一行价格。
     */
    @DeleteMapping("/pricing/{id}")
    @Operation(summary = "删除模型价格行")
    public ResponseEntity<RouterResponse<Map<String, Object>>> deletePricing(@PathVariable final long id) {
        if (!pricingService.delete(id)) {
            return ResponseEntity.status(404)
                    .body(RouterResponse.error("价格行不存在: " + id, ErrorCode.NOT_FOUND.code()));
        }
        final Map<String, Object> body = new LinkedHashMap<>();
        body.put("deleted", Boolean.TRUE);
        body.put("id", id);
        return ResponseEntity.ok(RouterResponse.success(body, "价格行已删除"));
    }

    /**
     * 校验写入请求；返回 null 表示通过。
     */
    private String validate(final PricingUpsertRequest request) {
        if (request == null) {
            return "请求体不能为空";
        }
        if (isBlank(request.provider) || isBlank(request.modelName)) {
            return "provider 与 modelName 不能为空";
        }
        if (request.inputPerMillion == null || request.outputPerMillion == null) {
            return "inputPerMillion 与 outputPerMillion 不能为空";
        }
        if (request.inputPerMillion.signum() < 0 || request.outputPerMillion.signum() < 0) {
            return "价格不能为负";
        }
        final String normalizedCurrency = PricingCurrencies.normalize(request.currency);
        if (!PricingCurrencies.isSupported(normalizedCurrency)) {
            return "currency 仅支持 " + String.join("/", PricingCurrencies.SUPPORTED)
                    + "（留空按 USD），收到: " + request.currency;
        }
        return null;
    }

    private static boolean isBlank(final String value) {
        return value == null || value.trim().isEmpty();
    }

    /**
     * 写入请求体。{@code effectiveFrom} 为空时按「现在」写入，即新增一条当前生效的档；
     * 要覆写某个历史档请显式给出该档的时间。
     */
    public static class PricingUpsertRequest {
        /** 供应商 */
        public String provider;
        /** 模型名 */
        public String modelName;
        /** 输入每百万 token 单价 */
        public BigDecimal inputPerMillion;
        /** 输出每百万 token 单价 */
        public BigDecimal outputPerMillion;
        /** 币种（ISO 4217），留空按 USD */
        public String currency;
        /** 生效时间；留空按现在 */
        public LocalDateTime effectiveFrom;
    }
}
