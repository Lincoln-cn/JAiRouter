package org.unreal.modelrouter.router.adapter.test;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import org.unreal.modelrouter.auth.security.audit.SecurityAuditService;
import org.unreal.modelrouter.auth.security.model.SecurityAuditEvent;
import org.unreal.modelrouter.common.dto.AuditEventType;
import org.unreal.modelrouter.common.util.UrlSecurityValidator;
import org.unreal.modelrouter.router.adapter.AdapterRegistry;
import org.unreal.modelrouter.router.http.WebClientPool;
import reactor.core.publisher.Mono;

import java.net.ConnectException;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeoutException;

/**
 * 适配器测试服务
 * 提供适配器连通性验证功能
 */
@Service
public class AdapterTestService {

    private static final Logger logger = LoggerFactory.getLogger(AdapterTestService.class);
    private static final Duration TIMEOUT = Duration.ofSeconds(10);

    /**
     * 测试请求用的客户端变体名（#702）。
     *
     * <p>池里每个变体都装着 {@code SsrfGuardedAddressResolverGroup}：连接期解析出的地址再过一次内网/元数据
     * 网段校验，能挡住「先解析成公网、建连时换成内网」的 DNS 重绑定。这里以前自己新建
     * WebClient，只做了建连前的一次性解析校验。</p>
     */
    static final String TEST_CLIENT_VARIANT = "adapter-test";

    private final WebClientPool webClientPool;
    private final AdapterRegistry adapterRegistry;
    /** #1308：测试执行留痕（目标地址/私网标记/结果）；允许为 null（测试夹具可不给）。 */
    private final SecurityAuditService securityAuditService;

    public AdapterTestService(final WebClientPool webClientPool,
                              final AdapterRegistry adapterRegistry,
                              final SecurityAuditService securityAuditService) {
        this.webClientPool = webClientPool;
        this.adapterRegistry = adapterRegistry;
        this.securityAuditService = securityAuditService;
    }

    /**
     * PING 测试：验证连通性和认证
     * 向目标 API 发送 GET /models 请求
     */
    public Mono<AdapterTestResult> testPing(final String baseUrl,
                                            final String authHeaderName,
                                            final String authHeaderValue) {
        long startTime = System.currentTimeMillis();
        final String safeBaseUrl;
        try {
            safeBaseUrl = UrlSecurityValidator.validateOutboundBaseUrl(baseUrl);
        } catch (SecurityException ex) {
            return Mono.just(AdapterTestResult.error("Base URL 不合法: " + describeFailure(ex)));
        }

        WebClient client = webClientPool.getOrCreate(safeBaseUrl, TEST_CLIENT_VARIANT, null);

        return client.get()
                .uri("/models")
                .header(authHeaderName != null ? authHeaderName : "Authorization",
                        authHeaderValue != null ? authHeaderValue : "")
                .retrieve()
                .toBodilessEntity()
                .map(response -> {
                    long latency = System.currentTimeMillis() - startTime;
                    AdapterTestResult result = AdapterTestResult.connected(latency,
                            "成功连接，延迟 " + latency + "ms");
                    result.setHttpStatusCode(response.getStatusCode().value());
                    return result;
                })
                .onErrorResume(WebClientResponseException.class, ex -> {
                    long latency = System.currentTimeMillis() - startTime;
                    int statusCode = ex.getStatusCode().value();
                    if (statusCode == 401 || statusCode == 403) {
                        return Mono.just(AdapterTestResult.authFailed(latency,
                                "认证失败 (" + statusCode + ")，请检查 API Key"));
                    }
                    return Mono.just(AdapterTestResult.error(
                            "请求失败 (" + statusCode + "): " + describeFailure(ex)));
                })
                .onErrorResume(TimeoutException.class, ex ->
                        Mono.just(AdapterTestResult.timeout("连接超时，请检查网络或 Base URL")))
                .onErrorResume(UnknownHostException.class, ex ->
                        Mono.just(AdapterTestResult.error("DNS 解析失败: " + describeFailure(ex))))
                .onErrorResume(ConnectException.class, ex ->
                        Mono.just(AdapterTestResult.error("连接被拒绝: " + describeFailure(ex))))
                .onErrorResume(ex -> {
                    logger.warn("PING 测试异常: {}", describeFailure(ex));
                    return Mono.just(AdapterTestResult.error("测试异常: " + describeFailure(ex)));
                })
                .timeout(TIMEOUT, Mono.just(AdapterTestResult.timeout("连接超时（10秒）")))
                // #1308：私网目标标注 + 审计留痕（目标地址必记）
                .doOnNext(result -> decorateAndAudit(result, baseUrl, "PING"));
    }

