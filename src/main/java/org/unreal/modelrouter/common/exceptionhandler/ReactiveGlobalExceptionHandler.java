package org.unreal.modelrouter.common.exceptionhandler;

import tools.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.webflux.error.ErrorWebExceptionHandler;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.ServerWebInputException;
import org.springframework.web.server.ResponseStatusException;
import org.unreal.modelrouter.router.handler.ServiceRequestHandler;
import org.unreal.modelrouter.router.model.NoAvailableInstanceException;
import org.unreal.modelrouter.common.controller.response.RouterResponse;
import org.unreal.modelrouter.common.exception.ApiException;
import org.unreal.modelrouter.common.exception.ApiExceptions;
import org.unreal.modelrouter.common.exception.AuthenticationException;
import org.unreal.modelrouter.common.exception.ClientFacingException;
import org.unreal.modelrouter.common.exception.ClientErrors;
import org.unreal.modelrouter.common.exception.DownstreamServiceException;
import org.unreal.modelrouter.common.exception.InvalidChatRequestException;
import org.unreal.modelrouter.common.exception.AuthorizationException;
import org.unreal.modelrouter.common.exception.SanitizationException;
import org.unreal.modelrouter.common.constants.ErrorCode;
import org.unreal.modelrouter.router.adapter.UpstreamResponseFormatException;
import org.unreal.modelrouter.common.exception.SecurityException;
import org.unreal.modelrouter.common.exception.SecurityAuthenticationException;
import org.unreal.modelrouter.monitor.monitoring.error.ErrorTracker;
import org.unreal.modelrouter.monitor.tracing.TracingContext;
import org.unreal.modelrouter.monitor.tracing.TracingContextHolder;
import org.unreal.modelrouter.router.vision.VisionPayloadRedactor;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/**
 * WebFlux 全局异常处理器
 * 替代 @RestControllerAdvice，避免 ReadOnlyHttpHeaders 问题
 *
 * <p>v3.1 PR-4d：错误体按请求路径分形状输出——{@code /v1/messages}（Anthropic 面）输出
 * {@code {"type":"error","error":{"type","message"}}}，其余 {@code /v1/**}（OpenAI 面）输出
 * {@code {"error":{"message","type","code"}}}，使 OpenAI SDK / Claude Code 能解析网关自身错误；
 * 状态码、日志与 {@code /api/**}（{@code RouterResponse}）行为保持不变。
 * 映射细节见 {@link V1ErrorBodyMapper}。</p>
 *
 * <p>v3.1 PR-4d.1：错误体字节一律显式按 {@link StandardCharsets#UTF_8} 编码（此前用平台默认
 * 字符集 {@code String#getBytes()}，在非 UTF-8 默认字符集的机器上会让「认证失败」「数据处理失败」
 * 等中文错误消息乱码）。在默认字符集本就是 UTF-8 的平台上（JDK 18+ 的 JEP 400 默认值），
 * 输出字节与改动前完全一致。</p>
 */
@Component
@Order(-2) // 高优先级，在默认异常处理器之前
@RequiredArgsConstructor
public class ReactiveGlobalExceptionHandler implements ErrorWebExceptionHandler {

    private static final Logger logger = LoggerFactory.getLogger(ReactiveGlobalExceptionHandler.class);

    /**
     * 兜底错误消息（异常处理器自身失败时使用）.
     */
    private static final String SIMPLE_ERROR_MESSAGE = "Internal Server Error";

    /**
     * 非 {@code /v1/**} 路径的静态兜底错误体（保持既有形状不变）.
     */
    private static final String SIMPLE_ERROR_BODY =
            "{\"success\":false,\"message\":\"Internal Server Error\",\"code\":\"500\"}";
    
    private final ErrorTracker errorTracker;
    private final ObjectMapper objectMapper = new ObjectMapper();

    {
        // Jackson 3 的 java.time 支持已内建，无需注册 module
    }

