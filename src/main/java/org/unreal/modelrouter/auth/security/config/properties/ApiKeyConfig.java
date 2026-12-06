package org.unreal.modelrouter.auth.security.config.properties;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;

/**
 * API Key配置类
 */
@Data
public class ApiKeyConfig {
    /**
     * 是否启用API Key认证
     */
    private boolean enabled = true;

    /**
     * API Key请求头名称
     */
    @NotBlank
    @Size(min = 1, max = 100)
    private String headerName = "X-API-Key";

    /**
     * 预配置的API Key列表
     */
    @Valid
    private List<ApiKey> keys;

    /**
     * 默认过期天数
     */
    @Min(1)
    @Max(3650)
    private long defaultExpirationDays = 365;

    /**
     * 缓存过期时间（秒）
     */
    @Min(60)
    @Max(86400)
    private long cacheExpirationSeconds = 3600;

    /**
     * WebSocket 握手时是否允许从 {@code ?api_key=} / {@code ?apiKey=} 回落取凭据。
     *
     * <p>默认关闭（#1537）：query 会随 URL 原样进入反向代理的 access log、浏览器历史与 Referer，
     * 凭据等于长期落盘。需要照顾无法设置请求头的旧客户端时，显式打开并自行在代理层做脱敏。</p>
     */
    private boolean wsQueryFallbackEnabled = false;
}
