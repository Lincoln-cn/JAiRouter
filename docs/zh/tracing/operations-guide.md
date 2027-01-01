# 运维指南

<!-- 版本信息 -->
> **文档版本**: 1.0.0
> **最后更新**: 2027-01-01
> **Git 提交**: 933eeadf
> **作者**: Lincoln
<!-- /版本信息 -->

本文档为生产环境中 JAiRouter 分布式追踪系统的运维提供完整指南。

## 生产环境部署

### 环境准备

#### 系统要求
- **JVM**: OpenJDK 17 或更高版本
- **内存**: 最小 4GB，推荐 8GB+
- **CPU**: 4 核心以上
- **磁盘**: SSD 存储，至少 50GB 可用空间

#### 依赖服务
```yaml
# docker-compose.yml 示例
version: '3.8'
services:
  jairouter:
    image: jairouter:latest
    environment:
      - JAIROUTER_TRACING_ENABLED=true
      - JAIROUTER_TRACING_EXPORTER_TYPE=otlp
    depends_on:
      - otel-collector
      
  otel-collector:
    image: otel/opentelemetry-collector:latest
    # 本仓库不含 otel-config.yaml：需自备 Collector 配置（至少包含接收 OTLP gRPC 的 4317 接收端）
    # 并通过 command 显式传入配置文件路径；参数与路径以所用 Collector 镜像的文档为准
    command: ["--config", "/etc/otelcol/config.yaml"]
    ports:
      - "4317:4317"
    volumes:
      - ./otel-config.yaml:/etc/otelcol/config.yaml
```

> ⚠️ 上面的 `otel-collector` 片段**不能原样运行**：`otel-config.yaml` 不在本仓库内，需要自行创建，
> 其中至少要有接收 OTLP gRPC（4317）的接收端与所选后端的导出端；`command` 中的路径也必须与
> `volumes` 的挂载位置及所用镜像的实际参数一致。

### 生产配置

#### 基础配置
```yaml
jairouter:
  tracing:
    enabled: true
    service-name: "jairouter-prod"
    service-version: "${app.version}"
    service-namespace: "production"

    # 采样配置
    #
    # 核对（issue #159 / #234）：原 `default-ratio` 以及 adaptive 下的 base-sample-rate /
    # max-traces-per-second / error-sample-rate / slow-request-threshold **类里都没有对应字段**；
    # 而 `strategy` 这个键在 issue #234 已真实实现，取值 ratio / rule / adaptive。
    sampling:
      # 本示例启用自适应采样；纯比例采样改成 strategy: ratio（按 ratio 生效），
      # 按规则放行错误请求改成 strategy: rule 并配置 rules；adaptive 还需
      # adaptive.enabled: true，否则实际回落到全局采样率 ratio。
      strategy: adaptive
      ratio: 0.01      # 全局采样率（v2.7.9+ 默认 0.1，这里按 1% 的高流量生产取值；也是 adaptive 的起点/回落值）
      
      # 自适应采样（strategy: adaptive 且 enabled: true 时生效）
      adaptive:
        enabled: true                 # 打开自适应采样
        target-spans-per-second: 100  # 目标每秒 Span 数
        min-ratio: 0.01               # 采样率下限
        max-ratio: 1.0                # 采样率上限
        adjustment-interval: 30       # 调整间隔（秒）
    
    # 导出配置 (v2.7.x 优化)
    exporter:
      type: "otlp"
      # 实现使用 OtlpGrpcSpanExporter（OTLP gRPC），默认端口 4317（tracing-base.yml 默认端点
      # http://localhost:4317）；这里指向同一 compose 网络内 collector 的 gRPC 端口
      otlp:
        endpoint: "http://otel-collector:4317"
        timeout: 10s
        compression: "gzip"

    # 性能配置 (v2.7.x 优化)
    performance:
      # true（默认）走异步队列与批处理；false 时在调用线程同步处理单条追踪数据（issue #2139）
      async-processing: true
      # 异步处理线程池（issue #215：原 async.worker-threads / async.queue-size 是死键，
      # 调了不生效；与代码对齐的键名是 thread-pool.*）
      thread-pool:
        core-size: 8
        queue-capacity: 8192
      batch:
        timeout: 30s
        size: 2048
      buffer:
        size: 8192
      
    # 脱敏配置（issue #2139）：sanitization.enabled 是总开关；
    # logging.sensitive-fields 追加敏感字段名；inherit-global-rules 控制是否委托全局脱敏服务；
    # additional-patterns（正则）与 sensitive-attributes（显式属性名）都会实际参与脱敏。
    logging:
      sensitive-fields:
        - "authorization"
        - "cookie"
        - "x-api-key"
    security:
      sanitization:
        enabled: true
```

