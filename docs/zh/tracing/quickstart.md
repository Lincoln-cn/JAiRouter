# 快速开始

<!-- 版本信息 -->
> **文档版本**: 1.0.0
> **最后更新**: 2026-06-15
> **Git 提交**: 933eeadf
> **作者**: Lincoln
<!-- /版本信息 -->

本指南将帮助您快速启用和配置 JAiRouter 的分布式追踪功能。

## 前提条件

- Java 17 或更高版本
- JAiRouter 服务已正常运行
- 对 YAML 配置文件有基本了解

## 基础配置

### 1. 启用追踪功能

在 `application.yml` 中添加追踪配置：

```yaml
jairouter:
  tracing:
    enabled: true
    service-name: "jairouter"
    service-version: "1.0.0"
```

### 2. 配置采样策略

```yaml
jairouter:
  tracing:
    enabled: true
    service-name: "jairouter"
    sampling:
      strategy: "ratio"  # 可选值：ratio（默认）, rule, adaptive —— 见 config-reference（issue #234）
      ratio: 1.0         # 100% 采样（开发环境推荐）
```

### 3. 选择导出器

#### 控制台日志导出（推荐用于开发）

```yaml
jairouter:
  tracing:
    enabled: true
    service-name: "jairouter"
    exporter:
      type: "logging"
```

#### Jaeger 兼容配置（实际走 OTLP）

`type: "jaeger"` 是兼容入口：实现会把 `jaeger.endpoint` 转换成 OTLP gRPC 的 4317 端口，
再用 OTLP gRPC 导出器发送（下面的 `http://localhost:14268/api/traces` 会被改写为
`http://localhost:4317`）。原生 Jaeger 协议已移除，生产环境推荐直接使用下方的 OTLP 配置。

```yaml
jairouter:
  tracing:
    enabled: true
    service-name: "jairouter"
    exporter:
      type: "jaeger"
      jaeger:
        endpoint: "http://localhost:14268/api/traces"
```

#### OTLP 导出（标准协议）

```yaml
jairouter:
  tracing:
    enabled: true
    service-name: "jairouter"
    exporter:
      type: "otlp"
      otlp:
        # 核对（issue #159）：没有 protocol 这个旋钮（OtlpConfig 只有 endpoint /
        # timeout / headers / compression），OTLP 走 gRPC。
        endpoint: "http://localhost:4317"
```

## 验证配置

### 1. 启动服务

```bash
# 使用 Maven 启动
mvn spring-boot:run

# 或使用 Docker
docker-compose up
```

### 2. 检查追踪日志

启动后，您应该在控制台看到类似的追踪日志：

```json
{
  "timestamp": "2024-01-15T10:30:15.123Z",
  "level": "INFO",
  "service": "jairouter",
  "traceId": "4bf92f3577b34da6a3ce929d0e0e4736",
  "spanId": "00f067aa0ba902b7",
  "message": "Request processed successfully",
  "duration": 150,
  "http.method": "POST",
  "http.url": "/api/v1/chat/completions"
}
```

### 3. 发送测试请求

```bash
# 发送 API 请求
curl -X POST http://localhost:8080/api/v1/chat/completions \
  -H "X-API-Key: <your-api-key>" \
  -H "Content-Type: application/json" \
  -d '{
    "model": "gpt-3.5-turbo",
    "messages": [{"role": "user", "content": "Hello"}]
  }'
```

### 4. 查看追踪数据

根据您配置的导出器类型：

#### 日志导出
检查应用日志中的追踪信息：

```bash
# 查看最新的追踪日志
tail -f logs/jairouter-all.log | grep traceId
```

#### Jaeger UI
打开浏览器访问 `http://localhost:16686`，搜索服务名称 "jairouter"。

#### OTLP 收集器
检查您的 OTEL 收集器配置和后端存储。

## 配置采样策略

### 比率采样（开发环境）

```yaml
jairouter:
  tracing:
    sampling:
      # 采样策略（issue #234 起真实存在）：ratio 只按采样率，rule 按 rules 匹配，adaptive 需开启对应子配置。
      strategy: "ratio"
      ratio: 1.0  # 100% 采样，用于开发调试
```

### 规则采样（生产环境）

```yaml
jairouter:
  tracing:
    sampling:
      # 规则采样要点：strategy 必须是 rule（issue #234）；规则的字段是 condition + ratio
      #（condition 是属性表达式，支持 >= / <= / == / !=，见 RuleBasedSamplingStrategy.matchesRule），
      # 原 service / operation / path-pattern / method / sample-rate 五个键都不存在。
      # 不匹配任何规则的请求走 sampling.ratio。
      strategy: "rule"
      rules:
        - condition: "http.status_code >= 500"                 # 错误请求：全采
          ratio: 1.0
        - condition: "http.route == /api/v1/chat/completions"  # 关键接口：50%
          ratio: 0.5
```

### 自适应采样（推荐）

```yaml
jairouter:
  tracing:
    sampling:
      # 自适应采样要点（issue #234）：strategy 设为 adaptive 且 adaptive.enabled=true 才生效；
      # 原 max-traces-per-second / base-sample-rate / error-sample-rate 三个键都不存在。
      strategy: "adaptive"
      adaptive:
        enabled: true
        target-spans-per-second: 100  # 目标每秒 Span 数
        min-ratio: 0.1                # 采样率下限
        max-ratio: 1.0                # 采样率上限
        adjustment-interval: 30       # 调整间隔（秒）
```

## 性能调优