    /**
     * CHAT 测试：发送最小聊天请求验证完整链路
     */
    public Mono<AdapterTestResult> testChat(final String baseUrl,
                                            final String authHeaderName,
                                            final String authHeaderValue,
                                            final String model,
                                            final boolean includeResponsePreview) {
        long startTime = System.currentTimeMillis();

        final String safeBaseUrl;
        try {
            safeBaseUrl = UrlSecurityValidator.validateOutboundBaseUrl(baseUrl);
        } catch (SecurityException ex) {
            return Mono.just(AdapterTestResult.error("Base URL 不合法: " + describeFailure(ex)));
        }

        WebClient client = webClientPool.getOrCreate(safeBaseUrl, TEST_CLIENT_VARIANT, null);

        Map<String, Object> requestBody = new HashMap<>();
        requestBody.put("model", model);
        requestBody.put("messages", new Object[]{
                Map.of("role", "user", "content", "Hi")
        });
        requestBody.put("max_tokens", 5);

        return client.post()
                .uri("/chat/completions")
                .header(authHeaderName != null ? authHeaderName : "Authorization",
                        authHeaderValue != null ? authHeaderValue : "")
                .bodyValue(requestBody)
                .retrieve()
                .toEntity(String.class)
                .map(entity -> {
                    long latency = System.currentTimeMillis() - startTime;
                    AdapterTestResult result = AdapterTestResult.connected(latency,
                            "成功连接并获取响应，延迟 " + latency + "ms");
                    result.setHttpStatusCode(entity.getStatusCode().value());
                    Map<String, Object> details = new HashMap<>();
                    final String responseBody = entity.getBody() == null ? "" : entity.getBody();
                    // #1308：默认只回「状态码 + 字节数 + 是否 JSON」元信息 ——
                    // 上游响应正文可能是含 PII 的 HTML/纯文本，回显给调用方就成了 PII 落地点。
                    details.put("responseChars", responseBody.length());
                    details.put("responseBytes", responseBody.getBytes(StandardCharsets.UTF_8).length);
                    details.put("responseIsJson", looksLikeJson(responseBody));
                    if (includeResponsePreview) {
                        // 显式开关（query includeResponsePreview=true）才给正文预览，默认关闭
                        details.put("responsePreview",
                                responseBody.length() > 200 ? responseBody.substring(0, 200) : responseBody);
                    }
                    result.setDetails(details);
                    return result;
                })
                .onErrorResume(WebClientResponseException.class, ex -> {
                    long latency = System.currentTimeMillis() - startTime;
                    int statusCode = ex.getStatusCode().value();
                    if (statusCode == 401 || statusCode == 403) {
                        return Mono.just(AdapterTestResult.authFailed(latency,
                                "认证失败 (" + statusCode + ")，请检查 API Key"));
                    }
                    if (statusCode == 404) {
                        return Mono.just(AdapterTestResult.error(
                                "模型不存在或 API 路径错误 (" + statusCode + ")"));
                    }
                    return Mono.just(AdapterTestResult.error(
                            "请求失败 (" + statusCode + "): " + describeFailure(ex)));
                })
                .onErrorResume(TimeoutException.class, ex ->
                        Mono.just(AdapterTestResult.timeout("请求超时，请检查网络或模型负载")))
                .onErrorResume(ex -> {
                    logger.warn("CHAT 测试异常: {}", describeFailure(ex));
                    return Mono.just(AdapterTestResult.error("测试异常: " + describeFailure(ex)));
                })
                .timeout(TIMEOUT, Mono.just(AdapterTestResult.timeout("请求超时（10秒）")))
                // #1308：私网目标标注 + 审计留痕（目标地址必记）
                .doOnNext(result -> decorateAndAudit(result, baseUrl, "CHAT"));
    }

