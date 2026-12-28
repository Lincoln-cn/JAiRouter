# 响应缓存

<!-- 版本信息 -->
> **文档版本**: 1.2.0
> **最后更新**: 2026-09-06
> **Git 提交**: -
> **作者**: Lincoln
<!-- /版本信息 -->

## 概述

JAiRouter 从 **v2.9.9** 起提供**响应缓存（response cache）**：将下游 LLM 服务的完整响应按缓存键（cache key）缓存，相同请求再次到达时直接复用缓存结果并**跳过下游调用**，显著降低延迟与成本。**v2.9.10** 扩展了三项能力：流式 SSE 缓存、失效 API（按服务 / 模型 / 全量清除）与缓存键三段式、以及限流提前短路语义优化。

- **默认全关（opt-in）**：`jairouter.response-cache` 默认不启用；开启后不影响任何未命中请求的行为
- **与 v2.9.0 前缀缓存（prefix cache / KV cache）可叠加**：两者定位不同——
  - 前缀缓存：仍调用下游，但复用其 prefill 计算，降低首 token 延迟（TTFT）与 prefill 开销
  - 响应缓存：字节级相同的请求**完全跳过下游**，直接返回缓存内容
- 命中不消耗下游 token 配额；未命中 / cacheSalt 绕过时行为与缓存关闭时完全一致

## 快速启用

```yaml
jairouter:
  response-cache:
    enabled: true        # 是否启用响应缓存（默认 false，opt-in）
    ttl: 1h              # 缓存有效期（默认 1h，对齐 liteLLM）
    max-size: 10000      # 最大缓存条目数（默认 10000）
```

| 配置项 | 默认值 | 说明 |
|--------|--------|------|
| `enabled` | `false` | 总开关；关闭时缓存命中查询短路，但失效/清空操作仍会执行以清理残留条目（#1824） |
| `ttl` | `1h` | 缓存条目有效期（对齐 liteLLM 默认）；须在 `1s`~`7d` 之间，越界时启动告警并回落到 `1h`（#1765） |
| `max-size` | `10000` | 最大缓存条目数，超出后由 Caffeine 按容量淘汰策略自动淘汰 |
| `only-deterministic` | `true` | 仅缓存确定性请求（见下节） |
| `skip-streaming` | `true` | 跳过流式请求；设为 `false` 可启用流式缓存（v2.9.10+） |
| `user-isolation` | `optional` | 租户内 `user` 隔离粒度（v3.10.0+）：`optional` 同租户内按请求体 `user` 隔离（与既往行为一致）；`strict` 必须带 `user` 才缓存（rerank 请求没有 `user` 字段，strict 下恒不缓存）；`off` 忽略 `user` 全部共享。非法值按 `optional` 处理，改动默认值会改变命中面 |

开启即生效，无需重启或额外配置；缓存为**纯增量能力**，未命中请求的转发行为与关闭时一致。

> `user-isolation` 只影响缓存键里的 `user` 段。它不改变租户维度：租户键始终是 API Key ID（缺失时回退客户端 IP），见下文「缓存键与租户隔离」。

## 适用请求

### P0 非流式（v2.9.9）

| 服务 | 可缓存条件 | 说明 |
|------|-----------|------|
| `chat`（非流式） | `temperature` 显式为 `0` **且** `n` 为 `1` 或省略 | 采样确定性、结果可复现；其余参数（messages 等）全部进入缓存键 |
| `embedding` | 天然确定性 | 直接可缓存 |
| `rerank` | 天然确定性 | 直接可缓存 |
| `image` / `TTS` / `STT` | 不缓存 | 二进制 / 非 P0 服务，不参与缓存 |

- `only-deterministic: true`（默认）时，`temperature` 必须**显式**为 `0`。**未指定 `temperature` 的请求不缓存**：OpenAI 兼容协议里缺省值是 `1.0`（随机采样），把它当确定性会让普通请求在 TTL 内一直返回第一次的输出（#723）
- `n` 必须为 `1` 或省略；`n > 1` 的请求不缓存（每次生成结果不同，缓存无意义）

