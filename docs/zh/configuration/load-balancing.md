# 负载均衡配置

<!-- 版本信息 -->
> **文档版本**: 1.0.2  
> **最后更新**: 2026-05-21
> **Git 提交**: 61384b4a  
> **作者**: Lincoln
<!-- /版本信息 -->

JAiRouter 提供四种负载均衡策略，支持全局、服务级别和实例级别的配置。本文档详细介绍各种负载均衡策略的配置方法和使用场景。

## 模块化配置说明

从 v1.0.0 版本开始，JAiRouter 采用模块化配置结构，负载均衡相关配置已移至独立的配置文件中：

- 主配置文件: `application.yml`
- 全局负载均衡策略: `config/base/model-services-base.yml`
- 服务级负载均衡与实例列表: `config/router/services.yml`（v3.5.3 起 `model.services` 只在 `config/router/services.yml` 定义一次，见 #643）

全局策略在 `config/base/model-services-base.yml`，每个服务的负载均衡类型与它下面的 `instances` 列表都在同一份 `config/router/services.yml` 里。

## 负载均衡概述

### 支持的策略

| 策略 | 算法 | 特点 | 适用场景 |
|------|------|------|----------|
| **Random** | 随机选择 | 简单高效，长期均匀 | 实例性能相近 |
| **Round Robin** | 轮询分配 | 保证每个实例都被使用 | 实例性能相近 |
| **Least Connections** | 最少连接数 | 自动平衡负载 | 请求处理时间差异大 |
| **IP Hash** | 客户端IP哈希 | 会话保持 | 需要客户端粘性 |
| **Latency**（v2.9.3+） | EWMA 延迟感知 | 按历史调用延迟加权，延迟越低概率越高 | 跨地域/混合硬件，实例延迟差异显著 |
| **Cost-aware**（v3.10.0+） | 按模型单价比较 | 优先选每百万 token 成本最低的实例，同价档内再按最少连接分散 | 多家供应商单价差异明显、成本敏感的多租户部署 |

> 候选实例可先按**实例标签**圈选（标签路由，v2.9.7+），再由负载均衡策略从中选择，详见 [路由规则配置](routing-rules.md)。

### 配置层级

```mermaid
graph TB
    A[全局负载均衡配置] --> B[服务级负载均衡配置]
    B --> C[实例权重配置]
    
    A --> D[默认策略: random]
    B --> E[服务特定策略]
    C --> F[实例权重: 1-10]
    
    style A fill:#e1f5fe
    style B fill:#f3e5f5
    style C fill:#e8f5e8
```

## 全局负载均衡配置

### 基础配置

在 `config/base/model-services-base.yml` 文件中配置全局负载均衡策略：

```yaml
# config/base/model-services-base.yml
model:
  # 全局配置
  load-balance:
    type: round-robin           # 全局默认策略
    hash-algorithm: "md5"       # IP Hash 策略的哈希算法

  # 全局适配器配置 - 如果服务没有指定适配器，将使用此配置
  adapter: gpustack # 支持: normal, gpustack, ollama, vllm, xinference, localai, nvidia, lmstudio, llamacpp, strata

  # 全局限流配置
  rate-limit:
    enabled: true
    algorithm: "token-bucket"
    capacity: 1000
    rate: 100
    scope: "service"
    client-ip-enable: true  # 启用客户端IP限流

  # 全局熔断配置
  circuit-breaker:
    enabled: true
    failureThreshold: 5
    timeout: 60000
    successThreshold: 2

  # 全局降级配置
  fallback:
    enabled: true
    strategy: default
```

### 高级配置

```yaml
model:
  load-balance:
    type: consistent-hash
    hash-algorithm: "md5"       # ip-hash / consistent-hash 的哈希算法
    virtual-nodes: 150          # 一致性哈希虚拟节点数
    ewma-alpha: 0.2             # EWMA 平滑因子（latency 策略专用）
```

## 服务级负载均衡配置

### YAML 配置方式

在 `config/router/services.yml` 文件中配置各服务类型的负载均衡策略：

