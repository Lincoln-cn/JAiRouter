# 故障排除

<!-- 版本信息 -->
> **文档版本**: 1.0.0
> **最后更新**: 2027-01-01
> **Git 提交**: b9fa976b
> **作者**: Lincoln
<!-- /版本信息 -->

本文档提供 JAiRouter 分布式追踪功能常见问题的诊断和解决方案。

## 追踪数据问题

### 1. 追踪数据缺失

**症状描述**：
- 日志中看不到 traceId 和 spanId
- 监控面板没有追踪数据
- 导出器没有收到追踪信息

**诊断步骤**：

🔑 **这些运维端点需要管理员凭据**：下列 `/actuator/**` 调用走**正常认证链** —— 只有 `/actuator/health`（含
> `liveness` / `readiness` 子路径）与 `/actuator/info` 默认允许匿名（供 k8s 探针）；`/actuator/prometheus`
> 默认**不**匿名（`jairouter.security.prometheus-public=false`），设为 `true` 才允许匿名抓取。其余端点
> 都需要 ADMIN 角色。**不带凭据会得到 `401 AUTH_MISSING`。**
> （修复前即使带了 ADMIN JWT 也会 401：认证链被整段排除，与 `hasRole("ADMIN")` 互相抵消，见 issue #340。）
>
> 取 JWT 与调用示例（本机实测通过）：
>
> ```bash
> TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
>   -H 'Content-Type: application/json' \
>   -d '{"username":"admin","password":"<你的管理员密码>"}' | jq -r .data.token)
> curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics | jq
> ```

```bash
# 1. 检查追踪功能是否启用（health 的 tracing 组件；需要 ADMIN）
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/health \
  | jq '.components.tracing'

# 2. 查看 jairouter.tracing 的运行时配置
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/api/tracing/actuator/config | jq

# 3. 检查生效的采样配置
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/api/tracing/actuator/config \
  | jq '.sampling'
```

**常见原因和解决方案**：

| 原因 | 解决方案 |
|------|----------|
| 追踪未启用 | 设置 `jairouter.tracing.enabled=true` |
| 采样率过低 | 临时设置 `sampling.ratio=1.0` 进行测试 |
| 导出器配置错误 | 检查导出器端点和认证配置 |
| 过滤器顺序问题 | 确保 TracingWebFilter 在过滤器链前端 |

### 2. 部分数据丢失

**症状描述**：
- 只有部分请求有追踪数据
- 子 Span 缺失
- 异步操作没有追踪信息

**解决方案**：

```yaml
# 临时提高采样率进行调试
jairouter:
  tracing:
    sampling:
      ratio: 1.0

# 启用调试日志（核对 #159：tracing 段里没有 logging.level 字段，用 Spring 的日志级别）
logging:
  level:
    org.unreal.modelrouter.monitor.tracing: DEBUG
```

## 性能问题

### 1. 追踪导致性能下降

**症状描述**：
- 响应时间明显增加
- CPU 使用率上升
- 内存使用量过高

**性能分析**：

```bash
# 列出追踪相关指标（名称含 tracing / trace）
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics \
  | jq '.names[] | select(test("tracing|trace"))'

# 检查 GC 情况
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jvm.gc.pause

# 查看线程使用情况
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jvm.threads.live
```

**优化措施**：

```yaml
jairouter:
  tracing:
    # 降低采样率
    sampling:
      ratio: 0.1
    
    # 异步处理说明：没有 async 段；performance.async-processing 仅被 /actuator/info 回显、
    # 当前没有行为消费方，不要把它当作开关（异步追踪处理器始终启动）。
    # 线程池在 performance.thread-pool 下；批处理器参数也在 performance 下，
    # 不在 open-telemetry 下。下面合并成同一个 performance 段。
    performance:
      thread-pool:
        core-size: 4
      # 优化批处理
      batch:
        size: 512
        timeout: 5s
```

### 2. 内存泄漏

**症状描述**：
- 堆内存持续增长
- 出现 OutOfMemoryError
- GC 频繁但内存不释放

**排查步骤**：