#### JVM 调优
```bash
# 生产环境 JVM 参数（JDK 17+：-XX:+PrintGC* / -Xloggc 一族已废弃）
-Xmx8g -Xms8g
-XX:+UseG1GC
-XX:MaxGCPauseMillis=200
-Xlog:gc*:file=/var/log/jairouter/gc.log:time,uptime,level,tags:filecount=5,filesize=50M
```

## 监控和告警

### Prometheus 指标配置

#### 指标收集
```yaml
# prometheus.yml
scrape_configs:
  - job_name: 'jairouter-tracing'
    static_configs:
      - targets: ['jairouter:8080']
    metrics_path: '/actuator/prometheus'
    scrape_interval: 30s
```

> ⚠️ 上面的抓取作业没有配置认证凭据，而 `/actuator/prometheus` 默认需要 ADMIN 角色凭据
> （`jairouter.security.prometheus-public` 默认 `false`），直接按此配置抓取会得到 `401`。
> 请在抓取配置中补充该服务要求的认证信息（见 Prometheus 文档中抓取认证的配置方式），或显式设置
> `jairouter.security.prometheus-public=true` 允许匿名抓取（请先评估暴露风险）。

#### 关键指标
```promql
# 链路数（每条完成的链路计一次，标签 service/operation/status）
rate(jairouter_trace_requests_total[5m])

# 链路耗时 p95（直方图，记录器已开启百分位桶）
histogram_quantile(0.95, sum by (le, service) (rate(jairouter_trace_duration_seconds_bucket[5m])))

# 异常链路数（标签 error_type）
rate(jairouter_trace_errors_total[5m])

# 性能监控器上报的追踪堆使用率，取值 0-100
tracing_memory_usage
```

> 以下指标已接入真实生产路径（issue #2139）：`jairouter_tracing_export_total`（span 导出器装饰）、
> `jairouter_tracing_export_duration_seconds`、`jairouter_tracing_export_batch_size`、
> `jairouter_tracing_sampling_decisions_total`（OTel 根采样器）、
> `jairouter_tracing_processing_*`（异步/同步处理器）、`jairouter_tracing_data_quality_*`（保存追踪时）、
> `jairouter_tracing_analysis_*`（统计计算时）。可在 `/actuator/prometheus` 查询样本。
> 仍有限制：`jairouter_tracing_operations_total` 与 `jairouter_tracing_operation_duration_seconds` 只在
> `AdapterMetricsRecorder.recordError` 中写入（`operation="adapter_error"`、`status="failure"`），
> 不是通用的「追踪操作」计数。

### 告警规则

```yaml
# tracing-alerts.yml
# 导出失败率告警可使用 jairouter_tracing_export_total{status="failure"}（issue #2139 起已接线）；
# 导出器健康仍可结合 /actuator/health 的 tracing 组件与日志排查。
groups:
  - name: jairouter_tracing
    rules:
      - alert: TracingMemoryUsageHigh
        expr: tracing_memory_usage > 85
        for: 1m
        labels:
          severity: critical
          service: jairouter
        annotations:
          summary: "追踪系统内存使用率过高"
          
      - alert: TracingSlowRequests
        expr: histogram_quantile(0.95, sum by (le) (rate(jairouter_trace_duration_seconds_bucket[5m]))) > 5
        for: 3m
        labels:
          severity: warning
        annotations:
          summary: "95% 请求处理时间超过 5 秒"
```

### Grafana 仪表板

#### 核心面板配置
```json
{
  "dashboard": {
    "title": "JAiRouter 追踪监控",
    "panels": [
      {
        "title": "请求追踪概览",
        "type": "stat",
        "targets": [
          {
            "expr": "rate(jairouter_trace_requests_total[5m])",
            "legendFormat": "RPS"
          }
        ]
      }
    ]
  }
}
```

> 导出状态面板可基于 `jairouter_tracing_export_total`（按 `status` 分组）与
> `jairouter_tracing_export_duration_seconds` 构建（issue #2139 起已接线）。

## 容量规划

### 内存规划

#### Span 内存估算
```bash
# 每个 Span 平均占用内存：约 2KB
# 每秒 1000 个请求、采样率 10%；留存上限由 max-spans-in-memory 决定
# 最坏情况 = 10000 个留存 Span * 2KB ≈ 20MB

# 建议配置
jairouter:
  tracing:
    # 核对（issue #159）：路径是 performance.memory，且没有 span-ttl 这个旋钮
    #（模型里没有固定 TTL，回收由 memory-limit-mb 的压力判定 + gc-interval 触发）。
    performance:
      memory:
        max-spans-in-memory: 100000  # 基于内存容量调整
        memory-limit-mb: 100
        gc-interval: 60s
```