```yaml
model:
  services:
    chat:
      load-balance:
        type: least-connections
        hash-algorithm: "sha256"  # 仅 IP Hash 策略需要
      adapter: gpustack # 使用GPUStack适配器
      # 服务级别限流配置
      rate-limit:
        enabled: true
        algorithm: "token-bucket"
        capacity: 100
        rate: 10
        scope: "service"
        client-ip-enable: true
      instances:
        - name: "high-perf-model"
          base-url: "http://gpu-server:8080"
          path: "/v1-openai/chat/completions"
          weight: 3               # 高权重实例
        - name: "standard-model"
          base-url: "http://cpu-server:8080"
          path: "/v1/chat/completions"
          weight: 1               # 标准权重实例
    
    embedding:
      load-balance:
        type: ip-hash
        hash-algorithm: "md5"
      rate-limit:
        enabled: true
        algorithm: "token-bucket"
        capacity: 200
        rate: 20
        scope: "service"
        client-ip-enable: true
      instances:
        - name: "embedding-model-1"
          base-url: "http://embed-server-1:8080"
          path: "/v1/embeddings"
          weight: 2
        - name: "embedding-model-2"
          base-url: "http://embed-server-2:8080"
          path: "/v1/embeddings"
          weight: 2
```

### JSON 配置方式

JAiRouter 也支持通过动态配置 API 更新实例配置：

```json
{
  "services": {
    "chat": {
      "loadBalance": {
        "type": "round-robin",
        "healthCheck": {
          "enabled": true,
          "interval": 30000,
          "timeout": 5000
        }
      },
      "instances": [
        {
          "name": "qwen2:7b",
          "baseUrl": "http://gpu-cluster:8080",
          "path": "/v1/chat/completions",
          "weight": 3
        },
        {
          "name": "llama3.2:3b",
          "baseUrl": "http://cpu-cluster:8080",
          "path": "/v1/chat/completions",
          "weight": 1
        }
      ]
    }
  }
}
```

## 负载均衡策略详解

### 1. Random（随机策略）

#### 配置示例

```yaml
model:
  services:
    chat:
      load-balance:
        type: random
      instances:
        - name: "model-1"
          base-url: "http://server-1:8080"
          weight: 1
        - name: "model-2"
          base-url: "http://server-2:8080"
          weight: 2
        - name: "model-3"
          base-url: "http://server-3:8080"
          weight: 1
```

#### 特点和适用场景

**特点**：
- 算法简单，性能开销最小
- 支持权重配置
- 长期来看请求分布均匀
- 无状态，易于扩展

**适用场景**：
- 实例性能相近
- 请求处理时间相对稳定
- 高并发场景
- 无状态服务

**权重计算**：
```
实例被选中概率 = 实例权重 / 总权重
```

示例中各实例被选中的概率：
- model-1: 1/4 = 25%
- model-2: 2/4 = 50%
- model-3: 1/4 = 25%

### 2. Round Robin（轮询策略）

#### 配置示例

```yaml
model:
  services:
    embedding:
      load-balance:
        type: round-robin
      instances:
        - name: "embed-1"
          base-url: "http://embed-server-1:8080"
          weight: 2
        - name: "embed-2"
          base-url: "http://embed-server-2:8080"
          weight: 1
        - name: "embed-3"
          base-url: "http://embed-server-3:8080"
          weight: 3
```

#### 特点和适用场景

**特点**：
- 保证每个实例都能获得请求
- 支持加权轮询
- 请求分布可预测
- 适合批量处理场景

**适用场景**：
- 实例性能相近
- 需要均匀分布请求
- 批量数据处理
- 测试和调试场景

**加权轮询算法**：
根据权重生成调度序列，权重为2的实例会连续被选中2次。

示例调度序列：embed-1, embed-1, embed-2, embed-3, embed-3, embed-3

### 3. Least Connections（最少连接策略）

#### 配置示例

