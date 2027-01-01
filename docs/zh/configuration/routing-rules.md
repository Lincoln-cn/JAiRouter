# 路由规则配置

<!-- 版本信息 -->
> **文档版本**: 1.0.1
> **最后更新**: 2026-08-25
> **Git 提交**: f8a2eebe
> **作者**: Lincoln
<!-- /版本信息 -->

## 概述

JAiRouter 提供**规则引擎**（v2.8.5），允许通过 Web 页面或 YAML 配置**条件路由规则**，实现按模型名、请求头、来源 IP 等条件进行灵活的路由控制，无需编写代码。

规则引擎在**每次请求**时求值：请求到达后，按优先级从高到低匹配规则，首条命中的规则生效；无规则命中时走原有路由逻辑，**行为与未启用规则引擎时完全一致**。

## 适用场景

| 场景 | 示例 |
|------|------|
| 灰度发布 | 按来源 IP 将 10% 流量路由到新模型 |
| 租户/渠道隔离 | 按请求头 `x-tenant` 路由到不同实例组 |
| 来源限制 | 内网 IP（CIDR）走专用实例，公网走默认实例 |
| 模型名重写 | 请求 `gpt-4` 实际路由到 `claude-3` |
| 实例锁定 | 指定请求固定使用某个实例 |
| 适配器切换 | 按请求头切换 OpenAI/Ollama 适配器 |
| 权重分流 | 同一请求稳定命中同一规则（基于 IP+模型名哈希） |

## 规则匹配原理

### 条件组合

- **规则内 AND**：一条规则的所有条件都满足才命中
- **规则间 OR**：按 `priority` 降序匹配，**首条命中即终止**

### 规则字段

| 字段 | 说明 |
|------|------|
| `id` | 唯一标识（创建时自动生成 UUID） |
| `name` | 规则名称（必填） |
| `enabled` | 是否启用，默认 `true`，停用的规则完全跳过 |
| `priority` | 优先级，数值越大越先匹配（0-9999） |
| `conditions` | 条件列表（全部满足才命中） |
| `action` | 命中后执行的动作 |

### 条件类型（type）

| 类型 | 说明 | 示例 value |
|------|------|-----------|
| `MODEL_NAME` | 请求模型名 | `gpt-4` |
| `SERVICE_TYPE` | 服务类型（chat/embedding/rerank/tts/stt/imgGen/imgEdit） | `chat` |
| `HEADER` | 请求头（需额外指定 `field` 为 header 名） | `vllm` |
| `CLIENT_IP` | 客户端 IP | `10.0.0.0/8` |
| `WEIGHT` | 权重分流（0-100 百分比） | `50` |

### 操作符（operator）

| 操作符 | 说明 | 适用条件 |
|--------|------|----------|
| `EQUALS` | 等于（忽略大小写） | 全部 |
| `CONTAINS` | 包含 | MODEL_NAME/HEADER/CLIENT_IP |
| `STARTS_WITH` | 前缀匹配 | MODEL_NAME/HEADER/CLIENT_IP |
| `REGEX` | 正则部分匹配（find 语义） | MODEL_NAME/HEADER |
| `CIDR_MATCH` | CIDR 网段匹配，如 `192.168.1.0/24` | 仅 CLIENT_IP |

> **WEIGHT 条件**：基于 `(clientIp + "|" + modelName)` 稳定哈希，`hash % 100 < weight` 即命中。同一（IP, 模型）请求**始终命中同一结果**，适合按比例分流。`weight` 取条件上的 `weight` 字段，缺省读 `value`，再缺省为 50。

### 动作类型（action.type）