### P1 流式缓存（v2.9.10）

| 服务 | 可缓存条件 | 说明 |
|------|-----------|------|
| `chat`（流式，`stream=true`） | `skip-streaming: false` **且** `temperature` 显式为 `0` **且** `n` 为 `1` 或省略 | 需显式关闭 `skip-streaming` 开启；确定性前提与非流式一致 |

- `skip-streaming: true`（默认）时，流式请求不生成缓存键、不读写缓存
- 流式与非流式缓存键天然分桶、互不干扰

## 缓存键与租户隔离

缓存键采用**三段式**格式（v2.9.10），兼顾可读前缀（支持按前缀失效）与内容防泄露：

```
rc:{serviceType}:{model}:{sha256}
```

- **前两段可读**：`serviceType`（如 `chat`、`embedding`）与 `model`（如 `gpt-4o`）以明文存储，支持失效 API 按前缀精确匹配清除
- **第三段 SHA-256 摘要**：规范化请求体的 SHA-256 哈希，**不含任何明文消息内容**

SHA-256 摘要计算输入：

```
SHA-256(tenantKey | [user?] | serviceType | model | canonicalJson(requestBody))
```

- **租户隔离（tenant isolation）**：`tenantKey` = API Key ID（`apiKeyId`），缺省（无 API Key）时回退客户端 IP（`clientIp`）。不同租户的相同请求键不同、互不共享缓存，防止跨租户数据泄漏
- **user 可选入键**（由 `user-isolation` 决定，v3.10.0+）：chat / embedding 请求携带可选 `user` 时，非空则作为键段参与计算；为空时缓存退化为 API Key（租户）粒度。`user-isolation` 三档：`optional`（默认，即上述行为）/ `strict`（必须带 `user`，否则不写不读；rerank 请求体没有 `user` 字段，strict 下恒不缓存）/ `off`（忽略 `user`，同租户共享）
- **规范化请求体**：字段固定顺序序列化、字符串去空白、嵌套对象字典序、列表保序——键序或空白差异不会产生缓存碎片
- **cacheSalt 绕过位**：chat / embedding 请求在 `options.cacheSalt` 传入非空值时，本次请求**既不读也不写**缓存，直接走下游（用于需要强制新鲜结果的场景）
- **会话语义**：网关无 sessionId 概念，会话历史由客户端全量携带在 `messages` 中——`messages` 完整参与键计算，天然区分不同上下文：
  - 同一会话重复请求（消息完全一致）→ 命中，符合预期
  - 不同会话仅在请求字节级完全相同时命中，确定性请求下不会产生上下文污染
- **通用问候无需特殊处理**：单轮高频问候（你好 / 你能干什么）天然高命中；陈旧由 TTL 与 cacheSalt 控制；语义级复用（你好 vs 嗨 的归一）属后续语义缓存评估范围

## 命中语义

- **响应结构一致**：控制台面 `/api/**` 命中时返回与正常非流式成功响应同构的 `RouterResponse`（`data` 为缓存的下游原始数据），调用方无感；原生面 `/v1/**`（OpenAI / Anthropic 兼容入口）命中时**直接返回下游原始 JSON**，不包 `RouterResponse`
- **命中不产生调用历史**：缓存命中的请求在适配器执行前短路返回（调用历史在下游执行路径记录），因此**不写入调用历史**，仅累加命中指标；需审计命中请求时以 `jairouter_response_cache_hits_total` 为准
- **不消耗下游 token 配额**：命中请求完全跳过下游调用，不产生新的下游用量
- **限流语义**（v2.9.10 更新）：缓存读提前到实例选择（`selectInstance`）之前——缓存查找前**先显式执行服务级限流**（扣一次），命中直接短路返回、跳过实例选择；限流超限 429 **优先于缓存**（硬边界）；未命中仍走完整 `selectInstance`（内部限流跳过，避免双扣）
- **指标**（标签：`service`、`model`）：