```yaml
model:
  services:
    chat:
      load-balance:
        type: least-connections
      instances:
        - name: "fast-model"
          base-url: "http://fast-server:8080"
          weight: 2
        - name: "slow-model"
          base-url: "http://slow-server:8080"
          weight: 1
```

#### 特点和适用场景

**特点**：
- 自动平衡负载
- 适应实例性能差异
- 需要维护连接状态
- 动态调整请求分配

**适用场景**：
- 实例性能差异较大
- 请求处理时间变化大
- 长连接服务
- 需要精确负载平衡

**选择算法**：
```
选择实例 = min(当前连接数 / 权重)
```

### 4. IP Hash（IP哈希策略）

#### 配置示例

```yaml
model:
  services:
    chat:
      load-balance:
        type: ip-hash
        hash-algorithm: "md5"    # 支持: md5, sha1, sha256
      instances:
        - name: "session-model-1"
          base-url: "http://session-server-1:8080"
          weight: 1
        - name: "session-model-2"
          base-url: "http://session-server-2:8080"
          weight: 1
        - name: "session-model-3"
          base-url: "http://session-server-3:8080"
          weight: 2
```

#### 特点和适用场景

**特点**：
- 同一客户端总是路由到同一实例
- 支持会话保持
- 实例变化时会影响路由
- 可能导致负载不均衡

**适用场景**：
- 需要会话保持
- 有状态服务
- 缓存本地化
- 用户个性化服务

**哈希算法选择**：

| 算法 | 特点 | 性能 | 分布均匀性 |
|------|------|------|------------|
| MD5 | 快速，分布均匀 | 高 | 好 |
| SHA1 | 安全性较好 | 中 | 好 |
| SHA256 | 安全性最好 | 低 | 最好 |

#### 一致性哈希配置

```yaml
model:
  services:
    chat:
      load-balance:
        type: ip-hash
        hash-algorithm: "md5"
        consistent-hash:
          enabled: true          # 启用一致性哈希
          virtual-nodes: 150     # 虚拟节点数量
          hash-function: "md5"   # 哈希函数
```

## 动态负载均衡配置

### 通过 API 更新负载均衡策略

```bash
# 更新服务的负载均衡策略（需要通过配置文件或重启）
# 注意：当前版本不支持直接通过 API 更新负载均衡策略
# 需要通过配置文件更新后重启服务

# 但可以通过调整实例权重来影响负载分布
# $ID = 该实例的 instanceId（UUID；v3.8.0 起的规范形态），从 GET /api/config/instance/{serviceType} 的响应里取
curl -X PUT "http://localhost:8080/api/config/instance/chat/$ID" \
  -H "X-Jairouter-Token: $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "instanceId": "high-perf-model@http://gpu-server:8080",
    "instance": {
      "name": "high-perf-model",
      "baseUrl": "http://gpu-server:8080",
      "path": "/v1/chat/completions",
      "weight": 5
    }
  }'
```

### 实例权重动态调整

```bash
# 场景：GPU 服务器性能提升，增加权重
# $ID = 该实例的 instanceId（UUID；v3.8.0 起的规范形态），从 GET /api/config/instance/{serviceType} 的响应里取
curl -X PUT "http://localhost:8080/api/config/instance/chat/$ID" \
  -H "X-Jairouter-Token: $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "instanceId": "gpu-model@http://gpu-server:8080",
    "instance": {
      "weight": 4
    }
  }'

# 场景：CPU 服务器负载过高，降低权重
# $ID = 该实例的 instanceId（UUID；v3.8.0 起的规范形态），从 GET /api/config/instance/{serviceType} 的响应里取
curl -X PUT "http://localhost:8080/api/config/instance/chat/$ID" \
  -H "X-Jairouter-Token: $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{
    "instanceId": "cpu-model@http://cpu-server:8080",
    "instance": {
      "weight": 1
    }
  }'
```

## 负载均衡监控

### 监控指标

JAiRouter 提供以下负载均衡相关指标：