| 类型 | 说明 | 目标字段 |
|------|------|----------|
| `TARGET_MODEL` | 重写模型名，按新模型名选择实例 | `modelName` |
| `TARGET_INSTANCE` | 锁定实例（按 instanceId 或 name） | `instanceId` |
| `TARGET_ADAPTER` | 切换适配器（按名取用，未注册时回退实例级适配器） | `adapterName` |
| `LB_STRATEGY` | 覆盖负载均衡策略 | `lbStrategy` |
| `RATE_LIMIT` | 规则级限流（按规则 ID 独立限流，超限返回 429） | `capacity` / `rate` / `algorithm` / `scope` |
| `TARGET_TAGS` | 标签路由（v2.9.7+）：按标签圈选实例（AND 语义） | `tags` |

> **LB_STRATEGY 支持的值**：`random` / `round-robin` / `least-connections` / `ip-hash` / `consistent-hash`，未知策略自动回退原配置。
>
> **TARGET_TAGS 动作（v2.9.7）**：按标签圈选实例（AND 语义），标签经动作的 `tags` 指定；详见文末「标签路由（v2.9.7+）」。
>
> **RATE_LIMIT 动作（v2.8.8）**：命中该规则后，按**规则 ID** 对请求进行限流（独立于服务级/实例级限流），`capacity`（令牌桶容量）与 `rate`（每秒补充速率）必填且需 > 0；`algorithm` 默认 `token-bucket`，`scope` 默认 `rule`。超限请求返回 `429 Too Many Requests`。删除规则或变更动作类型时自动清理对应限流器。`GET /api/services/{serviceType}/ratelimit` 可查看各限流器状态（含 `rule` 级）。

## Web 页面配置

1. 登录 JAiRouter 管理后台
2. 左侧菜单点击 **配置管理 → 路由规则**

### 新增规则

点击 **「新增规则」**，填写表单：

| 字段 | 说明 |
|------|------|
| **名称** | 规则名称 |
| **优先级** | 0-9999，越大越先 |
| **匹配条件** | 可添加多行：条件类型 → 操作符 → 值；值支持**下拉/自动补全**（模型名、服务类型、常用请求头），也可手动输入；HEADER 类型多一个 header 名选择；WEIGHT 类型用 0-100 数字 |
| **执行动作** | 单选动作类型，目标值按类型**下拉选择**（模型名/实例/适配器，支持搜索与自定义输入；LB 策略为固定 5 选 1） |

> 表单底部提供 **「模拟测试」** 按钮，可先验证规则命中再保存。
>
> 也可点击 **「从模板创建」**：选择预置场景模板（灰度发布/租户隔离/模型重写/权重分流/适配器切换/VIP 锁定），填写名称后生成规则草稿，预填表单后再编辑保存。

### 管理规则

- **启停**：表格"启用"开关即时生效
- **优先级拖拽**：拖动行首手柄按行序调整优先级（顶部最高），整批提交；YAML 规则显示 **YAML** 徽章且不可拖拽（其优先级不随拖拽改变）
- **命中统计**：表格"命中"列展示各规则累计命中数（Prometheus 指标 `jairouter_rule_hits_total`），右上角刷新按钮同步刷新
- **编辑/删除**：表格操作列

> 规则增删改后**立即热生效**，无需重启应用。

## YAML 配置文件

编辑文件 `src/main/resources/config/router/rules.yml`：

```yaml
model:
  rules:
    - id: route-vllm-header
      name: 按请求头路由到vLLM适配器
      enabled: true
      priority: 100
      conditions:
        - type: HEADER
          field: x-routing
          operator: EQUALS
          value: vllm
      action:
        type: TARGET_ADAPTER
        adapter-name: vllm

    - id: route-internal-ip
      name: 内网IP锁定专用实例
      enabled: true
      priority: 90
      conditions:
        - type: CLIENT_IP
          operator: CIDR_MATCH
          value: 10.0.0.0/8
      action:
        type: TARGET_INSTANCE
        instance-id: internal-gpu-1

    - id: route-model-rewrite
      name: gpt-4请求重写到claude-3
      enabled: true
      priority: 80
      conditions:
        - type: MODEL_NAME
          operator: EQUALS
          value: gpt-4
      action:
        type: TARGET_MODEL
        model-name: claude-3
```