```bash
# 1. 查看追踪性能监控器上报的堆使用率（取值 0-100）
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/tracing.memory.usage

# 2. 查看异步处理器队列与丢弃计数
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/health \
  | jq '.components.tracing.details.asyncProcessor'

# 3. 生成堆转储
jcmd <pid> GC.heap_dump /tmp/heap.hprof
```

**解决方案**：

```yaml
jairouter:
  tracing:
    # 核对（issue #159）：真实路径是 performance.memory，且没有 cleanup-interval /
    # span-ttl 这两个旋钮（内存压力由 memory-limit-mb 决定）。
    performance:
      memory:
        max-spans-in-memory: 5000    # 限制 Span 数量
        memory-limit-mb: 80          # 收紧内存上限，更早回收
        gc-interval: 15s             # 检查更频繁
```

## 配置问题

### 1. 配置不生效

**症状描述**：
- 修改配置后没有变化
- 配置验证失败
- 启动时配置错误

**检查配置语法**：

```bash
# 验证 YAML 语法
python -c "import yaml; yaml.safe_load(open('application.yml'))"

# 检查配置绑定（jairouter.tracing 的运行时视图）
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/api/tracing/actuator/config | jq
```

**常见配置错误**：

```yaml
# ❌ 错误配置
jairouter:
  tracing:
    sampling:
      ratio: 1.5                   # 超出范围 [0.0, 1.0]
    exporter:
      otlp:
        endpoint: "localhost:4317"   # 缺少协议
```

**同一条配置的正确写法**（两半拆成各自独立的块，整块才能过 YAML 语法校验）：

```yaml
# ✅ 正确配置  
jairouter:
  tracing:
    sampling:
      ratio: 1.0
    exporter:
      otlp:
        endpoint: "http://localhost:4317"
```

### 2. 动态配置更新失败

**诊断方法**：

```bash
# 组件级健康视图（需要 ADMIN）
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/health | jq '.components'

# 读取当前运行时配置（不存在配置历史端点）
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/api/tracing/actuator/config | jq
```

## 导出器问题

### 1. Jaeger 连接失败

**错误信息**：
```
Failed to export spans to Jaeger: Connection refused
```

**解决步骤**：

```bash
# 1. 验证 Jaeger 的 OTLP gRPC 端口（4317）网络连通性
telnet localhost 4317

# 2. 检查端口是否在监听
netstat -an | grep 4317
```

**配置调整**：

```yaml
jairouter:
  tracing:
    exporter:
      type: "jaeger"
      jaeger:
        # Jaeger 实际通过 OTLP gRPC（4317）导出；旧值 14268/api/traces 会被自动换算为 4317
        endpoint: "http://jaeger:4317"  # 使用服务名
        timeout: 30s                                # 增加超时时间
        # 核对（issue #159）：没有 retry-enabled 这个旋钮
        #（JaegerConfig 只有 endpoint / timeout / headers）。
```

### 2. OTLP 导出错误

**常见错误**：

| 错误 | 原因 | 解决方案 |
|------|------|----------|
| `UNAUTHENTICATED` | 认证失败 | 检查 API 密钥配置 |
| `RESOURCE_EXHAUSTED` | 配额不足 | 降低采样率或联系服务提供商 |
| `DEADLINE_EXCEEDED` | 超时 | 增加导出超时时间 |

## 上下文传播问题

### 1. 响应式流中上下文丢失

**问题表现**：
- 异步操作中没有 traceId
- 子 Span 创建失败
- MDC 信息缺失

**解决方案**：

```java
// ✅ 正确的响应式上下文传播
return Mono.just(data)
    .flatMap(this::processAsync)
    .contextWrite(Context.of("tracing", TracingContextHolder.getCurrentContext()));

// ❌ 错误的用法 - 没有传播上下文
return Mono.just(data)
    .flatMap(this::processAsync);
```

### 2. 线程池中上下文丢失

**配置线程池上下文传播**：