🔑 **这些运维端点需要管理员凭据**：下列 `/actuator/**` 调用走**正常认证链** —— 只有 `/actuator/health`（含
> `liveness` / `readiness` 子路径）、`/actuator/info`、`/actuator/prometheus` 允许匿名（供 k8s 探针与
> Prometheus 抓取），其余都需要 ADMIN 角色。**不带凭据会得到 `401 AUTH_MISSING`。**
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
# 查看负载均衡指标
curl "http://localhost:8080/actuator/metrics/jairouter_loadbalancer_selections_total"

# 查看实例请求分布
curl "http://localhost:8080/actuator/metrics/jairouter_requests_total"

# 查看连接数统计（仅 Least Connections 策略）
curl "http://localhost:8080/actuator/metrics/jairouter_rate_limit_remaining"
```

### Prometheus 指标

```prometheus
# 负载均衡请求总数
jairouter_loadbalancer_selections_total{service="chat",strategy="round-robin"}

# 实例请求分布
jairouter_requests_total{service="chat",instance="model-1",status="success"}

# 活跃连接数
jairouter_rate_limit_remaining{service="chat",instance="model-1"}

# 实例响应时间
jairouter_request_duration_seconds{service="chat",instance="model-1"}
```

### 监控仪表板配置

```yaml
# Grafana 仪表板查询示例
queries:
  - name: "请求分布"
    query: 'rate(jairouter_requests_total[5m])'
    
  - name: "负载均衡效果"
    query: 'jairouter_requests_total / ignoring(instance) group_left sum(jairouter_requests_total) by (service)'
    
  - name: "实例健康状态"
    query: 'jairouter_backend_health'
```

## 性能调优

### 5. Latency（延迟感知策略，v2.9.3+）

基于 EWMA（指数加权移动平均）的延迟感知负载均衡，根据每个实例的历史调用延迟动态调整选择概率：延迟越低的实例被选中的概率越高。

#### 工作原理

- 每次成功调用以实际耗时作为样本更新该实例的 EWMA：`ewma = alpha × sample + (1 - alpha) × ewma`
- 失败调用使用惩罚值（等效 30 秒超时）更新，惩罚高失败率实例
- 选择时按 `1 / (1 + ewma)` 作为权重进行加权随机选择
- 冷启动：未收到样本的实例权重为 1.0（零延迟等效），确保公平探索
- `alpha`（默认 0.2）控制平滑程度：值越大对新样本越敏感

#### 配置示例

```yaml
# 全局配置
model:
  load-balance:
    type: latency        # 延迟感知策略
    ewma-alpha: 0.2      # EWMA 平滑因子（可选，默认 0.2）

# 服务级配置（覆盖全局）
model:
  services:
    chat:
      load-balance:
        type: latency
        ewma-alpha: 0.3
```

#### 特点和适用场景

- **特点**：自动感知实例延迟变化并动态调整流量分配；无样本实例公平探索；延迟波动时逐步收敛
- **适用场景**：跨地域部署、混合硬件环境、实例负载随时间波动
- **注意**：延迟数据来自调用历史（非主动探测），高并发下约 1 个请求周期的收敛时间；与 Sticky 粘性路由配合时 duration 数据透传已打通

### 6. Cost-aware（成本感知策略，v3.10.0+）

按模型价格表比价，在候选实例中优先选择**每百万 token 成本最低**的那一档；与最低价相差不超过 5% 的实例算同一档，档内交给当前生效的负载均衡策略分配，兼顾成本优先与负载分散。

#### 工作原理

- 成本来自实例 `tags` 的 `provider` 与 `model`（键名大小写不敏感），按 `jairouter.cost.pricing` 价格表中**当前生效**的价格计算：成本 = 输入单价 + 输出单价（每百万 token，两者等权）
- 只比较**同一币种**内的实例：候选里出现多个币种时不做跨币种换算，整体交给当前生效的策略选择
- 最低价与「最低价 ×1.05」之间算同一档；档内多个实例时交给当前生效的策略（默认 `least-connections`）分配
- 最低价档只有一个实例、且候选里存在成本未知实例时，把未知实例并入兜底一起选，避免无价实例被长期饿死
- 缺少 `provider`/`model` 标签、或价格表没有对应行的实例视为「成本未知」，仍留在候选内 —— 漏配价格不会造成 404
- 全部候选成本未知（未配置价格表、或都没打标签）时整体退化为原策略的选择结果
- 查价异常按「成本未知」处理并打 debug 日志，不影响请求

#### 配置示例

```yaml
# 全局配置
model:
  load-balance:
    type: cost-aware      # 成本感知策略