| 指标 | 类型 | 说明 |
|------|------|------|
| `jairouter_response_cache_hits_total` | Counter | 缓存命中（cache hit）累计次数 |
| `jairouter_response_cache_misses_total` | Counter | 缓存未命中累计次数 |
| `jairouter_response_cache_hit_ratio` | Gauge | 命中率 0.0~1.0（累积 hit/(hit+miss)） |

## 流式缓存

v2.9.10 支持对 `stream=true` 的 chat 请求进行缓存，需满足以下条件：

- `skip-streaming: false`（显式开启，**默认 `true` 跳过**）
- `only-deterministic: true`（默认）时，`temperature` 必须显式为 `0`，`n` 必须为 `1` 或省略；未指定 `temperature` 视为非确定性，不缓存（#723）

### 存储

流式响应在全流拼接完成后写入缓存，存储值为 transform 后的逐块 SSE data 串列表、`model`、`usage` 与 `finish_reason`，保留原始 SSE 分帧边界。

### 回放

命中时以**裸 SSE 流**逐块回放（`Content-Type: text/event-stream`），末尾追加 `[DONE]` 标记——与正常流式响应形态一致，不使用 `RouterResponse` JSON 包装。

### 分桶

流式（`stream=true`）与非流式（`stream=false`）的缓存键天然分桶，互不干扰——相同消息的流式与非流式请求各自独立缓存。

## 失效 API

v2.9.10 提供显式缓存失效端点：

```
DELETE /api/config/cache/response
```

### 查询参数

| 参数 | 必填 | 说明 |
|------|------|------|
| `serviceType` | 否 | 服务类型（如 `chat`、`embedding`），按服务清除 |
| `model` | 否 | 模型名称（如 `gpt-4o`），与 `serviceType` 组合精确清除 |

- **无参数**：清除全部缓存
- **仅 `serviceType`**：清除该服务类型下的所有缓存
- **`serviceType` + `model`**：精确清除指定服务+模型的缓存
- **无效 `serviceType`**：返回 400

### 键三段式

失效 API 依赖缓存键三段式格式 `rc:{serviceType}:{model}:{sha256}` 的可读前缀，按前缀匹配批量清除。

### RBAC

失效接口需要 `config:cache:write` 权限；状态查询（`GET /api/config/cache/response`，v2.10.2）需要 `config:cache:read`。`ADMIN` 与 `OPERATOR` 角色默认包含这两个权限。

### 示例

```bash
# 清除全部缓存
curl -X DELETE http://localhost:8080/api/config/cache/response

# 按服务类型清除
curl -X DELETE "http://localhost:8080/api/config/cache/response?serviceType=chat"

# 精确清除（服务+模型）
curl -X DELETE "http://localhost:8080/api/config/cache/response?serviceType=chat&model=gpt-4o"
```

## 运行时状态与配置（v2.10.2）

管理端基于以下端点读取缓存状态并做运行时调整（不重启生效）：

```
GET  /api/config/cache/response        # 状态快照
PUT  /api/config/cache/response/config # 运行时部分更新
```

- **GET 状态快照**：返回 `enabled` / `ttlSeconds` / `maxSize` / `size` / `skipStreaming` / `onlyDeterministic` 及启动累计 `hits` / `misses` / `hitRatio`（无数据时为 `null`）；其中 `ttlSeconds` 是**实际生效值**（配置越界时为回落后的 `1h`）；需 `config:cache:read` 权限
- **PUT 运行时配置**：部分更新，仅传需变更字段——`enabled` / `skipStreaming` / `onlyDeterministic` / `ttlSeconds`（范围 1~604800）/ `userIsolation`（`off` / `optional` / `strict`）；任一字段非法时返回 400 `INVALID_REQUEST` 且整次请求不生效（不会部分写入）；`maxSize` 保持只读（Caffeine 构造期固定）
- 运行时改动**重启后还原为 yaml 配置**（不持久化）；持久化配置请修改 `jairouter.response-cache`（见「快速启用」）

## 限制与后续

当前版本边界：