### 1. 异步导出配置

```yaml
jairouter:
  tracing:
    # 核对（issue #224）：批处理器参数**不在** open-telemetry 段下（那里原有一套
    # sdk.trace.processors.batch.* 键，没有任何消费方，已删除），而在 performance 下。
    performance:
      batch:
        size: 100          # 最大导出一批的 Span 数
        timeout: 30s       # 导出超时（同时用作调度延迟）
      buffer:
        size: 2048         # 队列上限
```

### 2. 内存管理

```yaml
jairouter:
  tracing:
    # 核对（issue #159）：真实路径是 performance.memory，且没有 cleanup-interval /
    # span-ttl 这两个旋钮（字段是 max-spans-in-memory / memory-limit-mb / gc-interval）。
    performance:
      memory:
        max-spans-in-memory: 10000
        memory-limit-mb: 100
        gc-interval: 60s
```

### 3. 采样率动态调整

生产环境建议从低采样率开始：

```yaml
jairouter:
  tracing:
    sampling:
      # 自适应采样需要同时设置 strategy: adaptive 与 adaptive.enabled=true
      strategy: "adaptive"
      adaptive:
        enabled: true
        target-spans-per-second: 50
        min-ratio: 0.01    # 1% 采样率下限
        max-ratio: 1.0
```

## 集成监控

### 1. 与 Prometheus 集成

追踪系统会暴露以下监控指标（当前只有部分指标有真实写入，见下）：

```yaml
management:
  endpoints:
    web:
      exposure:
        include: "health,info,metrics,prometheus"
  metrics:
    export:
      prometheus:
        enabled: true
```

访问 `http://localhost:8080/actuator/prometheus` 查看追踪相关指标。默认安全配置下
`/actuator/prometheus` 需要 `ADMIN` 权限（`/actuator/**` 受 ADMIN 保护）；需要匿名抓取时可设置
`jairouter.security.prometheus-public=true`。

### 2. 关键指标

当前版本真正写入的链路指标（由 `TraceMetricsRecorder` 在 HTTP 追踪记录链路时写入）：

- `jairouter_trace_requests_total` - 链路总数（标签：`service`、`operation`、`status`）
- `jairouter_trace_duration_seconds` - 链路耗时直方图（标签：`service`、`operation`；仅记录耗时 > 0 的链路）
- `jairouter_trace_errors_total` - 异常链路数（标签：`service`、`operation`、`error_type`；仅存在错误 span 的链路）

示例 PromQL 查询（仅使用上述有写入的指标）：

```promql
# 链路总数与错误率
sum(rate(jairouter_trace_requests_total[5m]))
sum(rate(jairouter_trace_errors_total[5m])) / sum(rate(jairouter_trace_requests_total[5m]))

# 链路 p95 耗时（秒）
histogram_quantile(0.95, sum by (le) (rate(jairouter_trace_duration_seconds_bucket[5m])))
```

> **导出、采样与处理指标当前未接入采集。** `TracingMetricsDelegate` 中的
> `jairouter_tracing_operations_total`、`jairouter_tracing_operation_duration_seconds`、
> `jairouter_tracing_export_total`、`jairouter_tracing_export_duration_seconds`、
> `jairouter_tracing_export_batch_size`、`jairouter_tracing_sampling_decisions_total`、
> `jairouter_tracing_processing_total`、`jairouter_tracing_processing_duration_seconds`
> 等指标目前只注册了定义、没有生产调用方写入：Prometheus 查询无样本，`/actuator/metrics/<name>` 可能返回 404。
> 其中 `jairouter_tracing_operations_total` 与 `jairouter_tracing_operation_duration_seconds`
> 只在适配器错误路径（`operation="adapter_error"`）有写入，不能代表正常请求。不要为这些指标配置有效的告警或看板。
> 数据质量（`jairouter_tracing_data_quality_*`）与分析（`jairouter_tracing_analysis_*`）指标同样未接入写入。
>
> `TracingPerformanceMonitor` 的内部 Micrometer 指标使用 `tracing.*` 名称，不带 `jairouter_` 前缀：
> `tracing.overhead` 与 `tracing.processing.latency` 由请求路径实际记录；`tracing.memory.usage` 是读取时计算的堆使用率（百分比）Gauge；
> `tracing.performance.anomalies` 只在操作名命中内置慢操作阈值表（`trace.export`、`span.process`、`memory.check`、`batch.process`）时递增，
> 当前请求路径记录的操作名（`http.request`、`error.handling` 及 WebFilter 的 `METHOD /path`）不在其中，正常请求不会使其增加。

## 常见问题

### Q: 追踪数据没有导出

**检查项目：**
1. 确认 `jairouter.tracing.enabled=true`
2. 检查导出器配置是否正确
3. 验证网络连接（Jaeger/OTLP 端点）
4. 查看应用日志中的错误信息

### Q: 性能影响过大

**优化建议：**
1. 降低采样率：`sampling.ratio: 0.1`
2. 启用异步导出
3. 调整批处理大小
4. 监控内存使用情况

### Q: 追踪上下文丢失

**排查步骤：**
1. 检查异步操作是否正确传播上下文
2. 确认自定义过滤器的执行顺序
3. 验证 WebFlux 配置

## 下一步

- [配置参考](config-reference.md) - 查看所有配置选项
- [使用指南](usage-guide.md) - API 参考、高级使用技巧和最佳实践
- [故障排除](troubleshooting.md) - 解决常见问题
- [性能调优](performance-tuning.md) - 优化追踪性能