# 服务级配置（覆盖全局）
model:
  services:
    chat:
      load-balance:
        type: cost-aware
      instances:
        # 只有声明了 provider / model 的实例才参与比价
        - name: gpt-4o-mini
          base-url: https://api.openai.com
          tags:
            provider: openai
            model: gpt-4o-mini
        - name: deepseek-chat
          base-url: https://api.deepseek.com
          tags:
            provider: deepseek
            model: deepseek-chat
```

价格表本身在 `config/router/pricing.yml`，字段说明见 [应用配置](application-config.md)。

#### 特点和适用场景

- **特点**：改价后自动按新价格选择（价格缓存 60 秒）；5% 档内仍交给原策略分散负载；无价实例不会被剔除
- **适用场景**：同一能力接了多家供应商且单价差异明显；成本敏感的多租户部署
- **注意**：成本维度只认管理员在 `services.yml` 里声明的 `provider`/`model` 标签；这两个键属内部维度，请求头 `X-JAiRouter-Tags` 即使带了准入前缀（如 `x-provider`），剥掉前缀后也不会被采信




```mermaid
flowchart TD
    A[开始选择负载均衡策略] --> B{实例性能是否相近?}
    B -->|是| C{需要会话保持?}
    B -->|否| D[Least Connections]
    
    C -->|是| E[IP Hash]
    C -->|否| F{请求量是否很大?}
    
    F -->|是| G[Random]
    F -->|否| H[Round Robin]
    
    D --> I[配置连接跟踪]
    E --> J[选择合适的哈希算法]
    G --> K[优化权重配置]
    H --> L[配置轮询权重]
```

### 1. 策略选择指南

### 2. 权重配置最佳实践

```yaml
# 基于实例性能配置权重
model:
  services:
    chat:
      instances:
        # 高性能 GPU 服务器
        - name: "gpu-model"
          base-url: "http://gpu-server:8080"
          weight: 5              # 高权重
          
        # 中等性能服务器
        - name: "cpu-model"
          base-url: "http://cpu-server:8080"
          weight: 2              # 中等权重
          
        # 备用服务器
        - name: "backup-model"
          base-url: "http://backup-server:8080"
          weight: 1              # 低权重
```

### 3. 连接池优化

```yaml
# 针对 Least Connections 策略的优化
webclient:
  connection-pool:
    max-connections: 500        # 增加连接池大小
    max-idle-time: 30s         # 适当的空闲时间
    pending-acquire-timeout: 60s # 获取连接超时