```java
@Bean
public TaskExecutor tracingTaskExecutor() {
    ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
    executor.setCorePoolSize(4);
    // 没有内置 TracingTaskDecorator：用 TaskDecorator 自行捕获并恢复追踪上下文
    executor.setTaskDecorator(runnable -> {
        TracingContext captured = TracingContextHolder.getCurrentContext();
        return () -> {
            TracingContext previous = TracingContextHolder.getCurrentContext();
            TracingContextHolder.setCurrentContext(captured);
            try {
                runnable.run();
            } finally {
                TracingContextHolder.setCurrentContext(previous);
            }
        };
    });
    return executor;
}
```

## 调试技巧

### 1. 启用调试日志

```yaml
logging:
  level:
    org.unreal.modelrouter.monitor.tracing: DEBUG
    io.opentelemetry: DEBUG
```

### 2. 使用查询与管理端点

```bash
# 最近的链路
curl -s -H "X-Jairouter-Token: $TOKEN" 'http://localhost:8080/api/tracing/query/recent?limit=20' | jq

# 链路统计
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/api/tracing/query/statistics | jq

# 导出缓冲区中的链路（JSON 格式，最多 100 条；未指定 startTime/endTime 时不限时间范围）
curl -s -X POST -H "X-Jairouter-Token: $TOKEN" -H "Content-Type: application/json" \
  -d '{"format":"json","maxRecords":100}' \
  'http://localhost:8080/api/tracing/query/export' | jq
```

### 3. 本地测试工具

```bash
# 发一个请求，然后按 traceId 在日志中查找对应链路
curl -s http://localhost:8080/api/v1/chat/completions \
  -H 'Content-Type: application/json' -d '{}'

# 追踪状态不会通过响应头暴露；从健康组件读取
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/health \
  | jq '.components.tracing'
```

## 监控告警

### 1. 关键指标监控

```yaml
# Prometheus 告警规则
# 注意：jairouter_tracing_export_total / jairouter_tracing_sampling_decisions_total 目前没有生产写入方
# （TracingMetricsDelegate 未被任何生产代码接线），不要基于它们配置告警。
# 下面是 TraceMetricsRecorder 真实写入的指标。
groups:
  - name: tracing_alerts
    rules:
      - alert: TracingErrorRateHigh
        expr: sum(rate(jairouter_trace_errors_total[5m])) > 0.1
        labels:
          severity: warning
          
      - alert: TracingMemoryHigh
        expr: tracing_memory_usage > 80
        labels:
          severity: critical
```

### 2. 健康检查

```bash
# 追踪健康是主健康端点下的一项（详情需要 ADMIN）
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/health \
  | jq '.components.tracing'

# 预期的形状（details.elapsed 与具体数值随运行时变化）
{
  "status": "UP",
  "details": {
    "enabled": true,
    "serviceName": "gateway",
    "performanceStatus": "UP",
    "asyncProcessor": {
      "running": true,
      "queueSize": 0,
      "processedCount": 0,
      "droppedCount": 0,
      "successRate": 1.0
    },
    "memoryManager": {
      "heapUsageRatio": 0.1,
      "cacheSize": 0,
      "cacheHitRatio": 0.0,
      "pressureLevel": "LOW"
    },
    "openTelemetry": {"enabled": true, "sdkDisabled": false},
    "exporter": {"type": "jaeger", "loggingEnabled": false}
  }
}
```

## 常见错误码

链路追踪模块**不发出**代码化错误码：全仓没有 `TRACING_*` 形态的码。追踪链路的失败以本页上文各节的
日志与 `/actuator` 端点诊断为准；客户端可见的错误码见[错误码参考文档](../api-reference/error-codes.md)。

## 获取支持

如果遇到无法解决的问题：

1. **查看日志**：启用 DEBUG 级别日志获取详细信息
2. **检查配置**：使用 actuator 端点验证配置
3. **性能分析**：使用 JVM 工具分析性能问题
4. **社区支持**：在 GitHub Issues 中提交问题报告

## 下一步

- [性能调优](performance-tuning.md) - 优化追踪系统性能
- [运维指南](operations-guide.md) - 生产环境运维最佳实践
- [配置参考](config-reference.md) - 查看详细配置选项