    /**
     * 测试已注册的适配器
     */
    public Mono<AdapterTestResult> testRegisteredAdapter(final String adapterName,
                                                          final String testType,
                                                          final String apiKey,
                                                          final String model,
                                                          final String baseUrl,
                                                          final boolean includeResponsePreview) {
        if (!adapterRegistry.isAdapterSupported(adapterName)) {
            throw new IllegalArgumentException("适配器不存在: " + adapterName);
        }

        final String effectiveBaseUrl = baseUrl;

        // #1308：不再回落 http://localhost:8080 —— 未显式提供 baseUrl 直接报错。
        // 旧回落会把测试流量打到本机服务上，也让「测的到底是谁」不可预期。
        if (effectiveBaseUrl == null || effectiveBaseUrl.isBlank()) {
            return Mono.just(AdapterTestResult.error(
                    "必须显式提供 Base URL（#1308：不再默认回落 http://localhost:8080）"));
        }

        final String safeBaseUrl;
        try {
            safeBaseUrl = UrlSecurityValidator.validateOutboundBaseUrl(effectiveBaseUrl);
        } catch (SecurityException ex) {
            return Mono.just(AdapterTestResult.error("Base URL 不合法: " + describeFailure(ex)));
        }

        String authHeader = apiKey != null && !apiKey.isBlank() ? "Bearer " + apiKey : "";

        if ("CHAT".equalsIgnoreCase(testType)) {
            return testChat(safeBaseUrl, "Authorization", authHeader, model, includeResponsePreview);
        }
        return testPing(safeBaseUrl, "Authorization", authHeader);
    }

    /**
     * 预览测试（未注册的适配器配置）
     */
    public Mono<AdapterTestResult> testPreview(final String type,
                                                final String baseUrl,
                                                final String authHeaderName,
                                                final String authHeaderValue,
                                                final String testType,
                                                final String model,
                                                final boolean includeResponsePreview) {
        final String safeBaseUrl;
        try {
            safeBaseUrl = UrlSecurityValidator.validateOutboundBaseUrl(baseUrl);
        } catch (SecurityException ex) {
            return Mono.just(AdapterTestResult.error("Base URL 不合法: " + describeFailure(ex)));
        }

        if ("CHAT".equalsIgnoreCase(testType)) {
            return testChat(safeBaseUrl, authHeaderName, authHeaderValue, model, includeResponsePreview);
        }
        return testPing(safeBaseUrl, authHeaderName, authHeaderValue);
    }

    /**
     * #1308：判断测试目标是否为私网/回环地址。
     *
     * <p>运维测试工具允许打私网（内网 AI 服务是正常用途，见 {@link UrlSecurityValidator} 的类注释），
     * 但必须在响应里标注并进审计。</p>
     */
    static boolean isPrivateNetworkTarget(final String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            return false;
        }
        try {
            final String host = URI.create(baseUrl).getHost();
            if (host == null) {
                return false;
            }
            if ("localhost".equalsIgnoreCase(host)) {
                return true;
            }
            final InetAddress address = InetAddress.getByName(host);
            return address.isSiteLocalAddress() || address.isLoopbackAddress()
                    || address.isAnyLocalAddress() || address.isLinkLocalAddress();
        } catch (IllegalArgumentException | java.net.UnknownHostException ex) {
            return false;
        }
    }

    /** #1308：异常只描述「是什么错」，不回显原文（原文可能含上游返回内容）。 */
    static String describeFailure(final Throwable ex) {
        return ex.getClass().getSimpleName();
    }

    /** #1308：只判「像不像 JSON」，不解析、不回显内容。 */
    static boolean looksLikeJson(final String body) {
        if (body == null) {
            return false;
        }
        final String trimmed = body.strip();
        return trimmed.startsWith("{") || trimmed.startsWith("[");
    }

    /**
     * #1308：私网标注 + 审计留痕。审计事件必须记录目标地址（issue 要求）；
     * API Key 不入审计。
     */
    private void decorateAndAudit(final AdapterTestResult result,
                                  final String targetBaseUrl,
                                  final String testType) {
        final boolean privateNet = isPrivateNetworkTarget(targetBaseUrl);
        if (result.getDetails() == null) {
            result.setDetails(new HashMap<>());
        }
        result.getDetails().put("privateNetworkTarget", privateNet);
        if (privateNet && result.isSuccess()) {
            result.setMessage("测试通过（已连接私网地址）");
        }
        if (securityAuditService == null) {
            return;
        }
        final SecurityAuditEvent event = SecurityAuditEvent.builder()
                .eventType(AuditEventType.ADAPTER_TEST_EXECUTED.name())
                .resource("adapter-test")
                .action(testType)
                .success(result.isSuccess())
                .failureReason(result.isSuccess() ? null : result.getMessage())
                .timestamp(LocalDateTime.now())
                .additionalData(Map.of(
                        "targetBaseUrl", targetBaseUrl == null ? "" : targetBaseUrl,
                        "privateNetworkTarget", privateNet,
                        "httpStatusCode", result.getHttpStatusCode() == null ? -1 : result.getHttpStatusCode()))
                .build();
        securityAuditService.recordEvent(event)
                .subscribe(null, err -> logger.warn("适配器测试审计事件写入失败: {}", err.getMessage()));
    }
}