    @Override
    public Mono<Void> handle(final ServerWebExchange exchange, final Throwable ex) {
        ServerHttpResponse response = exchange.getResponse();
        logger.debug("响应状态: committed={}, status={}", response.isCommitted(), response.getStatusCode());

        // 如果响应已经提交，直接返回
        if (response.isCommitted()) {
            logger.warn("响应已提交，跳过异常处理: {}", ex.getMessage());
            return Mono.empty();
        }

        try {
            // 记录异常到追踪系统
            recordError(exchange, ex);
            
            // 根据异常类型设置响应
            if (ex instanceof SecurityException) {
                return handleSecurityException(exchange, (SecurityException) ex);
            } else if (ex instanceof SecurityAuthenticationException) {
                return handleSecurityAuthenticationException(exchange, (SecurityAuthenticationException) ex);
            } else if (ex instanceof AuthenticationException) {
                // 直接处理AuthenticationException异常，返回具体的错误信息
                return handleAuthenticationException(exchange, (AuthenticationException) ex);
            } else if (ex instanceof org.springframework.security.core.AuthenticationException) {
                // issue #205：Spring Security 的认证异常此前不匹配上面任何分支，落到最后的
                // 「系统异常 → 500」兜底 —— 于是"未认证"在客户端与 kubelet 探针看来像服务端故障
                // （真实集群里探针就观测到 500）。放在本仓自定义异常之后，既有行为不变。
                return handleSpringSecurityAuthenticationException(
                        exchange, (org.springframework.security.core.AuthenticationException) ex);
            } else if (ex instanceof org.springframework.security.access.AccessDeniedException) {
                return handleSpringSecurityAccessDeniedException(
                        exchange, (org.springframework.security.access.AccessDeniedException) ex);
            } else {
                RouterResponse<?> errorResponse;
                HttpStatus status;
                Long retryAfterSeconds = null;
                
                final InvalidChatRequestException wrappedInvalidChat =
                        InvalidChatRequestException.findInCauseChain(ex);
                if (wrappedInvalidChat != null) {
                    // V1：聊天请求体校验异常可能从 WebFlux 解码直接上抛，不经过 ResponseStatusException。
                    // 异常消息只含安全字段说明；只记录摘要，不展开可能包含原始 JSON 的解析堆栈。
                    final String clientMessage = ClientErrors.message(wrappedInvalidChat, null);
                    logger.warn("无效的聊天请求: reason={}, exceptionType={}",
                            wrappedInvalidChat.getMessage(), wrappedInvalidChat.getClass().getName());
                    errorResponse = RouterResponse.error(clientMessage, "400");
                    status = HttpStatus.BAD_REQUEST;
                } else if (ex instanceof ServerWebInputException) {
                    // #1197 / V5a：解析异常可能回显原始 JSON；日志只保留脱敏摘要，且不展开堆栈。
                    logger.error("请求体读取异常: type={}, message={}", ex.getClass().getSimpleName(),
                            VisionPayloadRedactor.redactSensitiveText(ex.getMessage()));
                    errorResponse = RouterResponse.error("请求体无效或缺失", "400");
                    status = HttpStatus.BAD_REQUEST;
                } else if (ex instanceof DownstreamServiceException downstreamError) {
                    // #717：下游错误体已读回 —— 用下游状态码与错误码回给调用方，
                    // 而不是落到「系统异常 500」把上游语义（超长/额度/退避）全部抹掉。
                    logger.error("下游服务异常: status={}, code={}, message={}",
                            downstreamError.getStatusCode(), downstreamError.getUpstreamCode(),
                            downstreamError.getMessage());
                    errorResponse = RouterResponse.error(downstreamError.getMessage(),
                            downstreamError.getUpstreamCode() != null
                                    ? downstreamError.getUpstreamCode()
                                    : String.valueOf(downstreamError.getStatusCode().value()));
                    status = downstreamError.getStatusCode();
                    retryAfterSeconds = downstreamError.getRetryAfterSeconds();
                } else if (ex instanceof UpstreamResponseFormatException formatError) {
                    // #1435: 上游 200 + 响应体不可解析（WAF 拦截页 / 网关错误页）——
                    // 502 + 独立错误码 UPSTREAM_RESPONSE_INVALID。上游正文不回显（#1352 口径），
                    // 正文摘要只进抛点日志（NonStreamingRequestProcessor#logUnparseableResponseBody，#725）。
                    // /v1/** 面由 serializeErrorBody 走 V1ErrorBodyMapper 渲染（502 → api_error），
                    // 固定文案不含上游内容，两面都安全。
                    logger.error("上游响应体不可解析: {}", formatError.getMessage(), formatError);
                    errorResponse = RouterResponse.error("无法解析下游服务响应",
                            ErrorCode.UPSTREAM_RESPONSE_INVALID.code());
                    status = HttpStatus.BAD_GATEWAY;
                } else if (ex instanceof org.springframework.core.io.buffer.DataBufferLimitException) {
                    // #700：出站响应体超过网关内存上限时，此前会落到「系统异常 500」，
                    // 让调用方误以为下游故障/可原样重试。这是网关侧的容量限制，回 502 + 可操作提示。
                    logger.error("下游响应体超过网关内存上限: {}", ex.getMessage());
                    errorResponse = RouterResponse.error(
                            "下游响应体超过网关允许的内存上限，请调大 jairouter.webclient.max-in-memory-size-bytes"
                                    + " 或改用流式接口",
                            "502");
                    status = HttpStatus.BAD_GATEWAY;
                } else if (isDownstreamTimeout(ex)) {
                    // #682：上游读超时/整体超时此前落到「系统异常 500」，还把内部异常文本
                    // （含下游地址）回给调用方。网关等不到上游属可重试的网关侧故障，回 504。
                    // #1011：日志补目标地址（从异常消息提取 host:port）；堆栈经 SLF4J 末参 Throwable 已携带
                    logger.error("下游服务响应超时: target={}, type={}",
                            extractTarget(ex), ex.getClass().getSimpleName(), ex);
                    errorResponse = RouterResponse.error("下游服务响应超时，请稍后重试", "504");
                    status = HttpStatus.GATEWAY_TIMEOUT;
                } else if (isDownstreamUnavailable(ex)) {
                    // #682：连接被拒/DNS 失败/TLS 握手失败同理，回 502 且只给固定外部文案，
                    // 不把异常消息里的内部地址与实现细节带给客户端。
                    // #1011：日志补目标地址与异常消息（Netty ConnectException 消息含 host:port；日志可带，响应体不能带）
                    logger.error("下游服务连接失败: target={}, type={}, cause={}",
                            extractTarget(ex), ex.getClass().getSimpleName(), ex.getMessage(), ex);
                    errorResponse = RouterResponse.error(
                            "下游服务连接失败，请检查实例地址与网络连通性", "502");
                    status = HttpStatus.BAD_GATEWAY;
                } else if (ex instanceof NoAvailableInstanceException noAvailable) {
                    // issue #1010：熔断全开的 503 携带最近一次真实失败详情（data.lastFailure），
                    // 不再让汇总文案遮蔽真实失败原因
                    logger.error("无可用实例: message={}", noAvailable.getMessage(), noAvailable);
                    errorResponse = RouterResponse.error("请求处理失败: " + noAvailable.getReason(),
                            String.valueOf(noAvailable.getStatusCode().value()), noAvailable.getLastFailure());
                    status = HttpStatus.SERVICE_UNAVAILABLE;
                } else if (ex instanceof ResponseStatusException) {
                    ResponseStatusException rse = (ResponseStatusException) ex;
                    // issue #1011：带 cause 的 ResponseStatusException（如 ErrorResponseBuilder 抛的
                    // 上游连接失败）此前只记 status+message，无堆栈无目标地址；现补 target 与 cause 堆栈
                    Object logTarget = rse.getCause() != null ? rse.getCause() : rse;
                    logger.error("响应状态异常: status={}, message={}, target={}",
                            rse.getStatusCode(), rse.getMessage(), extractTarget(ex), logTarget);
                    errorResponse = RouterResponse.error(reasonMessageOf(rse.getReason()),
                            String.valueOf(rse.getStatusCode().value()));
                    status = HttpStatus.resolve(rse.getStatusCode().value());
                    if (status == null) {
                        status = HttpStatus.INTERNAL_SERVER_ERROR;
                    }
                } else if (ex instanceof IllegalArgumentException
                        || ex instanceof ClientFacingException) {
                    // #1197：参数异常的原文不再直接回显；只有 ClientFacingException 的
                    // 消息（人工确认过的业务校验语）会由 ApiExceptions.wrap 追加到对外消息里
                    logger.warn("参数验证异常：type={}, message={}",
                            ex.getClass().getSimpleName(),
                            VisionPayloadRedactor.redactSensitiveText(ex.getMessage()));
                    final ApiException mapped = ApiExceptions.wrap(ex, "参数验证失败");
                    errorResponse = RouterResponse.error(mapped.getMessage(), mapped.getErrorCode());
                    status = mapped.getStatus();
                } else if (ex instanceof ApiException apiError) {
                    // #1627：非注解控制器上下文（过滤器/异步回调）抛出的 ApiException 此前落到兜底 500，
                    // 丢失业务错误码与设计状态码。ApiException 自带的码与状态即为对外契约，直接透出。
                    // 注意放在 ClientFacingException 分支之后：后者经 wrap 归一（消息原样、码缺省），
                    // 行为保持不变。
                    logger.warn("业务异常：code={}, message={}", apiError.getErrorCode(), apiError.getMessage());
                    errorResponse = RouterResponse.error(apiError.getMessage(), apiError.getErrorCode());
                    status = apiError.getStatus();
                } else {
                    // #856：兜底分支只给固定文案，异常原文（可能含类名 / SQL / 路径）只进日志。
                    // 与脱敏失败分支「数据处理失败」的既有约定一致：客户端可见体不得暴露内部细节。
                    logger.error("系统异常", ex);
                    errorResponse = RouterResponse.error("系统异常，请稍后重试", "500");
                    status = HttpStatus.INTERNAL_SERVER_ERROR;
                }
                
                // 安全地设置响应状态和头
                return setResponse(exchange, errorResponse, status, retryAfterSeconds);
            }
        } catch (Exception e) {
            logger.error("异常处理器本身发生异常", e);
            // 如果异常处理器本身出错，返回最简单的错误响应
            return setSimpleErrorResponse(exchange);
        }
    }
    