```

## 会话粘性与负载均衡（v3.8.6+）

会话粘性（`sticky`）与服务级负载均衡策略是**互斥**的两条路径：某个服务一旦打开粘性，同一个客户端标识的请求会被固定到同一个实例，负载均衡策略在该服务上不再参与选择。

| 关注点 | 说明 |
| --- | --- |
| 开关位置 | 控制台「配置管理 → 服务配置 → 编辑」里的「会话粘性」；或 `PUT /api/config/type/services/<类型>` 的 `sticky.enabled` |
| 粘性粒度 | `affinityKeyScope`：`tenant_model`（同一凭证 + 同一模型）或 `tenant`（同一租户跨模型），v3.8.6 起页面上有下拉可选 |
| 默认值 | v3.8.6 起**默认关闭**；此前的默认是开启 |
| 判断是否生效 | 路由监控里该服务的 `strategy` 会显示为 `StickyLoadBalancer`（而不是 `LeastConnectionsLoadBalancer` 等） |

### 升级时要注意版本差异

粘性开关是 v3.8.6 才加进控制台的。如果现场跑的是更早版本的前端，「服务配置」里**没有这一项**——看到的是「没有这个设置」，而不是「显示为关闭」，因此无法从界面上判断线上是否开着粘性。

两种方向相反的预期差异都会在升级时出现：

- 配置里**没有显式写** `sticky` 的服务：老版本按默认值开启，升级后按默认值关闭，行为从「固定实例」变成「按策略分摊」。
- 配置里**显式写了** `sticky.enabled=true` 的服务：升级后仍然固定实例（代码只认配置值），但页面上可能出现一个此前没见过的开关，且此时负载均衡依旧不生效。

因此升级后建议逐个服务确认一次该开关的期望值。有三个地方能提示这件事：

1. **服务列表**：粘性开启且实例数大于 1 的服务，会在「粘性」列显示「粘性 · 不分流」的警告标签（v3.8.6+）。
2. **启动日志**：出现 `STICKY_INEFFECTIVE` 表示存在「粘性开启 + 多实例」的服务，日志里附带关闭命令。
3. **sla 工具**：`sla doctor` 与 `sla audit` 都会单独报一项，`audit` 还会列出该服务的实例数与当前策略。

关闭方式（立即生效，不需要重启）：

```bash
curl -X PUT http://<网关>/api/config/type/services/chat \
  -H "X-Jairouter-Token: <JWT>" -H "Content-Type: application/json" \
  -d '{"sticky": {"enabled": false}}'
```

## 故障处理

### 1. 实例故障自动处理

健康检查由 `ServerChecker` 周期执行，判定为不健康的实例会从候选集中剔除、恢复后自动回归。
v3.5.4 起检查方式与节奏都可配置（默认值见 `config/router/health-check.yml`）：

```yaml
jairouter:
  health-check:
    mode: tcp          # tcp = 只探端口连通；http = 额外校验状态码（<500 视为可用）
    interval-ms: 30000 # 两轮之间固定延迟；上一轮没跑完时本轮触发会被跳过
    timeout-ms: 5000   # 单个实例探活超时
    parallelism: 4     # 同时检查几个服务类型（1-16）
    http-path: ""      # mode=http 时的探活路径；留空则用实例自己的 path
```

- `mode: tcp` 只判断端口能否连上，**不校验状态码**：上游进程活着但返回 5xx / 鉴权失败时仍会被判健康。
  需要按响应判断时改用 `mode: http`。
- `base-url` 缺失或格式非法会被直接判定为不健康（v3.5.4 之前只会打一条日志、沿用上一次状态）。
- 检查批次运行在专用线程池里，不再占用 Spring 默认的单线程调度器；间隔按「上一轮结束后」计算。

### 2. 故障转移配置

```yaml
model:
  services:
    chat:
      load-balance:
        type: round-robin
        failover:
          enabled: true          # 启用故障转移
          retry-attempts: 3      # 重试次数
          retry-delay: 1s       # 重试延迟
          circuit-breaker: true  # 启用熔断器
      instances:
        - name: "primary-model"
          base-url: "http://primary:8080"
          weight: 3
          priority: 1           # 主要实例
        - name: "secondary-model"
          base-url: "http://secondary:8080"
          weight: 2
          priority: 2           # 次要实例
        - name: "backup-model"
          base-url: "http://backup:8080"
          weight: 1
          priority: 3           # 备用实例