#### 动态调整策略
```yaml
# 核对（issue #159）：memory-threshold 与 auto-cleanup 这两组键没有对应字段；
# 内存压力由 memory-limit-mb 直接决定（越过即回收），检查频率由 gc-interval 控制。
jairouter:
  tracing:
    performance:
      memory:
        memory-limit-mb: 80   # 降低上限，更早触发回收
        gc-interval: 30s      # 检查更频繁
```

### 存储规划

#### 日志存储
```yaml
# logback-spring.xml
<configuration>
    <appender name="TRACING_FILE" class="ch.qos.logback.core.rolling.RollingFileAppender">
        <file>/var/log/jairouter/tracing.log</file>
        <rollingPolicy class="ch.qos.logback.core.rolling.SizeAndTimeBasedRollingPolicy">
            <fileNamePattern>/var/log/jairouter/tracing.%d{yyyy-MM-dd}.%i.log.gz</fileNamePattern>
            <maxFileSize>100MB</maxFileSize>
            <maxHistory>30</maxHistory>
            <totalSizeCap>10GB</totalSizeCap>
        </rollingPolicy>
    </appender>
</configuration>
```

## 安全运维

### 数据脱敏检查

```bash
# 定期检查敏感数据是否被正确脱敏
grep -r "password\|token\|secret" /var/log/jairouter/tracing.log

# 检查配置中的敏感信息
curl -s -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/api/tracing/actuator/config | \
  jq '.security.sanitization.sensitiveAttributes'
```

### 访问控制审计

> 核对（issue #159 / #224 批 B）：`jairouter.tracing.security.audit` 这**一整段配置不存在** ——
> 它对应的字段（`enabled` / `audit-data-access` / `audit-config-changes` / `storage.audit-log-retention`
> 等 11 个）全仓零消费方，即"追踪侧的审计能力没有落地"，字段与示例已一并删除。
>
> 需要审计能力时应先实现消费方再加回配置。**注意区分**：auth 模块有自己的一套安全审计
> （`SecurityProperties.audit` + `/api/security/audit` 相关接口），那是独立的、真实可用的功能，
> 与本段无关。

### 加密配置管理

```bash
# 使用环境变量管理敏感配置
export JAIROUTER_TRACING_EXPORTER_OTLP_HEADERS_API_KEY="your-api-key"

# 或使用 Kubernetes Secret
kubectl create secret generic tracing-config \
  --from-literal=api-key=your-api-key
```

## 性能调优

### 实时性能监控

🔑 **这些运维端点需要管理员凭据**：下列 `/actuator/**` 调用走**正常认证链** —— 只有 `/actuator/health`（含
> `liveness` / `readiness` 子路径）与 `/actuator/info` 允许匿名（供 k8s 探针），其余（包括
> `/actuator/prometheus`）都需要 ADMIN 角色；Prometheus 抓取需在抓取配置中携带认证信息，或显式设置
> `jairouter.security.prometheus-public=true` 允许匿名抓取（请先评估暴露风险）。**不带凭据会得到 `401 AUTH_MISSING`。**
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
# 监控脚本示例
#!/bin/bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"<你的管理员密码>"}' | jq -r .data.token)
while true; do
    echo "=== $(date) ==="
    
    # CPU 使用率
    echo "CPU: $(top -bn1 | grep "Cpu(s)" | awk '{print $2}' | cut -d'%' -f1)"
    
    # 内存使用
    echo "Memory: $(free -m | awk 'NR==2{printf "%.1f%%", $3*100/$2}')"
    
    # 链路数（真实写入方：TraceMetricsRecorder；/actuator/metrics 用 Micrometer 名，下划线）
    curl -s -H "X-Jairouter-Token: $TOKEN" \
      http://localhost:8080/actuator/metrics/jairouter_trace_requests_total | \
      jq '.measurements[0].value'
    
    sleep 30
done
```

### 自动化调优

> 核对（issue #159）：**没有 `jairouter.tracing.auto-tuning` 这一段** —— 全仓无对应字段，
> 原示例照抄不会生效。现有的"自动"行为只有两处可调：`sampling.adaptive.*`（按目标 Span 速率
> 自动调整采样率）与 `performance.memory.gc-interval`（定期检查内存压力），见上文「内存规划」。

## 备份和恢复

### 配置备份

```bash
# 每日配置备份脚本
#!/bin/bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"<你的管理员密码>"}' | jq -r .data.token)
DATE=$(date +%Y%m%d)
BACKUP_DIR="/backup/jairouter-config"