> 默认为空列表 `model.rules: []`，即不启用任何规则。YAML 中的规则与 Web 页面创建的规则合并：**同 id 时 Web 页面（持久化）规则覆盖 YAML**。

## API 接口参考

基路径：`/api/config/rules`

| 接口 | 方法 | 说明 |
|------|------|------|
| `/api/config/rules/list` | GET | 获取全部规则（按 priority 降序） |
| `/api/config/rules/{id}` | GET | 获取单条规则 |
| `/api/config/rules` | POST | 创建规则（同 id 返回 409） |
| `/api/config/rules/{id}` | PUT | 更新规则 |
| `/api/config/rules/{id}` | DELETE | 删除规则 |
| `/api/config/rules/{id}/enable` | PUT | 启用规则 |
| `/api/config/rules/{id}/disable` | PUT | 停用规则 |
| `/api/config/rules/priority` | PUT | 批量调整优先级 `[{id, priority}]`；未知 id（如 YAML 规则）跳过，返回 `{updated, skipped}` |
| `/api/config/rules/validate` | POST | 规则模拟测试（dry-run），只读不改状态 |
| `/api/config/rules/stats` | GET | 规则命中统计（ruleId/ruleName/actionType/hits） |
| `/api/config/rules/templates` | GET | 规则场景模板列表 |
| `/api/config/rules/templates/{id}` | GET | 获取单个模板详情（`RuleTemplateController:45`） |
| `/api/config/rules/templates/{id}/create` | POST | 从模板生成规则草稿（`{name, priority?}`，不持久化） |

### 创建规则示例

```bash
curl -X POST http://localhost:8080/api/config/rules \
  -H "Content-Type: application/json" \
  -H "X-Jairouter-Token: your-admin-token" \
  -d '{
    "name": "按请求头路由到vLLM",
    "priority": 100,
    "enabled": true,
    "conditions": [
      {"type": "HEADER", "field": "x-routing", "operator": "EQUALS", "value": "vllm"}
    ],
    "action": {"type": "TARGET_ADAPTER", "adapterName": "vllm"}
  }'
```

### 批量调整优先级示例

```bash
curl -X PUT http://localhost:8080/api/config/rules/priority \
  -H "Content-Type: application/json" \
  -H "X-Jairouter-Token: your-admin-token" \
  -d '[{"id": "rule-id-1", "priority": 200}, {"id": "rule-id-2", "priority": 100}]'
```

### 规则模拟测试（dry-run）

保存规则前，可用示例请求验证规则是否按预期命中，**只读、不修改任何状态**：

```bash
curl -X POST http://localhost:8080/api/config/rules/validate \
  -H "Content-Type: application/json" \
  -H "X-Jairouter-Token: your-admin-token" \
  -d '{
    "serviceType": "chat",
    "modelName": "gpt-4",
    "clientIp": "127.0.0.1",
    "headers": {"x-routing": "vllm"}
  }'
```

| 参数 | 必填 | 说明 |
|------|------|------|
| `modelName` | 是 | 示例请求的模型名 |
| `serviceType` | 否 | 服务类型，缺省 `chat`（chat/embedding/rerank/tts/stt/imgGen/imgEdit，忽略大小写） |
| `clientIp` | 否 | 来源 IP，缺省 `127.0.0.1` |
| `headers` | 否 | 请求头键值对 |

命中时返回：

```json
{
  "success": true,
  "data": {
    "matched": true,
    "ruleId": "xxx",
    "ruleName": "按请求头路由到vLLM",
    "priority": 100,
    "action": {"type": "TARGET_ADAPTER", "target": "vllm"},
    "message": "命中规则: 按请求头路由到vLLM"
  }
}
```

未命中时 `matched=false`。Web 页面的规则表单也内置 **「模拟测试」** 面板，可直接在表单中验证。

## 验证规则

1. 通过 **开发工具 → AI 试验场 → 对话测试** 发送请求验证路由效果
2. 观察后端日志中的 `Selected adapter` / 路由选择信息确认命中规则
3. 或直接调用 `/v1/*` API 带/不带条件请求头对比路由结果

