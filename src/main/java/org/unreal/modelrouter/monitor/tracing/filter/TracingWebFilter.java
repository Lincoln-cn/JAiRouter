package org.unreal.modelrouter.monitor.tracing.filter;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.Ordered;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import org.unreal.modelrouter.common.util.ClientIpResolver;
import org.unreal.modelrouter.monitor.tracing.TracingConstants;
import org.unreal.modelrouter.monitor.tracing.TracingContext;
import org.unreal.modelrouter.monitor.tracing.TracingContextHolder;
import org.unreal.modelrouter.monitor.tracing.TracingService;
import org.unreal.modelrouter.monitor.tracing.config.TracingComponentConfig;
import org.unreal.modelrouter.monitor.tracing.config.TracingConfiguration;
import org.unreal.modelrouter.monitor.tracing.logger.StructuredLogger;
import org.unreal.modelrouter.monitor.tracing.performance.TracingPerformanceMonitor;
import reactor.core.publisher.Mono;
import reactor.util.context.Context;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * 追踪Web过滤器
 * 
 * 在WebFlux过滤器链的最前端拦截HTTP请求，实现：
 * - 创建根Span并设置HTTP相关属性
 * - 提取和注入追踪上下文
 * - 记录请求开始和结束时间
 * - 处理异常情况下的Span状态设置
 * - 集成结构化日志记录
 * 
 * @author JAiRouter Team
 * @since 1.0.0
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class TracingWebFilter implements WebFilter, Ordered {
    
    private final TracingService tracingService;
    private final @Lazy StructuredLogger structuredLogger;
    private final TracingPerformanceMonitor performanceMonitor;

    /** 追踪配置（单测直接 new 时为空；issue #2139） */
    @Autowired(required = false)
    private TracingConfiguration tracingConfiguration;
    
    /**
     * 设置过滤器优先级，确保在缓存body过滤器之后、安全过滤器之前执行
     */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }
    
    @Override
    public Mono<Void> filter(final ServerWebExchange exchange, final WebFilterChain chain) {
        // 检查是否需要跳过追踪
        if (shouldSkipTracing(exchange)) {
            return chain.filter(exchange);
        }
        
        // 检查是否已存在追踪上下文（避免重复创建 traceId）
        TracingContext existingContext = exchange.getAttribute(TracingConstants.ContextKeys.TRACING_CONTEXT);
        if (existingContext != null && existingContext.isActive()) {
            log.debug("已存在追踪上下文，跳过重复创建: traceId={}", existingContext.getTraceId());
            // 使用已存在的上下文继续处理
            return chain.filter(exchange)
                .contextWrite(Context.of(
                    TracingConstants.ContextKeys.TRACING_CONTEXT, existingContext,
                    TracingConstants.ContextKeys.TRACE_ID, existingContext.getTraceId(),
                    TracingConstants.ContextKeys.SPAN_ID, existingContext.getSpanId()
                ));
        }
        
        long startTime = System.currentTimeMillis();

        // 追踪是否可用必须在"业务链之外"先决定。原实现把 chain.filter(exchange) 包在
        // flatMap 内、再对整个 Mono 挂 onErrorResume 兜底重新执行过滤器链，由此产生两个缺陷：
        //   1) 业务链自身抛错时会命中该兜底 → 整条过滤器链被第二次执行（响应/审计/指标翻倍），
        //      且原始异常被吞掉，客户端看到的是第二次执行的结果；
        //   2) 兜底无法区分"追踪初始化失败"与"业务失败"，日志语义也是错的。
        // 不能用 switchIfEmpty 兜底（Mono<Void> 恒 complete empty，会在每次成功请求上误触发）。
        return tracingService.createRootSpan(exchange)
            .onErrorResume(tracingError -> {
                log.warn("追踪初始化失败，跳过追踪继续处理请求: {}", tracingError.getMessage());
                return Mono.empty();
            })
            .map(Optional::of)
            .defaultIfEmpty(Optional.<TracingContext>empty())
            .flatMap(maybeContext -> maybeContext.isPresent()
                ? tracedChain(exchange, chain, maybeContext.get(), startTime)
                : chain.filter(exchange));
    }

    /**
     * 执行带追踪的业务链.
     *
     * <p>业务链在本方法内<b>恰好执行一次</b>：追踪前置（请求日志、上下文设置、上下文传播）
     * 失败时降级为直接放行——此时业务链尚未执行，故不存在重复执行；业务链自身的异常不做
     * 任何捕获，原样向上传播，交给全局异常处理器。</p>
     */
    private Mono<Void> tracedChain(final ServerWebExchange exchange, final WebFilterChain chain,
                                   final TracingContext context, final long startTime) {
        final Context reactorContext;
        try {
            // 记录请求开始
            structuredLogger.logRequest(exchange.getRequest(), context);

            // 设置追踪上下文到ThreadLocal（用于同步代码访问）
            TracingContextHolder.setCurrentContext(context);

            // 设置追踪上下文到exchange属性中
            exchange.getAttributes().put(TracingConstants.ContextKeys.TRACING_CONTEXT, context);

            // 在Reactor上下文中传播追踪信息
            reactorContext = Context.of(
                TracingConstants.ContextKeys.TRACING_CONTEXT, context,
                TracingConstants.ContextKeys.TRACE_ID, context.getTraceId(),
                TracingConstants.ContextKeys.SPAN_ID, context.getSpanId()
            );
        } catch (Exception tracingError) {
            // 追踪故障不得影响业务：此处业务链尚未执行，降级放行不会造成重复执行
            log.warn("追踪前置处理失败，跳过追踪继续执行主业务流程", tracingError);
            return chain.filter(exchange);
        }

        // 继续处理链，并在完成时记录响应（业务链异常不在此捕获，由上层处理）
        return chain.filter(exchange)
            .contextWrite(reactorContext)
            .doOnSuccess(v -> handleSuccess(exchange, context, startTime))
            .doOnError(error -> handleError(exchange, context, error, startTime))
            .doFinally(signal -> finishSpan(context, startTime));
    }
    
    /**
     * 检查是否应该跳过追踪
     */
    private boolean shouldSkipTracing(final ServerWebExchange exchange) {
        String path = exchange.getRequest().getPath().value();
        
        // 配置驱动：components.http.enabled 与 excluded-paths（issue #2139）
        if (tracingConfiguration != null && tracingConfiguration.getComponents() != null
                && tracingConfiguration.getComponents().getHttp() != null) {
            TracingComponentConfig.HttpConfig httpConfig = tracingConfiguration.getComponents().getHttp();
            if (!httpConfig.isEnabled()) {
                return true;
            }
            if (httpConfig.getExcludedPaths() != null) {
                AntPathMatcher pathMatcher = new AntPathMatcher();
                for (String pattern : httpConfig.getExcludedPaths()) {
                    if (pattern != null && !pattern.isEmpty() && pathMatcher.match(pattern, path)) {
                        return true;
                    }
                }
            }
        }
        
        // 跳过健康检查和监控端点
        if (path.startsWith("/actuator/health")
            || path.startsWith("/actuator/metrics")
            || path.startsWith("/actuator/prometheus")) {
            return true;
        }
        
        // 跳过静态资源
        if (path.startsWith("/swagger-ui/")
            || path.startsWith("/webjars/")
            || path.startsWith("/v3/api-docs/")) {
            return true;
        }
        
        return false;
    }
    
    /**
     * 处理请求成功完成
     */
    private void handleSuccess(final ServerWebExchange exchange, final TracingContext context, final long startTime) {
        try {
            long duration = System.currentTimeMillis() - startTime;
            
            // 设置响应相关的Span属性
            setResponseAttributes(context, exchange, duration);
            
            // 记录响应日志
            structuredLogger.logResponse(exchange.getResponse(), context, duration);
            
            // 记录性能指标
            recordPerformanceMetrics(exchange, context, startTime, duration, true);
            
            // 完成HTTP追踪并记录到查询服务
            tracingService.finishHttpSpan(exchange, context, duration);
            
            // 检查是否为慢请求并触发优化
            if (duration > 5000) { // 超过5秒的请求
                String operationName = buildOperationName(exchange.getRequest());
                log.warn("检测到慢请求: {} 耗时 {}ms", operationName, duration);
                triggerSlowRequestOptimization(operationName, duration, context);
            }
            
            log.debug("HTTP请求处理成功，耗时: {}ms (traceId: {}, spanId: {})", 
                    duration, context.getTraceId(), context.getSpanId());
        } catch (Exception e) {
            log.debug("处理成功响应时发生错误", e);
        }
    }
    
    /**
     * 处理请求错误
     */
    private void handleError(
            final ServerWebExchange exchange, final TracingContext context,
            final Throwable error, final long startTime) {
        try {
            long duration = System.currentTimeMillis() - startTime;
            
            // 设置错误相关的Span属性
            setErrorAttributes(context, error);
            setResponseAttributes(context, exchange, duration);
            
            // 记录错误日志
            structuredLogger.logError(error, context);
            
            // 记录错误性能指标
            recordErrorPerformanceMetrics(exchange, context, startTime, duration, error);
            
            // 完成HTTP追踪并记录到查询服务（错误情况）
            tracingService.finishHttpSpan(exchange, context, duration);
            
            log.debug("HTTP请求处理失败，耗时: {}ms (traceId: {}, spanId: {})", 
                    duration, context.getTraceId(), context.getSpanId(), error);
        } catch (Exception e) {
            log.debug("处理错误响应时发生错误", e);
        }
    }
    
    /**
     * 完成Span
     */
    private void finishSpan(final TracingContext context, final long startTime) {
        try {
            if (context != null && context.isActive()) {
                Span currentSpan = context.getCurrentSpan();
                if (currentSpan != null) {
                    // 设置总耗时
                    long totalDuration = System.currentTimeMillis() - startTime;
                    currentSpan.setAttribute(TracingConstants.HttpAttributes.RESPONSE_TIME, totalDuration);
                    
                    // 完成Span
                    context.finishSpan(currentSpan);
                }
            }
        } catch (Exception e) {
            log.debug("完成Span时发生错误", e);
        }
    }
    
    /**
     * 设置响应相关属性
     */
    private void setResponseAttributes(
            final TracingContext context, final ServerWebExchange exchange,
            final long duration) {
        if (context == null || !context.isActive()) {
            return;
        }
        
        try {
            Span currentSpan = context.getCurrentSpan();
            ServerHttpResponse response = exchange.getResponse();
            
            // 响应状态码
            org.springframework.http.HttpStatusCode statusCode = response.getStatusCode();
            if (statusCode != null) {
                currentSpan.setAttribute(TracingConstants.HttpAttributes.STATUS_CODE, statusCode.value());
                
                // 根据状态码设置Span状态
                if (statusCode.is4xxClientError() || statusCode.is5xxServerError()) {
                    currentSpan.setStatus(StatusCode.ERROR, "HTTP " + statusCode.value());
                } else {
                    currentSpan.setStatus(StatusCode.OK);
                }
            }
            
            // 响应大小（安全地获取，避免修改headers）
            try {
                long contentLength = response.getHeaders().getContentLength();
                if (contentLength > 0) {
                    currentSpan.setAttribute(TracingConstants.HttpAttributes.RESPONSE_SIZE, contentLength);
                }
            } catch (Exception e) {
                log.debug("获取响应大小时发生错误", e);
            }
            
            // 响应时间
            currentSpan.setAttribute(TracingConstants.HttpAttributes.RESPONSE_TIME, duration);
            
        } catch (Exception e) {
            log.debug("设置响应属性时发生错误", e);
        }
    }
    
    /**
     * 设置错误相关属性
     */
    private void setErrorAttributes(final TracingContext context, final Throwable error) {
        if (context == null || !context.isActive() || error == null) {
            return;
        }
        
        try {
            Span currentSpan = context.getCurrentSpan();
            
            // 设置错误状态
            currentSpan.setStatus(StatusCode.ERROR, error.getMessage());
            
            // 设置错误属性
            currentSpan.setAttribute(TracingConstants.ErrorAttributes.ERROR, true);
            currentSpan.setAttribute(TracingConstants.ErrorAttributes.ERROR_TYPE, error.getClass().getSimpleName());
            currentSpan.setAttribute(TracingConstants.ErrorAttributes.ERROR_MESSAGE, error.getMessage());
            
            // 添加错误事件
            context.addEvent(TracingConstants.Events.ERROR_OCCURRED, 
                java.util.Map.of(
                    "error.type", error.getClass().getSimpleName(),
                    "error.message", error.getMessage() != null ? error.getMessage() : "",
                    "timestamp", Instant.now().toString()
                ));
            
        } catch (Exception e) {
            log.debug("设置错误属性时发生错误", e);
        }
    }
    
    /**
     * 构建操作名称
     */
    private String buildOperationName(final ServerHttpRequest request) {
        String method = request.getMethod() != null ? request.getMethod().name() : "UNKNOWN";
        String path = request.getPath().value();
        
        // 简化路径，移除查询参数
        if (path.contains("?")) {
            path = path.substring(0, path.indexOf("?"));
        }
        
        return method + " " + path;
    }
    
    /**
     * 记录性能指标
     */
    private void recordPerformanceMetrics(final ServerWebExchange exchange, final TracingContext context, 
                                         final long startTime, final long duration, final boolean success) {
        try {
            String operationName = buildOperationName(exchange.getRequest());
            Map<String, Object> metadata = createPerformanceMetadata(exchange, context, success);
            
            performanceMonitor.recordOperationPerformance(
                operationName,
                startTime,
                System.currentTimeMillis(),
                success,
                metadata
            ).subscribe(
                null,
                error -> log.debug("记录性能指标失败", error)
            );
        } catch (Exception e) {
            log.debug("记录性能指标异常", e);
        }
    }
    
    /**
     * 记录错误性能指标
     */
    private void recordErrorPerformanceMetrics(final ServerWebExchange exchange, final TracingContext context,
                                              final long startTime, final long duration, final Throwable error) {
        try {
            String operationName = buildOperationName(exchange.getRequest());
            Map<String, Object> metadata = createErrorMetadata(exchange, context, error);
            
            performanceMonitor.recordOperationPerformance(
                "error." + operationName,
                startTime,
                System.currentTimeMillis(),
                false,
                metadata
            ).subscribe(
                null,
                perfError -> log.debug("记录错误性能指标失败", perfError)
            );
        } catch (Exception e) {
            log.debug("记录错误性能指标异常", e);
        }
    }
    
    /**
     * 创建性能元数据
     */
    private Map<String, Object> createPerformanceMetadata(final ServerWebExchange exchange, 
                                                          final TracingContext context, final boolean success) {
        Map<String, Object> metadata = new java.util.HashMap<>();
        
        ServerHttpRequest request = exchange.getRequest();
        if (request.getMethod() != null) {
            metadata.put("http.method", request.getMethod().name());
        }
        
        metadata.put("http.path", request.getPath().value());
        metadata.put("traceId", context.getTraceId());
        metadata.put("spanId", context.getSpanId());
        metadata.put("success", success);
        
        org.springframework.http.HttpStatusCode statusCode = exchange.getResponse().getStatusCode();
        if (statusCode != null) {
            metadata.put("http.status_code", statusCode.value());
        }
        
        String clientIp = getClientIp(request);
        if (clientIp != null) {
            metadata.put("client.ip", clientIp);
        }
        
        return metadata;
    }
    
    /**
     * 创建错误元数据
     */
    private Map<String, Object> createErrorMetadata(final ServerWebExchange exchange, 
                                                    final TracingContext context, final Throwable error) {
        Map<String, Object> metadata = createPerformanceMetadata(exchange, context, false);
        
        metadata.put("error.type", error.getClass().getSimpleName());
        metadata.put("error.message", error.getMessage());
        metadata.put("error.occurred", true);
        
        return metadata;
    }
    
    /**
     * 获取客户端IP地址
     */
    private String getClientIp(final ServerHttpRequest request) {
        // #151：收敛到共享 resolver——转发头仅在直连对端可信时采信，且按右向左走跳取真实客户端
        final String resolved = ClientIpResolver.resolve(request);
        return "unknown".equals(resolved) ? null : resolved;
    }
    
    /**
     * 触发慢请求优化
     */
    private void triggerSlowRequestOptimization(
            final String operationName, final long duration,
            final TracingContext context) {
        // 异步触发性能优化，避免影响主请求流程
        tracingService.triggerPerformanceOptimization()
            .subscribe(
                null,
                error -> log.warn("触发性能优化失败: operation={}, duration={}ms, traceId={}", 
                        operationName, duration, context.getTraceId(), error),
                () -> log.debug("为慢请求触发性能优化: operation={}, duration={}ms, traceId={}", 
                        operationName, duration, context.getTraceId())
            );
    }
}
