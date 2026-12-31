# Usage Guide

<!-- 版本信息 -->
> **Doc Version**: 1.0.0
> **Last Updated**: 2027-01-01
> **Git Commit**: 933eeadf
> **Author**: Lincoln
<!-- /版本信息 -->

This guide details how to effectively use JAiRouter's distributed tracing feature in various scenarios.

## Basic Usage

### Viewing Tracing Data

#### 1. Log Tracing Information

After tracing is enabled, all requests will include tracing information in the logs:

```bash
# 查看包含追踪信息的日志（应用日志文件名见 logback-spring.xml）
tail -f logs/jairouter-all.log | grep traceId

# 根据 traceId 查找特定请求的所有日志
grep "4bf92f3577b34da6a3ce929d0e0e4736" logs/jairouter-all.log
```

#### 2. Structured Log Query

```bash
# 结构化日志由 logback-spring.xml 的 jairouter-structured.log 输出（JSON）
tail -f logs/jairouter-structured.log | jq 'select(.traceId != null)'

# 查询特定服务的追踪数据
tail -f logs/jairouter-structured.log | jq 'select(.service == "jairouter" and .traceId != null)'
```

#### 3. Actuator Endpoint Query

🔑 **Admin credentials are required**: the `/actuator/**` calls below go through the **normal authentication chain** — only
> `/actuator/health` (including the `liveness` / `readiness` sub-paths) and `/actuator/info` are anonymous (for k8s
> probes); everything else (including `/actuator/prometheus`) needs the ADMIN role. Prometheus scraping must carry the
> required credentials, or you can explicitly set `jairouter.security.prometheus-public=true` to allow anonymous
> scraping (evaluate the exposure risk first). **Without credentials you get `401 AUTH_MISSING`.**
> (Before the fix even a valid ADMIN JWT got 401: the auth chain was excluded while `hasRole("ADMIN")` was
> still required, so the two cancelled out — see issue #340.)
>
> Fetch a JWT and call the endpoint (verified locally):
>
> ```bash
> TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
>   -H 'Content-Type: application/json' \
>   -d '{"username":"admin","password":"<your admin password>"}' | jq -r .data.token)
> curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics | jq
> ```

```bash
# 查看追踪健康状态（health 的 tracing 组件）
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/health \
  | jq '.components.tracing'

# 查看追踪配置信息
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/info | jq '.tracing'

# 查看追踪相关的指标名
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics \
  | jq '.names[] | select(test("tracing|trace"))'
```

### Custom Tracing Tags

#### 1. Adding Tags in Business Code

```java
@RestController
public class CustomController {


    @PostMapping("/api/custom")
    public ResponseEntity<?> customEndpoint(@RequestBody CustomRequest request) {
        TracingContext context = TracingContextHolder.getCurrentContext();
        if (context != null && context.isActive()) {
            Span span = context.getCurrentSpan();
            // 添加业务标签
            span.setAttribute("user.id", request.getUserId());
            span.setAttribute("business.type", request.getType());
            span.setAttribute("custom.operation", "data-processing");

            // 记录业务事件
            span.addEvent("business.started");
        }

        // 业务逻辑处理
        CustomResponse response = processRequest(request);

        // 记录处理结果
        if (context != null && context.isActive()) {
            Span span = context.getCurrentSpan();
            span.setAttribute("result.status", response.getStatus());
            span.addEvent("business.completed");
        }

        return ResponseEntity.ok(response);
    }
}
```

#### 2. Manually Creating Spans for Tracing

```java
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;

@Component
public class BusinessService {


    public Mono<ProcessResult> processUserData(UserData data) {
        TracingContext context = TracingContextHolder.getCurrentContext();
        if (context != null && context.isActive()) {
            Span parentSpan = context.getCurrentSpan();
            Span span = context.createChildSpan("user-data-processing", SpanKind.INTERNAL, parentSpan);
            try {
                return Mono.fromCallable(() -> {
                    // 业务逻辑
                    return new ProcessResult();
                }).doFinally(signal -> span.end());
            } catch (Exception e) {
                span.recordException(e);
                span.end();
                throw e;
            }
        }
        return Mono.fromCallable(() -> {
            // 业务逻辑
            return new ProcessResult();
        });
    }

    public List<Entity> queryDatabase(String condition) {
        TracingContext context = TracingContextHolder.getCurrentContext();
        if (context != null && context.isActive()) {
            Span parentSpan = context.getCurrentSpan();
            Span span = context.createChildSpan("database-query", SpanKind.CLIENT, parentSpan);
            span.setAttribute("operation", "query");
            try {
                // 数据库查询逻辑
                return entityRepository.findByCondition(condition);
            } finally {
                span.end();
            }
        }
        // 数据库查询逻辑
        return entityRepository.findByCondition(condition);
    }
}
```

## Advanced Scenarios

### Distributed Service Chain Tracing

#### 1. Inter-Service Call Tracing

```java
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;

@Service
public class ExternalServiceClient {

    @Autowired
    private WebClient webClient;


    public Mono<ExternalResponse> callExternalService(ExternalRequest request) {
        TracingContext context = TracingContextHolder.getCurrentContext();
        if (context == null || !context.isActive()) {
            return callExternalServiceInternal(request, null);
        }

        // 创建子 Span 用于外部服务调用
        Span parentSpan = context.getCurrentSpan();
        Span span = context.createChildSpan("external-service-call", SpanKind.CLIENT, parentSpan);
        // 添加服务信息
        span.setAttribute("external.service", "ai-model-service");
        span.setAttribute("external.endpoint", "/v1/chat/completions");
        span.setAttribute("request.model", request.getModel());

        return callExternalServiceInternal(request, span)
            .doFinally(signal -> span.end());
    }

    private Mono<ExternalResponse> callExternalServiceInternal(ExternalRequest request, Span span) {
        return webClient.post()
            .uri("/v1/chat/completions")
            .body(BodyInserters.fromValue(request))
            .retrieve()
            .bodyToMono(ExternalResponse.class)
            .doOnSuccess(response -> {
                if (span != null) {
                    span.setAttribute("response.status", "success");
                    span.setAttribute("response.tokens", response.getUsage().getTotalTokens());
                }
            })
            .doOnError(error -> {
                if (span != null) {
                    span.setAttribute("error.type", error.getClass().getSimpleName());
                    span.setAttribute("error.message", error.getMessage());
                    span.recordException(error);
                }
            });
    }
}
```

#### 2. Context Propagation in Reactive Streams

```java
@Component
public class ReactiveProcessor {


    public Mono<ProcessedData> processDataPipeline(InputData input) {
        return Mono.just(input)
            // 第一阶段：验证
            .flatMap(this::validateInput)
            .contextWrite(ctx -> {
                TracingContext tracing = TracingContextHolder.getCurrentContext();
                return tracing != null ? ctx.put("tracing", tracing) : ctx;
            })

            // 第二阶段：转换
            .flatMap(this::transformData)
            .contextWrite(ctx -> {
                // 在每个阶段更新追踪信息
                TracingContext context = TracingContextHolder.getCurrentContext();
                if (context != null && context.isActive()) {
                    Span span = context.getCurrentSpan();
                    span.addEvent("pipeline.stage.transform");
                }
                return ctx;
            })

            // 第三阶段：存储
            .flatMap(this::saveData)
            .doOnSuccess(result -> {
                TracingContext context = TracingContextHolder.getCurrentContext();
                if (context != null && context.isActive()) {
                    Span span = context.getCurrentSpan();
                    span.setAttribute("pipeline.result", "success");
                }
            });
    }
}
```

### Slow Query Detection

#### 1. Automatic Slow Query Detection

The system automatically detects requests that exceed the threshold:

```yaml
jairouter:
  tracing:
    sampling:
      # Checked in issue #159: slow-request-threshold / slow-request-sample-rate do not exist;
      # the strategy key exists (ratio / rule / adaptive, default ratio) — adaptive sampling only
      # takes effect when it is explicitly set to adaptive.
      strategy: adaptive
      adaptive:
        enabled: true
        target-spans-per-second: 1000  # Target spans per second
        min-ratio: 0.1                 # Lower bound of the sampling ratio
        max-ratio: 1.0                 # Upper bound of the sampling ratio
        adjustment-interval: 30        # Adjustment interval (seconds)
```

#### 2. Manual Slow Query Analysis

```java
@Component
public class SlowQueryAnalyzer {


    public void analyzeSlowOperation() {
        long startTime = System.currentTimeMillis();

        try {
            // 执行可能较慢的操作
            performComplexOperation();
        } finally {
            long duration = System.currentTimeMillis() - startTime;

            if (duration > 5000) { // 5秒阈值
                TracingContext context = TracingContextHolder.getCurrentContext();
                if (context != null && context.isActive()) {
                    Span span = context.getCurrentSpan();
                    // 标记为慢查询
                    span.setAttribute("performance.slow", "true");
                    span.setAttribute("performance.duration", String.valueOf(duration));
                    span.addEvent("slow.query.detected");
                }

                // 记录详细的性能信息
                recordPerformanceDetails();
            }
        }
    }
}
```

### Error Tracing and Analysis

#### 1. Automatic Exception Tracing

```java
@Component
public class ErrorHandlingService {


    public Mono<Result> processWithErrorHandling(Request request) {
        return Mono.fromCallable(() -> processRequest(request))
            .onErrorResume(BusinessException.class, ex -> {
                // 业务异常处理
                TracingContext context = TracingContextHolder.getCurrentContext();
                if (context != null && context.isActive()) {
                    Span span = context.getCurrentSpan();
                    span.setAttribute("error.type", "business");
                    span.setAttribute("error.code", ex.getErrorCode());
                    span.recordException(ex);
                }
                return Mono.just(createErrorResult(ex));
            })
            .onErrorResume(Exception.class, ex -> {
                // 系统异常处理
                TracingContext context = TracingContextHolder.getCurrentContext();
                if (context != null && context.isActive()) {
                    Span span = context.getCurrentSpan();
                    span.setAttribute("error.type", "system");
                    span.setAttribute("error.severity", "high");
                    span.recordException(ex);
                }
                return Mono.error(new SystemException("系统处理失败", ex));
            });
    }
}
```

#### 2. Custom Error Tracing

```java
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanKind;

@Component
public class CustomErrorTracker {


    public void trackCustomError(String operation, Throwable error, Map<String, Object> context) {
        TracingContext tracingContext = TracingContextHolder.getCurrentContext();
        if (tracingContext == null || !tracingContext.isActive()) {
            return;
        }

        Span parentSpan = tracingContext.getCurrentSpan();
        Span span = tracingContext.createChildSpan("error-analysis", SpanKind.INTERNAL, parentSpan);
        try {
            // 记录错误基本信息
            span.setAttribute("error.operation", operation);
            span.setAttribute("error.class", error.getClass().getSimpleName());
            span.setAttribute("error.message", error.getMessage());

            // 记录上下文信息
            context.forEach((key, value) ->
                span.setAttribute("context." + key, String.valueOf(value)));

            // 记录堆栈跟踪（脱敏处理）
            String sanitizedStackTrace = sanitizeStackTrace(error);
            span.addEvent("error.stacktrace");

            // 分析错误严重程度
            String severity = analyzeSeverity(error);
            span.setAttribute("error.severity", severity);
        } finally {
            span.end();
        }
    }

    private String sanitizeStackTrace(Throwable error) {
        // 实现堆栈跟踪脱敏逻辑
        return error.getStackTrace()[0].toString();
    }
}
```

## Performance Monitoring

### Real-time Performance Metrics

#### 1. Viewing Key Metrics

```bash
# 查看追踪相关的 Prometheus 指标
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/prometheus \
  | grep -E "^(jairouter_trace|jairouter_tracing|tracing_)"

# 链路数（Micrometer 名与 Prometheus 名一致，都是下划线）
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jairouter_trace_requests_total

# 链路耗时直方图
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jairouter_trace_duration_seconds

# 异常链路数
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jairouter_trace_errors_total
```

> ⚠️ Metrics defined by `TracingMetricsDelegate` — `jairouter_tracing_export_total`,
> `jairouter_tracing_export_duration_seconds`, `jairouter_tracing_export_batch_size` and
> `jairouter_tracing_sampling_decisions_total` — currently have **no production writer** and will not
> produce usable monitoring data; do not rely on them. `jairouter_tracing_operations_total` is written
> only by `AdapterMetricsRecorder.recordError` (`operation="adapter_error"`, `status="failure"`), not as
> a general tracing operation counter.

#### 2. Performance Monitoring Endpoints

These endpoints already exist in the code base — call them instead of re-implementing a controller:

| Endpoint | Returns |
|----------|---------|
| `GET /api/tracing/performance/stats` | performance statistics snapshot |
| `GET /api/tracing/performance/bottlenecks` | detected bottlenecks |
| `GET /api/tracing/performance/suggestions` | optimization suggestions |
| `GET /api/tracing/performance/report` | full performance report |
| `GET /api/tracing/performance/memory-stats` | memory manager statistics |
| `GET /api/tracing/performance/health` | performance health view |

```bash
curl -s -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/api/tracing/performance/report | jq
```

### Memory Usage Monitoring

#### 1. Monitoring Tracing Memory Usage

```java
@Component
public class TracingMemoryMonitor {

    private final TracingMemoryManager tracingMemoryManager;

    public TracingMemoryMonitor(final TracingMemoryManager tracingMemoryManager) {
        this.tracingMemoryManager = tracingMemoryManager;
    }

    @Scheduled(fixedRate = 30000) // 每30秒检查一次
    public void monitorMemoryUsage() {
        MemoryStats stats = tracingMemoryManager.getMemoryStats();

        if (stats.getHeapUsageRatio() > 0.8) {
            // 内存使用率超过 80%，触发一次清理
            tracingMemoryManager.performGarbageCollection().subscribe();

            // 记录内存压力事件
            TracingContext context = TracingContextHolder.getCurrentContext();
            if (context != null && context.isActive()) {
                Span span = context.getCurrentSpan();
                span.addEvent("memory.pressure.detected");
            }
        }
    }
}
```

#### 2. Memory Usage Optimization

```yaml
jairouter:
  tracing:
    # Checked in issue #159: the real path is performance.memory; cleanup-interval / span-ttl /
    # memory-threshold do not exist (memory pressure is driven by memory-limit-mb, the check
    # frequency by gc-interval).
    performance:
      memory:
        max-spans-in-memory: 50000  # Adjust to the actual heap
        memory-limit-mb: 70         # Tighten the limit
        gc-interval: 30s            # Check more often
```

## Security and Privacy

### Sensitive Data Sanitization

#### 1. Automatic Sensitive Data Detection

```java
@Component
public class TracingSanitizer {

    public void sanitizeSpanAttributes(Span span, Map<String, Object> attributes) {
        attributes.forEach((key, value) -> {
            if (isSensitiveAttribute(key)) {
                // 脱敏处理
                String sanitizedValue = sanitizeValue(String.valueOf(value));
                span.setAttribute(key, sanitizedValue);
            } else {
                span.setAttribute(key, String.valueOf(value));
            }
        });
    }

    private boolean isSensitiveAttribute(String key) {
        // 检查是否为敏感属性
        return key.toLowerCase().contains("password") ||
               key.toLowerCase().contains("token") ||
               key.toLowerCase().contains("secret") ||
               key.toLowerCase().contains("api-key");
    }

    private String sanitizeValue(String value) {
        if (value.length() <= 4) {
            return "***";
        }
        // 保留前2位和后2位，中间用*代替
        return value.substring(0, 2) +
               "*".repeat(value.length() - 4) +
               value.substring(value.length() - 2);
    }
}
```

#### 2. Configuring Sensitive Data Filtering Rules

```yaml
jairouter:
  tracing:
    # Only these actually drive sanitization: security.sanitization.enabled (the switch) and
    # logging.sensitive-fields (extra field names on top of built-in fields/patterns — see
    # TracingSanitizationService). Note: security.sanitization.inherit-global-rules and
    # sensitive-attributes are only echoed by /actuator/info; additional-patterns is loaded into
    # tracingSanitizationRules but nothing reads that map — none of the three affects sanitization.
    logging:
      sensitive-fields:
        - "authorization"
        - "cookie"
        - "x-api-key"
        - "password"
        - "token"
    security:
      # enabled is a condition-only key (TracingSecurityAutoConfiguration @ConditionalOnProperty;
      # there is no field of that name, absent means on), so it still works.
      enabled: true
      # Checked in issues #159 / #224: sensitive-headers / sensitive-params / mask-pattern do not
      # exist. An earlier revision also used tracing-rules.default-mask-character — that field had
      # **no consumer** (the mask character is not configurable) and was deleted in #224.
      sanitization:
        enabled: true
```

### Access Control

#### 1. Role-Based Tracing Data Access

```java
@Component
public class TracingSecurityManager {
    
    @PreAuthorize("hasRole('ADMIN')")
    public List<TraceData> getAllTraces() {
        return tracingQueryService.findAllTraces();
    }
    
    @PreAuthorize("hasRole('USER')")
    public List<TraceData> getUserTraces(String userId) {
        return tracingQueryService.findTracesByUser(userId);
    }
    
    @PreAuthorize("hasRole('VIEWER')")
    public TraceData getFilteredTrace(String traceId) {
        TraceData trace = tracingQueryService.findById(traceId);
        return filterSensitiveData(trace);
    }
}
```

## Troubleshooting

### Common Issue Diagnosis

#### 1. Missing Tracing Data

**Diagnosis Steps:**

```bash
# 1. 检查追踪是否启用
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/health \
  | jq '.components.tracing'

# 2. 检查采样配置（运行时视图）
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/api/tracing/actuator/config \
  | jq '.sampling'

# 3. 检查异常链路计数（导出失败指标目前没有生产写入方，不能用于诊断）
curl -s -H "X-Jairouter-Token: $TOKEN" \
  'http://localhost:8080/actuator/metrics/jairouter_trace_errors_total'
```

**Solutions:**

```yaml
# 临时提高采样率进行调试
jairouter:
  tracing:
    sampling:
      strategy: "ratio"
      ratio: 1.0  # 100% 采样
```

#### 2. Performance Impact Too Large

```bash
# 查看追踪处理延迟（DistributionSummary）
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/tracing.processing.latency

# 查看追踪自身的堆使用率（0-100）
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/tracing.memory.usage

# 查看 JVM 内存使用情况
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jvm.memory.used
```

**Optimization Suggestions:**

```yaml
jairouter:
  tracing:
    # 降低采样率
    sampling:
      ratio: 0.1
    
    # Async processing (checked in issues #159 / #224): there is no async section;
    # performance.async-processing is only echoed by /actuator/info with no behavior consumer,
    # so do not treat it as a switch. The pool lives under performance.thread-pool, and the real
    # path for memory is performance.memory.
    performance:
      thread-pool:
        core-size: 4
      memory:
        max-spans-in-memory: 5000
        gc-interval: 15s
```

#### 3. Context Propagation Issues

**Check Reactive Stream Context:**

```java
@Component
public class ContextDiagnostic {


    public Mono<String> diagnoseContext() {
        return Mono.deferContextual(ctx -> {
            boolean hasTracing = ctx.hasKey("tracing");
            TracingContext context = TracingContextHolder.getCurrentContext();
            String traceId = context != null ? context.getTraceId() : "null";

            return Mono.just(String.format(
                "Context有追踪: %s, 当前TraceId: %s",
                hasTracing, traceId));
        });
    }
}
```

## API Reference

### TracingService

The core interface of the tracing service, providing Span management and tracing context operations.

```java
@Service
public class TracingService {
public class TracingService {

    /**
     * 为 HTTP 请求创建根追踪上下文
     */
    public Mono<TracingContext> createRootSpan(ServerWebExchange exchange);

    /**
     * 创建业务操作的追踪上下文
     */
    public TracingContext createOperationSpan(String operationName, SpanKind kind);

    /**
     * 完成 HTTP 请求的追踪
     */
    public void finishHttpSpan(ServerWebExchange exchange, TracingContext context, long duration);

    /**
     * 记录错误到追踪上下文
     */
    public void recordError(TracingContext context, Throwable error);

    /**
     * 获取性能统计信息
     */
    public Mono<Map<String, Object>> getPerformanceStats();

    /**
     * 触发性能优化
     */
    public Mono<Void> triggerPerformanceOptimization();
}
```

### TracingContext

The tracing context interface, providing core functionality for distributed tracing.

```java
public interface TracingContext {

    // Span 管理
    Span createSpan(String operationName, SpanKind kind);
    Span createChildSpan(String operationName, SpanKind kind, Span parentSpan);
    Span getCurrentSpan();
    void setCurrentSpan(Span span);
    void finishSpan(Span span);
    void finishSpan(Span span, Throwable error);

    // 属性管理
    void setTag(String key, String value);
    void setTag(String key, Number value);
    void setTag(String key, Boolean value);
    void addEvent(String name);
    void addEvent(String name, Map<String, Object> attributes);

    // 上下文传播
    void injectContext(Map<String, String> headers);
    TracingContext extractContext(Map<String, String> headers);
    TracingContext copy();

    // 日志关联
    String getTraceId();
    String getSpanId();
    Map<String, String> getLogContext();

    // 状态管理
    boolean isActive();
    boolean isSampled();
    void clear();
}
```

### TracingContextHolder

The tracing context holder, providing thread-local storage for tracing contexts.

```java
public class TracingContextHolder {

    /**
     * 获取当前线程的追踪上下文
     */
    public static TracingContext getCurrentContext();

    /**
     * 设置当前线程的追踪上下文
     */
    public static void setCurrentContext(TracingContext context);

    /**
     * 清理当前线程的追踪上下文（重要：防止内存泄漏）
     */
    public static void clearCurrentContext();

    /**
     * 检查当前线程是否有追踪上下文
     */
    public static boolean hasCurrentContext();

    /**
     * 获取当前追踪 ID
     */
    public static String getCurrentTraceId();

    /**
     * 获取当前 Span ID
     */
    public static String getCurrentSpanId();
}
```

## Test Support

### Unit Tests

```java
@ExtendWith(MockitoExtension.class)
class TracingServiceTest {

    @Mock
    private SpanExporter spanExporter;

    @Mock
    private Tracer tracer;

    @InjectMocks
    private TracingService tracingService;

    @Test
    void testCreateRootSpan() {
        // Given
        String operation = "test-operation";
        ServerWebExchange exchange = mock(ServerWebExchange.class);

        // When
        StepVerifier.create(tracingService.createRootSpan(exchange))
            .assertNext(context -> {
                assertThat(context).isNotNull();
                assertThat(context.isActive()).isTrue();
            })
            .verifyComplete();
    }

    @Test
    void testContextAttributeSetting() {
        // Given
        TracingContext context = new DefaultTracingContext(tracer);
        Span span = context.createSpan("test", SpanKind.INTERNAL);

        // When
        context.setTag("test.key", "test.value");

        // Then
        assertThat(context.isActive()).isTrue();
    }
}
```

### Integration Tests

```java
@SpringBootTest
@AutoConfigureTestDatabase
class TracingIntegrationTest {

    @Autowired
    private TestRestTemplate restTemplate;

    @Autowired
    private TracingService tracingService;

    @Test
    void testTracingIntegration() {
        // Given
        HttpEntity<String> entity = new HttpEntity<>("{}");

        // When
        ResponseEntity<String> response = restTemplate.exchange(
            "/api/test", HttpMethod.POST, entity, String.class);

        // Then
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);

        // 验证追踪上下文已清理
        assertThat(TracingContextHolder.getCurrentContext()).isNull();
    }
}
```

## Best Practices

### 1. Sampling Strategy Selection

- **Development Environment**: Use 100% sampling rate for debugging
- **Test Environment**: Use rule-based sampling, focusing on critical interfaces
- **Production Environment**: Use adaptive sampling, balancing performance and observability

### 2. Span Naming Conventions

```java
// ✅ 好的命名
context.createSpan("user-authentication", SpanKind.INTERNAL);
context.createSpan("database-query", SpanKind.CLIENT);
context.createSpan("external-api-call", SpanKind.CLIENT);

// ❌ 避免的命名
context.createSpan("op1", SpanKind.INTERNAL);
context.createSpan("doSomething", SpanKind.INTERNAL);
```

### 3. Tag Usage Conventions

```java
// ✅ 有意义的标签
span.setAttribute("http.method", "POST");
span.setAttribute("user.id", userId);
span.setAttribute("business.operation", "payment");

// ❌ 避免的标签
span.setAttribute("tag1", "value");  // 不明确的命名
span.setAttribute("user_data", largeObject.toString());  // 过大的值
```

### 4. Error Handling

```java
// ✅ 正确的错误记录
span.setAttribute("error", "true");
span.setAttribute("error.type", "validation");
span.recordException(exception);

// ❌ 避免记录敏感错误信息
span.setAttribute("error.details", exception.getMessage());  // 可能包含敏感信息
```

### 5. Performance Considerations

- Avoid adding too many tags in high-frequency call paths
- Use async export to avoid affecting request performance
- Regularly clean up expired tracing data
- Monitor the tracing system's own resource usage

### 6. Context Cleanup

```java
// ✅ 确保上下文被清理
try {
    TracingContextHolder.setCurrentContext(context);
    // 业务逻辑
} finally {
    TracingContextHolder.clearCurrentContext();
}

// ❌ 忘记清理会导致内存泄漏
TracingContextHolder.setCurrentContext(context);
// 业务逻辑后忘记清理
```

## Next Steps

- [Performance Tuning](performance-tuning.md) - In-depth performance optimization guide
- [Troubleshooting](troubleshooting.md) - Detailed troubleshooting manual
- [Operations Guide](operations-guide.md) - Production environment operations best practices