## 注意事项

1. **热生效**：规则增删改后立即生效，无需重启
2. **持久化**：Web 页面创建的规则存储在 StoreManager（key=`rule_definitions`），重启后自动恢复
3. **优先级**：同优先级时先添加的规则优先；规则间是"首条命中"语义，注意避免规则互相覆盖
4. **性能**：规则数量建议控制在 100 条以内，每请求求值开销可忽略
5. **TARGET_ADAPTER**：指定的适配器未注册时，会告警并回退到实例级适配器，不影响请求
6. **HEADER 条件**：仅对 `/v1/*` API 请求链路生效（请求头用于规则匹配，不影响出站转发）

---

## 资源池与 auto-model(v2.8.9)

资源池把一组同服务类型实例打包成命名集合,请求 model 使用池名(约定名 uto-model)时,自动从池内健康实例中选择执行。

### 配置方式

1. **YAML**(config/router/pools.yml):

```yaml
model:
  pools:
    - pool-name: auto-model
      name: 默认自动分流池
      service-type: chat
      enabled: true
      strategy: weighted-random
      members:
        - instance-id: inst-gpt
          weight: 9
        - instance-id: inst-claude
          weight: 1
```

2. **Web 界面**:配置管理 → 资源池(增删改 + 热生效,持久化到 StoreManager key=pool_definitions)

### 行为说明