# 备份当前配置
mkdir -p $BACKUP_DIR
curl -s -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/api/tracing/actuator/config > \
  $BACKUP_DIR/config-$DATE.json

# 保留 30 天备份
find $BACKUP_DIR -name "config-*.json" -mtime +30 -delete
```

### 追踪数据备份

> 核对（issue #159）：**没有 `exporter.backup` 这一段** —— 追踪数据没有内置的备份/归档能力
> （全仓无对应字段）。长期留存请让 `exporter.type` 指向带存储的后端（OTLP 后端 / 日志采集），
> 或按「配置备份」一节对数据库做常规备份。

## 升级和维护

### 滚动升级策略

```bash
# 滚动升级脚本
#!/bin/bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"<你的管理员密码>"}' | jq -r .data.token)

# 1. 健康检查
curl -f -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/health \
  | jq -e '.components.tracing' > /dev/null || exit 1

# 2. 导出当前配置
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/api/tracing/actuator/config \
  > /tmp/pre-upgrade-config.json

# 3. 执行升级
docker-compose pull jairouter
docker-compose up -d jairouter

# 4. 升级后验证
sleep 30
curl -f -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/health \
  | jq -e '.components.tracing' > /dev/null || {
    echo "升级失败，回滚中..."
    docker-compose down
    # 回滚逻辑
}
```

### 维护窗口操作

```bash
# 维护模式脚本
#!/bin/bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"<你的管理员密码>"}' | jq -r .data.token)
case $1 in
    "enter")
        # 进入维护模式
        echo "进入维护模式..."
        
        # 降低采样率以减少负载
        curl -X PUT http://localhost:8080/api/tracing/actuator/config \
             -H "Content-Type: application/json" \
             -H "X-Jairouter-Token: $TOKEN" \
             -d '{"sampling": {"strategy": "ratio", "ratio": 0.01}}'
        
        # 等待当前 Span 处理完成
        sleep 60
        ;;
        
    "exit")
        # 退出维护模式
        echo "退出维护模式..."
        
        # 恢复正常采样率
        curl -X PUT http://localhost:8080/api/tracing/actuator/config \
             -H "Content-Type: application/json" \
             -H "X-Jairouter-Token: $TOKEN" \
             -d '{"sampling": {"strategy": "ratio", "ratio": 0.1}}'
        ;;
esac
```

## 应急响应

### 常见应急场景

#### 1. 追踪系统过载
```bash
# 紧急降低采样率（运行时更新 jairouter.tracing.sampling）
curl -X PUT http://localhost:8080/api/tracing/actuator/config \
     -H "Content-Type: application/json" \
     -H "X-Jairouter-Token: $TOKEN" \
     -d '{"sampling": {"strategy": "ratio", "ratio": 0.001}}'

# 临时禁用追踪（没有 duration 参数；用 /enable 恢复）
curl -X POST http://localhost:8080/api/tracing/actuator/disable \
     -H "X-Jairouter-Token: $TOKEN"
```

#### 2. 导出器故障
```yaml
# 核对（issue #159）：没有 exporter.fallback 这些键。要做等效的降级，
# 直接把导出器类型换成 logging 即可（logging 导出器是真实存在的）。
jairouter:
  tracing:
    exporter:
      type: "logging"
      logging:
        enabled: true
```

#### 3. 内存泄漏
```bash
# 触发一次追踪缓冲区内存清理（不是 JVM 的 System.gc()）
curl -X POST http://localhost:8080/api/tracing/performance/memory/gc \
     -H "X-Jairouter-Token: $TOKEN"
```

### 应急联系方式

建立应急响应流程：
1. **监控告警** → 自动通知运维团队
2. **问题分类** → 确定影响范围和优先级  
3. **应急处理** → 执行预定义的应急脚本
4. **问题跟进** → 记录和分析根因

## 最佳实践总结

### 1. 监控策略
- 设置多层次告警（警告、严重、紧急）
- 定期检查追踪数据完整性
- 监控系统资源使用趋势

### 2. 性能优化
- 根据业务需求调整采样率
- 定期清理过期数据
- 合理配置批处理大小

### 3. 安全管控
- 定期审查敏感数据过滤规则
- 启用配置变更审计日志
- 实施最小权限原则

### 4. 容灾准备
- 建立备份和恢复流程
- 准备应急响应预案
- 定期进行故障演练

## 下一步

- [故障排除](troubleshooting.md) - 详细的问题诊断和解决方案
- [性能调优](performance-tuning.md) - 深入的性能优化指南
- [使用指南](usage-guide.md) - API 参考和最佳实践