    /**
     * issue #1352：{@code ResponseStatusException#getReason()} 的二次兜底.
     *
     * <p>reason 会被拼成 {@code "请求处理失败: " + reason} 下发，而 {@link
     * org.unreal.modelrouter.common.exceptionhandler.V1ErrorBodyMapper#sanitizeMessage}
     * 对 {@code /v1/**} 只剥包装、保留 reason 原文 —— reason 一旦是内部异常文本
     * （NPE 的 helpful message 含参数名 / 类名 / 方法名 / 行号），细节就直接到了客户端。
     * 判定为可疑时整体改用固定文案，异常原文只留在上一行的日志里。</p>
     *
     * <p>可疑 = 为空 / 超过 200 字符 / 含 {@code Exception} 或 {@code Error} 字样。</p>
     *
     * @param reason 原 reason，可为 {@code null}
     * @return 客户端可见消息（正常时保留既有 {@code "请求处理失败: " + reason} 形态）
     */
    static String reasonMessageOf(final String reason) {
        if (reason == null || reason.isBlank()
                || reason.length() > 200
                || reason.contains("Exception") || reason.contains("Error")) {
            return "请求处理失败";
        }
        return "请求处理失败: " + reason;
    }

    /**
     * issue #1011：从异常链消息里提取目标地址（host:port），只进日志、不进响应体（#682 边界不变）.
     *
     * <p>Netty 的 ConnectException 消息形如 {@code Connection refused: /127.0.0.1:8080}；
     * exchange attributes 里没有实例 URL，故从消息正则提取；提取不到时返回 {@code unknown}。</p>
     *
     * @param ex 异常（沿 cause 链逐层找）
     * @return host:port 或 {@code unknown}
     */
    static String extractTarget(final Throwable ex) {
        java.util.regex.Pattern pattern = java.util.regex.Pattern
                .compile("([\\w.-]+|\\d{1,3}(?:\\.\\d{1,3}){3}):(\\d{2,5})");
        java.util.Set<Throwable> seen = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Throwable current = ex; current != null && seen.add(current); current = current.getCause()) {
            String message = current.getMessage();
            if (message != null) {
                java.util.regex.Matcher matcher = pattern.matcher(message);
                if (matcher.find()) {
                    return matcher.group(1) + ":" + matcher.group(2);
                }
            }
        }
        return "unknown";
    }

    /**
     * 判断异常链里是否出现「等不到上游」的超时（#682）.
     *
     * <p>同时认 JDK 的 {@link java.util.concurrent.TimeoutException} 与 Reactor Netty 的
     * {@code io.netty.handler.timeout.TimeoutException}（前者覆盖整体超时，后者覆盖
     * {@code ReadTimeoutException} 这类传输层读超时）。</p>
     *
     * @param ex 待判定异常
     * @return 命中任一超时类型返回 {@code true}
     */
    private static boolean isDownstreamTimeout(final Throwable ex) {
        return hasCause(ex, java.util.concurrent.TimeoutException.class)
                || hasCause(ex, io.netty.handler.timeout.TimeoutException.class);
    }

    /**
     * 判断异常链里是否出现「连不上下游」的网络故障（#682）.
     *
     * <p>典型来源：{@code WebClientRequestException}（Spring 对连接期 IO 故障的包装）、
     * {@link java.net.ConnectException}、{@link java.net.UnknownHostException} 与
     * {@link javax.net.ssl.SSLException}。命中后应回 502，而不是兜底 500。</p>
     *
     * @param ex 待判定异常
     * @return 命中任一连接类故障返回 {@code true}
     */
    private static boolean isDownstreamUnavailable(final Throwable ex) {
        return ex instanceof org.springframework.web.reactive.function.client.WebClientRequestException
                || hasCause(ex, java.net.ConnectException.class)
                || hasCause(ex, java.net.UnknownHostException.class)
                || hasCause(ex, javax.net.ssl.SSLException.class);
    }

    /**
     * 沿 {@code cause} 链查找指定类型的异常（#682）.
     *
     * @param ex   起始异常，可为 {@code null}
     * @param type 目标类型
     * @return 链上存在该类型返回 {@code true}
     */
    private static boolean hasCause(final Throwable ex, final Class<? extends Throwable> type) {
        Throwable current = ex;
        int depth = 0;
        while (current != null && depth < 10) {
            if (type.isInstance(current)) {
                return true;
            }
            current = current.getCause();
            depth++;
        }
        return false;
    }

    /**
     * 记录错误信息
     */
    private void recordError(final ServerWebExchange exchange, final Throwable ex) {
        try {
            // 不记录认证相关的 401 错误（这是正常的安全机制）
            if (isAuthenticationError(ex)) {
                logger.debug("跳过认证错误的记录：{}", ex.getClass().getSimpleName());
                return;
            }

            Map<String, Object> additionalInfo = new HashMap<>();
            additionalInfo.put("handler", "ReactiveGlobalExceptionHandler");

            // #1189：带上「这条异常属于谁」。异常列表与异常统计要按账号切割
            // （monitoring:exceptions:self:read），而这张表此前没有任何归属列。
            // 来源与网关写进 exchange 的属性同源：API Key 调用取 keyId，
            // 控制台 JWT 调用取「jwt:<用户名>」再还原成账号名。
            if (exchange != null) {
                Object apiKeyId = exchange.getAttribute(ServiceRequestHandler.API_KEY_ID_ATTRIBUTE);
                if (apiKeyId instanceof String key && !key.isBlank()) {
                    additionalInfo.put("apiKeyId", key);
                }
                Object callerId = exchange.getAttribute(ServiceRequestHandler.CALLER_ID_ATTRIBUTE);
                if (callerId instanceof String caller) {
                    String account = ServiceRequestHandler.toAccountName(caller);
                    if (account != null) {
                        additionalInfo.put("userId", account);
                    }
                }
            }
            
            TracingContext context = TracingContextHolder.getCurrentContext();
            if (context != null && context.isActive()) {
                additionalInfo.put("traceId", context.getTraceId());
                additionalInfo.put("spanId", context.getSpanId());
            }
            
            // 根据异常类型设置不同的响应状态
            if (InvalidChatRequestException.findInCauseChain(ex) != null) {
                additionalInfo.put("responseStatus", "400");
                additionalInfo.put("errorCode", "400");
            } else if (ex instanceof ServerWebInputException) {
                additionalInfo.put("responseStatus", "400");
            } else if (ex instanceof ResponseStatusException) {
                ResponseStatusException rse = (ResponseStatusException) ex;
                additionalInfo.put("responseStatus", String.valueOf(rse.getStatusCode().value()));
            } else if (ex instanceof SecurityException) {
                additionalInfo.put("responseStatus", String.valueOf(((SecurityException) ex).getHttpStatus().value()));
                additionalInfo.put("errorCode", ((SecurityException) ex).getErrorCode());
            } else if (ex instanceof SecurityAuthenticationException) {
                additionalInfo.put("responseStatus", "401");
                additionalInfo.put("errorCode", ((SecurityAuthenticationException) ex).getErrorCode());
            } else {
                additionalInfo.put("responseStatus", "500");
            }
            
            // 添加异常类型信息
            additionalInfo.put("exceptionType", ex.getClass().getSimpleName());
            
            errorTracker.trackError(ex, "reactive_global_exception_handling", additionalInfo);
        } catch (Exception trackingException) {
            logger.warn("错误追踪失败: {}", trackingException.getMessage());
        }
    }
    
    /**
     * 安全地设置响应
     */
    private Mono<Void> setResponse(
            final ServerWebExchange exchange,
            final RouterResponse<?> errorResponse, final HttpStatus status) {
        return setResponse(exchange, errorResponse, status, null);
    }

    /**
     * #717：写错误响应，并按需下发 {@code Retry-After}。
     *
     * @param exchange          当前交换对象
     * @param errorResponse     错误响应载体
     * @param status            已确定的状态码
     * @param retryAfterSeconds 下游要求的退避秒数；{@code null} 表示不下发该头
     * @return 写响应完成信号
     */
    private Mono<Void> setResponse(
            final ServerWebExchange exchange,
            final RouterResponse<?> errorResponse, final HttpStatus status,
            final Long retryAfterSeconds) {
        try {
            final ServerHttpResponse response = exchange.getResponse();
            // 检查响应是否已提交
            if (response.isCommitted()) {
                logger.warn("响应已提交，无法设置错误响应");
                return Mono.empty();
            }
            
            // 设置状态码
            response.setStatusCode(status);
            
            // #717：下游要求退避时把等待时间回给调用方（同值、不做任何加工）
            if (retryAfterSeconds != null && !response.getHeaders().containsHeader(HttpHeaders.RETRY_AFTER)) {
                response.getHeaders().set(HttpHeaders.RETRY_AFTER, String.valueOf(retryAfterSeconds));
            }

            // 安全地设置响应头，避免重复设置
            if (!response.getHeaders().containsHeader("Content-Type")) {
                response.getHeaders().add("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            }
            
            // 序列化响应体：/v1/** 按客户端协议形状输出，其余路径沿用 RouterResponse（状态码不变）
            String jsonResponse = serializeErrorBody(exchange, errorResponse, status);
            DataBuffer buffer = response.bufferFactory().wrap(jsonResponse.getBytes(StandardCharsets.UTF_8));
            
            // 再次检查响应是否已提交
            if (response.isCommitted()) {
                logger.warn("响应已提交，无法写入错误信息");
                DataBufferUtils.release(buffer);
                return Mono.empty();
            }
            
            return response.writeWith(Mono.just(buffer));
            
        } catch (Exception e) {
            logger.error("设置错误响应失败", e);
            return setSimpleErrorResponse(exchange);
        }
    }

    /**
     * 序列化错误体：{@code /v1/**} 按客户端协议形状（Anthropic / OpenAI）输出，其余路径沿用
     * {@link RouterResponse} 形状（v3.1 PR-4d）.
     *
     * @param exchange      当前交换对象（仅用于取路径）
     * @param errorResponse 既有错误响应载体（消息与 errorCode 原样透出）
     * @param status        已确定的状态码
     * @return JSON 文本
     * @throws Exception 序列化异常（由调用方捕获并降级）
     */
    private String serializeErrorBody(final ServerWebExchange exchange, final RouterResponse<?> errorResponse,
                                      final HttpStatus status) throws Exception {
        final Map<String, Object> clientBody = V1ErrorBodyMapper.toErrorBody(
                V1ErrorBodyMapper.requestPathOf(exchange), status.value(),
                errorResponse.getMessage(), errorResponse.getErrorCode());
        if (clientBody != null) {
            return objectMapper.writeValueAsString(clientBody);
        }
        return objectMapper.writeValueAsString(errorResponse);
    }
    
    /**
     * 处理安全异常
     */
    private Mono<Void> handleSecurityException(final ServerWebExchange exchange, final SecurityException ex) {
        // 根据异常类型进行不同的处理
        if (ex instanceof AuthenticationException) {
            return handleAuthenticationException(exchange, (AuthenticationException) ex);
        } else if (ex instanceof AuthorizationException) {
            return handleAuthorizationException(exchange, (AuthorizationException) ex);
        } else if (ex instanceof SanitizationException) {
            return handleSanitizationException(exchange, (SanitizationException) ex);
        } else {
            return handleGenericSecurityException(exchange, ex);
        }
    }

    /**
     * 处理认证异常
     */
    private Mono<Void> handleAuthenticationException(
            final ServerWebExchange exchange, final AuthenticationException ex) {
        logger.warn("认证失败: {} - {}", ex.getErrorCode(), ex.getMessage(), ex);
        
        RouterResponse<Void> errorResponse = RouterResponse.error(ex.getMessage(), ex.getErrorCode());
        return setResponse(exchange, errorResponse, ex.getHttpStatus());
    }

    /**
     * 处理授权异常
     */
    private Mono<Void> handleAuthorizationException(final ServerWebExchange exchange, final AuthorizationException ex) {
        logger.warn("授权失败: {} - {}", ex.getErrorCode(), ex.getMessage(), ex);
        
        RouterResponse<Void> errorResponse = RouterResponse.error(ex.getMessage(), ex.getErrorCode());
        return setResponse(exchange, errorResponse, ex.getHttpStatus());
    }

    /**
     * 处理数据脱敏异常
     */
    private Mono<Void> handleSanitizationException(final ServerWebExchange exchange, final SanitizationException ex) {
        // 记录完整的异常堆栈信息
        logger.error("数据脱敏异常: {} - {}\n{}", ex.getErrorCode(), ex.getMessage(), getStackTraceAsString(ex), ex);
        
        RouterResponse<Void> errorResponse = RouterResponse.error("数据处理失败", ex.getErrorCode());
        return setResponse(exchange, errorResponse, ex.getHttpStatus());
    }

    /**
     * 处理通用安全异常
     */
    private Mono<Void> handleGenericSecurityException(final ServerWebExchange exchange, final SecurityException ex) {
        // 记录完整的异常堆栈信息
        logger.error("安全异常: {} - {}\n{}", ex.getErrorCode(), ex.getMessage(), getStackTraceAsString(ex), ex);
        
        RouterResponse<Void> errorResponse = RouterResponse.error(ex.getMessage(), ex.getErrorCode());
        return setResponse(exchange, errorResponse, ex.getHttpStatus());
    }

    /**
     * 将异常堆栈转换为字符串
     */
    private String getStackTraceAsString(final Throwable throwable) {
        StringBuilder sb = new StringBuilder();
        for (StackTraceElement element : throwable.getStackTrace()) {
            sb.append(element.toString()).append("\n");
        }
        return sb.toString();
    }
    
    /**
     * 处理Spring Security认证异常
     */
    private Mono<Void> handleSecurityAuthenticationException(
            final ServerWebExchange exchange,
            final SecurityAuthenticationException ex) {
        logger.warn("认证失败: {} - {}", ex.getErrorCode(), ex.getMessage(), ex);
        
        RouterResponse<Void> errorResponse = RouterResponse.error(ex.getMessage(), ex.getErrorCode());
        return setResponse(exchange, errorResponse, HttpStatus.UNAUTHORIZED);
    }
    
    /**
     * 处理 Spring Security 的认证异常（issue #205）
     *
     * <p>这类异常不属于本仓的 {@code AuthenticationException}/{@code SecurityAuthenticationException}，
     * 此前落到「系统异常 → 500」兜底；现按语义回 401（并降为 WARN 日志：这是客户端的认证失败，
     * 不是服务端故障）。</p>
     *
     * <p><b>为何此处保持硬编码 401、而不做「携带状态就透传」（issue #420 取证结论）</b>：
     * 本分支的入参类型是 {@link org.springframework.security.core.AuthenticationException}，而本仓自有的
     * {@code common.exception.AuthenticationException}（携带 {@code getHttpStatus()}，认证链上唯一非 401
     * 的取值是 429）继承的是本仓 {@code SecurityException}，<b>不</b>属于 Spring Security 的异常体系 ——
     * 且 {@link #handle} 的分派顺序把它先交给 {@code ex instanceof SecurityException} 分支，最终由
     * {@link #handleAuthenticationException} 用 {@code ex.getHttpStatus()} 渲染。因此：</p>
     * <ul>
     *   <li>本仓异常<b>即使</b>经 entryPoint（{@code SecurityConfiguration#securityWebFilterChain} 的
     *       {@code authenticationEntryPoint} → {@link #handle}，唯一装配点）进来，也会透出自己携带的状态，
     *       <b>不可能</b>被这里的 401 压回；</li>
     *   <li>Spring Security 自身的认证异常没有任何 HTTP 状态载体（{@code InsufficientAuthenticationException}
     *       之类只有消息），故本分支<b>没有</b>可透传的状态，401 是唯一有依据的取值；在此加透传判断只会
     *       引入一个恒不成立的分支。</li>
     * </ul>
     * <p>回归守卫见 {@code AuthenticationEntryPointStatusTest}（本仓异常携带 429 经 entryPoint 仍为 429、
     * Spring Security 异常仍为 401）。</p>
     */
    private Mono<Void> handleSpringSecurityAuthenticationException(
            final ServerWebExchange exchange,
            final org.springframework.security.core.AuthenticationException ex) {
        logger.warn("认证失败: {}", ex.getMessage());

        RouterResponse<Void> errorResponse = RouterResponse.error(ex.getMessage(), "401");
        return setResponse(exchange, errorResponse, HttpStatus.UNAUTHORIZED);
    }

    /**
     * 处理 Spring Security 的授权异常（issue #205）：回 403。
     */
    private Mono<Void> handleSpringSecurityAccessDeniedException(
            final ServerWebExchange exchange,
            final org.springframework.security.access.AccessDeniedException ex) {
        logger.warn("授权失败: {}", ex.getMessage());

        RouterResponse<Void> errorResponse = RouterResponse.error(ex.getMessage(), "403");
        return setResponse(exchange, errorResponse, HttpStatus.FORBIDDEN);
    }

    /**
     * 设置最简单的错误响应
     */
    /**
     * 判断是否为认证相关的错误（不记录到数据库）
     */
    private boolean isAuthenticationError(final Throwable ex) {
        String className = ex.getClass().getSimpleName();
        // Spring Security 的认证异常
        if ("AuthenticationCredentialsNotFoundException".equals(className)) {
            return true;
        }
        if ("AccessDeniedException".equals(className)) {
            return true;
        }
        if ("InsufficientAuthenticationException".equals(className)) {
            return true;
        }
        // 自定义认证异常
        if (ex instanceof org.springframework.security.core.AuthenticationException) {
            return true;
        }
        return false;
    }

    /**
     * 设置最简单的错误响应（异常处理器自身失败时的兜底）.
     *
     * <p>{@code /v1/**} 场景下同样按客户端协议形状输出，避免客户端拿到无法解析的兜底体；
     * 其余路径的兜底体保持原样。</p>
     *
     * @param exchange 当前交换对象
     * @return 写入结果
     */
    private Mono<Void> setSimpleErrorResponse(final ServerWebExchange exchange) {
        final ServerHttpResponse response = exchange.getResponse();
        // 检查响应是否已提交，避免递归
        if (response.isCommitted()) {
            return Mono.empty();
        }
        
        try {
            response.setStatusCode(HttpStatus.INTERNAL_SERVER_ERROR);
            
            // 安全地设置响应头，避免重复设置
            if (!response.getHeaders().containsHeader("Content-Type")) {
                response.getHeaders().add("Content-Type", MediaType.APPLICATION_JSON_VALUE);
            }
            
            String simpleError = serializeSimpleErrorBody(exchange);
            DataBuffer buffer = response.bufferFactory().wrap(simpleError.getBytes(StandardCharsets.UTF_8));
            
            // 再次检查响应是否已提交
            if (response.isCommitted()) {
                logger.warn("响应已提交，无法写入简单错误信息");
                DataBufferUtils.release(buffer);
                return Mono.empty();
            }
            
            return response.writeWith(Mono.just(buffer));
        } catch (Exception e) {
            logger.error("设置简单错误响应也失败了", e);
            // 即使设置简单响应失败，也要确保返回Mono.empty()避免递归
            return Mono.empty();
        }
    }

    /**
     * 序列化兜底错误体.
     *
     * @param exchange 当前交换对象（仅用于取路径）
     * @return {@code /v1/**} 的客户端协议形状 JSON；其余路径返回既有静态兜底体
     */
    private String serializeSimpleErrorBody(final ServerWebExchange exchange) {
        final int status = HttpStatus.INTERNAL_SERVER_ERROR.value();
        final Map<String, Object> clientBody = V1ErrorBodyMapper.toErrorBody(
                V1ErrorBodyMapper.requestPathOf(exchange), status, SIMPLE_ERROR_MESSAGE, String.valueOf(status));
        if (clientBody != null) {
            try {
                return objectMapper.writeValueAsString(clientBody);
            } catch (Exception e) {
                logger.warn("序列化 /v1 兜底错误体失败，回退静态兜底体: {}", e.getMessage());
            }
        }
        return SIMPLE_ERROR_BODY;
    }
}