- **池名即虚拟模型名**:请求 model=auto-model(或任意已配置池名)命中池路由;未配置任何池时,uto-model 回退为该服务全部健康实例
- **选择流程**:池成员(按实例 ID 引用)→ 状态/健康/熔断过滤 → 池级权重 → 池策略选择;成员实例被删时自动跳过
- **策略**:weighted-random(默认)/ round-robin / least-connections / ip-hash / consistent-hash(注意:一致哈希忽略权重)
- **规则联动**:规则 TARGET_MODEL 目标可直接填池名,命中后走池路由
- **响应回显**:池路由后响应与下游请求的 model 字段为实际实例模型名(非流式;流式出站请求同步改写)
- **目标路径取自选中实例**:出站请求的路径使用该实例自己声明的 `path`(未配置时才回退按模型名反查)。池名/`auto-model` 不是实例名,早期版本按模型名反查会取到空路径并把请求打到上游根地址,`v3.5.2` 起已修(见 #635)
- **服务级/实例级限流、熔断**:池选出的实例继续走既有限流与熔断链路

---

## 标签路由（v2.9.7+）

标签路由允许按**实例标签**圈选候选实例：命中 `TARGET_TAGS` 规则或请求携带标签 header 时，仅保留 tags 包含**全部**指定键值对（**AND 语义**）的实例参与后续选择。

### 实例标签配置

实例（ModelInstance）新增 `tags` 字段（`Map<String, String>`），在 YAML 中与 `instance-id` 同级配置：

```yaml
model:
  services:
    chat:
      instances:
        - name: "qwen2.5-72b"
          instance-id: "inst-gpu-a100-1"
          base-url: "http://10.0.0.1:8000"
          tags:
            gpu_type: a100
            region: cn-north
            tier: premium
```

> 标签为任意键值对，常用如 `gpu_type`（GPU 型号）、`region`（地域）、`tier`（服务分级）。未配置 tags 的实例在标签圈选时会被排除。

### 规则 TARGET_TAGS

动作类型选择 `TARGET_TAGS`，动作的 `tags` 指定圈选标签：

```yaml
model:
  rules:
    - id: route-premium-a100
      name: 圈选A100
      enabled: true
      priority: 100
      conditions:
        - type: HEADER
          field: X-User-Tier
          operator: EQUALS
          value: premium
      action:
        type: TARGET_TAGS
        tags:
          gpu_type: a100
```

命中规则后按 `tags` 圈选实例（实例必须包含全部键值对才入选）。

> Web 页面同样支持：动作类型选择「标签路由」，在「目标标签」中按「标签名 / 值」逐行添加。

### 请求级 header 圈选

不带规则时，可直接通过请求 header 圈选实例：

```
X-JAiRouter-Tags: x-gpu_type=a100,x-region=cn-north
```

```bash
curl http://localhost:8080/v1/chat/completions \
  -H "Content-Type: application/json" \
  -H "X-JAiRouter-Tags: x-gpu_type=a100,x-region=cn-north" \
  -d '{"model": "gpt-4", "messages": [{"role": "user", "content": "hi"}]}'
```

- 逗号分隔多个键值对，多键为 **AND 语义**
- 容忍空格与空项（如 `x-gpu_type=a100, x-region=cn-north ,,`）
- **键必须带 `x-` 前缀**，前缀在匹配前被剥掉：`x-gpu_type=a100` 匹配实例标签 `gpu_type: a100`。不带前缀的键被忽略 —— 网关内部维度（`provider`、`model` 等）因此无法由调用方圈选，只对管理员配置的规则 `TARGET_TAGS` 可见
- header 缺失、空白或解析后为空时不圈选，走原路由逻辑

该 header 的准入由 `jairouter.routing.tags-header` 控制：

```yaml
jairouter:
  routing:
    tags-header:
      enabled: true           # 关闭后整条 header 不参与选路
      allowed-prefix: x-      # 置空表示不做命名空间隔离（仅建议内网使用）
      sync-interval-ms: 30000 # 多副本兜底轮询间隔（事件通道未启用时靠它收敛，下限 1000ms）
```

> 规则侧不受前缀限制：`TARGET_TAGS` 是管理员配置，`tags` 里可以写任意键（含 `provider`、`model` 这类内部维度）。

在控制台（**配置 → 路由行为**）改这两个开关时，值会**持久化**到网关存储，并广播集群事件让其它副本立即重读；
事件通道未启用（`jairouter.cluster.events.enabled=false`，默认）或事件丢失时，`sync-interval-ms` 轮询兜底。
重启后以持久化记录为准，`config/router/tags-header.yml` 只是首次启动的默认值。

`GET /api/config/routing/tags-header` 返回的 `source` 字段标明当前值来源：`persisted`（控制台改过并已落库）、`default`（没有持久化记录，仍是 yml 默认值）或 `unreadable`（持久化记录存在但读取/解析失败，此时返回的是本副本内存值，后端会打 warn —— 请检查存储与日志）。`sync-interval-ms` 小于 `1000` 会被钳到 `1000`。

> 能力隔离：v3.11 起网关内置 `tools` 能力感知路由，v3.12 起加入 `vision` 图片输入能力。两者都由网关识别请求并按实例标签过滤，见下节。

### 优先级与空候选语义

- **TARGET_TAGS 优先于请求 header**：命中 `TARGET_TAGS` 规则时以规则 tags 为准，忽略请求 header；无规则提供标签时才解析 `X-JAiRouter-Tags`（规则 tags 不受 `x-` 前缀限制，header 受）
- **TARGET_INSTANCE 锁定 > 标签过滤**：实例锁定先按 instanceId/name 圈定，标签过滤在其基础上进一步收窄（锁定动作本身不产生标签要求）
- **空候选 404**：标签过滤后无匹配实例返回 `404 Not Found`（与 TARGET_INSTANCE 无目标实例时一致）
- 未配置任何标签圈选时，行为与未启用该功能完全一致

### 与资源池的关系

资源池路由（请求 model 为池名）**不受标签圈选影响**：池内实例按池配置解析，不经过标签过滤。

---

## 能力感知路由（v3.11+：`tools` / `vision`） {#vision-capability-routing}

网关会在 **chat** 请求上自动推断所需能力，并要求被选中的实例同时通过能力声明与适配器传输能力检查。v3.11 引入 `tools`（工具调用），v3.12 引入 `vision`（图片输入）；两者可以同时要求，按 AND 关系处理。

### 实例声明：保留标签 `capability.tools` 与 `capability.vision`

能力声明写在实例的 `tags` 中，键名分别为 `capability.tools` 与 `capability.vision`。值只接受 `"true"` / `"false"`（去首尾空白、忽略大小写）：

```yaml
model:
  services:
    chat:
      instances:
        - name: "qwen2.5-72b-tools"
          instance-id: "inst-tools-1"
          base-url: "http://10.0.0.1:8000"
          tags:
            gpu_type: a100
            capability.tools: "true"   # 显式支持 tools
            capability.vision: "true"  # 声明支持图片输入（仍需适配器具备传输能力）
        - name: "qwen2.5-72b-plain"
          instance-id: "inst-plain-1"
          base-url: "http://10.0.0.2:8000"
          tags:
            capability.tools: "false"  # 显式不支持：带 tools 的请求不会选中它
            capability.vision: "false" # 显式不支持：含图请求不会选中它
```

| 能力标签的值 | 判定 | 请求要求该能力时（默认 `unknown-policy: allow`） |
|---|---|---|
| `"true"` | 支持 | 保留 |
| `"false"` | 不支持 | 排除 |
| 未声明、空串或其它值 | 未知（UNKNOWN） | 保留 |

> ⚠️ **要排除一个不支持某项能力的实例，必须显式写 `capability.tools: "false"` 或 `capability.vision: "false"`**。缺少该标签的实例按 UNKNOWN 处理，默认 `allow` 策略下仍可能被选中。非 `true` / `false` 的值也按 UNKNOWN 处理，并对同一实例同一键只告警一次。只有 `capability.tools` / `capability.vision` 参与判断；`gpu_type` 等普通业务标签不参与能力判断。

### `vision` 的第二道门槛：适配器传输能力

`capability.vision: "true"` 只表示**实例声明支持图片输入**，不代表网关一定能把它转换为上游协议。即使声明为 `true`，或缺失声明而默认策略放行，实例还必须通过实际生效适配器的图片传输能力（`AdapterCapabilities.supportVisionInput`）检查：

| 适配器 | 图片输入传输 |
|---|---|
| `normal`、`vllm`、`gpustack`、`xinference`、`localai`、`claude`、`nvidia`、`lmstudio`、`llamacpp`、`strata` | 支持 |
| 通过配置创建的通用 OpenAI 兼容适配器 | 支持；但 `ollama-compatible` 类型不支持 |
| `extend` 继承扩展适配器 | 沿用父适配器；覆盖 `capabilities` 不会把父适配器的图片传输能力关掉 |
| `ollama`、`ollama-compatible`、`gemini`、`cohere`、未知或未注册的适配器 | 不支持 |

第二条规则同样适用于规则指定的适配器：`TARGET_ADAPTER` 指定了已注册适配器时，按该适配器的传输能力判断；否则按实例实际解析出的适配器判断。网关无法探测模型本身是否理解图片——适配器能传图、但所选模型不支持视觉时，请在实例上显式写 `capability.vision: "false"`。

### 请求内容如何推断

- 仅对服务类型为 `chat` 的请求推断；embedding / rerank / tts 等服务不受影响。
- OpenAI 兼容的 chat 请求顶层 `tools` 数组非空 ⇒ 需要 `tools`。
- Anthropic 原始请求携带 `tools`、`tool_use` 或 `tool_result` 块（翻译后仍保留工具声明）⇒ 需要 `tools`。
- 归一化后的 `wireMessages` 中，某条消息的 `content` 为数组且包含对象块 `type == "image_url"` ⇒ 需要 `vision`。OpenAI 兼容入口与 Anthropic 入口的图片块都会归一化成这个形状；只看真实图片块，不看模型名或自然语言中是否出现“图片”。
- 没有对应信号 ⇒ 不施加该项能力约束；空的 `tools` 数组、空 `wireMessages` 或非 `chat` 服务都不会触发推断。同时带工具和图片的请求会同时要求两项能力。
- 旧式 `functions` 参数不参与推断。

### 配置

```yaml
jairouter:
  routing:
    capability:
      enabled: true          # 总开关（默认 true）；false 时关闭声明层推断/过滤与能力指标
      unknown-policy: allow  # allow（默认）保留 UNKNOWN；deny 只保留显式声明为 true 的实例
```

- `enabled: true`（默认）+ `unknown-policy: allow`（默认）下，**未配置任何 `capability.tools` 或 `capability.vision` 标签的存量实例全部按 UNKNOWN 保留**；只有运维开始声明标签（或把 `unknown-policy` 设为 `deny`）才会因声明排除实例。`vision` 的适配器传输门槛不在此豁免内：不支持传图的适配器仍会被排除。
- `unknown-policy: deny` 时，对于要求相应能力的请求，实例必须显式声明 `capability.tools: "true"` / `capability.vision: "true"` 才会进入下一关；缺声明或值非法都被排除。
- `enabled: false` 时，`tools` 与 `vision` 都不再做声明层推断和过滤，也不记录能力指标；普通文本与 tools-only 行为回到旧版。但如果请求仍含图片，`vision` 的适配器传输门槛继续生效：不支持图片传输的适配器不会被选中，无候选时仍返回 503，避免把图片发给无法承接的协议。

### 过滤语义与优先级

- 推断出的能力需求是**硬性约束**，与显式标签圈选（`TARGET_TAGS` 规则或 `X-JAiRouter-Tags`）**AND 叠加**：实例必须同时满足显式标签条件和能力条件。
- 能力过滤在普通候选、`auto-model` 候选以及**资源池**候选汇总后执行；因此与纯标签圈选不同，**资源池与 `auto-model` 路由同样受能力约束**。
- 被 `TARGET_INSTANCE` 锁定的实例也要经过能力过滤；若它显式不支持所需能力，会被排除并进入下面的无候选语义。
- `vision` 还要通过上面的适配器传输门槛；同一实例同时因多项能力被排除时只计一次，原因优先级为 `declared_false` > `unknown` > `adapter_unsupported`。每个实际触发排除的“能力 + 原因”仍分别记一次 `excluded` 指标。
- 能力过滤在候选汇总之后、负载均衡选择之前执行，健康/可用性沿用原有过滤逻辑；失败重试与实例重选会**保持同一份能力需求**，不会重选到一个显式不支持该能力的实例。
- 过滤后无可用候选返回 `503 Service Unavailable`，错误消息形如：
  `No available instances supporting required capabilities [tools] for model '<model>' (excluded by capability metadata: <n> [declared_false=<f>, unknown=<u>])`

  有图片请求因适配器传输能力被排除时，消息会追加 `; excluded by adapter transport: <t>`；若排除全部来自传输门槛，则为 `(excluded by adapter transport: <t>)`。错误消息只含计数与能力名，不包含图片 URL、Base64 或请求正文。

### 可观测性

能力路由指标前缀沿用 `monitoring.prefix`（默认 `jairouter`，指标名 `<prefix>_routing_capability_*`）：

| 指标 | 标签 | 含义 |
|---|---|---|
| `<prefix>_routing_capability_requests_total` | `capability`, `outcome`（`applied` / `none`） | 进入选路且命中能力约束（`applied`）或未产生能力需求（`none`）的请求 |
| `<prefix>_routing_capability_excluded_total` | `capability`, `reason`（`declared_false` / `unknown` / `adapter_unsupported`） | 被能力过滤排除的实例数；`adapter_unsupported` 只用于 `vision` 的传输门槛 |
| `<prefix>_routing_capability_no_candidate_total` | `capability` | 因能力过滤后无候选而返回 503 的次数 |

> 默认前缀下指标名形如 `jairouter_routing_capability_requests_total`。其它路由错误保持原有语义；能力过滤独有的空候选响应是上面的 `503`。