```

#### 请求级故障转移（v2.9.6+）

从 v2.9.6 起，调用失败（可重试错误：连接错误 / 5xx / 超时）时，网关会**重新选择其他实例重试**，而非反复重试同一实例：

- **换实例重试**：可重试错误发生时，当前实例加入本次请求的失败黑名单，经正常选择链（健康/熔断过滤 + 负载均衡策略）重新选择未失败的实例重试
- **黑名单隔离**：同一请求内已失败的实例不会被重复选择（避免反复打同一故障实例）
- **全失败回退**：若所有实例均已失败或仅有一个实例，回退为原实例重试（保持既有行为），重试次数仍由 `RetryPolicy` 控制
- **不可重试错误**（如 4xx 客户端错误）不换实例、不重试，直接返回
- 默认启用，无需额外配置；重试上限沿用各服务类型配置的重试次数
- **不幂等的服务只在建连失败时重试**（#827）：`tts` / `stt` / `imgGen` / `imgEdit` 的上游可能已经生成内容并计费，所以只有「请求根本没发出去」（连接被拒 / 域名解析失败 / 无路由）才重试；5xx 与读超时直接返回错误。
- **`chat` / `embedding` 的读超时同样不重试**（#1277）：读超时意味着请求已完整写出、上游可能已生成并计费，换实例重发会重复计费；建连失败仍可重试。如需恢复「超时也重试」的旧行为，设置 `jairouter.router.retry.non-idempotent-timeout: true`（每次重试都可能被计费）。`rerank` 不受此限制。
- **上游响应格式异常的实例摘除**（#1436）：上游返回 200 但响应体不可解析（例如被 WAF 拦截页替换）时，该实例**不计入熔断失败**；改由独立检测器做窗口计数（默认 60 秒 20 次），只有当**某个实例的次数显著高于其他实例**（`>= 2 × 次高 + 3`）时，才把它从选择池里摘除 300 秒。窗口内只有它一个实例有此类错误、或各实例次数接近时不摘除（后者通常是全局配置写错，逐个摘除会放大成全站 503），只打告警日志。配置：`jairouter.router.upstream-format-detection.{enabled,threshold,window-seconds,isolation-seconds,ratio,min-excess}`。

### 3. 负载均衡问题诊断

```bash
# 检查实例状态
curl -H "X-Jairouter-Token: $TOKEN" "http://localhost:8080/api/config/instance/chat"

# 查看负载分布
curl "http://localhost:8080/actuator/metrics/jairouter_requests_total"

# 检查连接状态（Least Connections）
curl "http://localhost:8080/actuator/metrics/jairouter_rate_limit_remaining"

# 查看健康检查状态
curl "http://localhost:8080/actuator/health"
```

## 实际使用案例

### 案例 1：电商推荐系统

```yaml
# 需要会话保持的推荐服务
model:
  services:
    recommendation:
      load-balance:
        type: ip-hash
        hash-algorithm: "md5"
      instances:
        - name: "rec-server-1"
          base-url: "http://rec-1:8080"
          weight: 1
        - name: "rec-server-2"
          base-url: "http://rec-2:8080"
          weight: 1
        - name: "rec-server-3"
          base-url: "http://rec-3:8080"
          weight: 1
```

### 案例 2：多模型 AI 服务

```yaml
# 不同性能的模型实例
model:
  services:
    chat:
      load-balance:
        type: least-connections
      instances:
        - name: "gpt-4"
          base-url: "http://openai-proxy:8080"
          weight: 1              # 慢但质量高
        - name: "llama3.2:70b"
          base-url: "http://gpu-cluster:8080"
          weight: 3              # 快且质量好
        - name: "qwen2:7b"
          base-url: "http://cpu-cluster:8080"
          weight: 2              # 中等性能
```

### 案例 3：高并发场景

```yaml
# 高并发聊天服务
model:
  services:
    chat:
      load-balance:
        type: random             # 最低延迟
      instances:
        - name: "chat-1"
          base-url: "http://chat-server-1:8080"
          weight: 1
        - name: "chat-2"
          base-url: "http://chat-server-2:8080"
          weight: 1
        - name: "chat-3"
          base-url: "http://chat-server-3:8080"
          weight: 1
```

## 下一步

完成负载均衡配置后，您可以继续了解：

- **[限流配置](rate-limiting.md)** - 设置流量控制和保护
- **[熔断器配置](circuit-breaker.md)** - 配置故障保护机制
- **[监控指南](../monitoring/index.md)** - 设置负载均衡监控
- **[故障排查](../troubleshooting/index.md)** - 负载均衡问题诊断
