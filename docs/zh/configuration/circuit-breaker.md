# 熔断器配置

<!-- 版本信息 -->
> **文档版本**: 1.1.0  
> **最后更新**: 2026-12-20
> **Git 提交**: ff426382b  
> **作者**: Lincoln
<!-- /版本信息 -->

---

> ⚠️ 本页已按当前实现重写（issue #2004）。旧版列出的 `recoveryTimeout`、`statistics.*`、`exceptions.*`、`monitoring.*` 等配置键并没有绑定到 `CircuitBreakerConfig`；`jairouter.circuitbreaker.*` 指标前缀、Grafana 仪表板与 Alertmanager 规则也不在本仓实现。以下内容以 `LockFreeCircuitBreaker`、`CircuitBreakerManager`、`ModelRouterProperties` 与 `DefaultMetricsCollector` 的代码为准。

## 概述

JAiRouter 的熔断器按**上游实例**隔离：`CircuitBreakerManager` 为每个实例维护一个 `LockFreeCircuitBreaker`（键优先取 `instanceId`，缺失时退化为实例 `baseUrl`，按需创建）。每个实例熔断器的三个阈值与含义如下：

| 参数 | 默认值 | 含义 |
|---|---|---|
| `failureThreshold` | `5` | `CLOSED` 状态下连续失败达到该次数时熔断（迁移到 `OPEN`） |
| `timeout` | `60000` 毫秒 | 熔断保持时间：距最近一次失败达到该值后允许一次试探；也用作半开探针的失效时限 |
| `successThreshold` | `2` | `HALF_OPEN` 状态下连续成功达到该次数后恢复（迁移到 `CLOSED`） |

## 状态机与判定

```mermaid
stateDiagram-v2
    [*] --> CLOSED
    CLOSED --> OPEN : 失败计数达到 failureThreshold
    OPEN --> HALF_OPEN : 距最近一次失败达到 timeout，且本请求抢到 CAS 资格
    HALF_OPEN --> CLOSED : 试探成功且 successCount 达到 successThreshold
    HALF_OPEN --> OPEN : 试探失败
    HALF_OPEN --> HALF_OPEN : 在飞探针超过 timeout 后放行下一次试探
```

| 状态 | 请求是否放行 | 计数与迁移 |
|---|---|---|
| `CLOSED` | 全部放行 | 成功清零 `failureCount`；失败先 `failureCount + 1` 并刷新 `lastFailureTime`，达到 `failureThreshold` 时以 CAS 迁移到 `OPEN` 并记录 `openedAt` |
| `OPEN` | 拒绝（`canExecute()` 返回 `false`） | 在途请求的失败会把 `lastFailureTime` 刷新为当前时刻（顺延下一次试探）；迟到的成功被忽略；距 `lastFailureTime` 达到 `timeout` 后，第一个抢到 CAS 的请求迁移到 `HALF_OPEN` 并成为探针 |
| `HALF_OPEN` | 只放行一个探针，其余请求快速失败 | 探针成功则 `successCount + 1`，达到 `successThreshold` 时迁回 `CLOSED` 并清零计数；探针失败则立刻迁回 `OPEN` 并重新计时 |

几个容易忽略的边界：

- **成功会清零 `CLOSED` 的失败计数** —— `failureThreshold` 统计的是「自上一次成功以来的连续失败次数」，不是累计失败总数。
- **半开探针有失效时限** —— 探针在 `timeout` 内没有回报 `onSuccess`/`onFailure`（例如异常路径被吞掉）时，超时后可再放行一个试探；该支路同样用 CAS 只放行一个（#1850）。
- **只读判定不占探针** —— `isAvailable()` 是只读观察（`CLOSED` 返回 `true`、`OPEN` 看是否已过 `timeout`、`HALF_OPEN` 看是否有在飞探针或已超时），不会占用半开探针名额；真正可能占用名额的是 `canExecute()`。
- **成功不清除最近失败详情** —— `onSuccess()` 只清零失败计数；`getLastFailure()` 保留最近一次失败的 `FailureDetail`，直到 `reset()` 或下一次失败覆盖。

## 配置项与位置