- **分布式**：当前为进程内 Caffeine 缓存，多实例各自独立；共享 / Redis 缓存后续版本支持
- **语义匹配**：精确未命中时可选用 SimHash 近似匹配（见下节「语义缓存」），默认关闭；近似命中会跳过上游调用，因此只在请求被判定为确定性时才启用
- 二进制服务（image / TTS / STT）不参与缓存
- **语义缓存的候选集读取**：判定命中时会把该模型/范围下的候选条目整批取回再逐条比较，条目数接近上限时读延迟与内存开销随之上升；读取形态的改造已排期（[#1708](https://github.com/Lincoln-cn/JAiRouter/issues/1708)）。

## 语义缓存（可选）

精确缓存要求请求体字节级相同。语义缓存在此之上再加一层：精确未命中时，用 SimHash 判断新请求与已缓存的请求是否「换了个说法」。**默认关闭，必须显式设 `jairouter.semantic-cache.enabled: true` 才启用 —— 仅开启精确缓存（`jairouter.response-cache.enabled`）不会连带开启它。**

```yaml
jairouter:
  semantic-cache:
    enabled: true            # 默认 false
    max-entries-per-model: 512
    ttl: PT10M
    max-hamming-distance: 3  # 越小越严；0 等价于要求指纹完全相同
    min-text-length: 8       # 更短的请求不做语义比对（问候语之类）
    allow-non-deterministic: false
```

工作原理：

1. 请求文本归一化（小写、标点折成单空格），切成字符 3-gram，用 SHA-256 取 64 位指纹；
2. 新请求与同模型下每条缓存项比较汉明距离，距离不超过 `max-hamming-distance`、且两边 token 数相差不超过 20% 才算命中；
3. 命中即直接返回缓存响应，**不调用上游**；未命中则照常转发，成功后记录一条语义缓存。写侧使用与读侧同源的原始请求文本参与比对，不受调用历史记录级别或 `maxContentLength` 截断影响。

为什么用 SimHash 而不是向量 embedding：embedding 需要为每个请求再调一次上游，把本该「省一次调用」的收益反向吃掉；SimHash 零外部调用、零依赖，代价是只能认出字面接近的换述（"今天天气怎么样" vs "今天天气如何" 命中，"天气如何" 不命中）。

行为约定：

- **非流式与流式路径均生效**：非流式命中直接回放整块响应；流式命中按缓存值以 SSE 逐帧回放，需要 usage 时按回放规则补帧；
- 默认只在请求被判定为确定性时启用（`temperature` 为 0 或未设置、且未要求 `n > 1`），否则会与采样语义冲突；需要突破时显式设 `allow-non-deterministic: true`；
- 缓存按模型分桶、每模型最多 `max-entries-per-model` 条（超出淘汰最早写入的），过期时间 `ttl` 默认 10 分钟；
- **含图请求旁路语义缓存**：请求只要有 `image_url` 图片块，语义缓存既不查找也不写入；即使同一段文字之前单独缓存过，换图或新增图片都不会近似命中。精确缓存不受此限制，但只有请求键完全一致（含图片内容）才命中；
- 多副本各自独立，与本进程的精确缓存一致。

指标：`jairouter.semantic.cache.hits` / `jairouter.semantic.cache.misses`（见 [监控指标参考](../monitoring/metrics.md)）。

### 命中审计

跨用户命中会写一行审计（cache_cross_tenant_audit），只记元数据：命中的 scope、条目存在了多久、同 scope 下有多少候选。不记命中的正文 —— 正文可能含敏感内容，审计只需要能回答「这个 scope 有没有被别的租户读到」。

审计表由 SemanticCacheAuditCleanupScheduler 每天 04:20 清理 30 天前的记录（与调用历史 02:00、用量数据 03:00 错开，避免三张表同时扫）。

## 相关文档

- [更新日志](../reference/changelog.md)
- [KV缓存](./kv-cache.md)
- [限流配置](./rate-limiting.md)
- [监控指标参考](../monitoring/metrics.md)
