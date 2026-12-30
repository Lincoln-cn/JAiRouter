# Prometheus + Grafana 监控 JAiRouter

<!-- 版本信息 -->
> **文档版本**: 1.0.0
> **最后更新**: 2026-12-30
> **适用版本**: v3.12.x
> **Git 提交**: 664d88ad8
> **作者**: Lincoln
<!-- /版本信息 -->

上生产后最想知道的三件事：**现在每秒多少请求？错误率是多少？P95 延迟是多少？** JAiRouter 通过 `/actuator/prometheus` 暴露 Micrometer 指标，Prometheus 定时抓取后即可在 Grafana 里出图。本文给出最小可用配置和常用 PromQL。

## 前置条件

- JAiRouter 已在运行，监控系统能访问它的 `8080` 端口（容器部署时用同一个 Docker 网络或内网地址）。
- Prometheus 与 Grafana 可用（本文只给抓取配置与查询语句，不绑定特定的监控栈部署方式）。
- 网关配置中已启用指标暴露（默认配置即可）。

## 第 1 步：确认指标端点

```bash
curl -s http://localhost:8080/actuator/prometheus | head -20
```

能看到 `jairouter_` 开头的指标即正常。另外两个常用端点：

- `GET /actuator/health`（以及 `/actuator/health/liveness`、`/actuator/health/readiness`）
- `GET /actuator/info`

`/actuator/health`、`/actuator/info`、`/actuator/prometheus` 允许匿名访问；其他 `/actuator/**` 端点需要 ADMIN 角色的 JWT。

## 第 2 步：配置 Prometheus 抓取

在 `prometheus.yml` 中加入一个 job（`jairouter:8080` 换成你的网关地址；同一主机时可用 `localhost:8080`）：

```yaml
global:
  scrape_interval: 15s
  evaluation_interval: 15s

scrape_configs:
  - job_name: 'jairouter'
    metrics_path: '/actuator/prometheus'
    scrape_interval: 10s
    scrape_timeout: 5s
    honor_labels: true
    static_configs:
      - targets: ['jairouter:8080']
```

重载 Prometheus 配置（例如 `curl -X POST http://localhost:9090/-/reload`，或在你的部署方式中重启 Prometheus）后，在 **Status → Targets** 里确认 `jairouter` 为 UP。

> 如果 Prometheus 跑在 Kubernetes 里，也可以改用 `kubernetes_sd_configs` 或 `static_configs` 指向 Service；核心不变：路径必须是 `/actuator/prometheus`，超时不要超过抓取间隔。

## 第 3 步：常用指标与 PromQL

### 指标分组

| 分组 | 关键指标 |
| --- | --- |
| 入口请求 | `jairouter_requests_total{service, method, status}`、`jairouter_request_duration_seconds`（Histogram）、`jairouter_request_size_bytes`、`jairouter_response_size_bytes` |
| 下游调用 | `jairouter_backend_calls_total`、`jairouter_backend_call_duration_seconds`、`jairouter_backend_health`、`jairouter_health_check_duration_seconds` |
| 限流 | `jairouter_rate_limit_events_total`、`jairouter_rate_limit_remaining`、`jairouter_rate_limit_usage_ratio` |
| 熔断 | `jairouter_circuit_breaker_state`、`jairouter_circuit_breaker_events_total` |
| 负载均衡 | `jairouter_loadbalancer_selections_total`、`jairouter_loadbalancer_delegations_total` |
| 安全 / 配额 | `jairouter_security_api_key_daily_token_usage`、`jairouter_security_api_key_daily_request_count`、`jairouter_security_api_key_quota_exceeded_total` 等 |

完整指标名与标签见 [指标参考](../monitoring/metrics.md)。

### 四个最常用的查询

**① 每秒请求数（RPS）**

```promql
sum(rate(jairouter_requests_total[5m]))
```

**② 5xx 错误率（%）**

```promql
sum(rate(jairouter_requests_total{status=~"5.."}[5m]))
/
sum(rate(jairouter_requests_total[5m])) * 100
```

**③ 请求延迟 P95（秒）**

```promql
histogram_quantile(
  0.95,
  sum(rate(jairouter_request_duration_seconds_bucket[5m])) by (le)
)
```

**④ 各服务类型 QPS**

```promql
sum(rate(jairouter_requests_total[5m])) by (service)
```

## 第 4 步：Grafana 面板建议

新建一个 Dashboard，至少放这几个 Panel：

1. **当前 QPS**（Stat）：查询 ①。
2. **5xx 比例**（Stat / Gauge）：查询 ②，阈值设 1% 和 5%。
3. **延迟分布**（Time series）：`histogram_quantile(0.50|0.90|0.99, ...)` 三条曲线。
4. **按服务的请求量**（Time series）：查询 ④。
5. **下游健康**（State timeline / Table）：`jairouter_backend_health`、`jairouter_circuit_breaker_state`。
6. **限流触发明细**（Time series）：`sum(rate(jairouter_rate_limit_events_total[5m])) by (service, result)`（标签以实际暴露为准，可在 Explore 里查看可用标签）。

Grafana 数据源指向你的 Prometheus 地址即可；Dashboard JSON 可按团队习惯自行保存或导入。

## 告警规则示例

```yaml
groups:
  - name: jairouter
    rules:
      - alert: JAiRouterHighErrorRate
        expr: |
          sum(rate(jairouter_requests_total{status=~"5.."}[5m]))
          /
          sum(rate(jairouter_requests_total[5m])) > 0.05
        for: 5m
        labels:
          severity: warning
        annotations:
          summary: "JAiRouter 5xx 比例超过 5%"
      - alert: JAiRouterHighLatency
        expr: |
          histogram_quantile(0.95,
            sum(rate(jairouter_request_duration_seconds_bucket[5m])) by (le)) > 2
        for: 10m
        labels:
          severity: warning
        annotations:
          summary: "JAiRouter P95 延迟超过 2 秒"
```

规则按需调整阈值与 `for` 时长，接入已有 Alertmanager 通知通道即可。

## 常见问题

| 现象 | 排查 |
| --- | --- |
| Prometheus target DOWN | 确认 `metrics_path: /actuator/prometheus`、目标地址与端口可达（容器网络用服务名） |
| 指标为空 | 请求还没发生或抓取间隔内无流量；先 `curl` 几次 `/v1/chat/completions` 再看 |
| `histogram_quantile` 返回 NaN | 最近窗口内没有该指标的 `_bucket` 样本；确认有流量并且指标名正确 |
| 401/403 访问 `/actuator/env` | 正常——除 health/info/prometheus 外的 actuator 端点需要 ADMIN JWT |

更多监控配置与指标说明见 [监控配置](../monitoring/setup.md) 与 [指标参考](../monitoring/metrics.md)。

## 下一步

- 把 API Key 用量做成团队看板：[多租户 API Key、配额与限流](./multi-tenant-api-keys.md)。
- 遇到错误激增？先看 [故障排除](../troubleshooting/common-issues.md) 和 [错误码对照表](../api-reference/error-codes.md)。