默认配置位于 `config/router/circuitbreaker.yml`（由 `application.yml` 引入），前缀为 `model.circuit-breaker`：

```yaml
model:
  circuit-breaker:
    enabled: true              # 代码默认 false；随仓 yml 显式设为 true
    failureThreshold: 5        # CLOSED 状态下触发熔断的失败次数
    timeout: 60000             # 熔断时长（毫秒），到期后才允许半开试探
    successThreshold: 2        # HALF_OPEN 恢复到 CLOSED 需要的连续成功次数
    shared-state:
      enabled: false           # 跨副本共享熔断打开状态，默认关闭
```

| 键（`model.circuit-breaker.` 下） | 类型 | 默认值 | 说明 |
|---|---|---|---|
| `enabled` | `Boolean` | `false`（代码）；随仓 yml 为 `true` | ⚠️ 当前 `CircuitBreakerManager` 与其他生产代码**不读取该字段**，熔断判定始终生效。要跳过某个实例的熔断判定请用实例级开关（见下文） |
| `failureThreshold` | `Integer` | `5` | 连续失败阈值 |
| `timeout` | `Long` | `60000` | 熔断时长与探针失效时限（毫秒） |
| `successThreshold` | `Integer` | `2` | 半开恢复所需的连续成功次数 |
| `shared-state.enabled` | `Boolean` | `false` | 是否开启跨副本共享熔断打开状态（见「跨副本共享」一节）；默认关闭，单副本无收益 |

`config/router/services.yml` 中的实例或服务可以在各自层级写 `circuit-breaker` 段。随仓示例中的 `embedding` 服务写了：

```yaml
circuit-breaker:
  enabled: true
  failureThreshold: 10
  timeout: 30000
  successThreshold: 3
```

其中只有实例级的 `enabled` 有运行时读取方；服务级与实例级的阈值字段不会驱动 `CircuitBreakerManager`（见下一节）。

### 实例级开关

`ModelRouterProperties.ModelInstance` 上有一个 `circuit-breaker` 段（`CircuitBreakerConfig`：`enabled`、`failureThreshold`、`timeout`、`successThreshold`、`sharedState`）。当前运行时的消费情况是：

- **实例级 `enabled=false`**：`InstanceAvailability.isCircuitClosed()` / `tryAcquireCircuit()` 在 `Boolean.FALSE.equals(cbConfig.getEnabled())` 时直接放行，**跳过熔断器检查**（实例仍然要满足候选与健康等其他条件）。`SelectInstanceOptimizer` 也读取该字段。
- **实例级 `failureThreshold`/`timeout`/`successThreshold`**：`CircuitBreakerManager` 创建熔断器时使用的是**全局阈值**（或自适应覆盖值），不读取实例配置里的这三个字段。
- **服务级 `circuit-breaker` 段**：由 `ServiceConfigBuilder` 读入并随服务配置保存、可经服务配置接口回显，但除回显接口外没有读取方，**不影响熔断判定**。

> 结论：当前真正作用于熔断器的是全局 `model.circuit-breaker.{failureThreshold,timeout,successThreshold}`；实例级唯一生效的字段是 `enabled: false`（跳过熔断检查）。

### 阈值热更新

`ModelServiceRegistry.refreshFromMergedConfig()` 在配置刷新时调用 `CircuitBreakerManager.applyConfig(...)`：

1. 仅比较 `failureThreshold`、`timeout`、`successThreshold`，三者都没变时直接返回，**不重建**（避免每次刷新都把已累计的失败计数清零）。
2. 有变化时更新全局字段，然后只移除处于 `CLOSED` 且**没有**自适应阈值覆盖的熔断器条目；它们会在下次使用时按新阈值重建。
3. `OPEN` / `HALF_OPEN` 中的熔断器**保留原对象与计数**，其 `timeout`/`successThreshold` 仍是上次重建时的值，等其自然恢复后按需重建（#1463）。
4. 带自适应失败阈值覆盖（`adaptiveFailureThresholds`）的熔断器不参与重建，阈值仍取覆盖值。
5. `shared-state.enabled` 只在启动时由 `CircuitBreakerManager.initialize(...)` 读取一次，运行中修改该开关需要重启副本。

## 跨副本共享

开启 `model.circuit-breaker.shared-state.enabled=true` 后，`CircuitBreakerManager` 会用 Redis 记录被熔断打开的实例，键为哈希 `jairouter:circuit-breaker:open`（字段为实例标识，值为打开时间）。各副本每 5 秒（初始延迟 15 秒）同步一次打开状态，并对已存在的熔断器尝试恢复。

注意这是**打开状态的最简同步**，不是完整的分布式状态机：`HALF_OPEN` 的探针名额与成功/失败计数仍在各自副本内存中；本仓没有「先写 Redis 再判定」的原子配额。Redis 不可用时相关操作失败开放（fail-open），熔断判定退回本地内存状态。

## 监控与指标

### 指标

`DefaultMetricsCollector` 注册的熔断器指标只有以下两个（`metricPrefix` 默认为 `jairouter`，来自 `monitoring.prefix`）：

| 指标 | 类型 | 标签 | 说明 |
|---|---|---|---|
| `jairouter_circuit_breaker_events_total` | Counter | `service`（实际为实例标识）、`event` | 熔断事件计数；`event` 取值为 `success`、`state_change`、`reset` |
| `jairouter_circuit_breaker_state` | Gauge | `service`（实际为实例标识） | 最近一次事件后的状态：`0`=`CLOSED`、`1`=`OPEN`、`2`=`HALF_OPEN` |

说明：失败不会产生单独的 `event`（失败只更新内部计数，达到阈值时才发 `state_change`）；`success` 在 `CLOSED` 与「半开但未达恢复阈值」时都会发出。仓库不含预置的 Grafana 仪表板或 Alertmanager 规则，需要按上述指标自行配置告警。

### 监控接口

`CircuitBreakerMonitorController` 前缀为 `/api/v1/circuit-breaker-monitor`，提供实例状态、事件历史、采样率/历史容量调整、暂停/恢复、重置与 JSON/CSV 导出；`CircuitBreakerConfigController` 前缀为 `/api/config/circuit-breaker`，提供全局熔断配置与历史记录接口；服务级接口为 `/api/services/{serviceType}/circuitbreaker`（详情见 API 文档）。

全局配置对象 `CircuitBreakerGlobalConfigDTO` 的字段与当前消费情况：

| 字段 | 默认值 | 当前消费 |
|---|---|---|
| `adaptiveThresholdEnabled` | `false` | 生效：保存后立即写入 `AdaptiveThresholdManager`，启动时也会从库中同步 |
| `historyRetentionDays` | `30` | 生效：仅用于历史清理 |
| `cleanupIntervalMinutes` | `30` | 仅落库回显，运行时不读取 |
| `defaultFailureThreshold` | `5` | 仅落库回显，运行时不读取（阈值请用 `model.circuit-breaker.*`） |
| `defaultSuccessThreshold` | `2` | 仅落库回显，运行时不读取 |
| `defaultTimeoutMs` | `60000` | 仅落库回显，运行时不读取 |

监控自身的采样率、历史容量与开关在 `jairouter.circuit-breaker.monitor.*`（`enabled` 默认 `true`、`sampleRate` 默认 `0.1` 且被夹取在 `0..1`、`historySize` 默认 `500` 且被夹取在 `50..5000`、`websocketEnabled` 默认 `true`）。

## 降级与排障

- **降级策略**独立于熔断器，配置在 `config/router/fallback.yml`（`model.fallback.enabled`、`model.fallback.strategy`，随仓为 `enabled: true`、`strategy: default`），由 `FallbackManager` 按服务或全局降级配置选择策略。
- 实例持续处于 `OPEN`：检查上游连通性、全局 `timeout`（决定多久后才试探）与 `failureThreshold`；必要时通过监控接口重置该实例的熔断器。
- 触发熔断的常见原因：连接失败、超时或上游返回错误；可在监控接口的历史与最近失败详情中查看 `reason` 与异常类名。
- 调大阈值前先确认失败是上游问题而非本机网络；成功请求会自动清零 `CLOSED` 下的失败计数，短暂的失败突发未必需要调参。

## 相关文档

- [实例配置](instance-examples.md)
- [校验规则](validation-rules.md)
- [版本管理](version-management.md)
