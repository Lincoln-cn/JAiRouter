# 更新日志

<!-- 版本信息 -->

> **文档版本**: 3.12.2
> **最后更新**: 2027-01-01
> **作者**: JAiRouter Team

<!-- /版本信息 -->

本文档记录了 JAiRouter 项目的版本更新历史和重要变更。

## 版本规范

JAiRouter 遵循 [语义化版本](https://semver.org/lang/zh-CN/) 规范：

* **主版本号 (MAJOR)**: 不兼容的 API 变更

* **次版本号 (MINOR)**: 向后兼容的功能新增

* **修订号 (PATCH)**: 向后兼容的问题修正

## 版本历史

### [Unreleased]

#### 新增

- **业务指标分析**（#2159、#2160、#2161）：新增 `/api/monitoring/business-metrics` 的 catalog、summary、时间序列与 breakdown 四个只读端点，统一 `api_call_history` 与 `token_usage` 两类数据源的 11 项业务指标口径；支持按服务器时区分桶、保留期裁剪与 `clamped` 标记、`prev_period`/`prev_year` 环比同比与基线裁剪提示；新增 `monitoring:businessmetrics:read`、`monitoring:businessmetrics:self:read` 两个权限码（总数 82→84），USER 角色只持有本人读码。
- **业务指标控制台页面**（#2161）：新增“运行观测 / 业务指标分析”菜单与 `/monitoring/business-metrics` 页面，提供时间范围、维度筛选、多指标选择、分桶、环比、币种、汇总卡、趋势图、单位成本与分组明细。
- **自定义告警规则**（#2163、#2164、#2165）：新增规则、状态与历史三张表（V33 迁移），支持请求数、错误率、平均延迟、Token 总量与成本五类白名单指标的阈值、窗口、持续时长与冷却；每个评估间隔通过调度锁单副本评估，按 OK/PENDING/FIRING/RESOLVED 状态机迁移并将触发、恢复与重复提醒写入 `alert_rule_history`；新增历史分页查询接口、`jairouter.alert_rule_*` Prometheus 指标与业务事件结构化日志，历史按保留期每日清理；新增 `monitoring:alertrules:read`、`monitoring:alertrules:write` 权限码（总数 84→86）与四类审计事件（枚举 43→47）。
- **告警规则控制台页面**（#2166）：新增“运行观测 / 告警规则”菜单与 `/monitoring/alert-rules` 页面，提供规则列表、新建/编辑抽屉、启停、删除确认与历史抽屉；写操作按 `monitoring:alertrules:write` 权限显示，无写权限时只读。
- **限流拒绝统计**（#2180，v3.13.1 指标可信度）：新增 `rate_limit_rejection` 事件表（V34 迁移）与异步批量写入器 `RejectionEventRecorder`（有界队列、满则丢弃并计数，不阻塞请求），记录数据面 `/v1/**` 的 9 类 429 限流/配额拒绝；新增只读端点 `/api/monitoring/rejection-stats/{summary,timeseries,breakdown}`（单值过滤、服务器时区分桶、保留期裁剪、分组排序分页），新增 `monitoring:rejectionstats:read` 与 `monitoring:rejectionstats:self:read` 权限码（总数 86→88）、配置块 `jairouter.monitoring.rejection-stats.*` 与每日 05:00 的保留期清理。

#### 文档与测试

- 新增中英文业务指标分析文档（`docs/zh/monitoring/business-metrics.md`、`docs/en/monitoring/business-metrics.md`），说明 11 项指标口径、数据来源与保留期、时区分桶、窗口与基线裁剪、对比含义、分页过滤、权限、配置与当前边界，并加入站点导航与监控指南索引（#2162）
- 新增业务指标分析 E2E 与前端菜单/路由计数同步（#2162）；配置键与权限码同步到配置文档与 RBAC 权限矩阵
- 新增中英文自定义告警规则文档（`docs/zh/monitoring/alert-rules.md`、`docs/en/monitoring/alert-rules.md`），说明 5 项白名单指标口径、规则模型与校验、状态机与迁移、评估调度与并发、历史查询与清理、Prometheus 指标与结构化日志、HTTP API、权限审计、配置与当前边界，并接入站点导航与监控指南索引（#2167）
- 新增自定义告警规则 E2E（创建 → 启用 → 评估 → 历史 → 停用）并接入稳定子集（#2167）
- 新增中英文限流拒绝统计文档（`docs/zh/monitoring/rejection-stats.md`、`docs/en/monitoring/rejection-stats.md`），并接入站点导航、监控指南索引、配置文档与 RBAC 权限矩阵；补充限流拒绝统计 E2E 并接入稳定子集（#2180）

#### 修复

- **调用历史统计失败不再静默返回 0**（#2178）：`ApiCallHistoryService.getStatisticsGlobal` 任一段聚合查询抛异常时，接口返回 `503 SERVICE_NOT_AVAILABLE`（`RouterResponse.error("调用历史统计查询失败，请稍后重试")`）并记录带堆栈的错误日志，不再以默认 0 / 空列表冒充「无数据」；`/api/call-history/statistics*` 与 `/dashboard` 共用该语义，受限本人读的 `aggregateInMemory` 路径保持原有行为。
- **价值概览 `backendP95` 口径命名对齐**（#2179）：`/api/monitoring/value-summary` 新增 `backendMaxMs`（每实例最大耗时，毫秒）并保留 `backendP95` 为兼容别名（实际语义一直是最大值，下个主版本移除旧名）；前端价值概览卡片优先读取 `backendMaxMs` 并兼容旧字段。

### [3.12.2] - 2027-01-01 - 前端开发依赖安全维护、脱敏代码清理与文档事实校准

> 本版为 v3.12.1 之后的 PATCH 维护发布，更新前端开发依赖的 overrides 与锁文件以消除审计告警，删除脱敏规则引擎中未使用的统计值类，并隔离限流追踪单测的线程上下文；同时校准中英文监控、追踪、排障与参考文档。无业务运行时行为变更、无破坏性 API 变更、无新增数据库迁移、配置项或权限码。本版只列 v3.12.1 之后的变化，不重复列出 v3.12.1 已发布的修复。

#### 修复与维护

- **前端开发依赖安全告警**：将 `overrides` 中的 `glob` 从 14.0.6 升级到 15.0.20、`minimatch` 从 11.0.10 升级到 11.0.31，并在父依赖允许范围内刷新 `ws`、`parse5`、`semver`。`npm audit` 为 0 告警，`lint:ci`、`type-check`、构建及前端单元测试通过。仅涉及开发依赖与锁文件，不改变运行时依赖或业务代码（#2131）
- **脱敏规则引擎清理**：删除 `OptimizedSanitizationRuleEngine` 中零引用的 `CacheStatistics` 嵌套值类，不改变脱敏匹配或缓存行为（#2132，PR #2133）
- **追踪测试隔离**：`RateLimiterTracingWrapperTest` 在 `@BeforeEach` 与 `@AfterEach` 清理 `TracingContextHolder` 线程上下文，避免限流追踪上下文在用例之间串扰（#2134，PR #2135）

#### 文档与站点

- 依据当前源码与配置校准 40 篇中英文档，覆盖监控告警规则、仪表板、部署与测试，追踪配置、使用与排障，故障排查，安全概览与参考入口：更正默认认证头与 actuator 匿名范围、Prometheus 默认受保护、真实配置键与指标名、模板路径、端口与示例命令，并明确尚未接线的指标与仅回显配置的边界（#2091，PR #2136）
- 中英文 OpenAPI 参考改为当前 dev profile 实际导出（OpenAPI 3.1.0，约 348 个路径），移除旧认证方案与过期端点（#2091，PR #2136）
- 文档审阅新登记的待办已单独入账、未在本补丁修改：监控安装脚本的预置文件路径与端口不一致（#2137）、预置 Grafana 仪表板查询与实际导出指标或桶不一致（#2138）、追踪导出/采样/处理类指标缺少生产写入方及部分追踪配置仅回显（#2139）

#### 升级提示

- 从 v3.12.1 升级无需数据库迁移、配置键或权限码变更；升级容器镜像或应用包即可，客户端兼容性不变。
- 旧版监控与追踪文档中部分配置键、指标名和告警示例并无可消费的实现，请以本版更新后的文档为准；v3.12.1 已发布的内容不在本版重复。

### [3.12.1] - 2026-12-29 - 演练场图片输入与配置保存、预算告警修复

> 本版为 v3.12.0 之后的 PATCH 发布，补齐控制台演练场对话的图片输入，并修复流式参数映射、OpenAI 兼容入口工具调用历史、首次配置保存版本分配、通用入口限流配置校验及成本预算并发告警问题。无破坏性 API 变更、无新增数据库迁移、配置项或权限码；不包含 v3.13 自定义告警/业务指标分析或 v3.14 成本硬上限（#2071）。

#### 新增

- **Playground 对话图片输入**：可点击图片按钮、拖拽或粘贴图片，支持 PNG/JPEG/WebP/GIF 的客户端类型与文件魔数校验、多图预览和移除；第一轮发送与重新生成保留历史图文顺序，纯文本请求形状保持不变（#2112）
- **图片仅驻留会话内存**：浏览器本地存储只保留文本、文件名等元信息，图片 Base64 不写入本地存储；刷新、切换或新建对话后释放原图，历史显示脱敏占位，缺少图片的历史不能发送或重新生成（#2112）
- **请求限制与错误提示**：整个请求体（含 Base64）上限 10 MiB，超限或文件无效时在发送前提示；网关返回的 400、413、503 错误在页面上可见（#2112）

#### 修复

- **演练场流式生成参数生效**：流式 Playground 请求此前直接发送 `maxTokens`、`topP`、`frequencyPenalty`、`presencePenalty` 等驼峰字段，被后端静默忽略；现复用与非流式一致的 `snake_case` 映射，`max_tokens`、`top_p`、`frequency_penalty`、`presence_penalty` 正确透传，对话消息、自定义字段及纯文本请求形状保持不变（#2121）
- **OpenAI 兼容入口工具调用历史**：纯文本或含图的工具调用历史不再丢失消息级 `tool_calls`、`tool_call_id`、`function_call` 等附加字段；无附加字段的普通纯文本请求仍沿用原转发形状（#2116）
- **全新数据库首次保存配置**：当 `config_data` 已有历史版本但版本序列尚未初始化时，首次配置保存不再因版本号冲突报「保存配置版本失败」；版本分配器从已有历史最大值继续并持久化序列，已有序列的 CAS 逻辑不变（#2114）
- **通用入口服务限流配置写入校验**：`PUT /api/config/type/services/{serviceType}` 保存前按运行时一致规则校验合并后的最终 `rateLimit`，非法值返回 400 且不落库、不追加配置版本或审计；写锁内二次校验；Warm Up 算法必须显式提供正数 `warmUpPeriod`。控制台在发出 PUT 前拦截非法配置，并随表单提交 `warmUpPeriod`（#2101）
- **成本预算并发告警去重**：首次告警状态行改为仅原子 INSERT，不再通过 JPA `merge` 用旧快照覆盖并发请求已推进的 `alertedLevel`，避免同一预算窗口重复告警；唯一约束竞争仅在状态行已存在时视为成功，既有 CAS 推进与告警出口不变（#2102）

#### 测试与验证

- **v312 语义缓存 E2E 稳定性**：调整视觉能力语义缓存「写旁路」探针文案，避免与读旁路文本偶然落入默认 SimHash 阈值而误命中旧条目；不修改生产缓存算法或默认阈值（#2119）

#### 文档与站点

- 更新中英文 Web 控制台入门与演练场章节，说明图片输入操作、视觉能力的声明与适配器双重门槛，以及图片存储和隐私边界（#2112）

### [3.12.0] - 2026-12-28 - 多模态图片输入透传与视觉能力路由：v3.12 主题 A 落地

> 本版为 v3.11.2 之后的 MINOR 发布，交付 v3.12 主题 A：多模态图片输入透传、视觉能力声明与适配器传输约束，以及含图请求的缓存和记录保护。无破坏性 API 变更、无新增数据库迁移或权限码、无新控制台页面；不含 Playground 图片输入（另排 v3.12.1，#2112）。

#### 新增

- **多模态图片输入**：OpenAI 兼容入口与 Anthropic Messages 入口支持 `user` 图文混排，按现有图片块格式接收 PNG/JPEG/WebP/GIF 的 Base64 data URL 与仅透传的 `http(s)` 图片地址，保留多图与图文顺序；非法或不支持的图片块返回 400，错误不回显图片原文（#2096、#2097）
- **视觉能力感知路由**：新增 `Capability.VISION`，根据含 `image_url` 的 wire 消息推断；实例通过 `capability.vision` 声明，支持 `tools` 与 `vision` 交集、`unknown-policy` 的 `ALLOW`/`DENY` 语义、声明与适配器传输能力双重门槛、503 可诊断信息及按能力/原因计数的路由指标（#2094）
- **适配器图片传输与出口转换**：适配器能力新增 `supportVisionInput`，按内建矩阵声明是否支持传图；OpenAI 兼容 wire 与 Claude Messages 出口保留图片块顺序和结构（#2093）
- **部署形态文档**：新增单节点部署指南，说明本地态与共享状态多副本的边界，并补充部署文档索引（#2099）

#### 安全与隐私

- 含图请求旁路语义缓存的读取与写入，精确缓存键包含归一化后的图文 wire，图片不同或纯文本与含图请求互不复用；上游请求仍保留原始图片数据（#2095）
- 日志、调用历史、审计、错误响应与异常兜底对 data URL 只记录 MIME 类型与字符数，对远程图片 URL 去除 query、fragment 与 userinfo；每张图片的保守估算为 85 token，结算以上游 usage 为准（#2095）

#### 修复

- 精确与语义缓存命中回放前校验已存储字符串是合法 JSON，非法的历史缓存值不返回客户端，而是按未命中回源并覆盖（#2109，PR #2110）

#### 文档与站点

- **v3.12 能力文档**：补齐能力表、视觉路由三态与排除原因、入口图片限制、缓存与脱敏边界、适配器传输矩阵和单节点部署指南（#2098、#2099）
- **官网与文档站**：新增中英双语推广首页，将文档站迁至 `/docs/` 与 `/docs/en/`，保留旧路径跳转并统一站点地图；文档站与推广页改为在用户同意后加载 GA4 与 AdSense，提供双语隐私政策与 Cookie 设置入口，同时接入无 Cookie 的 Cloudflare Web Analytics 匿名统计

#### 验证与已知边界

- 补齐 v3.11 成本预算报表与能力路由的真实链路 E2E 覆盖（#2090）
- 真实 dev 后端与本地假上游的 E2E 覆盖多图图文保序、声明/传输过滤、`tools` 与 `vision` 交集、`unknown-policy` 两种取值、503 与脱敏、语义缓存旁路和精确缓存隔离；该项已接入 `e2e-smoke` 工作流（#2098）
- 远程图片 URL 只做格式校验并原样透传，不由网关下载；图片 token 的 85 为保守预留值，不是供应商计费承诺；适配器支持矩阵以能力表为准

### [3.11.2] - 2026-12-26 - 未接线配置清理与过期配置文档校准

> 本版为 v3.11.1 之后的 PATCH 发布，仅包含未接线配置清理、相关注释与文档修正，以及过期配置文档的复核；无新增功能、数据库迁移或配置项，运行时行为不变。

#### 修复

- 状态持久化配置只保留运行时实际读取的四个键（`redis.enabled`、`file.enabled`、`file.path`、`recovery.enabled`）：删除未接线的 `StatePersistenceProperties` 绑定类及 Redis 连接/TTL、H2、文件压缩、恢复策略和退坡策略影子键，并同步修正中英文配置文档与说明（#2084）
- 路由监控删除从未被读取的 `jairouter.loadbalancer.routing-monitor.stats-refresh-interval-ms` 配置及 `RoutingMonitorConfig.statsRefreshIntervalMs` 绑定字段；WebSocket 保持连接时初始快照、路由事件实时推送与 30 秒心跳，不新增周期统计推送（#2085）
- 删除未接线的 `PerformanceThresholdConfig` 绑定类：`monitoring.performance.thresholds.*` 没有任何读取方，实际生效的性能阈值仍由 `MonitoringProperties` 的 `monitoring.thresholds.*` 提供（#2086）

#### 文档

- 复核并修正过期的配置文档（#2087）：配置导入清单补全 `pricing.yml`、`tags-header.yml`（32→34 项）；KV 缓存文档改为默认关闭、需显式开启；修正动态配置文档的认证头、登录示例和多余实例字段；修正适配器文档的上游凭据说明。

#### 升级前请留意

- 本次删除的绑定类与配置键都没有运行时读取方，服务行为不变，也不需要数据库迁移。若自定义 YAML 仍保留已删除的持久化键（如 `redis.host`、`h2.enabled`、`file.compress`、`recovery.timeout`、`fallback.*`）、`monitoring.performance.thresholds.*` 或路由监控的 `stats-refresh-interval-ms`，建议一并清理；性能阈值应继续使用实际生效的 `monitoring.thresholds.*`。
- 无需修改调用方 API、权限码或环境变量。升级后可正常使用配置管理、健康检查与成本预算功能。

### [3.11.1] - 2026-12-26 - 成本预算金额精度、事务边界与限流配置保留

> 本版为 v3.11.0 之后的 PATCH 发布，仅包含缺陷修复，无新增数据库迁移或配置项。

#### 修复

- 成本预算与成本报表的金额字段改为十进制 JSON 字符串，控制台从预填、校验、提交到展示全程按字符串处理，避免大额或极小金额经 JavaScript `number` 舍入、变成科学计数法或被静默改写（#2074）
- 服务管理保存限流配置时，关闭总开关不再只提交 `{ enabled: false }`：两次 PUT 仍携带完整参数与界面未展示的字段，只把 `enabled` 置为 `false`，重新开启后不会回到缺省限流参数（#2075）
- 成本预算的创建、更新与删除改为在单个事务内写入预算与提醒状态，唯一约束冲突只在保存时转换为 409；巡检 Gauge 改为事务提交后再清理，避免写入失败或回滚时留下陈旧的提醒状态或误删指标（#2076）

#### 升级前请留意

- 成本预算配置、预算状态与成本报表接口中的金额字段改为十进制 JSON 字符串：成本报表的 `byCurrency[].totalCost`，预算配置的 `limitAmount`，预算状态的 `limitAmount`、`spentAmount`、`remainingAmount`、`utilizationRatio`。读取这些响应的自定义客户端与脚本请按十进制字符串解析，不要先转为浮点数；请求体仍兼容字符串或数字，但新客户端建议发送字符串。内置控制台已同步适配。
- 服务级限流关闭再开启时保留原完整配置；成本预算写操作失败时整体回滚。无需数据库迁移，也无需修改既有配置。

### [3.11.0] - 2026-12-26 - 能力感知路由与成本治理：v3.11 主题 A/B 落地

> 本版为 v3.10.3 之后的 MINOR 发布，交付 v3.11 两个主题：能力感知路由（主题 A）与成本治理（主题 B），并汇总区间内的修复、文档与依赖维护（本节括号内为合并 PR 号）。新增 V32 数据库迁移；两主题默认向后兼容，升级注意事项见文末。

#### 能力感知路由（主题 A）

- 新增 `tools` 能力推断、实例 `capability.tools` 三态解析（`true` / `false` / `UNKNOWN`）与 `jairouter.routing.capability.*` 配置；仅在 chat 请求携带工具声明时要求 `TOOLS`。默认 `enabled: true`、`unknown-policy: allow`，未声明的存量实例不受影响（#2061）
- 选路层在分支、资源池与 `auto-model` 解析后按能力声明过滤候选，无候选时返回明确的 503；新增请求、排除原因与无候选的 Micrometer 指标（#2062）
- 能力需求从首次选路透传到流式/非流式与适配器重选上下文，重选不丢失约束（#2063）
- 补充能力标签配置与运维文档、同步注释（#2064）

#### 成本治理（主题 B）

- 新增 Flyway V32：`cost_budget`、`cost_budget_state` 两表与 `token_usage` 两条索引；实现按范围（`GLOBAL` / `API_KEY`）、自然周期（`DAILY` / `MONTHLY`）与币种（`USD` / `CNY` / `EUR` / `JPY` / `GBP`）的预算模型、精确阈值判定与成本汇总（#2065）
- 新增 `/api/config/quota/budgets` 与 `/api/monitoring/quota/budgets`、60 秒后台巡检、`WARNING`（80%）/ `EXCEEDED`（100%）的阈值 Counter、结构化日志、进程内事件与去重状态；软预算仅告警，不拦截请求（#2066）
- 新增 `GET /api/token-usage/cost-report` 按币种成本报表与控制台成本区块：未定价用量单独统计，受限范围超过 20000 行时置 `truncated`，不跨币种相加或换算（#2067）
- 控制台配额配置页新增成本预算管理与预算状态区（新建、编辑、启停、删除及实时已用/剩余/利用率/级别展示），沿用既有配额读写权限（#2068）
- 修复已删除 API Key 的预算：保持原绑定的预算仍可修改其它字段；巡检跳过缺失的 Key、不告警也不保留 Gauge；新建或改绑到不存在的 API Key 返回 400（#2070）
- 新增中英双语「成本预算」文档，补充成本报表与 API 文档、同步 Javadoc 口径，并记录成本硬上限等后续评估事项（#2072）

#### 修复

- JWT 清理结果按后端真实字段展示（`removedTokens`、`removedBlacklistEntries`、`durationMs` 等）；`success=false` 时显示错误而非成功提示（#2046）
- 保存服务级限流时保留客户端 IP 开关与界面未展示的扩展字段，避免第二次 PUT 覆盖（#2047）

#### 文档与依赖

- 校准路线图过期事实（技术栈、存储、语义缓存、发布周期）并标注 v3.11 主题（#2051）
- 前端依赖 `postcss-selector-parser` 由 7.1.6 升级到 7.2.1（#2033）
- `jjwt-impl` 的 JWE 解压告警经代码取证为不可达（上游暂无修复版本）：在 OSV 基线登记风险接受，并新增压缩 JWE 拒绝回归测试（#2049）

#### 升级前请留意

- 本版包含 Flyway V32（H2 与 PostgreSQL 各一份）：新增 `cost_budget`、`cost_budget_state` 两表，并在既有 `token_usage` 上新增 `idx_token_usage_api_key_occurred`、`idx_token_usage_currency_occurred` 两索引。PostgreSQL 存量部署若表较大，建议在维护窗口先按迁移内注释用 `CREATE INDEX CONCURRENTLY IF NOT EXISTS` 预建同定义索引再执行迁移，否则普通 `CREATE INDEX` 期间会阻塞写入；两张新表无此问题。
- 能力感知路由默认启用（`jairouter.routing.capability.enabled: true`）且 `unknown-policy: allow`：未声明 `capability.tools` 的存量实例按 `UNKNOWN` 保留，默认选路行为不变；将实例标为 `capability.tools: "false"` 或将 `unknown-policy` 设为 `deny` 后，带工具声明的请求将不再匹配相应实例。完整语义见[路由规则配置](../configuration/routing-rules.md)。
- 成本预算为软预算，仅提供状态、指标、结构化日志与进程内事件，不拒绝请求。用量记账是异步 best-effort；阈值信号与巡检 Gauge 最多滞后约一个巡检周期（60 秒加执行时间），状态接口读时实时计算。未定价用量不计入预算金额；成本硬上限不在本版范围。
- 绑定已删除 API Key 的 `API_KEY` 预算仍可改限额或删除，但不再参与巡检告警，也不再出现在 Gauge 中；新建或改绑到不存在的 API Key 返回 400。控制台可按需清理。
- `jjwt-impl` JWE 解压告警（`GHSA-j78m-9g88-c867` / `CVE-2026-142242`）上游暂无修复版本；本版经代码取证不涉及 JWE 解密，登记为不可达并补 JWE 拒绝回归测试。若后续引入 JWE 解密须重新评估。

### [3.10.3] - 2026-12-23 - 第 20–32 轮审计修复：可观测性真实读数、追踪导出与路由边界

> 汇总 v3.10.2 之后合并的审计修复、文档校准与依赖安全修复（本节括号内为合并 PR 号）。不涉及数据库结构变更；一处占位端点下线与若干行为口径修正见「升级前请留意」。

#### 并发、限流与路由规则

- cluster 降级路径叠加全站并发上限（#1956）；单主体上限关闭时保留全站并发闸门（#1964）；集群并发名额申请加显式超时并降级本地（#2000）
- 服务级限流配置增加校验，拦截非法覆盖（#2031）
- 安全正则校验识别 `COMMENTS` 模式组后注释隐藏的量词（#1965）、命名反向引用，并放行合法组前缀（#1961）；全局正则编译缓存设置上限（#1971）
- `WEIGHT` 条件修正 `MIN_VALUE` 种子导致恒命中（#1969）；自研比例采样修正实际采样率与确定性，并保留非标准 traceId 的确定性兜底（#1967）
- 采样率配置拦截 NaN 等非有限值（#1998）

#### 流式、缓存与消息通路

- 显式携带 `stream_options.include_usage` 时按原值转发给 OpenAI 兼容上游，并按真实回传用量校验（#2034）
- 非流式语义缓存写侧改用与读侧同源的原始请求文本，不再受调用历史记录级别或 `maxContentLength` 截断影响（#2035）
- WebSocket 监控鉴权拦截器恒注册：关闭 JWT 时对 JWT bearer 握手 fail-closed（401），API Key 分支仍校验 Key 效力与分支读权限（#1992）
- 健康状态先落库再通知，并跳过无订阅者快照（#1999）
- 配置版本信息列表接口脱敏敏感请求头（#2030）

#### 可观测性真实读数与追踪

- 审计日志容量检查接入真实表占用测量（#2016）
- Redis 内存用量指标读取真实 `INFO memory`（#2017）；JWT 持久化健康检查读取真实 `INFO clients/memory`（#2018）
- JWT 黑名单清理统计真实 Redis 删除数并停止掩盖失败（#2025）
- 模型调用趋势、追踪操作列表与追踪中的限流剩余容量改为读取真实数据（#2024、#1988、#2026）
- 指标实例缓存接入 `MetricsMemoryManager` LRU（#2020）；接通指标重试队列并缓存监控聚合读端点（#2019）
- 下线追踪占位导出端点，统一文档指向 `POST /api/tracing/query/export`（#2021）；前端追踪搜索导出改为下载后端返回的内容（#1973）

#### 追踪查询、事件历史与清理

- 追踪搜索时间范围按毫秒时间戳下发（#1975）；最近追踪分页保持列表口径（#1977）；搜索结果排除追踪接口自身链路（#1979）
- 追踪导出沿用搜索筛选并包含异常保留链路（#1985）；操作列表从真实追踪聚合，不再返回占位常量（#1988）；清理接口校验保留时长并返回 400（#1989）
- 链路缓存回退排序前复制只读列表（#1982）；异常链路遍历前持锁复制快照（#1983）
- 熔断与路由事件记录器的环形缓冲回正历史顺序并取最新窗口（#1959）；记录器复用配置夹取后的历史窗口（#1957）
- 退场从未接线的错误处理、性能跟踪、JWT 持久化指标与清理指标服务（#2003、#2002）；清理已确认零引用的遗留方法与整类（#2001）

#### 文档校准

- 修正过时校验规则与存储文档并记录人工评审（#2005）；按实现重写熔断器文档（#2006）
- 校准全局限流口径：本地模式按 `scope` 分桶（默认 `service`，每个服务类型各自一份上限），分布式模式各副本共享同一个 Redis 键（#2032）

#### 依赖安全

- Spring Boot 从 4.1.2 升级到 4.1.4（同 4.1 补丁线，解析到 Spring Framework 7.0.12、Spring Security 7.1.4），修复 CVE-2026-59414（#2038）
- 前端 axios 从 1.20.0 升级到 1.23.0，修复 CVE-2026-139876；锁文件移除不再使用的 `proxy-from-env` 传递依赖（#2038）

#### 升级前请留意

- `GET /api/tracing/actuator/export` 占位端点已下线；导出请使用 `POST /api/tracing/query/export`，通过 JSON 请求体指定 `startTime`、`endTime`、`format`、`maxRecords` 及可选筛选条件，导出文本位于响应 `data.data`。
- 关闭 JWT 时，携带 JWT bearer 子协议的 WebSocket 握手现在返回 401；API Key 分支不受影响，默认 JWT 开启行为不变。
- 安全正则校验覆盖更多写法（`COMMENTS` 模式注释中的量词、命名反向引用等），更多不安全或非法 `REGEX` 配置会被拒绝或跳过；`WEIGHT` 条件修正 `MIN_VALUE` 种子后，命中结果可能与之前不同；采样率只接受 `[0, 1]` 内的有限数值。
- 集群并发名额申请增加显式超时并降级本地；集群降级路径与单主体上限关闭时均保留全站并发闸门；非法的服务级限流覆盖会被拦截。
- 显式携带 `stream_options.include_usage` 的流式请求现在会透传给上游，并使用上游真实回传的用量；非流式语义缓存在调用历史关闭或被截断时也可按原始请求正确写入与命中；监控聚合读端点接入缓存，读数可能略有滞后。
- Spring Boot 升级到 4.1.4、前端 axios 升级到 1.23.0 以包含两项依赖安全修复；本仓未使用受 Spring Boot 4.1.4 的 gRPC reflection 默认值变化影响的服务端能力。

### [3.10.2] - 2026-12-17 - 第 10–21 轮审计修复：启动并发、流式与导出边界、规则安全与发布守卫

> 汇总 v3.10.1 之后合并的审计修复、依赖升级与控制台/文档校准（本节括号内为合并 PR 号）。无破坏性变更；真实双副本并发、PostgreSQL 迁移与前端构建验证结论见当轮审计记录。

#### 成本、统计与配额

- 价格写入：空白归一、币种白名单（USD/CNY/EUR/JPY/GBP，留空按 USD）、并发撞唯一键重查（#1838）
- 价格写入与删除先失效缓存再落库（#1833）；查价失败不再把「无价格」缓存 60 秒（#1834）
- 价格页只采纳最后一次查询响应（#1836）；筛选/分页写入 URL、支持回车、前端切片（#1804）
- 受限（self scope）用量统计把 owner 过滤下推到 SQL 并按页读取，服务端上限 20000 行（#1828）
- 受限统计的周/月键补零并跳过 `NULL` 行；未知负载均衡策略不再静默回退随机（#1839）
- LB 选择计数的实例标签逐实例拆分（#1835）；配额预留锁改固定 256 条带，避免按 API Key 无限累积（#1939）

#### 认证、规则与启动并发

- JWT 解码改走 base64url + UTF-8，兼容纯 ASCII 旧令牌与含中文 claim（#1827）
- 401 只清理本次请求实际发出的令牌，避免多标签页互相踢下线（#1826）
- 定制角色的普通撤销码不再被无条件回收（#1832）；校验链同时校验 hash 维度黑名单（#1879）
- 初始管理员口令来源判定与启动门闩同口径（#1889）
- 路由规则 REGEX 条件统一走 `SafeRegexValidator` 校验与编译，不安全或非法模式返回 400 或热路径跳过（#1934）
- 批量优先级接口对 null 元素与无法解析的 priority 返回 400，不再部分更新（#1936）
- 安全正则校验拦截顶层连续可变量词与嵌套交替 ReDoS（#1950）
- 多副本首次启动时角色权限种子按幂等写入（#1942）、JWT 账户唯一键冲突容忍（#1947）、配置与服务配置经 CAS 收敛（#1952）

#### 缓存、配置、流式与路由

- 标签头配置字段加 `volatile` 发布（#1829）、以内容变化判定跨副本更新（#1830）、补跨副本事件链测试（#1831）
- 标签头配置边界收紧、缓存失效与模型键转义（#1842）
- 运行时配置校验失败不再部分写入（#1901）；热改字段加 `volatile` 可见性（#1903）
- 限流配置加字段白名单与类型校验，防止坏配置落库（#1905）
- 语义缓存 scope 改用可逆转义，避免 `|` 与 `/` 归一后撞桶（#1917）
- Claude/Cohere 流内 error 与 Anthropic 原生体验对齐：输出协议错误帧并终止，不再补成功结束帧（#1878）
- 流式缓存回放按请求 `include_usage` 补 usage 帧，并把该字段纳入缓存键（#1924）
- 重选携带路由上下文与服务级限流已获取标志、半开探针分离、粘性环改快照（#1880、#1887）
- 资源池策略名缺失时回退到服务类型负载均衡器（#1825）
- 追踪包装器统计映射改并发安全并限制客户端 IP 键数（#1922）

#### 长稳、线程模型与运维文档

- 过期清理改分片删除并设单轮上限（#1898）；清理去外层事务并迁入阻塞池（#1892）
- 遗留阻塞型定时任务迁入独立调度池（#1894）；剩余阻塞型定时任务与集群事件回调隔离（#1896）
- 清理分片、调度锁租约续期、限流器状态持久化移除与审计配置清理（#1882）
- 配置版本元数据与历史改线程安全集合（#1919）
- 性能统计趋势计算（#1907）、追踪链路回退读取（#1909）、集群状态成员查询（#1911）、熔断器管理查询（#1913）移出事件循环线程
- 发布清单纳入版本守卫，补 `[Unreleased]` 与「tag ≠ Release」说明（#1841）；发布正文 PR 列表与计数自检并修正 v3.10.1 正文（#1837）
- 快闸允许「计划支持」段为空或缺失（#1802）；多副本 API Key 收敛口径改为 60 秒整表刷新（#1803）
- 环境变量文档口径与失效引用修正（#1890）；按代码重写监控指标参考（#1925）
- 按代码现状更新数据库迁移文档（#1940）；修正应用侧迁移 `lock_timeout` 配置说明（#1948）；按条校验索引迁移并发预建指引（#1949）

#### 控制台、查询边界与依赖

- 缓存管理/路由页区分加载失败与空态并给重试（#1840）；异常摘要加载失败显示错误占位（#1885）
- 审计、黑名单、访问热度页与治理链面板修复（#1881）
- 分页、`limit` 与偏移边界收敛，偏移溢出修复（#1927）
- 追踪导出时间范围缺省时按开放边界处理（#1931）
- 导出链路 CSV/JSON 转义与公式前缀防护，覆盖追踪、熔断事件与路由事件导出（#1932）
- 开发依赖 Vite 由 8.3.5 升级到 8.4.4（#1937）

#### 升级前请留意

- 价格写币种只接受白名单；CSV 导出对以 `=`、`+`、`-`、`@` 等开头的单元格前置单引号，机器消费请按 CSV 转义规则解析。
- 规则 REGEX 写入会拒绝非法或不安全模式；流式错误统一输出协议错误帧并终止，不再补成功结束帧；缓存回放只在请求要求时补 usage 帧。
- 分页/limit 越界值改为夹取或回落而非 500；运行时配置校验失败不再部分生效；语义缓存 scope 转义使旧的 `|`/`/` 冲突桶不再复用。

### [3.10.1] - 2026-12-13 - 第 9 轮审计修复：成本口径、缓存失效与路由准入

> 修复 2026-12-13 第 9 轮审计发现的 26 条问题（P2/P3 已全部落 issue 并闭环；#1739 按 B 档位声明边界）。无破坏性变更。

#### 成本与业务指标

- 价格表写入语义对齐：币种统一为大写、按单侧条件筛选不再退回全量、留空生效时间按「立即生效」处理（#1757、#1763、#1775）(#1784)
- 受限统计视图（仅 `monitoring:tokenusage:self:read`）补齐 `byCostCurrency`，与全局视图同口径（#1755）(#1785)
- 成本感知负载均衡改为按 token 加权成本比较，加 5% 最低价容忍带；无价实例并入兜底、多币种候选不做折算（#1756、#1758）(#1786)
- 价格页单价按每百万 token 的 8 位小数展示，「已生效档位」口径与列表一致，表格与空态不再同屏（#1778）(#1798)
- 价格页读失败显示错误并可重试，写失败不再静默（#1769）(#1774)

#### 负载均衡

- 策略名收敛到 `LoadBalancerManager` 单一权威清单，`weighted-random` 作为别名、大小写不敏感（#1766）(#1795)
- 成本感知选择按实际生效策略记指标，并单列「成本感知委托」事件（#1768）(#1790)

#### 缓存与租户隔离

- 「按模型失效」不再退化为清空全部缓存（P1，逐服务类型删除模型前缀）(#1773)
- 缓存 TTL 越界时回落 1 小时，状态快照回显生效值（#1765）(#1793)
- 缓存页区分「加载失败」与「未就绪」，服务类型与统计口径收敛（#1769、#1783）(#1791)
- 语义缓存状态读取补 `config:cache:read` 权限规则（#1779）(#1787)

#### 路由与安全

- 标签头拒绝剥前缀后撞上 `provider`/`model` 内部维度的请求级键（#1760）(#1794)
- 标签头总闸改为单次提交，关闭前二次确认（#1781）(#1797)
- 标签头配置落库（独立存储键）并跨副本同步；GET 返回 `source` 标明持久值/默认值（#1776）(#1799)
- 标签头保存提示改为「运行时配置」表述（#1770）(#1782)
- 控制台配置端点的权限规则补齐语义测试（#1767）(#1796)

#### 前端与守卫

- 空权限不再放行、多标签页令牌同步与单飞刷新（#1780）(#1789)
- 缓存键黄金键与样式入口守卫扩面（#1762、#1771）(#1788)
- 关闭 Element Plus 按需样式注入，开发服务器不再因整页重载丢状态 (#1754)

#### 文档

- 成本与缓存文档对齐实现口径（#1759、#1761、#1764、#1772）(#1792)
- 能力匹配边界写入路线图与路由规则（#1739）(#1800)

### [3.10.0] - 2026-12-13 - 成本归属闭环、能力匹配负载均衡与租户/路由隔离

#### 成本与业务指标分析

- 新增模型价格表（迁移 V28）：`model_pricing` 按 `provider + modelName + effectiveFrom` 存每百万 token 单价，`ModelPricingService` 提供带缓存的查价入口（#1725）
- 用量写入时按「当时的价」算定成本（迁移 V29 给 `token_usage` 增 `cost_amount` / `cost_currency`）：历史记录不随改价回溯（#1726）
- 用量统计增加按币种的成本汇总（`byCostCurrency`），前端用量页展示成本卡片（#1727、#1733）
- 支持通过 `jairouter.cost.pricing.models` 在启动时导入价格：条目非法或单条失败只跳过该条，不阻断启动（#1728）
- Token 用量页补齐 API Key / 调用方 / 上游三个维度（#1738）
- 控制台新增模型价格管理页（`/config/pricing`）：列表、新增、删除，单价按「每百万 token」录入

#### 负载均衡

- 新增 `cost-aware` 成本感知策略：按输入/输出单价折算的成本在可用实例中择优（#1729）
- 控制台策略清单与筛选项同步展示该策略

#### 缓存与租户隔离

- 响应缓存新增 `jairouter.response-cache.user-isolation`（`off` / `optional` / `strict`，默认 `optional` 与旧行为等价）：`strict` 下缺少用户信息即拒绝缓存，修复共享档位下跨用户串响应（#1730）
- 语义缓存候选读取改为「元数据与正文分离」，命中后按 id 取正文，降低大响应体的重复读取成本（#1708）
- 实例与模型配置变更时失效响应缓存（#1654）

#### 路由与安全

- 请求级标签头增加准入开关与命名空间隔离：客户端标签仅接受 `x-` 前缀，未声明前缀不参与路由；控制台可读写该配置（#1734）
- 全站并发上限超限返回 429，并按拒绝来源区分提示文案（#1654、#1717）
- 限流存储故障增加 fail-closed 开关，默认维持 fail-open（#1653）
- IP 黑名单判定缓存 TTL 可配置（#1653）
- 数据脱敏排除面按「精确 + 分隔符边界」判定（#1716）
- 新增权限码 `config:routing:read|write`、`config:pricing:read|write`，并同步角色模板与 URL 规则（100 条）

#### 适配器

- 新增 Cohere v2 适配器（`/v2/chat`，流式与非流式），统一错误映射（#1731）

#### 可维护性与配置诚实性

- 审计保留天数收敛为单一定义，单源守卫识别宽松写法（#1721）
- 阻塞型定时任务改用独立调度池，避免长任务互相饿死（#1722）
- 删除 JWT 持久化监控下两处无读取方的配置键（#1715）
- 管理控制台可关闭：关闭时 `/admin` 返回 404（#1653）
- 文档配置示例与真实键对齐，补齐中文缺失的三节（#1701、#1713）

#### CI

- 文档版本管理回写 master 增加并发组与推送重试，避免竞态红（#1743）
- sitemap 工作流不再把推送失败吞成绿色（#1744）

#### 升级提示

- 新增迁移 **V28**（`model_pricing`）与 **V29**（`token_usage.cost_amount` / `cost_currency`），均为增量、向后兼容，**无需** `flyway repair`
- 成本能力默认处于「未配置」状态：不配置价格时用量成本为 NULL，这类请求不计入按币种成本汇总（#1726）
- `cost-aware` 策略需在负载均衡配置中显式启用；`user-isolation` 默认为 `optional`（与旧行为等价），`strict` 要求请求携带 `user` 才缓存
- Cohere 适配器需配置 `api-key` 与实例后方可使用

### [3.9.4] - 2026-12-11 - 七轮审计缺陷修复、配置单源与依赖升级

#### 安全与认证

- 客户端 IP 解析统一到 `jairouter.security.client-ip.trusted-proxies`（唯一生效键）：此前三套键名并存、只有限流一处生效，登录防爆破与审计看到的 `remoteAddr` 是反代地址（#1607）；`legacy` 传递令牌不再无条件注入，必须来自受信代理
- 生产与 staging 启动门闩：新增**配置的 API Key 强度**检查，长度不足 24 字符或含示例词的密钥在生产/预发直接拒绝启动（逃生舱 `JAIRouter_ALLOW_WEAK_CONFIGURED_API_KEYS`，只放行这一项）；`staging` 与 `prod` 同等判定（#1484、#1487）
- `legacy` 配置树与 `jairouter.security.enabled=false` 的组合在 prod/staging 拒绝启动：该组合会让全部主面端点匿名可达；dev/test/default 放行，可在 `security-base.yml` 设 `enabled: true` 恢复（#1655）
- JWT 增加 `aud` 校验，未声明 audience 的客户端可用 `jwt.audience` 留空放行（#1562）；WebSocket 握手不再匿名放行，复用同一套鉴权链（#1541、#1559）
- 黑名单在 Redis 不可用时改为 fail-closed（`jwt.blacklist-fail-closed-when-unavailable`），不再静默降级为「黑名单失效但请求照放」（#1547）
- 登录防爆破按真实客户端 IP 计数并新增「不可信代理解析」告警；修复失败计数过期不生效（#1526）
- SSRF 防护对私网/环回地址硬拒绝、解析后再校验（DNS 重绑定）；WebSocket 握手接入鉴权（#1610、#1617）
- `/actuator/prometheus` 默认需认证（`jairouter.security.prometheus-public: false`）：此前被 springdoc 生成的空 `SecurityRequirement{}` 误放行；依赖匿名抓取的部署需显式打开（#1687）
- 新增 `OpenApiSecurityCustomizer` 清理 springdoc 空安全需求，`/v3/api-docs` 不再因空白 BasicAuth 需求全部 401（#1684）
- 脱敏失败统一走中央异常处理器（`数据处理失败` + 错误码），修复「错误体拼好却未使用」；流式脱敏修复取消后缓冲区未释放的泄漏

#### 配置与启动

- YAML 种子不再覆盖管理面写入的 API Key：按墓碑/软删除语义比较，重启后已吊销的密钥不会复活（#1656）
- 配置单源清理：删除重复键 36 处（#1639、#1664），删除 `jairouter.security.legacy-enabled` 与死配置树；新增配置重复键门闩
- 启动阶段改为异步分层初始化，健康检查不再被 15 秒串行加载阻塞（#1671）；每层失败独立报告
- 熔断/限流配置初始化合并为一次，修复限流规则重复加载与 `POST /refresh` 不生效（#1680）
- 显式配置调度器关闭等待（`scheduler.shutdown.await-termination-seconds`），避免关停时任务被静默丢弃（#1681）
- 默认 `@Async` 执行器改为有界队列（core 8 / max 16 / queue 1000 / CallerRuns 兜底），不再用无界 `SimpleAsyncTaskExecutor` 每请求起线程（#1697）

#### 路由、适配器与流式

- 负载均衡的 `active` 计数修复：请求结束与失败路径一致释放，不再把已结束请求算作活跃（#1698、#1696）
- 流式错误改为客户端可读的错误帧（OpenAI `data: {"error":…}` / Anthropic `event: error`），不再只打日志后静默断流
- 请求体缓存过滤器只对需要重试的路径缓存，固定长度请求体不再复制整份字节
- 适配器代码片段（curl）在模型名含反斜杠时正确转义；Base64 图片保留
- 删除 `EnterpriseRetryPolicy` 死代码与 `RetryPolicy.withRetry`（零调用方，#1695）

#### 计费、配额与缓存

- 配额只在日窗口重置，请求配额不再跨窗口清零；历史补记按窗口归属（#1667）
- 缓存命中不再跳过配额：预留 0 token 检查限流与额度，超限按配额拒绝
- API Key 轮换改为原子生成（数据库生成主键、唯一冲突即重试），并发轮换不再产生两个新密钥（#1668）
- 响应缓存配置刷新/回滚时失效缓存（`ResponseCacheConfigRefreshInvalidator`，#1689）
- 文件状态存储改为原子写（tmp + 替换），损坏文件显式抛 `IllegalStateException` 而非静默丢状态（#1686）
- 删除 `@Transactional` 标注的 `Mono` 返回方法（事务从未生效，且误导调用方，#1676）

#### 审计与运维

- 审计异步队列拒绝时记录 `RejectedExecutionException` 并打点，不再静默丢事件（#1672）
- 审计日志清理加分布式锁（`taskLock.tryAcquire("audit.cleanup", …)`），多副本不再同时全表清理（#1690）
- 旧日志归档改为单写者 + 分页读取，避免并发归档重复写同一文件（#1694）
- 配置清理按批提交（每批 200 行），大表清理不再一次拉全量（#1693）
- 服务配置更新改为行锁读改写，修复并发更新字段互覆盖（#1670）
- 数据范围声明「无码即拒」：`dataScope` 未声明时不放行（#1683）
- 恢复 V20 迁移为 v3.9.3 已发布内容，并新增迁移文件不可变性守卫（#1700）

#### 前端控制台

- 统一 401 处理：会话过期后全局登出并跳登录，不再只弹 toast（#1540）
- 修复强制刷新后会话恢复、「记住我」失效
- 删除无格式 JSON 渲染器与重复的监控快照逻辑

#### 依赖与构建

- 前端 `minimatch` 从 11.0.8 升到 11.0.10，关闭 Dependabot 告警（#1691）

#### 升级注意

- **V20 迁移**：3.9.3 **不需要**修复；**≤3.9.2 直升 3.9.4 会因校验和不一致启动失败**，升级前需 `flyway repair`（或加 `--jairouter.migration.repair-on-start=true`），详见部署文档「从 3.9.x 升级」
- **新启动门闩**：生产/预发缺强 `JWT_SECRET` / `INITIAL_ADMIN_PASSWORD`、配置的 API Key 过弱、或 `legacy` + `security.enabled=false` 组合，都会直接拒绝启动；staging 与 prod 等同
- **Prometheus 默认需认证**：匿名抓取的部署需设 `jairouter.security.prometheus-public: true`
- **K8s 部署清单镜像标签**：`deploy/k8s/base/deployment.yaml` 与 `deploy/k8s/migrate/migration-job.yaml` 需手工改成 `3.9.4`（发布脚本不覆盖这两处）
- **k8s 的 `JWT_PERSISTENCE_*` 环境变量自本版起真正生效**：显式设 `JWT_PERSISTENCE_ENABLED=true` 才会使用数据库存储，未设时回落到文件存储
- **V27 索引**：PostgreSQL 大表（千万行级）建议先手工 `CREATE INDEX CONCURRENTLY` 再启动，避免启动期长锁；H2 无此问题
- **删除的配置树**：`jairouter.security.audit.*` 下的 7 个子块、`jairouter.security.performance.*` 整棵、`jairouter.security.legacy-enabled` 均已删除；仍写在 yml 里不会再被绑定

#### 完整说明

逐条变更见 [更新日志](https://github.com/Lincoln-cn/JAiRouter/blob/master/docs/zh/reference/changelog.md)。

### [3.9.3] - 2026-12-05 - 五域审计缺陷修复批次

#### 协议与上游错误语义

- 上游返回 200 但响应体不是合法 JSON（HTML 错误页、网关拦截页）时，改为 **502 + `UPSTREAM_RESPONSE_INVALID`** 快速失败，不再按实例故障重试；该失败不计入实例熔断，避免把「配置写错」放大成全站 503。持续出现格式错误的单个实例由新增的全局对比（`jairouter.router.upstream-format-detection.*`）摘除 300 秒，只有显著高于次高实例才摘，各实例接近时只告警
- 可逆脱敏的数据库访问移出事件循环：流式响应在开流前预取一次映射，逐分片只做内存替换（#1347）
- `/admin/**` 静态资源回退校验点段，并限制在 `static/admin` 子树内（#1348）
- 兜底异常分支改用固定文案，不再把内部异常信息回显给客户端（#1352）
- token 用量按实际服务类型落库并兼容大小写（#1369）

#### 计费、用量与配额

- 缓存命中回放时为 OpenAI 兼容客户端补发 usage 帧（`stream_options.include_usage`），缓存命中不再拿不到 token 统计（#1385）
- `estimated` 标记全链贯通（DTO / 实体 / 迁移 V24），前端可区分估算值与上游实际值（#1386）
- 取消与失败统一按「已交付给客户端的实际产出」结算：流式在错误或取消时按已转发分片结算，产出为 0 则整笔撤销（#1387）
- 配额周窗口改用 ISO 周（此前 `WeekFields.of(Locale.CHINA)` 是周日起算，跨年周归属错误）（#1389）
- 工具调用与图片按真实 token 估算，不再只数字符（#1390）

#### 配置写入与版本

- 熔断、负载均衡、限流配置的 PUT 真正持久化并广播（#1363、#1366）
- 实例级与服务级配置写入分配版本号并校验阈值（#1364、#1365）
- 配置版本写入串行化：按 key 加锁 + 独立事务，`is_latest` 恒为一行；版本号倒挂时按「大者胜」收敛（#1377）
- 监控开关补 `jairouter.` 前缀（#1378）
- 配置写路径原子化：失败不留半写状态，校验统一（#1373–#1376）

#### 限流与熔断

- 全局限流接入主请求链路（此前只在管理接口生效）（#1368）
- 熔断阈值随配置热更新，自适应评估在集群内排他（#1362、#1367）；阈值经共享存储跨副本收敛（#1409）
- 限流与熔断的六条卫生问题：软故障计数、无效字段只告警一次、线程池关闭、多订阅、重置清缓存、滑动窗口时钟（#1379–#1384）

#### 审计与可观测

- 账号与权限管理操作写入安全审计事件（#1370）
- JWT 清理耗时、审计与告警失败升级为 warn、过滤器认证失败与缺令牌补审计、PII 失败审计、IP 黑名单拦截审计（#1391–#1396）
- 补齐 Reactor 上下文传播，异步审计的 trace_id 不再为空（#1392）
- 仪表盘读点对齐注册名并补埋点：活跃 API Key 数、在途请求数、5 分钟活跃主体数（#1371、#1404）
- 删除从未被递增的基础计数器；脱敏与安全违规的已知 tag 组合改为启动即预注册 0 值序列（#1405、#1407、#1430）
- 诊断输出不再直写 stdout/stderr（#1432）；删除无引用的私有方法（#1431）
- 审计相关的四类缺口：保留期等级配置支持大小写不敏感（#1428）、清理方法名与实际范围对齐（#1429）、存储上限估算为硬编码时不再触发紧急清理（#1346）、按风险等级清理不再串用保留期（#1345）

#### 调用历史与缓存

- 摘要列不再落正文明文：METADATA_ONLY 留空、FULL 记占位（#1397）；SUMMARY 模式先脱敏再截断（#1414）
- 语义缓存命中比较采样参数，不同 `max_tokens` 不再复用同一缓存（#1350）；旧版键不再命中（#1372）

#### 其他

- IP 黑名单接入请求拦截（默认关闭）（#1342）
- 配置写操作记录改动前后值（#1343）
- 配置写操作支持通过请求头携带变更原因（#1433）

#### 升级注意

- **上游格式错误的语义有变**：客户端会收到 502 与错误码 `UPSTREAM_RESPONSE_INVALID`（此前是 500 且会重试 3 次），重试最多 1 次。若要关闭「持续格式错误的实例被摘除」，设 `jairouter.router.upstream-format-detection.enabled=false`；快速失败与 502 语义不受该开关影响
- 新增迁移 **V24**（`token_usage.estimated`）与 **V25**（审计事件类型约束放开 `IP_BLACKLIST_BLOCKED`）
- 脱敏与安全违规的 0 值序列在启动时预注册；新增告警类型时需要同步 `SecurityMetrics#preRegisterKnownZeroSeries`

#### 完整说明

逐条变更见 [更新日志](https://github.com/Lincoln-cn/JAiRouter/blob/master/docs/zh/reference/changelog.md)。

### [3.9.2] - 2026-11-29 - 清理零引用代码与陈旧文档段

#### 清理

- 删除 `monitor/stats` 整包（事件总线、批处理器、环形缓冲、聚合统计）：包内五个类型只互相引用，包外零命中；仓库里真正在用的统计事件机制是 Spring `ApplicationEventPublisher`
- 删除 `SimpleExpiringCache`（客户端 IP 限流缓存已由 Caffeine 实现）、`ByteBufferPool`、`MetricsSupport`、`ReactiveStoreManager`
- 同步删除 7 个测试类与 `config/suppressions.xml` 中的失效条目，合计 −3279 行

#### 文档

- 英文更新日志移除 `[Unreleased] - In Development` 模板段：该段只有占位句、没有具体条目，且夹在历史版本之间造成阅读错位
- README 中英双语的测试规模按实测更新为「680 个测试类 / 5,400+ 个测试方法」

### [3.9.1] - 2026-11-28 - 计费准确性、多副本一致性与跨协议流式

#### 缺陷修复

- **跨协议流式正文丢失**：以 OpenAI 协议接入 claude / gemini 实例时，适配器的分块转换方法从未进入调用链，正文整段丢失；现已接入，并处理 Anthropic `ping` 之类无正文档位。
- **计费漏记**：流式与非流式两条链路的用量解析都只认 OpenAI 字段，anthropic 的 `input_tokens` / `output_tokens`、gemini 的 `usageMetadata` 读不到 ⇒ 流式整条请求不落库、非流式落到文本估算；现按上游形状归一，并补 `total` 缺失时的补齐规则。
- **并发名额跨副本**：新增 `jairouter.ratelimit.concurrent-scope`（默认 `local` 保持原行为），设为 `cluster` 时用 Redis 做全局计数；名额键 TTL 以秒为单位，崩溃未归还时到期自然释放。
- **配置首存冲突**：跨副本并发首次写入同一配置项撞上唯一约束时自动重试（最多 3 次），不再把异常抛给调用方。

#### 运维注意

- `concurrent-scope=cluster` 需要同时开启 `jairouter.security.cache.redis.enabled` 并配置 Redis；缺失时启动日志打 ERROR 并退回本地计数（按副本各算一份）。

### [3.9.1] - 2026-11-28 - 下线 `/api/tracing/query/performance/errors`

`GET /api/tracing/query/performance/errors` 已移除。它是 `/api/tracing/query/error-analysis` 的
功能子集 —— `errorTrend` 来自同一个方法，错误率分布少了 `operation` / `instance` / `client`
三个过滤维度 —— 并且 `commonErrors` 字段从来只是空数组（代码注释写着「模拟」）。控制台的
错误趋势改由 `/error-analysis` 取数后，它已无调用方。

- **调用方需要改**：仍调这个端点的外部脚本会收到 404，改用
  `GET /api/tracing/query/error-analysis`（支持三个过滤参数，返回 `errorTrend`、三个维度的
  排行与 `filterOptions`）。
- **同时清理**：前端 `getErrorAnalysis()` 与 `ErrorAnalysis` / `ServiceErrorRate` /
  `CommonError` 三个类型定义。

### [3.9.1] - 2026-11-28 - 控制台菜单重分类、深色可读性与列表页统一

- **菜单重分类**（不改变 URL、权限码与页面数量，仍是 **8 组 35 项 / 49 个页面**）：
  - 审计日志从「安全」移到「运行观测」；
  - 响应缓存管理、配额运行时配置从「流量治理」移到系统侧；
  - 账户管理、权限管理、SLA 接入从系统组抽出，新建一级分组 **访问与身份**；
  - 原「系统」组更名 **平台设置**，组内按小节呈现：运行时配置 / 部署与基础设施 / 审计。
- **深色模式可读性修复**（[#1178](https://github.com/Lincoln-cn/JAiRouter/issues/1178)）：手动切深色时 `body` 文字沿用首帧内联的近黑色（对比度 1.03:1），配置项标签几乎不可见；现由 `tokens.css` 的基座规则接管文字色，并补上 `html.dark` 首帧样式、表头色与 `.config-label` 系列标签色。
- **列表页与混排页规范落地**：12 个集合页统一为「统计卡 → 工具栏 → 表格 → 空态」结构，编辑统一右侧抽屉、危险操作统一二次确认（`ConfirmAction`）；混合页按「拆 tab / 只读卡下移」重排。

### [3.9.1] - 2026-11-28 - 登录保护配置（阈值落库 + 解除锁定）

- **新增 `security:loginguard:read` / `security:loginguard:manage`**（权限码 76 个）：前者看阈值与当前被锁主体，后者改阈值与解除锁定。内置角色模板仍是 6 个，配对表增至 11 对；OPERATOR（55 码）不持 `loginguard:manage`，按 B11 规则也不获得对应读码。
- **新增表 `security_login_guard_config`**（单行，`config_id = 'default'`）：`config/auth/login-guard.yml` 的 `jairouter.auth.login-bruteforce.*` 只在表里还没有那一行时作为初始值，之后以数据库为准（同 `jwt_accounts` 口径）。dev profile 单独放宽为 20 次 / 5 分钟窗口 / 锁 5 分钟。
- **登录失败告警可读性**：429 文案改为「登录尝试过于频繁，请在 N 分 M 秒后重试」，不再只说「请稍后再试」。
- **新增端点** `GET|PUT /api/security/login-guard`、`GET /api/security/login-guard/locked`、`POST /api/security/login-guard/unlock`，并新增审计事件 `LOGIN_GUARD_CONFIG_CHANGED` / `LOGIN_GUARD_UNLOCKED`（枚举 33 个，迁移 `V17`）。
- **新增页面**：安全 → 登录保护（`/security/login-guard`），含阈值表单、当前被锁主体列表与服务端解锁。
- 迁移 `V17__login_guard_config.sql` 会建表并将 `security_audit.event_type` 扩到 33 个值；已有部署升级后首次启动会自动落库一行。

### [3.9.1] - 2026-11-28 - SLA 接入凭据（一次性令牌 + refresh）

- **新增 `system:sla:read` / `system:sla:manage`**（权限码 74 个），内置角色模板增至 6 个：`SLA_READONLY`（35 码，只读巡检面）与 `SLA_OPERATOR`（53 码，只读巡检面 + 配置写）。
- **新增 SLA 接入端点**：`POST /api/auth/sla/bootstrap`（匿名，用一次性令牌换凭据）、`POST /api/auth/sla/refresh`（匿名，换 access token）；管理端 `/api/security/sla/**`（账号 CRUD、签发一次性令牌、吊销）。
- **新增表**：`sla_service_accounts`、`sla_bootstrap_tokens`、`sla_refresh_tokens`（V16 迁移）。
- **新增控制台页**：系统 → SLA 接入（`/system/sla`）。
- 审计新增 4 类事件：`SLA_BOOTSTRAP_ISSUED` / `SLA_BOOTSTRAP_CONSUMED` / `SLA_REFRESH` / `SLA_CREDENTIAL_REVOKED`。
- 迁移提示：SLA 工具可把 `sla/lib/client.mjs` 的 `login()`（管理员密码）换成 bootstrap + refresh；未切换前旧路径仍可用。
- **运行态修复（真机实测暴露，本地单测全绿）**：
  - `POST /api/auth/sla/bootstrap` 与 `/refresh` 曾返回 401 `AUTH_MISSING` —— 认证过滤器早于授权链执行，只在 `SecurityConfiguration` 里 `permitAll` 不足以放行；两条端点已同时登记进认证排除清单，并新增守卫测试（`AnonymousEndpointConsistencyTest`）防止再次漏登记。
  - SLA 失败语义的状态码改为显式指定：令牌无效/已用/过期 → 401，绑定 IP 不符或账号禁用 → 403，重名 → 409，账号不存在 → 404（此前部分情形落成 500）。
  - `expiresIn` 单位是**秒**（默认 3600）；文档示例曾误写 60，已更正。
  - 新增内置角色现在会对存量库按模板首次播种；此前增量收敛对「库里一行都没有的角色」直接跳过，导致升级后 SLA 令牌登录成功、所有请求 403。

### [3.9.1] - 2026-11-28 - 调用历史正文与元数据分权

`callhistory:view` 拆成 `callhistory:read` + `callhistory:full-content`：

* **元数据与正文分权**：`/api/call-history/**` 的读规则改挂 `callhistory:read`；FULL 级别记录的正文只在主体持 `callhistory:full-content` 时解密并记 `FULL_CONTENT_ACCESS` 审计，否则列表与详情都只返回摘要（加密字段置空）。`DELETE /api/call-history/cleanup` 仍无写规则，靠默认拒绝（仅 ADMIN）。
* **角色影响**：OPERATOR 由「全部 `:read`」规则自动获得 `callhistory:read`（54 码），可在控制台看调用记录与摘要；`callhistory:full-content` 默认仅 ADMIN；USER / VIEWER 两个码都不持有（VIEWER 显式排除以保持 31 码）。全量权限码 70 → 71。
* **迁移说明**：`callhistory:view` 已不在权限码全集里；手工给角色勾过该码的部署需在「系统 → 权限管理」改勾 `callhistory:read`（要看正文还需 `callhistory:full-content`）。

### [3.9.1] - 2026-11-28 - 监控配置页、双入口收口与应急操作影响面

* **新增「系统 → 监控配置」页**：两项 tab —— `监控配置`（`/monitoring/config`，热改监控开关、指标前缀、采集间隔、采集类别、6 档采样率与采集性能；只改内存，重启后回到配置文件）与 `运行时与应急`（`/monitoring/config/runtime`，展示健康、降级、错误、缓存与两级熔断状态，并提供错误重置、强制恢复、清缓存、熔断开合等应急操作，均二次确认）。菜单可见按 `monitoring:config:read`、写按钮按 `monitoring:config:write`，内置角色里只有 ADMIN 与 OPERATOR 能进。
* **热改与应急操作写审计**：新增审计事件 `MONITORING_CONFIG_CHANGED`（`AuditEventType` 26 → 27，H2 与 PostgreSQL 各一条 V15 迁移），记录操作者、动作与细节；审计写入失败不影响操作本身。
* **两套写入口的校验收在一处**：`/api/monitoring/config/*` 与 `/actuator/metrics/*` 的采样率/性能写入共用同一套边界（采样率 0~1、`batchSize ≥ 1`、`bufferSize ≥ batchSize`），越界在两条路径上都返回 400；`/actuator/metrics/*` 明确为 ADMIN 的 break-glass 旁路并标注 `@Deprecated`，控制台不消费它。
* **应急操作影响面预览**：新增 `GET /api/monitoring/emergency/preview?action=`，执行前返回条目数、错误键 top 列表、当前降级级别与采样率、熔断器状态与失败率（明细最多 20 条，总数单独给出），控制台把它拼进二次确认气泡。
* **权限码 71 → 72**：新增 `monitoring:config:read`（监控配置页与影响面预览的读码），按「管理面读码与写码配对」规则授给已持写码的 OPERATOR（54 → 55）；VIEWER 仍 31、USER 仍 33，监控配置页对二者不可见。

### [3.9.0] - 2026-11-20 - 控制台信息架构重做，权限收到「看得见的入口」上

这一版把控制台从「功能堆在菜单里」重做成「一个对象一个入口」，并让权限码与菜单入口一一对上：能看到的页面都有码，码也都能找到对应页面。

**权限模型**

* **新增 AUDITOR 角色（7 角色 / 79 权限码）**：给第三方审计方的最小只读集合 —— 仪表板、审计日志、页面访问热度、客户端接入指南四项，不含任何写操作。
* **「本人只读」作用域落地**：新增 `callhistory:self:read`、`monitoring:tokenusage:self:read`、`monitoring:exceptions:self:read`。USER 持这些码时后端按 `DataScope` 只返回本人记录（调用记录按 userId 或本人创建的密钥判定；越界详情返回 404 而非 403，避免泄露存在性）。
* **USER 模板从 34 个码收窄到 9 个**：每个码都对应一个能进的页面。存量库启动时按 `REVOKED_BY_ROLE` 回收多余码 —— `RolePermissionSeeder` 原本契约是「只增不删」，不回收的话老库升级后 USER 仍握着用不上的配置类读码。
* **页面级 audience 契约**：菜单项声明 `object / audience / view`，前端按角色过滤菜单，路由守卫按页面级 `audience` 把人送回自己角色的首页。

**控制台**

* **五套角色首页**：ADMIN 治理指挥台、OPERATOR 运营看板、USER 我的用量、VIEWER 趋势报表、AUDITOR 审计日志。登录后各落其位，手输别人的首页会被弹回。
* **一对象一入口（39 项 / 53 页）**：原为 49 项平铺且同组内配置、列表、图表混排；现在同一对象的多视图（调用记录/调用统计、熔断监控/历史/配置、部署三项、监控配置/运行时）合并为一项，视图切换条移到内容区顶部；AI 试验场 5 个工具与客户端接入指南拆为独立菜单项。
* **配置页统一「一页一保存 + 开关即时」**：共用 `ConfigPageShell` + `useConfigDraft`，动作条吸底常驻，开关改完立即生效、失败回弹；配置页不再夹带统计卡与列表。
* **集合页统一右侧抽屉**，观测页统一工具栏顺序与空态，混排页按「观测 / 列表 / 配置」拆分。
* **新增页面**：SLA 接入、页面访问热度（只记 userId + 路径 + 角色，不记查询串与客户端 IP）、登录保护阈值配置。

**SLA 接入**

* 一次性接入令牌换长期刷新凭据（默认 90 天滚动续期），部署侧不再保存管理员密码；`SLA_READONLY` / `SLA_OPERATOR` 两个服务角色，可随时吊销。

**视觉**

* 按 unslop 收口：Inter 字体本地打包、单一强调色（明 `#0e7490` / 暗 `#6ee0e8`）、墨色主按钮、去掉胶囊与渐变、图表分类色阶独立于强调色、`--ja-primary` 别名退役。

**修复**

* **Token 用量与异常不再跨用户泄漏（#1185 / #1189）**：`exception_events` 补 `user_id` / `api_key_id` 两列，并按 `trace_id` 从调用历史回填（V19）。
* **审计事件落库保留 `details` 列（#1186）**：此前 `SecurityAuditEvent` 没有该字段，经 `recordEvent` 写入的行 details 恒为空。
* **追踪搜索的服务名称下拉恢复可选**（后端字段是 `name`，前端按 `serviceName` 取）；**API 密钥权限不再显示 `imggen` / `imgedit` 原文**（后端统一存权威驼峰，前端兼容历史小写数据）；**模型与实例组图标补上 `cpu`**。
* **迁移版本单一来源**：新增守卫测试，版本号从 `db/migration` 目录读，不再散落在四个测试里。
* **dev 脚本修正**：`-Dserver.port` 写在 `-jar` 之后会被 JVM 丢弃（端口失效）、`-Pfast` 会产出没有 `static/admin` 的薄 jar、`dev-start.sh` 写死路径 —— 三处一并修掉。

**升级注意**

* 新增两个迁移：`V18__ui_page_views.sql`（页面访问表）、`V19__exception_ownership.sql`（异常表加归属两列并按 `trace_id` 回填，关联不上的留空）。
* **USER 权限收窄属行为变更**：升级后 USER 只能看到与自身 9 个入口对应的页面。若有集成依赖 USER 早先的 `config:*:read`，需在「访问与身份 → 权限管理」里重新授予。
* 控制台自定义样式若引用 `--ja-primary`，改用 `--ja-accent`（带 `-light-N` / `-dark-N` 后缀的 Element 镜像变量仍保留）。

### [3.8.8] - 2026-11-16 - 请求追踪从「能看」到「能查」

这一版把链路追踪补成一条可用的排障链路：服务名分层、控制台操作留痕、异常链路不被挤出、追踪指标可接告警、异常按维度聚合。

* **服务名与 span 类型分层（#1153）**：服务名统一为 `gateway`（`/v1/**`）/ `console`（控制台与内部 API）/ `web`（静态资源），span 增加 `spanKind`（`SERVER` / `INTERNAL` / `CLIENT`）。详情页能直接看出「网关自身耗时」与「上游调用耗时」各占多少。
* **控制台操作记录（#1154 / #1160）**：控制台写操作进链路追踪，操作名可读（如 `cluster.config.update`），并写入变更审计的 `trace_id`；「系统 → 操作记录」页按「谁在什么时候改了什么」展示，可一键跳到链路。管理面写操作强制采样，不受全局采样率影响。
* **异常链路独立保留并归档（#1155）**：内存里异常链路单独占 1000 条保留区，不再被高频普通链路挤出；4xx/5xx 链路异步归档到新表 `trace_archive`（默认 7 天），重启后仍能被搜索到。
* **追踪指标（#1156）**：新增 `jairouter_trace_requests_total` / `jairouter_trace_duration_seconds`（带直方图）/ `jairouter_trace_errors_total`，以及静态资源侧的 `jairouter_web_requests_total` / `jairouter_web_errors_total` / `jairouter_web_errors_by_client_total`。告警走 Prometheus + 外部 Alertmanager，产品不内置推送。
* **异常分析聚合（#1167）**：仪表盘「错误分析」Tab 按 operation / 上游实例 / 客户端三个维度排行，外加错误时间线与筛选条。
* **调用历史不再丢记录（#1165）**：`Mono.zip` 在两条流都为空时永不触发记录回调、`trace_id` 非空约束与兜底冲突、批量队列刷完不清空 —— 三个缺陷一并修掉；调用历史现在写入真实 traceId，慢请求可跳到对应链路。

### [3.8.7] - 2026-11-14 - 健康探针用对端点，依赖故障不再误杀副本

这一版处理的是「探针该问哪个端点」以及「依赖挂了副本还算不算活着」两个问题。此前所有 Dockerfile 的 `HEALTHCHECK` 都打整体 `/actuator/health`，而该端点包含 `jwtRedis` 等依赖组件——Redis 抖动时副本被判死、被重启，可它其实还能服务请求。现在部署资产改用 `liveness`/`readiness`，并给依赖判定加了热改开关。

* **部署资产改用专用探针**：5 个 Dockerfile 的 `HEALTHCHECK` 全部改打 `/actuator/health/liveness`，`deploy/demo/docker-compose.yml` 的 `healthcheck` 改打 `/actuator/health/readiness`。整体 health 不再用于编排探针。
* **jwtRedis 故障判定可关**：新增 `jairouter.security.jwt.redis-health.fail-health`（默认 `true`，保持既有行为）。设为 `false` 后 Redis 不可达时该组件返回 `UP` 并在 `details` 里写明影响面（限流与配额 fail-open、JWT 黑名单可能失效），不再把 `/actuator/health` 拉成 503。
* **就绪可纳入依赖聚合**：新增 `jairouter.health.readiness.include-dependencies`（默认 `false`）与恒装配的 `readinessDependencies` 聚合器。开启后就绪探针会参考 `db`/`redis`，未装配的贡献者自动跳过、贡献者自身异常不影响结果。默认关闭是因为依赖故障时摘流会放大故障面。
* **Web 可配置**：控制台「系统 → 健康探针设置」页可查看与修改上述两项，改动即时生效；同页给出各探针端点的语义对照表。权限码新增 `config:health:read/write`（67 → 69）。
* **文档补齐**：`api-reference/monitoring-api` 新增「各探针该用哪个端点」三节（含「为什么 readiness 不含依赖」的严格存在性校验说明），部署文档里的探针示例同步改为 liveness。
* **升级注意（从 3.8.6 升级）**：3.8.6 曾把 `config_sequences` 表写进 `V1__baseline.sql`，本版把它移回独立的 `V12__config_sequences.sql`，以免修改已发布的迁移文件。Flyway 按校验和判断文件是否变动，因此 **3.8.6 创建的库**升级时会报 `Migration checksum mismatch for migration version 1`，需要先对同一数据库执行 `flyway repair`，或用新增的 `--jairouter.migration.repair-on-start=true` 启动一次（先 repair 再迁移，用完移除）。3.8.5 及更早版本、以及全新安装都不受影响，详见部署文档 `production.md` 的「升级现有部署（Flyway 校验）」一节。

### [3.8.6] - 2026-11-14 - 多副本下配置、成员与健康状态开始互认

这一版处理的是同一类问题：**多副本部署里，每个副本各说各话**。配置改了只有本副本知道，成员有几台没人说得清，同一个上游实例在 A 那里是坏的、在 B 那里还是好的。三件事现在都有了对策，并且都能在控制台里看见。

* **配置变更跨副本同步（#1132）**：新增 `jairouter.cluster.config-sync.{enabled（默认 true）, poll-interval-ms（默认 5000）, event-bus-enabled（默认 true）}`。每个副本定时读取共享库里的配置版本号，发现前进就重建运行时配置；开启 `cluster.events.enabled` 后还通过 Redis pub/sub 即时通知。原先「其它副本不会被主动通知」的契约就此作废。
* **配置版本号跨副本唯一（#1135）**：新增 `config_sequences` 表（V12 迁移）与 `ConfigVersionAllocator`，用「读当前值 → CAS 写入 → 失败退避重试」分配版本号，替换原来的「读最大版本 + 1」。并发写入不再撞同一个版本号。
* **集群成员发现与状态可见（#1136）**：新增 `jairouter.cluster.{mode=auto|standalone|cluster, advertise-url, heartbeat-interval-ms=5000, ttl-seconds=15, member-store=redis|db}`。集群形态下每个副本每 5 秒续期一条成员记录（Redis 租约或 PostgreSQL 表），失联由 TTL 判定；`GET /api/cluster/status` 返回成员表、配置版本与汇总，控制台「系统 → 集群设置」页直接展示。**单机形态零开销**：判定为单机时不启动心跳线程。
* **上游健康状态跨副本共享（#1137）**：新增 `jairouter.cluster.health-sharing.{enabled（默认 false）, mode=local|shared|quorum, tolerance-count=1, grace-seconds=30}`。默认关闭，行为与之前一致；打开后路由可参考其它副本的上报，`quorum` 语义为「本地健康即健康，本地不健康时要求足够多副本看到健康」。
* **PostgreSQL 下的可选条件查询可以执行了（#1134）**：审计事件、异常事件、调用历史三处「参数为 null 就不限」的 JPQL 改成 Spring Data Specification 动态拼条件。原先在 PostgreSQL 上会报 `could not determine data type of parameter $1`（H2 上不报，所以测试一直没抓到），并且补了静态守卫，禁止再写 `(:param IS NULL OR ...)`。
* **健康检查自身不再把 `/actuator/health` 变成 400（#1133）**：`Health.Builder#withDetail` 与 `Map.of` 都拒绝 null，而 Redis 超时时异常消息常常是空的，于是健康检查自己抛 NPE、被全局异常处理器变成 400。新增 `HealthDetails.safeMessage(Throwable)`，3 个健康指示器共 9 处统一改用。

**限流与配额**

* **API Key 每分钟限流接入主链路（#1113/#1114）**：新增固定窗口的每分钟限流（`jairouter.ratelimit.apiKey.*`，默认开启），在配额检查之前执行，超限返回 429 + `X-RateLimit-*` 头；多副本下通过 Redis Lua 原子自增实现全局上限，Redis 不可用时按 `fail-open` 降级。原先认证侧那套每分钟限流已删除，避免双重判定。配额窗口不再包含 `MINUTE`（存量数据仍兼容）。
* **Web 可配置（#1116）**：控制台「流量治理 → 限流配置」页可查看与修改每分钟限流参数，改动即时生效；需要重启的字段会明确提示。权限码新增 `config:ratelimit:read/write`。

**部署与运维**

* **Kubernetes 多副本资产（#1108–#1113）**：`deploy/k8s/base/postgres.yaml`（Secret + Service + StatefulSet）、ConfigMap 补 `DATABASE_URL/USERNAME` 与 `semantic-cache.redis.enabled`、Deployment 用 secretKeyRef 注入 `DATABASE_PASSWORD`；迁移 Job 独立到 `deploy/k8s/migrate/`，配套 `deploy/k8s/apply.sh`。
* **生命周期脚本（#1117、#1140）**：`deploy/lifecycle/{linux,windows}` 在真实服务器上跑了安装、卸载、重装、purge 全链路，修掉 9 类问题（docker compose 探测、`--dry-run` 强依赖 jar、prefix 归属保护、env 文件多实例冲突、`spring.config.import` 优先级导致端口配置不生效、`JAVA_OPTS` 未加引号、日志目录未切工作目录、回滚只杀包装进程留下孤儿 java 持 H2 锁、卸载非 purge 误删标记文件）。

**会话粘性与前端**

* **粘性配置无效时启动提示（#1127）**：`sticky.enabled=true` 且实例数大于 1 时，负载均衡实际不会分散。启动时输出 `STICKY_INEFFECTIVE` 警告与修复命令，`sla doctor` 也新增对应检查。
* **粘性粒度可视化（#1128–#1130）**：服务管理页新增「粘性」列与粒度下拉（同一凭证 + 同一模型 / 同一租户跨模型），列表对「粘性且多实例」标出橙色标签。

**其它**

* 认证失败提示点明应使用哪个请求头与哪个端点（#1124）；API Key 未显式指定 `permissions` 时默认允许全部服务类型（#1125）。

### [3.8.5] - 2026-11-12 - 实例变动不再抹掉服务级配置

这次的问题与上一版同源：**写进去的配置在另一条路径上被整段丢掉**。实例增删（`createInstance` /
`updateInstance` / `deleteInstance`）结束时都会调用 `saveVersion()`，后者用
`buildFullConfigFromDatabase()` 生成新版本并立即刷新运行时配置 —— 而那个方法为每个服务**新建空 map**，
只写 `adapter`、`loadBalance`、`instances` 三个键。

于是「先关闭会话粘性、再新增一个实例」之后，粘性悄悄回到开启状态；服务级 `rateLimit`、
服务级 `circuitBreaker`、`fallback` 一并丢失，`loadBalance.hashAlgorithm` 被改回 `md5`。

* **实例变更保留服务级配置（#1102）**：`buildFullConfigFromDatabase()` 改为以既有服务配置为基线，
  只覆盖来自实体的 `adapter` 与 `loadBalance.type`，其余键原样保留；不再硬编码 `hashAlgorithm`。

### [3.8.4] - 2026-11-12 - 粘性开关的状态在接口里看得见了

上一版让粘性可以被关闭，但**读面没有回显**：`GET /api/config/type/services/{type}` 返回
`ServiceConfiguration#toMap()`，而该 record 没有 `sticky` 字段 —— 于是写进去的开关在响应里彻底消失。
结果是运维看不到当前状态、前端编辑框只能显示默认值、SLA 的 `verify` 也无法通过回读确认关闭是否生效。

* **服务配置读面回显 `sticky`（#1099）**：新增 `StickyConfiguration` record，`ServiceConfiguration` 增加
  `sticky` 字段（保留兼容构造器，既有调用点零改动）。`fromMap` 支持布尔与字符串 `true` / `false`；
  无法识别的值**不写成 false**（`getStickyScope` 把非 TRUE 一律当作已关闭，写成 false 会误关粘性）；
  未配置过的服务**不输出该键**，避免「未配置」与「显式开启」混淆。

### [3.8.3] - 2026-11-12 - 会话粘性可关闭：负载均衡策略终于能生效

多实例部署时，无论把负载均衡策略设成 `round-robin` / `random` / `least-connections` / `ip-hash` /
`consistent-hash`，请求都会落在同一个实例上。根因不是负载均衡器写错了，而是**会话粘性默认开启**并且
**没有任何途径关闭它**：`getStickyScope` 在实例数 > 1 且服务未显式配置 `sticky` 时默认返回
`tenant_model` 亲和（键为 `apiKeyId|serviceType|modelName`），而配置接口缺少 `sticky` 字段、
`ConfigConverterHelper` 也不解析该块 —— 即使在 YAML 里写了 `sticky.enabled=false` 同样不生效。

会话粘性本身是刻意设计（对上游前缀缓存友好），问题在于它不可见、不可关，运维会把它当成「负载均衡有 bug」。

* **服务配置支持 `sticky` 增量写入（#1095）**：`PUT /api/config/type/services/{type}` 新增 `sticky`
  字段（`enabled` / `affinityKeyScope`），沿用 #1088 的增量语义；`ConfigConverterHelper` 补上 sticky 解析，
  使「关闭」能真正热生效。解析失败时保持默认 `true`，不会因为写坏一个字段而误关粘性。
* **控制台「服务管理 → 编辑」增加会话粘性开关**：回显实际生效值（未配置时显示开启，与服务端缺省一致），
  保存时显式提交，说明文字写明「开启后负载均衡策略不会真正分流」。
* **SLA 工具链同步（`sla-0.2.2`）**：`verify` 新增 `sticky.toggleable` 检查；`lb.spread` 增加粘性前置判定
  —— 粘性未关闭且健康实例 > 1 时直接报「负载均衡被会话粘性覆盖」，不再误报成负载均衡缺陷；`bundle` 的
  summary 新增「负载均衡与会话粘性」小节，逐类型给出实例数、健康数与粘性状态。

### [3.8.2] - 2026-11-12 - 网关行为修正：配置写入、负载均衡、配额与运维修正

本轮的共同特征是「配置看起来生效了，实际没有」：服务配置写入会把没提交的字段清空、最少连接策略从不分散、
按 Key 配置的配额从不拦截、追踪系统的丢弃率恒显示 50%。这些都不会报错，只有在真机压测和逐项核对时才会露出来。

* **服务配置更新改为增量合并（#1088）**：`PUT /api/config/type/services/{type}` 原先从空 Map 开始构建新配置、只保留 `instances`，未提交的 `adapter` / `rateLimit` / `circuitBreaker` / `fallback` 会被静默清空而接口仍返回成功（实测把 chat 的 `adapter: gpustack` 改成 `null`，整个服务类型随即不可路由）。现在以现有配置为基线，`null` 字段表示不修改，子配置块内部也按字段合并，并补上此前从未写回的 `fallback`。
* **最少连接策略真正分散（#1085）**：并列比较用的是严格小于，多个实例加权连接数相等时永远选遍历到的第一个。串行请求下连接数恒为 0，于是 30 次请求全部落在同一实例。改为用游标轮转起点，连接数不同时仍选最小的。
* **删除实例时清理熔断器（#1086）**：删除只删了 `instance_circuit_breaker` 表里配置，注册表仍留该实例，同 `baseUrl` 新建后复用旧熔断状态。
* **健康检查日志收敛（#1087）**：上游持续不可达时每轮每个实例各写一条 WARN（实测 9 实例 / 22 分钟 4653 条），会把真正的错误挤出轮转窗口。现在只在状态翻转那一轮打 WARN。
* **配额账本默认开启（#1089）**：`QuotaProperties.enabled` 默认 `false`，`QuotaEnforcementService` 直接放行，按 Key 配置的日/时/月额度从不生效（实测 `dailyRequestLimit=5` 打 8 次全部 200）。默认改为开启，需要关闭时显式 `jairouter.quota.enabled=false`。
* **镜像内存参数（#1090）**：六个 Dockerfile 同时写了 `-Xmx` 与 `-XX:MaxRAMPercentage=75.0`，前者覆盖后者，容器给 2GB 时堆上限仍是 512MB。已移除 `-Xmx`，堆上限改由容器内存决定。
* **部署文档补目录属主（#1090）**：镜像以 uid/gid 10010 运行，root 创建的 `data/`、`logs/` 会导致 `Permission denied` 无限重启（且日志目录为空、看不出原因）。文档补上首次部署的 `chown -R 10010:10010`。
* **`/actuator/info` 暴露 build.version（#1077）**：此前只有 `tracing.config.serviceVersion=1.0.0`（不是产品版本），SLA 工具链无法判定版本兼容性。
* **静态资源 404 可追溯（#1079）**：构建产物缺失时既不返回内容也不留日志，Prometheus 又把 URI 模板化成 `/admin/**`，具体路径无法追溯。现在记 WARN 并返回 `text/plain` 的 404。
* **生产环境暴露 threaddump（#1081）**：进程卡死或死锁时没有任何现场取证手段。heapdump 刻意不暴露（单次数百 MB）。
* **追踪丢弃率不再虚高（#1083）**：过期清理把数据从只用于容量判断的影子队列移除，这些数据随后仍被正常处理并计入已处理数，同时又计入丢弃数，于是 `dropRate` 恒在 50% 附近。真实丢弃的计数逻辑未变。

**升级提示**

* **配额开始真正拦截**：升级后按 API Key 配置的日/时/月请求与 Token 限额会生效，超限返回 429。需要保持旧行为时设置 `jairouter.quota.enabled=false`。
* **镜像堆上限变化**：不再固定 512MB/1GB/256MB，而是容器内存的 75%。容器内存限制很小（如 256MB）时请相应调整。
* **`/actuator/info` 多出 `build` 段**，`/actuator/prometheus` 的 `threaddump` 端点仅在 prod 暴露；有严格响应体断言的客户端需要同步。
* **服务配置写入语义变为增量**：无法再通过该接口把字段显式置为 `null`（例如清空 `fallback`），需要清空时走版本回滚。

### [3.8.1] - 2026-11-08 - 可用性审计修复：图像路由、健康判定、控制台兜底

本轮是对「能不能用」的一次专项审计与修复：以「web 控制台打不开 / 服务端不可用」为排查目标，从前端构建产物、55 条控制台路由、325 条 OpenAPI 路径、真实启动实例逐项取证，没有发现 P0；修掉的是三处「看起来能用、实际静默降级」的可用性缺陷，以及一批运维可见性问题。

* **图像服务的服务类型解析（#1031）**：`ServiceTypeResolver` 用「转小写并去掉连字符」的串去比驼峰常量 `ServiceTypeConstants.IMG_GEN`（值为 `"imgGen"`），该比较恒为假；`ServiceType.valueOf("imggen")` 同样因为枚举值是驼峰而必抛。结果是 `img-gen`、`imgEdit`、`img-edit` 三种写法全部解析为 `null`，运行时的 `getAllInstances()` / `getAvailableServiceTypes()` 把这些服务静默过滤掉 —— 图像编辑端点 100% 返回 `404 No instances found`，图像生成与编辑也永不参与健康检查与统计（健康检查批次只覆盖 5 个服务 / 7 个实例，而配置里有 7 个服务 / 9 个实例）。现在解析逻辑收敛到唯一的 `ServiceTypeNames`（先按枚举名大小写不敏感匹配，再走归一化别名表），`ConfigurationValidator` 与 `ConfigValidator` 里两份重复实现改为委托，并补了「每个枚举的服务配置键必须能反解回自身」的往返测试。修复后健康检查覆盖 7 服务 / 9 实例，`/api/models/stats` 的实例数从 0/0 变为 1/1，`/v1/images/edits` 从本地拒绝的 404 变为真正发往上游。
* **未匹配路由的空白页（#1032）**：控制台没有 catch-all 路由，任何拼错或过期的地址都会渲染成一整张白屏（`title` 只有站名、`body` 为空），看起来像服务挂了。现在兜底到带布局的 404 页，回显当前路径并给出「返回仪表板 / 返回上一页」。
* **静态资源的缓存策略（#1033）**：入口页与构建产物（`/admin/assets/**`，文件名带内容哈希）此前一律 `no-cache, no-store`，每次刷新都要重下约 3.3 MB；同时缺失的资源会被 SPA 兜底伪装成 `text/html` 的 200，浏览器拿到当作 `.js` 的 HTML 只会报一句含糊的 MIME 错误。现在哈希对象走 `max-age=31536000, immutable`，其余保持 `no-store`，`/admin/assets/**` 下缺失的资源直接 404。
* **`/v1/images/edits` 的响应语义（#1034）**：该端点只接受 `multipart/form-data`，但 JSON 请求会落到通配兜底并收到一条「该接口在 /v1 下未提供」的 501，而同一条文案又说「图像生成/编辑已提供 /v1 原生映射」——自相矛盾且指向了错误的排查方向。现在 JSON 请求得到 415 并说明应当如何提交（`image` 文件字段 + 普通表单字段），其余未映射路径的 501 文案改为陈述真实覆盖范围。
* **父级菜单的落地页（#1035）**：`/config`、`/security`、`/system`、`/monitoring`、`/tools` 五个父级路由没有重定向，点进去只有面包屑。现在各自重定向到首个子路由。
* **生产档的日志双写（#1036）**：`prod` 档同时把 `CONSOLE` 与 `ASYNC_TRACING` 挂在 root 上，而后者直接写 stdout，等于同一条日志在容器日志里出现两遍。已从 prod 分支移除追踪 appender（结构化事件仍由 `ASYNC_STRUCTURED` 落文件；需要 JSON stdout 时用 `json-logs` 档）。
* **H2 的 schema 归属（#1037）**：H2 此前既跑 Flyway 又保留 `ddl-auto=update`，后者每次启动都要逐表探「是否存在」，探不到就重发 `CREATE TABLE`，于是每次启动都刷十几条 `Table "xxx" already exists` 与堆栈。现在与 PostgreSQL 一样由 Flyway 独自建表（`ddl-auto` 覆盖为 `none`），24 个实体表与 H2 脚本一一对应已核对。
* **迁移 baseline 的版本（#1046）**：承接上一条，「有表但没有 `flyway_schema_history`」的库会被 baseline 到版本 1 然后重放 V2..V11，在 `V6__jwt_account_soft_delete` 的 `ADD COLUMN deleted` 上因列已存在而失败。现在 baseline 版本取迁移目录里的最新版本，这类库直接认定为最新、一个历史脚本都不执行。
* **健康检查的假绿灯（#1038）**：判定式 `probeHealthy || failureStreak < failureThreshold` 让滞回无条件生效，配合「上一状态默认 true」，从未连通过的上游首轮失败会被阈值吞掉并记为健康 —— 上游全不可达时健康检查反而报 `9 healthy / 0 unhealthy`。现在只有真正探测成功过的实例才享受滞回，其余首轮失败即判不健康。
* **静态资源压缩（#1039）**：控制台产物里三个 chunk 都超过 1 MB 且此前完全未压缩。开启 `server.compression`（Netty 栈实测生效）后，`/admin/assets/*.js` 带 `Accept-Encoding: gzip` 会返回 `Content-Encoding: gzip`；SSE 端点不受影响（`text/event-stream` 走 chunked、不参与压缩）。
* **镜像元数据与 jar 选择（#1047、#1048）**：六个 Dockerfile 的 `LABEL version` 固定为 `3.1.1`，已改为由 `APP_VERSION` 构建参数注入（CI 与构建脚本都会传真实版本）；`COPY target/model-router-*.jar app.jar` 在 `target/` 有多个 jar 时会以一条与根因无关的报错失败，改为先复制到目录、再断言恰好一个并给出目录清单。

**升级提示**

1. **H2 的 `ddl-auto` 从此由 Flyway 接管**（#1037、#1046）：普通升级不需要任何操作。若启动日志出现 `Successfully baselined schema with version: 11`，说明该库此前没有迁移历史、被整体认定为最新 —— 如果这个库的结构其实落后于 3.8.1，缺失的列不会被自动补上，需要人工核对。留意日志是判断依据。
2. **健康状态可能比升级前「变差」**（#1038）：此前被误判为健康的上游现在会如实报不健康。这是修正而非回归，但如果监控依赖旧的健康数做基线，需要重新取基线。
3. **开启响应压缩**（#1039）：如果前置的 Nginx/网关也开了 gzip，会出现双重压缩。按需在其中一侧关闭。
4. 本轮不涉及任何对外 API 契约变更；`/v1/images/edits` 的 JSON 请求由 501 变为 415 属错误码纠正（原先的 501 与真实原因不符），multipart 请求的路径与响应不变。

### [3.8.0] - 2026-11-08 - 实例标识统一、熔断失败详情、语义缓存共享后端

- **实例标识统一为 UUID（#1009）**：实例的 `instanceId` 此前有两套语义 —— 查询接口返回数据库主键的字符串形式（"1"），而熔断器、限流器的运行时标识用的是 services.yml 配置的 UUID，拿前者调熔断管理接口必然失败。现在 DTO 的 `instanceId` 一律返回 UUID（与 `service_instance.instance_id` 列一致），数据库主键仍是 `id` 字段。管理端点同时接受两种形态（UUID 或纯数字主键），历史存量调用不中断；规则 TARGET_INSTANCE 与池成员匹配同时认 UUID、实例名与主键三种标识，存量配的主键照常命中。
- **熔断 503 携带真实失败详情（#1010）**：全部实例熔断时的 503 此前只说「全部实例处于熔断状态」，把真实失败原因（连接失败、超时、5xx）完全遮住 —— 排障要靠猜。现在 503 响应体的 `data` 字段带上最近一次失败详情（`lastFailure: {instanceId, instanceName, reason, at, exceptionClass}`），`GET /api/config/instance/{serviceType}` 的熔断配置对象新增 `circuitState` / `openedAt` / `lastFailureReason` 三个字段，熔断复位响应也带 `lastFailureReason`。
- **下游失败日志补目标地址（#1011）**：502/504 的错误日志此前只打异常类名，没有目标实例地址，多实例场景下无法定位是哪台上游出的问题。现在日志带 `target=host:port`（从异常消息沿 cause 链提取）与完整堆栈。日志不含请求体与凭证 —— 这与「内部地址不回给客户端」的既有口径互补：客户端仍拿不到内部地址，运维在服务端日志里能看到。
- **实例查询带上适配器诊断（#1004 的可观测面）**：`GET /api/config/instance/{type}` 的每个实例新增 `adapterResolved` 与 `adapterWarning` 两个诊断字段 —— 适配器没配上时直接说明「请求会在转发阶段失败」并指出应配的位置；适配器名写了但没注册时，warning 里列出已注册的适配器。`adapterResolved` 是三态：`true` / `false` / `null`（注册表不可用时为 `null`，表示未知，不误报）。这两个字段只做排查提示，不改变健康状态与路由选择。
- **语义缓存可插拔共享后端（#1002）**：语义缓存的近邻池此前在进程内存里，多副本部署下命中率被摊薄为单副本的 1/N 且没有任何信号。现在抽出 `SemanticCacheStore` 接口，默认实现仍是内存（行为不变）；新增 Redis 共享后端（`jairouter.semantic-cache.redis.enabled`，默认 false，条目经 AES 加密后存 hash），开启后多副本共享同一批语义缓存条目，跨租户隔离不变（tenant A 的条目 tenant B 永远不命中）。多副本未开此开关时，多副本自检门会给出 WARN（与 API Key 缓存等共享状态开关同列）。
- **网关价值概览前端卡片（#1005 补完）**：仪表盘新增「网关带来的价值」卡片，展示语义缓存命中率、省下的上游调用次数、护栏拦截次数（脱敏/阻断）与出站最慢实例 —— 数据全部来自运行计数，不折算金额。
- **修正**：容器网络下按 compose 服务名访问上游 502（#1014：SSRF 防护的 DNS 解析委托给了 Netty 的 DNS 解析器，解析不了 Docker 内置 DNS 的服务名，改回 JDK 默认解析器，防护判定不变）；服务级 adapter 配置没有落到实例上导致转发 502（#1004：初始化写库时补「实例级→服务级→全局默认」回退，存量实例行需在控制台重存一次或重建）。
- **文档**：性能 KPI 表补「与实测基线的逐项对应」（#944）—— 哪些指标实测过、哪些没有，以及容量估算公式的适用边界；scripts/ 目录梳理（移除三类 v1.8.1/v2.x 时期的一次性脚本；README 与实际目录对齐 —— 此前 tools/ 表里列着 3 个并不存在的文件）。

**升级提示**

1. **`instanceId` 语义变更是对外契约变更**：任何直接消费 `instanceId` 当数据库主键用的脚本/集成，需要改读 `id` 字段（或继续用纯数字调管理端点 —— 双轨兼容保留）。前端与管理接口不受影响。
2. 语义缓存 Redis 后端默认关闭，不开启行为完全不变；开启需要部署侧有 Redis，并建议在多副本部署时开启。
3. 503 响应体的 `data` 字段此前恒为 null，现在熔断场景下携带失败详情 —— 只依赖 `success`/`message`/`errorCode` 的解析方不受影响。

### [3.7.3] - 2026-11-06 - 可逆脱敏补上字段级策略与流式链路

- **字段级策略生效**：`json-paths` 此前写在配置里但没有消费方，实际一直在做全文本正则替换 —— 配了不生效，比没有这个配置更容易误导人。现在按路径匹配，支持 `$.a.b` 与 `$.a[*].b` 两种写法，占位符编号跨路径连续。路径全部未命中、请求体不是 JSON、或解析失败时**回退到全文本匹配** —— 配错路径不会导致漏脱敏。
- **流式链路接上可逆脱敏**：此前只覆盖非流式路径，开启后流式请求的 PII 照样明文发往上游。现在请求侧照常换成占位符，响应侧逐块还原。响应侧不做跨 chunk 缓冲：上游把一个占位符切成两块时，那一段还原不到，客户端把相邻块拼起来看到的是完整的 `[PII_1]`，真实值在请求侧就已换掉、没有出境。

**升级提示**

1. 字段级策略与流式还原都不改变默认行为 —— 可逆脱敏仍默认关闭，开启后才生效。
2. 如果此前配过 `json-paths` 并以为它生效了，升级后行为会变：只有命中路径的字段参与匹配。担心漏脱敏的，把 `json-paths` 清空即可恢复全文本匹配。
3. 流式场景下，被上游切开的占位符不会还原 —— 这是「占位符原样保留、不猜」这条语义在流式下的表现，不是缺陷。

### [3.7.2] - 2026-11-06 - 语义缓存、可逆脱敏与用量数据保留

- **语义缓存（可选，默认关闭）**：精确缓存未命中时，按 SimHash 近似匹配复用上次的响应。配置项在 `jairouter.semantic-cache.*`，默认 `enabled: false`。选择 SimHash 而非向量 embedding，是因为走 embedding 意味着每次请求多一次上游调用，而语义缓存的收益本就来自省掉那次调用；代价是只认措辞相近、不认换句话问。
- **可逆脱敏（可选，默认关闭）**：把请求里的身份证 / 手机号 / 银行卡 / 邮箱换成 `[PII_n]` 再发往上游，上游回复后换回原值。规则可配置，占位符的原文以 AES-256-GCM 加密存入 `pii_token_vault`（带 TTL，过期自动清理）。还原只做精确字符串替换 —— 被模型改写的占位符原样返回，不做任何猜测。每次还原都会在 `pii_access_audit` 留一条不含原值的记录（scope、调用方、路径、还原处数）。配置项在 `jairouter.pii.reversible.*`，默认 `enabled: false`。
- **用量数据保留**：`token_usage` 此前没有任何清理任务（其余六张表都有），长期运行会无界增长。新增按天保留的清理任务（默认保留 90 天，每天 03:00 执行，与调用历史清理错开时间）。配置项在 `jairouter.monitoring.token-usage.*`。

**升级提示**

1. 三个能力都默认关闭，升级后行为不变；开启需要显式配置。
2. 新增两条数据库迁移：`V9`（可逆脱敏映射表）、`V10`（可逆脱敏访问审计表）。启动时自动执行。
3. 新增配置文件 `config/security/pii-reversible.yml`（默认关闭、规则为空），已加入 `application.yml` 的 `spring.config.import`。
4. 可逆脱敏当前只覆盖非流式 JSON 路径；流式链路未接线（#989），字段级策略尚未消费 `json-paths` 配置（#988）—— 两条都已记录，且流式在开启本能力时会表现出与非流式不同的行为，请据此评估。
5. 还原时的 vault 查询跑在事件循环线程上（与同方法内既有的 token 统计同类），单次约 1 毫秒；若可逆脱敏成为热路径，需要改为 `boundedElastic` + `flatMap`。

### [3.7.1] - 2026-11-04 - 镜像构建修复（#980）

#### 修正

- **Docker 镜像构建失败**：`Dockerfile.optimized` / `Dockerfile.distroless` / `Dockerfile.jlink` 三个变体仍使用 Spring Boot 4.0 已移除的 `layertools` 打包模式，`v3.7.0` 的镜像构建在 `extract` 步骤失败（`Error: Unsupported jarmode 'layertools'`）。三个变体改用 `tools` 模式，与主 `Dockerfile` 一致。

#### 说明

- `v3.7.0` 的 GitHub Release 与 jar 包不受影响，本次仅补发容器镜像。


### [3.7.0] - 2026-11-04 - Spring Boot 4.1 升级与 Jackson 3 迁移（#963–#978）

这一版的主项是**框架升级**：Spring Boot 从 3.5.16 升到 4.1.2，业务代码整体迁到 Jackson 3。3.5 的 OSS 支持已于 2026-06-30 结束，停在旧版本意味着安全修复只能靠商业订阅。

升级过程中顺带暴露并修掉两个与框架版本无关的真实约束缺失（见「修正」）。

#### 升级

* **Spring Boot 4.1.2**：模块化拆包后的大量包名迁移、Spring Security 7 的授权契约变更、Spring Framework 7 的 `HttpHeaders` 不再实现 `MultiValueMap`。
* **Jackson 3**：业务代码 169 个文件从 `com.fasterxml.jackson.*` 迁到 `tools.jackson.*`。起因是 4.1 的 HTTP 转换器用 Jackson 3、业务代码用 Jackson 2，两套并存时转发给上游的请求体变成了 `JsonNode` 的 getter 输出（详见下文「修正」）。
* **Flyway 改用 starter**：4.0 起 Flyway 的自动配置只在 `spring-boot-starter-flyway` 里。

#### 修正

* **转发请求体损坏（P0）**：4.1 升级后所有代理请求（chat / embeddings / rerank / tts）发给上游的 body 都是 `{"array":false,"nodeType":"OBJECT",...}` 这种形状，上游必然报错。根因是两套 Jackson 并存，已通过统一到 Jackson 3 根治。
* **时间戳列缺 NOT NULL**：`V1` baseline 里 21 个 `created_at` / `updated_at` 是可空的，而实体标了 `nullable = false` —— 同一个模型两套写法。H2 走 `update` 模式不会补约束，空库启动不报错，只有 schema 比对测试能发现。已补 `V8`（h2 与 postgres 各一份，先回填再加约束）。
* **迁移 Job 空转**：只声明 `flyway-core` 时 4.1 不会执行迁移，`migrate` profile 的进程看起来正常退出（退出码 0），但库里连 `flyway_schema_history` 都没有。
* **jar 缺 Redis 依赖**：`spring-boot-starter-data-redis-reactive` 标了 `optional`，而 4.1 起 boot 自己把 `spring-data-redis` 也标成 optional，两层叠加后打包时被整体剔除，运行期报 `NoClassDefFoundError: ReactiveStringRedisTemplate`。本项目是应用不是库，已去掉该标记。

#### 升级提示

1. **`-DskipTests` 语义变了**：4.1 起它不再跳过测试的 AOT 处理，要用 `-Dmaven.test.skip=true`。本仓 CI 与构建脚本已同步。
2. **时间戳列会变成 NOT NULL**：`V8` 会把历史为 NULL 的行回填成当前时间（原本就是 NULL 的行没有真实时间可还原）。
3. **JSON 对象键顺序变了**：Jackson 3 的属性发现顺序与 2.x 不同。JSON 对象键顺序对客户端没有语义，但如果有下游按字符串比对响应体，需要确认。
4. **`yyyy-MM-dd HH:mm:ss` 时间格式保持不变**：内部缓存（Redis 里的 JWT 黑名单）沿用了原有格式，历史数据可继续读取。
5. 依赖安全基线已在新 BOM 上重扫，之前登记接受的两条 Spring Framework advisory 因升级而不再适用，已从接受清单移除。

### [3.6.0] - 2026-11-02 - 流式响应护栏、容量指标补齐与吞吐口径纠偏（#944–#966）

这一版的主项是**流式响应护栏**：在此之前，响应脱敏只覆盖非流式路径，`stream=true` 时敏感内容原样下发给客户端。同时补齐了最后几处容量指标，并把三处没有出处的吞吐数字换成了实测值。

#### 新能力

* **流式响应护栏（SSE）**：`stream=true` 时每个 chunk 在交给适配器变换之前先过判定链，支持放行 / 脱敏改写 / 阻断终止三种结果。命中脱敏时把改写后的文本继续交给后续变换；命中阻断时以终止帧收尾并结束整条流，且**不写响应缓存**（否则回放的是被截断的内容）。护栏内部异常降级为放行并打 warn —— 它不能成为中断源。默认关闭。

  ```yaml
  jairouter:
    guard:
      enabled: true
      redact:
        patterns:
          - name: phone
            regex: '\b1[3-9]\d{9}\b'
            replacement: '[PHONE]'
      block:
        patterns:
          - name: api-key
            regex: '(?i)sk-[a-z0-9]{8,}'
  ```

* **WebSocket 活跃会话计数**：新增 `jairouter.ws.active.sessions{endpoint}`，覆盖断路器监控与负载均衡监控两条推送通道。

#### 可观测性

* 指标清单新增两条：`jairouter.ws.active.sessions{endpoint}`（当前打开的 WebSocket 会话数）与上一版已有的 `jairouter.sse.active.connections{endpoint}`。
* 文档里补了判读顺序：饱和度排查先看两个排队指标（出站连接池 pending、Hikari pending），再看长连接计数。

#### 文档与口径

* `troubleshooting/performance.md` 补上**流式**压测基线（并发 10 / 50 / 100：111.4 / 599.7 / 465.3 RPS），并写明测前必须关掉三层限流与熔断。
* 清掉三处没有出处的吞吐数字：`reference/faq.md` 的「1000+ RPS / P95 < 100ms / 1000+ 并发连接」、`monitoring/performance.md` 的「启用监控 950 RPS / 性能影响 5%」，以及该文里教读者运行一个**并不存在**的基准测试类的那段说明。全部换成实测记录与可复现命令。
* `configuration/store-config.md`、`configuration/index.md` 的存储示例改为真实可用的 `spring.datasource.*` / `spring.datasource.hikari.*`（原示例写的是已移除的 R2DBC 键与不存在的 `store.type: file`）。

#### 升级提示

1. **护栏默认关闭**，本版不改变任何现有部署的响应内容。启用前请先在预发环境确认规则不会误伤。
2. 新增 `config/router/guard.yml`，已通过 `spring.config.import` 自动导入；没有自定义需求的部署无需改动。
3. 阻断的流不写缓存属于**有意的行为约定**：缓存里不会出现被截断的响应。
4. 护栏按 chunk 判定、不做跨 chunk 拼接 —— 敏感串被上游切在两个字块之间时匹配不到，这是当前明确的边界，需要跨 chunk 缓冲的场合请单独评估。
5. 文档里的 RPS 数字整体下调为实测值；若过去的容量规划引用了「1000+ RPS」，请按新表重算。

### [3.5.10] - 2026-11-01 - 性能基线落地、E2E 与覆盖率门闩接入、OpenTelemetry 迁移（#940–#959）

v3.5.9 之后补上三块此前从未系统治理的面：性能容量第一次有了可复现的压测资产与实测数字，
控制台 E2E 真正进了 CI，覆盖率门闩从「配了但从不执行」变成真门闩；同时完成 OpenTelemetry
1.35 → 1.67 的迁移。**没有 API 破坏性变更**，有四处需要知道的变化，见文末「升级提示」。

#### 性能与容量

- **压测资产与实测基线（#944）**：新增 `scripts/perf/mock-upstream.mjs`（零依赖的 OpenAI 兼容上游）与 `scripts/perf/loadtest.mjs`（零依赖压测器，输出 RPS / p50 / p95 / p99 / 错误率）。`troubleshooting/performance.md`（中英）新增「本仓的测量方法（可复现）」：三层限流开关、独立库建议、三步命令、基线表与读法。此前文档里的「RPS > 100」从未在真实构建上测过。
- **连接池参数从隐式默认变显式（#945）**：`config-service/core.yml` 新增 `hikari` 块（`maximum-pool-size: 10`、`minimum-idle: 2`、`connection-timeout: 30000`、`max-lifetime: 1800000`），值等于 Hikari 此前的隐式默认，**不改运行时行为**，只是让「池多大」变成一个能审阅的决定。新增 `HikariPoolSettingsTest` 直接绑真实 YAML 断言四个值（10 → 20 会红）。
- **饱和的根因不是连接池（#945）**：压测到约 100 RPS 饱和时，连接池不是瓶颈 —— 池从 10 加到 32、并发 100 下吞吐 384.7 vs 368.6，p99 反而从 1160 ms 涨到 2552 ms；reactor 出站连接池 pending 全程为 0；三份 jstack 显示 8 个 `reactor-http-nio-*` 全在 `Selector.select`。真正的原因是 **dev profile 把 `org.unreal.modelrouter` 开到 DEBUG**：压测 20 秒写 425,210 行日志（约 21k 行/秒），调到 WARN 后同并发吞吐 97.2 → 320.5 RPS、p50 493 → 79.8 ms。文档已改为「压测前先关 DEBUG」。
- **容量指标补齐（#947）**：出站连接池注册 `jairouter.outbound.requests.inflight` 与 `outbound.request.duration`，并打开 reactor 内建指标（`reactor.netty.connection.provider.*`，带 `name=jairouter-outbound` 标签）；SSE 长连接新增 `jairouter.sse.active.connections`，按端点标注，已接入 `v1-chat-completions` / `chat-completions` / `anthropic-messages` / `health-status` 四处；响应缓存新增 `jairouter.cache.response.size`（按需估算，不触发清理）。

#### CI 门闩

- **覆盖率门闩第一次真正执行（#949）**：JaCoCo 规则此前写在 execution 里、而 CI 只跑 `mvn -B test`，`check` 从未被触发；实测覆盖率是行 54.23% / 分支 32.47%。现在规则提到插件级、CI 显式执行 `mvn -B jacoco:check`，阈值取现状下沿（行 0.52 / 分支 0.31 / 复杂度 0.35）。
- **控制台 E2E 接入 CI（#948）**：新增 `.github/workflows/e2e-smoke.yml`，在改动前端或后端时起一个真后端跑 `smoke,overview` 两组 spec，失败导出后端日志。`harness.mjs` 去掉写死在开发机上的 Chromium 路径，改读 `CHROMIUM_PATH` 或 playwright 自报路径；`runner.mjs` 新增 `E2E_MIN_CHECKS` 反空转守卫（执行的检查项低于下限即 `exit 1`，避免「只跑了一条也算绿」）。概览页四个跳转的定位改成中英双语，不再依赖浏览器 locale。

#### 依赖

- **OpenTelemetry 1.35 → 1.67（#940）**：升级后 tracing 测试 17 例红，根因不是 span 语义，而是**没有任何 SpanProcessor 的 `SdkTracerProvider` 会退化成 noop**（`PropagatedSpan`，`isValid()` 为 false）。生产代码总挂 `BatchSpanProcessor` 所以不受影响，改的是 5 个测试夹具（新增 `TestTracerProviders.sdk()`）。`zipkin` 导出器自 1.65 起移出 BOM，本仓保留该导出路径并把版本显式钉在最后一个发布版 `1.64.0`，另加 `ZipkinExporterCompatibilityTest` 用真实 `SpanData` 跑一次导出，守住混用的二进制兼容。OSV 扫描命中从未接受 4 条降到 **0 条**。

#### 文档

- **存储配置示例迁到真实配置面（#946）**：`store-config.md`（中英）的 6 处 `spring.r2dbc.*` 改为 `spring.datasource.*` + `spring.datasource.hikari.*`；`store.type` 只认 `jpa` / `h2`（由 `ConfigIntegrityValidator` 启动期拒绝其他值），删掉 file / memory 两节；补 Hikari 的真实报错文案 `Connection is not available, request timed out after 30000ms`；H2 数据文件路径更正为 `./data/jairouter`。
- **配置概览的虚构小节（#955）**：`configuration/index.md` 第 6 节整段是虚构的（`store.type: file`、`auto-backup`、`backup-interval` 全部查无此键），改为真实配置面，并写明「没有自动备份开关」。

#### 升级提示

1. **没有 API 破坏性变更**：错误码、协议形状、端点都没动。
2. **连接池参数变成显式值**：`spring.datasource.hikari.*` 现在写死在 `config-service/core.yml`（10 / 2 / 30000 / 1800000）。要调池大小改这里，不再依赖 Hikari 的隐式默认。
3. **OpenTelemetry 升到 1.67**：`tracing.exporter.type=zipkin` 的用户无需操作，导出器已钉在兼容版本；用自定义 `SdkTracerProvider` 的二次开发代码需要确认挂了 SpanProcessor。
4. **两个新 CI 门闩**：改代码要过 `jacoco:check`（行 52% / 分支 31%），改前端或后端要过 `e2e-smoke`。本地复现方法写在 `development/contributing.md`。


### [3.5.9] - 2026-11-01 - 依赖安全基线、客户端错误语义与多副本启动修复（#899–#941）

v3.5.8 之后的一批收口：供应链安全、客户端可感知的错误语义、多副本启动与凭据、前端 XSS 与一批守卫测试。
**没有 API 破坏性变更**，但有五处行为变化，见文末「升级提示」。

#### 依赖与供应链安全

- **运行时依赖升到安全修复线（#931）**：Spring Boot 3.5.5 → 3.5.16，并覆盖 BOM 仍落后的 netty 4.1.139、jackson 2.21.7、postgresql 42.7.14、log4j2 2.26.1、commons-lang3 3.19.0。按 `mvn dependency:list` 逐条查 OSV，命中从 **27 个 artifact / 102 条 advisory（4 条 CRITICAL）降到 3 个 artifact / 4 条**，未接受风险 0。
- **新增依赖门闩（#931 / #941）**：`scripts/audit/osv-scan.py` + `osv-baseline.json` + `.github/workflows/dependency-scan.yml`，每周一与改 `pom.xml` / `package*.json` 时自动扫；同一条 workflow 补前端 `npm audit --omit=dev --audit-level=high`，只对进产物的依赖判红，开发链 advisory 只记录。同时产出 CycloneDX SBOM 作为发布物留档。
- **前端三条传递依赖收口（#96 / #98）**：`follow-redirects` 1.16.1 → 1.16.2（high，axios 链）、`minimatch` 10.2.5 → 11.0.3、`glob` 13.0.6 → 14.0.3（后两条 moderate）。`npm audit` 从 21 条降到 0，lint / build / 221 例单测全绿。

#### 客户端可感知的错误语义

- **每日配额耗尽由 401 改为 429（#926）**：401 的语义是「凭据不可用」，OpenAI / Anthropic 客户端收到 401 不会重试，还会把 Key 标记为失效；而配额只是当天额度用尽、次日恢复。`DAILY_QUOTA_EXCEEDED` 与 `TOKEN_QUOTA_EXCEEDED` 现在都映到 429。
- **上游超时映射 504、连接失败映射 502（#924）**：此前两者都落进兜底 500，客户端还会看到 Netty 原文。现在按 cause 链区分，`extractHttpStatus` 同步，指标不再把 504 记成 500。
- **实例 baseUrl 被 SSRF 守卫拒绝时返回 400（#928）**：写入侧抛的是 JDK `SecurityException`，全局处理器只认仓库自己的异常类型，于是管理员配到危险地址只看到「500 系统异常」。新增 `INVALID_BASE_URL`（400），把 JDK 异常归一为仓库异常。
- **安全错误体的 `path` 字段改回真实请求路径（#930）**：`getCurrentPath()` 此前恒返回占位值 `/api/security`，与真实请求无关；现在读 `ServerWebExchange` 的实际路径，无 exchange 时返回 `null` 而不编造。

#### 多副本与凭据

- **开启集群事件广播即启动失败（#918）**：`RedisClusterEventBus` 有两个 public 构造器却都没标 `@Autowired`，Spring 退回无参构造器而该类没有，`jairouter.cluster.events.enabled=true` 时直接 `No default constructor found`。双参构造器已标注；新增上下文测试覆盖「有 Redis」与「无 Redis 降级」两例。
- **多副本未共用 `JWT_SECRET` 现在会告警（#919）**：`secret` 默认 `${JWT_SECRET:${random.uuid}}`，不设环境变量时每个副本各自生成密钥，表现为约 `(n-1)/n` 的请求间歇性 401。多副本自检新增一条 WARN，写明「令牌无法跨副本验证」，不改变健康状态。
- **多副本口径写进文档（#920）**：`multi-replica.md`（中英）新增「所有副本共用同一个 JWT_SECRET」前提；补实测数字——新建 Key 跨副本可见约 28.5 秒、吊销收敛以刷新间隔为上界但出现过超 80 秒未收敛、API Key 的 `rateLimitPerMinute` 是每副本独立的本机令牌桶（不受 `ratelimit.distributed.enabled` 影响）。

#### 安全

- **监控 WebSocket 的控制消息只允许管理员（#916）**：两个 WS 端点既推送事件也接受 `pause` / `resume` / `updateConfig`，但安全规则只有 `authenticated()`；REST 侧同一组动作要求 `MONITORING_ROUTING_READ` / `LB_CONFIG_WRITE`。结果是一把只有 `ROLE_CHAT` 的 Key 走 REST 会被 403、走 WS 却能暂停监控。控制消息现在在入口处判定 `ROLE_ADMIN`，非管理员只记 warn 后忽略。
- **控制台渲染模型输出前统一消毒（#899）**：Playground 的助手消息经 `marked` 渲染后直接 `v-html` 注入，`marked` 自 v5 起不再自带 `sanitize` ⇒ 模型输出里的 HTML 会以管理员身份执行。现由 `useMarkdown` 统一走 `DOMPurify`。

#### 可观测性与日志

- **默认 profile 的应用日志降到 INFO，且 stdout 只输出一次（#932）**：默认档继承 root 的 DEBUG 且同一行经两个 appender 各打一遍；按 3 rps 跑 6.5 小时产出 2.9 GB。现在默认 INFO、stdout 单写，需要 DEBUG 时显式开。

#### 守卫与工具

- **一键发布脚本 + 七处版本号一致性守卫（#914）**：`scripts/release/release.py`（`check` / `bump` / `tag`，默认 dry-run）与 `ReleaseVersionConsistencyTest`，发布检查清单从「四处」更正为七处。
- **三个对外错误面的键集合逐键钉死（#912）**：新增 `ErrorBodyContractSnapshotTest`，OpenAI 面 9 个状态码的顶层键、Anthropic 面不得出现 `code`、控制台面不被 `/v1` 形状接管，各面逐键断言。
- **配置键绑定扫描从审计模式转为硬断言（#911）**：非绑定键集合必须等于登记表、无消费方孤儿键必须为空；同时修掉「`redis-reachability` / `redis-timeout-ms` 被误报为孤儿键」的常量解析假阳性。
- **两套迁移脚本的成对性守卫（#908）**：新增 `MigrationScriptParityTest`，断言 H2 与 PostgreSQL 的版本号集合与描述完全一致、同方言内不重复，并带反空转断言。
- **外链检查的站侧抖动源登记（#934）**：`regexr.com` 归为抖动源，避免改文档时被站点侧不稳定反复判红。
- **发布脚本的 `latest_release` 行修复（#942）**：`bump` 此前只替换到左括号，旧日期残留在行尾（`v3.5.9 ( 2026-11-01)2026-10-31)`），且 `check` 的正则同样只读版本号、看不出来；现在整行替换，`check` 改为整行严格匹配（版本 + 日期 + 行尾）。

#### 文档

- **Kubernetes Secret 收敛成一套口径（#939）**：旧示例用 `jairouter-secret`（单数）与 `api-key` / `jwt-secret` / `database-password`，与清单里的 `jairouter-secrets` + `envFrom.secretRef` 不兼容，照抄会 `CreateContainerConfigError`。统一为 `jairouter-secrets`，键改为环境变量名（`JWT_SECRET` / `INITIAL_ADMIN_PASSWORD` / `REDIS_PASSWORD`），并删掉配置里不存在的 `PROD_*_API_KEY` 与已不存在的 `api-key.keys` 形状。

#### 升级提示（行为变化）

1. **配额耗尽的状态码变了**：`DAILY_QUOTA_EXCEEDED` / `TOKEN_QUOTA_EXCEEDED` 由 401 改为 429。若你的客户端按 401 做「Key 失效」处理，需要同步调整。
2. **上游故障的状态码变了**：上游超时现在是 504、上游连接失败是 502（此前都是 500）。
3. **默认日志级别是 INFO**：默认 profile 不再输出 DEBUG。排查问题需显式设置 `logging.level.*`。
4. **依赖门闩会判红**：新增的 OSV / `npm audit` 步骤在 `high` 及以上时会让 PR 失败；确有未修复项时走 `scripts/audit/osv-baseline.json` 登记（附理由）。
5. **WebSocket 控制消息只允许管理员**：以低权限主体调用 `pause` / `resume` / `updateConfig` 将被忽略并记 warn。

### [3.5.8] - 2026-10-31 - 可观测性面两条 P0 + 十九项正确性与诚实性修复（#848–#897）

第二轮审计（先审可观测性链路，再把剩余面逐个过一遍）的落地版。**没有 API 破坏性变更**，但有六处行为变化，见文末「升级提示」。

#### 阻断级（P0，都在可观测性面）

- **异步指标采集器把处理结果回灌自身（#848）**：`AsyncMetricsProcessor` 注入的是 `@Lazy MetricsCollector`，解析到 `@Primary` 的异步采集器自身；每处理一个事件就再入队一个。实测 71 秒自产 167 万事件、`metrics-processor` 线程吃满约 75% 单核，而 `/actuator/prometheus` 里 `jairouter_requests_total` 一条都没有——业务指标全被自产事件淹没。现在处理器改注入同步采集器，并在处理器线程内加保险丝（一律走同步采集）。
- **关闭追踪导致应用启动失败（#849）**：`TracingService` 等 Bean 无条件依赖 `Tracer`，而 `Tracer` 由 `@ConditionalOnProperty(tracing.enabled=true)` 提供；文档里示范的 `enabled: false` 会让应用以 `APPLICATION FAILED TO START` 退出。现在关闭追踪时补 `TracerProvider.noop()`，且 `TracingHealthIndicator` 的「追踪已禁用」由 DOWN 改为 UP（Docker HEALTHCHECK 用聚合端点，DOWN 会让容器反复重启）。

#### 请求链路正确性

- **降级缓存写侧用已被清空的 ThreadLocal 重算键（#850）**：读键在装配期算好，写键却在响应到达时重算，此时 `AffinityContextHolder` 已被清理 ⇒ 写键恒 `anonymous`，`strategy: cache` 永不命中。现在写侧复用装配期的键。
- **健康判定没有滞回（#855）**：单轮探活全失败就把整类服务判 503。现在需要连续 `failure-threshold`（默认 2）次失败才摘除实例。
- **兜底 500 回显异常原文（#856）**：`"系统异常: " + ex.getMessage()` 会把 `jdbc:...password=…` 这类内部细节写给客户端。现在固定为「系统异常，请稍后重试」，原文只进日志。
- **小时审计统计因自调用绕过事务（#857）**：`this::flushHourlyStatsToDatabase` 不经过 Spring 代理，`@Transactional` 不生效，`merge` 抛 `TransactionRequiredException` 被吞掉 ⇒ 统计永不落库。改为 `ObjectProvider` 拿代理调用。
- **上传没有体积上限（#862）**：音频/图像上传被整份读进堆再转发（`spring.codec.multipart.max-in-memory-size` 对 `FilePart.content()` 无效），80 MiB 可被完整接收。现在默认上限 25 MiB（`jairouter.multipart.max-file-size-bytes`），超限 413 并释放已缓冲的 `DataBuffer`。
- **健康状态 SSE 每个连接一条定时器（#866）**：N 个控制台标签页 = 每 5 秒 2N 次全表扫描。现在共享一份快照（`share()` + refCount），无人订阅时停表。
- **熔断半开态放行全部并发（#870）**：`OPEN → HALF_OPEN` 之后直接 `return true`，60 秒积压的请求同时打向刚恢复的实例。现在只放行一个探测，其余按超时兜底。
- **管理端点阻塞事件循环（#854 / #864）**：监控包 7 个控制器与其余同步控制器直接返回 `ResponseEntity` 并在 Netty 线程上做 JPA。先按监控白名单卸载（#854），随后改为反向规则：`/api/**` 一律卸载，只排除 `/api/v1/**`（流式）、`/api/health-status/**`（SSE）与 `/actuator/metrics`。

#### 数据与配置诚实性

- **审计事件类型库约束只有 16 个取值（#868）**：`AuditEventType` 有 26 个常量，但 H2 的 `enum(...)` 与 PostgreSQL 的 `check` 只允许 16 个 ⇒ 10 类事件写库必失败，而热路径都吞异常，表现为审计静默丢失。新增 `V7` 迁移在两侧补齐。
- **降级缓存 `cache-ttl` 从未生效（#872）**：`ComponentFactory` 只把 `cache-size` 传给策略。现在 TTL 真正生效，过期按未命中处理。
- **降级策略热更新后不重建（#873）**：策略按 `serviceType` 缓存，改配置后仍用旧实例。现在按配置指纹判断，变化即重建。
- **首启初始化非原子（#874）**：判据是「两张表都空」，`config` 写成功而 `service_config` 失败后，下次启动永久跳过。现在按存储各自判空，失败回滚本次写入。
- **`store.type` 与 `spring.r2dbc.*` 没有消费方（#875）**：`store.type` 只有 JPA 一条实现，`spring.r2dbc.*` 连依赖都没有。现在合法值收窄为 `jpa` / `h2`，删除 R2DBC 配置并在非 JPA 值上打 warn。
- **配置版本号是进程内自增、回滚不实现（#876）**：现在版本号从持久化历史推导，回滚 = 把旧版本追加为新版本。
- **路由统计与客户端限流器无界 / 非原子（#877 / #878）**：客户端映射加上限（默认 10000）并按写入顺序淘汰；Caffeine `get(key, loader)` 原子装载，避免并发首次访问各建一个令牌桶。
- **弱密钥判定不说明命中什么（#879）**：长口令里偶然出现 `abcdef` 就被判 VERY_WEAK 且拒绝启动。现在要求片段占主导（≥15%）并点名片段与占比。
- **临时加密密钥静默使用（#880）**：未配置 `jairouter.security.encryption.key` 时用临时密钥，重启后备份解不开。现在启动即 warn、只打印密钥指纹，解密失败给出「配置固定密钥」的提示。
- **降级缓存容量 0 时无上限、淘汰不确定（#890）**：`cache-size <= 0` 现在表示关闭缓存；淘汰改为按写入顺序。
- **流式响应被写进降级缓存（#892）**：`Flux` 体被当普通响应长期持有，回放时二次订阅得到空流。现在写入侧拒绝 `Publisher` 体，读取侧遇到历史条目按未命中处理。

#### 仓库与依赖卫生

- **新增 `SECURITY.md`（#894）**：报告渠道（private vulnerability reporting）、支持版本、范围、两条按设计接受的 CodeQL 告警解释、上线加固清单；双语 README 各挂一行。
- **删除零调用方的 `HttpRequestProcessor`（#896）**：170 行的第三份「发送层」实现，`getHttpRequestProcessor()` 全仓零调用。
- **依赖升级（#799 / #800）**：`vue-i18n`、`@intlify/shared`、`@intlify/core-base` 到 11.4.16。

#### 升级提示

1. 健康判定需要连续 `failure-threshold` 次失败（默认 2）才摘除实例；要恢复旧语义把它设为 1。
2. 上传超过 `jairouter.multipart.max-file-size-bytes`（默认 25 MiB）回 413，不再整份读进堆。
3. 新增 Flyway 迁移 `V7__audit_event_type_values.sql`（H2 与 PostgreSQL 都重写 `security_audit.event_type` 约束）；若曾手工改过该约束，请先比对。
4. `store.type` 只接受 `jpa` / `h2`，写 `redis` / `memory` 会在启动期报错；`spring.r2dbc.*` 已删除。
5. `fallback.cache-size <= 0` 现在表示不缓存；降级缓存的 `cache-ttl` 生效（默认 300000 ms）。
6. 兜底 500 的响应体固定为「系统异常，请稍后重试」，不再包含异常消息。

### [3.5.7] - 2026-10-31 - 阻断可用的五条 P0 收口 + 四项能力补齐（#801–#846）

一次核心链路审计之后的整批修复：五条会直接挡住业务使用的 P0 全部修掉，另有 16 条 P1–P3 一并收口。**没有 API 破坏性变更**，但升级前请读文末「升级提示」——健康检查默认模式、默认上游地址、JWT 头名、新密钥格式四处会影响既有部署。

#### 阻断可用的五条（P0）

- **API Key 认证在默认 profile 下失效（#801）**：`security-base.yml` 在 `config/auth/api-key.yml` 之后导入，且写死了 `api-key.enabled: false` ⇒ 不带 profile 裸跑时 API Key 全部 401。现在安全基础模板不再声明任何 `api-key.*` 键，并加了守卫测试防止再被覆盖。
- **重启后启动日志打印的管理员口令不生效（#802）**：口令只在首启写库时有效，但旧实现每次启动都把当时的环境变量/随机值打印一遍，重启后照着日志输必然失败。现在只在**真正创建账号**的那次启动打印，已有账号时改为明确提示「本次不再生成口令，请用首启口令或控制台重置」。
- **`--spring.profiles.active=legacy` 必然启动失败（#803）**：`application-legacy.yml` 里自引用 `spring.profiles.active: legacy`（profile 文件不能设置 active profile），且把 `jwt.secret` 清空撞上长度校验。两处都已移除，legacy profile 可以正常启动。
- **默认 services 配置指向内网示例地址（#804）**：九个实例的 `base-url` 全是 `http://172.16.30.6:9090`，配合健康检查 ⇒ 所有端点 503。现在改为 `${MODEL_UPSTREAM_BASE_URL:http://localhost:11434}`。
- **JWT 默认头名含下划线，反向代理会丢（#805 / #846）**：`Jairouter_Token` 在 nginx 默认 `underscores_in_headers off` 下会被丢弃 ⇒ 登录成功但后续请求全 401。默认头名改为 `X-Jairouter-Token`，旧名保留为兼容兜底（含 Java 侧字段默认值）。

#### 核心链路正确性

- **超过脱敏缓冲上限的响应改为原样透传（#822）**：旧实现里带 `Content-Length` 的超限响应被静默跳过脱敏，不带长度（chunked）的直接 500。现在改为「边收边攒」，超限时把已收到的字节原样透传，不丢数据也不失败。
- **跨源部署的预检请求不再被鉴权层拒（#818）**：新增 `jairouter.security.cors.allowed-origins`，配置后启用 CORS 并放行 `OPTIONS` 预检；默认仍不开启跨源。
- **降级缓存按请求键隔离（#823）**：`FallbackStrategy` 契约改为带 `FallbackRequestKey`（服务 + 模型 + 调用方 + 请求体哈希），成功响应在 2xx 时写入缓存，命中回放时加 `X-Fallback: cache` 并计数；实现了「不缓存、不跨请求命中」的硬约束。
- **运行时配置改为快照替换并支持回滚（#819）**：`ModelServiceRegistry` 的实例/适配器更新改为「复制 → 改副本 → 单次发布」，刷新失败时三处引用一起回滚；派生组件（负载均衡器/限流器）失败不再只打日志。
- **媒体类服务不再重试非建连失败（#827）**：`tts` / `stt` / `imgGen` / `imgEdit` 只在连接未建立（`ConnectException` / `UnknownHostException` / `NoRouteToHostException`）时重试，避免读超时后重复下发带来的重复计费。
- **staging/prod 启动期校验共享态依赖可达（#825）**：开关打开却没部署 Redis 时，启动阶段直接给出可行动的失败；`OFF`/`WARN`/`FAIL` 三档可配，仅 staging/prod 生效。
- **JWT 密钥长度不再由 Bean Validation 拦截（#821）**：`@Size` 会先于启动门闩失败，导致 `JAIRouter_SKIP_AUTH_WARNING=true` 逃生舱失效；长度与强度判定保留在 `SecurityConfigurationValidator` 与 `StartupSecretKeyChecker`。
- **API Key 用量统计只回写单个 Key（#811）**，以及 **YAML 内置 Key 的旧权限也走归一化（#813）**：前者消掉每请求整表序列化与多副本回滚风险，后者修好 dev 内置 Key 调服务 403。
- **降级策略只求值一次（#816）**：`fallbackStrategy.fallback(...)` 不再被调用两次。

#### 能力补齐与观测

- **`/v1` 原生面补齐音频与图像（#835）**：`POST /v1/audio/speech`、`/v1/audio/transcriptions`、`/v1/images/generations`、`/v1/images/edits` 四个端点可用，响应不再被 `RouterResponse` 包裹；仍未映射的媒体路径给出 501 与 `/api/v1/...` 指引（#830）。
- **密钥格式编入 keyId（#826）**：新密钥形如 `sk-<keyId>.<secret>`，校验从「遍历整个缓存逐个比对哈希」降为「按 keyId 取唯一候选比对一次」；旧格式继续可用。
- **健康检查默认改为 HTTP 探活（#833）**：默认 `mode: http` + `http-path: /v1/models`，2xx/3xx/404/405 视为健康，5xx/超时/连不上视为不健康 —— 解决「进程僵死但端口还开着仍判健康」。
- **服务级限流桶的全局语义可见（#824）**：启动时点名未开启 `client-ip-enable` 的服务，并补了文档说明该桶是全局上限。
- **认证排除清单改为分隔符边界匹配（#834）**：`/health` 不再顺带把 `/healthz` 之类的新端点变成匿名。
- **文档认证头示例统一（#820）**：143 处 `Authorization: Bearer` 示例改写为 `X-API-Key` / `X-Jairouter-Token`，保留 8 处确实指下游凭据的示例。

#### 升级提示

1. **健康检查默认改为 HTTP**：升级后默认会 `GET <base-url>/v1/models`，上游返回 5xx 会被判不健康。想保留旧语义请设 `jairouter.health-check.mode: tcp`。
2. **JWT 头名默认改为 `X-Jairouter-Token`**：旧头名仍被接受（兜底），但建议客户端一并迁移。
3. **默认上游改为 `http://localhost:11434`**：`config/router/services.yml` 的九个实例全部改用 `${MODEL_UPSTREAM_BASE_URL:...}`，请按实际部署设置该环境变量。
4. **新密钥格式 `sk-<keyId>.<secret>`**：新签发的密钥形态变化，旧密钥继续可用；请在客户端按「不透明字符串」处理，不要解析前缀。
5. **staging/prod 会校验共享态 Redis 可达性**：若依赖 Redis 却没部署，启动会失败；可用 `jairouter.cluster.shared-state-check.redis-reachability: OFF` 关闭。

### [3.5.6] - 2026-10-30 - 缺陷修复（v3.5.5 八段审计收口时仍开着的 14 条：#776–#789）

`v3.5.5` 的后续补丁版：审计收口时留下的 14 条开放 issue 全部修完，覆盖账户权限、配置写入的运行时生效、入口协议面、控制台回显、配置与测试诚实性，以及三条需要先定行为再动手的缺陷。**无 API 破坏性变更**，但有三处行为变更与一条库结构迁移值得在升级前看一眼（见文末「升级提示」）。

#### 账户与权限（#789 / #777）

- **JWT 账户以数据库为准（#789，P1）**：此前认证先查 `auth/jwt.yml` 的 YAML 账户，命中即不再看数据库 ⇒ 控制台删除或禁用某个账户后，同名的 YAML 账户仍然能登录（删除还会在下一次启动时被种子数据重新写回）。现在库里只要存在该账户就是权威：禁用即拒绝、删除即失效；YAML 账户退化为「首次启动的种子数据」（表为空时才写入），yml 里的注释也写明了这一点。
- **控制台删除账户改为软删除（#789）**：硬删除后同名的 YAML 账户会在重启时被重新种回，等于「删了又回来」。现在改为打 `deleted` 标记（迁移 `V6__jwt_account_soft_delete.sql`，H2 与 PostgreSQL 各一份），列表与登录都过滤该标记；同名再建会复活该行，而不是插入重复用户名。
- **API Key 视图回显 IP 白名单（#777，P3）**：`ApiKeyVO` 新增只读字段 `allowedIpAddresses`（无白名单时返回空数组），控制台编辑弹窗据此回填 —— 此前打开编辑后直接保存会把白名单清空。

#### 控制台写入的运行时生效（#776 / #778）

- **服务配置写入后刷新运行时注册表（#776，P2）**：保存、删除、更新服务配置只写库与本机缓存，运行时按服务类型缓存的实例集合没变 ⇒ 控制台显示「保存成功」，实际路由仍用旧实例，重启才生效。现在六条写路径都调用 `ModelServiceRegistry.refreshServiceConfig(serviceType)`，校验失败时不刷新。
- **适配器加载失败不再静默（#778，P2）**：加载单个适配器时捕获异常只打日志，失败的定义从此消失、没人知道。现在失败被记进注册表（`loadFailures`），并由新增的 `/actuator/health` 指示器 `adapterLoad` 报告（`jairouter.router.adapter.health.enabled` 默认开启；`fail-health` 默认 false ⇒ 只报告、不把容器拖成 unhealthy，避免一个坏定义让整个实例退出负载均衡）。

#### 入口协议面（#779 / #781）

- **`/v1/messages` 空请求体回 400（#779，P2）**：此前空体在空指针上落 500。现在与 `/v1/chat/completions` 一致，返回 400。
- **`/v1/messages` 的 413 用 Anthropic 的错误类型（#781，P3）**：超限请求体此前返回 `invalid_request_error`，Anthropic 客户端会当成「参数写错」。现在 413 在 Anthropic 面映射为 `request_too_large`，OpenAI 原生面仍为 `invalid_request_error`。

#### 配置与测试诚实性（#787 / #788 / #783 / #784）

- **删掉三处未接线的管理端点开关（#787，P3）**：`jwt-tokens` / `jwt-blacklist` / `jwt-persistence-health` 三个 `management.endpoint.*.enabled` 在仓库里没有任何 `@Endpoint` 实现 ⇒ 打开也访问不到。按「不能接线就删」从三个 yml 文件删除。
- **删掉零消费方的持久化属性类（#788，P3）**：`JwtPersistenceConfiguration` 里的两个 `@ConfigurationProperties` 类与两个 `@Bean` 全仓无读取方，整文件删除；`jairouter.security.jwt.persistence.*` 键树本身仍是活的（多处 `@ConditionalOnProperty` 消费），未动。
- **`FILTER-012` 改成真正验证它覆盖的契约（#783，P3）**：原名「大请求体跳过缓存」的用例实际只发 15 字节，且没有任何缓存断言。现在改名为「小请求体缓存后原样透传给下游」，并断言下游再读能拿到逐字节相同的 body（真实超限覆盖仍在 `CachedBodyWebFilterPayloadLimitTest`）。
- **注释指向不存在的类（#784，P3）**：改为指向真实存在的 `AdapterConfigRequestBodyEndToEndTest`（真起 Netty、真控制器与真中央处理器的 400 路径）。

#### 行为决策（#780 / #782 / #785）

- **重置配置的备份文案如实说明（#780，P3）**：备份是单槽覆盖写、且没有一键恢复接口，响应 message 却说「已备份到键 xxx」。现在明确写出「没有一键恢复接口，恢复需在配置存储层手工操作；每次重置会覆盖上一次的备份」。
- **服务能力全为 false 的适配器写入前拒绝（#782，P2）**：`capabilities` 全 false（或不传）此前能保存成功并注册，但没有任何服务类型会路由到它。现在前置校验并返回 400，说明「至少要有一项服务能力」。
- **安全通知的错误体回填同一个请求 ID（#785，P3）**：响应头与结构化日志用的是 `resolveRequestId(exchange)`，错误体里的 `requestId` 却恒为 null。现在序列化前把同一个值填进 `requestId` / `request_id`，三方可以互相关联。

#### 升级提示

- **JWT 账户优先级变了**：`auth/jwt.yml` 的 `accounts` 现在只是首次启动的种子数据。库里已有同名账户时，改 yml **不会**改变该账户的口令、角色或启用状态——请到控制台改。
- **库结构迁移**：新增 `V6__jwt_account_soft_delete.sql`（给 `jwt_accounts` 加 `deleted` 列，默认 false），Flyway 启动时自动执行。
- **控制台删除账户是软删除**：行仍在库里（`deleted=true`），只是不再出现在列表与登录校验中；要彻底清除请在数据库里删掉该行。
- **能力全为 false 的 Adapter 现在会被拒绝**：既有脚本或模板若提交全 false 的 `capabilities`，升级后会拿到 400；至少勾选 chat / embedding / rerank / tts / stt / imgGen / imgEdit 之一（只勾 `streaming` 不算）。
- **`/v1/messages` 的 413 错误类型变了**：由 `invalid_request_error` 改为 `request_too_large`，按 `error.type` 分支的客户端需要兼容。

### [3.5.5] - 2026-10-29 - 缺陷修复（八段流程审计：入口协议 / 认证权限 / 路由决策 / 出站 / 响应侧 / 记账 / 控制台写入 / 失败语义）

本次发布把一次「按『一次请求从进来到出去』拆成八段」的审计结果全部落地：45 条发现里凡影响调用成败与响应正确性的都已修复，其余以 issue 留存。

#### 入口协议与错误语义（#681 / #682 / #683 / #685 / #686 / #717）

- **超限请求体以 413 终止（#681，P1）**：请求体超过 10MB 上限时，此前读完即丢弃、继续放行，客户端拿到的是「请求成功但没有内容」。现在以 `413 PAYLOAD_TOO_LARGE` 终止并给出明确错误体。
- **聊天补全缺请求体回 400（#683，P1）**：`/api/v1/chat/completions` 空体此前在空指针上落 500。现在返回 400 与「Request body is required」。
- **认证失败响应补 Content-Type（#686，P2）**：401 响应体是 JSON 却没有 `Content-Type: application/json`，部分客户端会按文本解析失败。
- **下游连接失败与超时回 502 / 504（#682，P1）**：此前统一落 500，且把下游地址与「Connection refused」原文回给客户端。现在分别是 502「下游服务连接失败」与 504「下游服务响应超时」，固定文案、不带内部细节。
- **非流式路径读回下游错误体（#717，P1）**：此前上游 4xx/5xx 的响应体被整段丢弃，客户端只看到「下游服务返回 400」。现在解析 `error.message` / `error.code` / `Retry-After` 并透出上游语义，状态码保持上游原始码。
- **Anthropic 面错误类型按状态码选择（#685，P2）**：502 此前也标 `invalid_request_error`，现在 4xx 用 `invalid_request_error`、5xx 用 `api_error`，并翻译下游错误体。

#### 认证与权限（#693 / #694 / #695 / #696 / #697 / #698 / #704 / #705 / #706）

- **API Key 的 IP 白名单真正生效（#693，P1）**：认证链从未把客户端 IP 交给校验器，`ipAllowlist.contains(null)` 恒假 ⇒ **只要配了白名单，这把 Key 一律 401**。现在把真实客户端 IP 传入并按 CIDR 匹配，`unknown` 一律拒绝（fail-closed）。
- **刷新令牌先过黑名单（#694，P1）**：此前 `/refresh` 不查黑名单，已吊销但未过期的令牌可以换来一枚新令牌；同时修掉「复制自定义声明时把旧 `jti` 也复制过去」导致新令牌一签发就在黑名单里的缺陷。
- **日志与 span 里的凭据不再落盘（#695，P2）**：URL 的查询串统一脱敏，`?token=` / `?access_token=` 只在 WebSocket 握手路径保留（该路径确实需要）。
- **自助撤销按令牌属主判权（#696，P2）**：撤销校验的是请求体里的 `userId`，与目标令牌的真实属主没有绑定。现在改为按令牌记录的属主判定。
- **登录失败按用户名 / IP 累计并锁定（#697，P2）**：此前登录端点没有任何频控，唯一能发 `BRUTE_FORCE_ATTEMPT` 审计的是测试数据接口。现在累计失败达阈值即锁定，并发出真实审计事件。
- **调用历史摄取按主体校验属主（#698，P2）**：`/api/call-history/record` 可写入任意 `apiKeyId` 的历史。现在校验写入主体与 `apiKeyId` 的归属。
- **账户删除 / 禁用后已签发令牌立即失效（#704，P1）**：删除账户只删库、禁用只改标志位，令牌继续可用到过期。现在两者都会把该账户的活跃令牌拉黑。
- **重置 API Key 保留白名单与配额（#705，P1）**：重置此前是「删掉再建」并只带 6 个字段，IP 白名单、配额、限流设置全部丢失。现在先读出旧设置、再原子替换。
- **配置重置需要显式确认（#706，P1）**：重置动作不可逆却无需确认，且失败仍返回 200。现在需要显式确认、重置前自动备份，失败如实回错。

#### 路由与负载均衡（#687 / #688 / #689 / #690 / #691 / #692）

- **一致性哈希环构建后只读（#687，P1）**：环是类级 `TreeMap`，每个请求都在共享环上增删，并发下可能读到半更新的结构。现在按实例集合缓存不可变快照（`computeIfAbsent` 原子构建，上限 128）。
- **在途调用记账落在同一个负载均衡器上（#688，P1）**：加计数打在池策略 / 粘性包装器上，减计数却回到服务类型默认 LB ⇒ 最少连接策略的在途数只增不减。现在成对记账。
- **亲和性上下文单点清理（#689，P1）**：限流早退的三条路径没有清理 `ThreadLocal`，`boundedElastic` 线程复用会把上一个请求的 `apiKeyId` 带给下一个请求（API Key 串号）。现在统一 `try/finally` 清理，且 `set(null)` 会清除旧值。
- **粘性包装器按委托复用（#690，P2）**：每次选择都 `new StickyLoadBalancer`，内部哈希环快照永远命中不了。现在按委托 LB 缓存。
- **虚拟节点键回退到实例标识（#691，P2）**：`instanceId` 缺失时虚拟节点键退化成 `null#i`，同一环里的实例互相覆盖、部分实例永远选不到。现在按 `instanceId → baseUrl → name` 回退。
- **ip-hash 环按候选集缓存（#692，P3）**：每个请求重建环、每个节点新建一个 `MessageDigest`。现在环缓存 + `ThreadLocal` 复用摘要。

#### 出站（#699 / #700 / #701 / #702 / #703）

- **WebClient 缓存键改用稳定变体名（#699，P1）**：键里含 `Consumer` 的 identity hashCode，追踪路径每次新建 lambda ⇒ 缓存永不命中且无界增长。现在按「URL + 变体名」缓存并设上限。
- **出站响应体内存上限可配（#700，P1）**：未设 `ExchangeStrategies`，默认 256KB ⇒ 长响应、含图片或 TTS 音频的响应直接 500（上游已计费）。现在默认 10MB、可配，超限回 502。
- **流式请求用独立传输层超时（#701，P1）**：`responseTimeout` 60 秒是「相邻两次网络读」的上限，SSE 每块都算一次读 ⇒ 静默 60 秒即被传输层掐断，而应用层 5 分钟的空闲看门狗永远等不到。现在流式变体单独放宽到 10 分钟、可配。
- **适配器测试接口恢复连接期 SSRF 守卫（#702，P2）**：该接口自建 `WebClient`，只用「建连前解析一次」的校验，DNS 重绑定可绕过。现在统一走连接池，由连接期解析器拦截。
- **URL 规范化不再丢查询串（#703，P3）**：带 `?api-version=` 的上游地址被规范化截断成无参路径。现在保留查询串，fragment 仍丢弃但会告警。

#### 记账与配额（#710 / #711 / #712 / #713 / #714 / #715 / #716 / #719）

- **中断的流也记用量（#710，P1）**：客户端中途断开时既不记用量、配额还整笔回滚 ⇒「读几个块就断开」可反复绕过每日 token 配额。现在按实际消耗结算并记失败调用历史。
- **今日请求数不再重复自增（#711，P2）**：一次认证里统计对象自增两次，日配额与概览读数翻倍。
- **非流式响应缺少 usage 时按文本估算（#712，P2）**：此前无 `usage` 就既不估算也不记账，配额停在预估值。现在按请求 / 响应文本估算（与流式同口径）。
- **TokenUsage 携带 apiKeyId（#713，P1）**：记录里从不写 Key，按 Key 的 token 统计恒为空。
- **成功率分母改为区间（#714，P2）**：分母用全量计数、分子用区间计数，成功率被稀释。
- **用量统计并发安全（#715，P2）**：`HashMap` 读改写 + 整仓保存 → 丢更新与写放大；现在用并发容器并只落盘被更新的那个 Key。
- **流式成败在流终端记账（#716，P1）**：流式响应当「建流即成功」，失败流也记 200 成功、熔断器从不动作。现在在流的终端（完成 / 异常 / 取消）记最终结果。
- **配额结算只在最终结果落一次（#719，P2）**：重试链路里第一次失败的结算消费掉 CAS，重试成功后无法再结算；现在只在「确定不再重试」时结算，取消路径仍即时结算。

#### 响应侧与缓存（#684 / #720 / #721 / #722 / #723 / #724 / #725）

- **SSE 脱敏按 UTF-8 字符边界解码（#684，P2）**：跨块的多字节字符被逐块解码成 U+FFFD，中文与 emoji 在响应里变成乱码。
- **支持 `stream_options.include_usage`（#720，P1）**：该参数此前被静默丢弃，客户端永远等不到 usage 帧。现在按请求在 `[DONE]` 前补一帧 `usage`。
- **截断流不写缓存（#721，P1）**：上游异常结束时，已收到的部分块被当作完整响应缓存 1 小时。现在只有带终止标记（`[DONE]` / `finish_reason` / `message_stop`）的流才入缓存。
- **缓存键补入两个影响输出的参数（#722，P2）**：`include_stop_str_in_output` / `ignore_eos` 不进键，取值不同的请求会互相命中。
- **未指定 temperature 不再视为确定性（#723，P2）**：`temperature == null` 表示「用上游默认值」，不表示确定性；此前这类请求会被缓存并在 1 小时内复用。
- **响应统一回写 `X-Request-Id`（#724，P3）**：`extractRequestId` 全仓零调用，客户端拿不到可追踪的请求标识。
- **响应体解析失败不再打全量正文（#725，P3）**：日志只记长度与摘要，避免用户内容与上游细节落盘。

#### 重试与失败语义（#718）

- **客户端错误不再重试（#718，P1）**：不可重试名单只认 Spring 的阻塞式异常，网关自己的 `DownstreamServiceException` 被显式列为可重试 ⇒ 上游 400/422 也被重放三次；同时支持从异常携带的 `Retry-After` 生成重试预算。

#### 配置与运维（#674 / #676 / #677 / #678 / #679）

- **凭据环境变量只认主名（#674，P2）**：`DEV_JWT_SECRET` / `STAGING_JWT_SECRET` / `PROD_JWT_SECRET` / `ADMIN_PASSWORD` 四套别名与配置绑定读取的变量不一致 —— 最坏情况下「门闩检查强密钥、绑定用弱密钥」。现在只认 `JWT_SECRET` 与 `INITIAL_ADMIN_PASSWORD`，旧名字只告警。
- **JWT 持久化配置只保留一处定义（#676，P2）**：同一棵配置在两份 yml 里重复定义，后导入者胜 ⇒ 改 `config/auth/jwt.yml` 的持久化开关一律无效。现在只在 `config/security/persistence-base.yml` 定义。
- **镜像导出的 JWT 旋钮真正生效（#677，P3）**：`JWT_ALGORITHM` / `JWT_EXPIRATION_MINUTES` 此前没有绑定；同时删掉三个从未被读取的 ENV。
- **黑名单检查只在确实使用 Redis 时探测（#678，P3）**：默认部署每次启动都会告警「黑名单存储不可达…撤销的令牌不会被拦截」，而实际黑名单走本地存储 —— 告警与事实相反。
- **新增《环境变量参考》（#679）**：此前没有任何一篇文档列出完整环境变量清单；同批修掉配置页里两个并不存在的变量与一个不存在的 CLI 参数。

#### 控制台与配置写入（#707 / #708 / #709）

- **服务类型配置写入后本机缓存立即刷新（#707，P2）**：写入只落库与广播，本机 `ModelServiceRegistry` 的服务配置缓存不失效 ⇒ 本副本要重启才生效（多副本下表现为「有的副本生效、有的不生效」）。现在按服务键精确重建缓存并重载负载均衡与限流，已删除的服务会被摘掉。
- **YAML 定义的规则 / 资源池不再谎报删除成功（#708，P2）**：`remove` 是 `void` + `removeIf` 静默，删不掉的条目仍参与路由而接口回 200。现在 `remove` 返回是否真的删掉，YAML 只读条目与持久化层缺失都返回 409 并说明原因；成功删除仍 200，但响应体新增 `yamlRuleActive` / `yamlPoolActive`，提示「删掉同 id 覆盖项后 YAML 条目会复活」。
- **创建 Adapter 先校验后落库（#709，P2）**：`capabilities` 里显式给 `null` 会在构造期拆箱 NPE、`type=extend` 缺 parent 被兜底 catch 包成 500，而定义**已经落库**（重试永远 409）。现在值级与字段级校验前置于构造，返回 400 并点名字段，顺序改为「校验 → 构造 → 落库 → 切内存」。**行为收紧**：省略 `auth` / `capabilities` 由 201 改为 400（控制台向导始终发全字段，直连 API 的客户端会感知）。

#### 升级提示

- **`/api/auth/jwt/tokens` 等网关自身端点仍用 `X-Jairouter-Token` 头**（`Authorization` 留给下游）——与 3.5.4 一致，本次未改。
- **`jwt.persistence.enabled` 的语义已在文档里写明**：它只控制生命周期服务、过期调度器、健康探针与两个配置属性，**不控制令牌是否落库**。
- **配置重置现在需要显式确认**：脚本化调用请带上确认参数，否则返回参数错误。
- **流式传输层超时与空闲看门狗仍是两处配置**：`jairouter.webclient.streaming-response-timeout-seconds`（默认 600）与 `jairouter.streaming.idle-timeout`（默认 5 分钟），二者都会生效，取先到者。


### [3.5.4] - 2026-10-27 - 缺陷修复（路由与熔断记账 / 健康检查 / 默认凭据与启动 profile）

#### 路由与熔断记账（#647 / #648 / #649 / #653 / #654 / #655）

- **4xx 不再计入熔断失败（#647，P1）**：此前上游 400/401/404/429 与 5xx 一样记为实例失败 —— 客户端把请求写错，就能把健康实例打进熔断。现在调用结果三分类（`SUCCESS` / `CLIENT_ERROR` / `INSTANCE_FAILURE`）：4xx（含上游 429）只完成在途计数、不计失败；5xx、超时、连接失败才计入。`ModelServiceRegistry.recordCallComplete` 的 `success` 参数也真正生效了（此前无条件记成功）。
- **实例级限流拒绝后继续尝试（#654，P1）**：`selectWithRateLimit` 的尝试上限从 `min(size, 3)` 改为候选总数 —— 前几个实例被限流时不再误报 503「All instances rate limited」，只要还有空闲实例就能选到。
- **随机负载均衡器不再自带熔断器（#648，P2）**：移除类内的 `Map<String, CircuitBreaker>` 与硬编码 5 次 / 60 秒 / 2 次的阈值，可用性统一由 `CircuitBreakerManager` 与上游判定 ⇒ 实例级 `circuit-breaker.enabled=false` 现在真正被尊重；空候选统一抛 `IllegalArgumentException`；每请求 `SecureRandom.getInstanceStrong()` 改为类级实例。
- **按策略名缓存负载均衡器（#649，P2）**：池路由下 round-robin 此前每请求新建负载均衡器 ⇒ 永远选第一个实例。现在按策略名 `computeIfAbsent` 缓存，计数跨请求累积（这才是它的语义）。
- **自适应阈值真正写入熔断器（#653，P2）**：`AdaptiveThresholdManager.updateCircuitBreakerThreshold` 此前只把新阈值写进日志，而且每个自适应周期都会 reset 实例熔断状态。现在阈值经 `CircuitBreakerManager.updateFailureThreshold(...)` 落到实例覆盖表，阈值未变时不动现有状态。
- **失败请求释放在途计数（#655，P2）**：最少连接策略的 `recordCallFailure` 此前只增不减 ⇒ 实例的在途计数持续上涨、会被永久压到队尾；现在失败同样释放并钳在 0。`LoadBalancerManager` 的容器改 `ConcurrentHashMap` + `computeIfAbsent`，轮询下标改 `Math.floorMod`，`isInstanceHealthy` 复用 `InstanceKeys.healthKey`。

#### 健康检查（#650 / #651 / #652）

- **实例不再连坐（#650）**：无效或缺失 `base-url` 的实例直接判不健康并给出原因；单个实例的异常不再中断同服务其它实例的检查。
- **探活参数可配（#651）**：新增 `jairouter.health-check.*`（探活方式 / 间隔 / 超时 / 并发）；检查批次移出默认单线程调度器，上一轮未完成则跳过本轮，间隔按上一轮结束时间计。文档里从未绑定过的 `model.load-balance.health-check.*` 已更正。
- **状态入库按副本匹配（#652）**：缺 `instance-id` 时按 `base-url` 匹配同名副本；状态未变不写库。

#### 默认凭据与启动 profile（#663 / #664 / #666）

- **内置测试 API Key 撤出基础配置（#663，P1）**：`config/auth/api-key.yml` 不再内置 `sk-test-api-key-12345678`，改由 `application-dev.yml` 提供。该密钥此前在 `prod` 也生效（`/v1/**` 只要求「已认证」），等于给所有人一条可用的调用凭据。
- **JWT 密钥与管理员口令不再有公开兜底（#664，P1）**：基础配置的回落从已知字面量改为 `${random.uuid}`，随机值在启动日志里打印一次；生产仍由启动门闩拒绝启动。默认管理员口令的提示文案同步更正（此前它说「首次启动将生成随机密码」，而当时并没有随机生成）。
- **不再隐式以 dev 启动（#666，P1）**：`config/common/server.yml` 里的 `spring.profiles.active: dev` 已删除 —— 它随发布包分发，导致任何未显式指定 profile 的启动都按 dev 跑、公开测试凭据随之生效。现在不指定即 `default` profile。

#### 日志（#669）

- **其它 profile 的日志不再全丢**：`logback-spring.xml` 的所有 root 都写在 `<springProfile>` 块内，只有 dev/default、test、prod、json-logs 能匹配 —— 仓库里真实存在的 `staging` 落在块外 ⇒ appender 全部「not referenced」，应用日志与启动失败栈一行都不出现（实测只有 5 行 logback 自身的警告，随后进程以退出码 1 结束）。现补一段 `name="!(dev | default | test | prod | json-logs)"` 的兜底 root（CONSOLE + ASYNC_FILE + ASYNC_ERROR）。

#### 依赖（#612 / #613）

- `frontend`：happy-dom 20.14.5 → 21.0.4（GitHub advisory GHSA-834v-8h66-3h79），vitest / @vitest/mocker → 5.0.5（两条同源 advisory，受影响上限均为 5.0.3 以下）；两条 Dependabot alert 已清零。

#### 升级提示

- **裸跑不再进 dev**：`java -jar …` 或 `./mvnw spring-boot:run` 不带 profile 时按 `default` 启动 —— 没有内置测试 Key、没有固定口令（随机值打印在启动日志）。要 dev 的便利请显式加 `--spring.profiles.active=dev`（或 `-Dspring-boot.run.profiles=dev`）；文档已同步。
- **内置测试 API Key 只在 dev**：`sk-test-api-key-12345678` 不再出现在发布包里。依赖它的脚本请显式启用 dev profile，或自带 Key。
- **非 prod 且未设 `JWT_SECRET` 时密钥每次启动随机生成** ⇒ 重启后旧令牌全部失效；多副本或共享环境请显式设置。
- **staging 必填 `JWT_SECRET`**（兼容别名 `STAGING_JWT_SECRET`）：缺了会在绑定阶段失败（`@Size(min = 32)`）。文档新增「各 profile 的必填环境变量」表。
- **健康检查配置项换了位置**：现在读 `jairouter.health-check.*`；旧的 `model.load-balance.health-check.*` 从未绑定过。
- **只影响此前记账或选路错误的场景**：#647（4xx 不再算失败）/ #654（限流后继续尝试）/ #655（失败释放在途计数）/ #649（池路由的 round-robin 真正轮转）/ #653（自适应阈值真正生效，此前新阈值只出现在日志里）。无 API 契约变更。

### [3.5.3] - 2026-10-25 - 缺陷修复（主流程审计：配置优先级 / 图像编辑 / 健康键 / 出站路径 / adapter 校验）

#### 主流程审计与五条修复（#634 / #635 / #636 / #637 / #638）

- **外部挂载配置现在真正覆盖（#634，P1）**：`spring.config.import` 的语义是「同一列表里越靠后越优先」，而 `application.yml` 曾把 `/app/config` 的三条外部导入排在最前面 ⇒ 挂载文件里的同名键被 classpath 默认值静默覆盖，与文档和 k8s ConfigMap 的承诺相反。现已把三条外部导入移到列表末尾；新增 `ExternalConfigReporter`，启动时打印「外部配置已生效（按后导入者优先覆盖 classpath 同名键）: …」，目录存在却读不到任何已知文件时告警。
- **图像编辑改为 multipart（#637，P2）**：`/api/v1/images/edits` 此前声明 `@RequestBody ImageEditDTO.Request`，而该 DTO 含 `List<FilePart>`、JSON 根本反序列化不出来；试验场发的又是 multipart ⇒ 该端点对两端都不成立。现改为与 STT 一致的 multipart（`image` / `image[]` / `mask` + 文本部件），出站把文件部件读成内存资源再组装（此前 `MultipartBodyBuilder` 直接塞 `FilePart`，出站同样会失败）。
- **健康状态键不再坍缩（#636，P2）**：实例未配 `instance-id` 时，`ServiceStateManager` 与 `ServerChecker` 用 `serviceType:null` 作键 ⇒ 同服务所有无 id 的实例共享一份健康状态，一个不健康会连坐其它实例。新增 `InstanceKeys`（`instance-id` → `baseUrl` → `name` → `unknown`）。
- **出站路径取自被选中实例（#635，P2）**：`BaseAdapter` 原先按模型名反查 `path`，而池名 / `auto-model` / 别名并不是实例名 ⇒ 取到空串、请求被打到上游根路径；同名多实例时还会串用别人的 path。改为优先用选中实例自己的 `path`，缺失才回退反查。
- **adapter 名启动期校验（#638，P3）**：未注册的 adapter 名原先要等首个请求才抛 `IllegalArgumentException`。新增 `AdapterReferenceValidator`（`ApplicationReadyEvent`）扫描全局 / 服务级 / 实例级三层引用，默认只 `ERROR` 不阻断启动，`jairouter.config.validation.strict-mode=true` 才阻断；请求期报错同时带上 `registered=[…]` 上下文。

#### 配置单源化（#643）

- `model.services` 曾在 `config/router/services.yml` 与 `config/base/model-services-base.yml` 各定义一次，因 base 导入更靠后而实际生效 —— router 那份是死配置，改它不生效且无任何提示。现单源化到 `config/router/services.yml`（搬运的是**当前实际生效**的那套实例定义），base 只保留全局聚合策略（`load-balance` / `adapter` / `rate-limit` / `circuit-breaker` / `fallback`）。
- 新增 `ServiceDefinitionSingleSourceTest` 双向守卫：结构上只允许一处定义 `model.services`（带反空转断言），且默认实例值不得因搬家而变化。

#### 升级提示

- **#634 是行为变更**：此前「写在 `/app/config` 却没生效」的同名键，升级后真正生效。升级前请核对挂载文件的内容；启动日志里的「外部配置已生效…」可用来确认挂载被读到。挂载没写的键仍取 classpath 值（不是整树替换）。
- **#637 是契约变更**：`/api/v1/images/edits` 现在只接受 `multipart/form-data`（例：`-F "image[]=@body-lotion.png" -F "mask=@mask.png" -F "prompt=…"`），JSON 调用方会收到 415。
- **#636 会让健康状态重置一次**：已配 `instance-id` 的实例键完全不变；未配的从 `chat:null` 变为 `chat:<baseUrl>`。
- **#635 只影响此前打错的请求**（池路由 / `auto-model` / 同名多实例）；**#638 默认只告警不拦启动**；**#643 的生效值保持不变**（默认实例仍是 `qwen3:4b` / `gpustack`）。

### [3.5.2] - 2026-10-24 - 功能发布（终端用户级限流 + 客户端维度限流接线）

#### 终端用户级限流（#627 / #628 / #629）

- **新能力**：按 `(调用方 API Key × 终端用户)` 计每分钟额度。这是「多人共用一个 API Key」场景下唯一不需要一人一 Key 的办法 —— 共享 Key 此前只能靠「按 IP 计」或干脆不限。
- **身份取值顺序**：请求头 `X-End-User-Id` → 请求体 `user`（`ChatDTO.Request` / `EmbeddingDTO.Request` / `ImageGenerateDTO.Request` / `ImageEditDTO.Request`）→ Anthropic `metadata.user_id`。只接受 `[A-Za-z0-9._:@/-]` 且 ≤64 字符；不合规或超长取 SHA-256 前 16 位。**原始标识绝不进入 Redis 键、日志或错误响应**（日志只打 8 位指纹）。
- **计数**：固定分钟窗口（按钟对齐）。键 = `sha256(apiKeyId|userId)` 前 16 位。默认本机 Caffeine 有界计数器（条目上限 `local-cache-size`，默认 50000）；开启 `jairouter.ratelimit.distributed.enabled` 后改用 Redis 单脚本原子计数（`INCR` → 首次写入设 TTL → 超限 `DECR` 回滚），Redis 故障 fail-open 并计 `degraded`。
- **超限响应**：429 + `Retry-After` / `X-RateLimit-Limit` / `X-RateLimit-Remaining` / `X-RateLimit-Reset`；响应体沿用中央异常处理器与 `V1ErrorBodyMapper`（`/v1/**` 上是 `rate_limit_error`），不新增错误码、消息里不含用户标识。
- **配置**：`jairouter.ratelimit.end-user.*` —— `enabled`（默认 `false`）、`requests-per-minute`（默认 60）、`header-enabled`、`missing-identity`（`skip` / `reject`）、`local-cache-size`、`fingerprint-length`。
- **不是安全边界**：身份由调用方自报，可被伪造。要防冒用，需要在网关层做鉴权；本层只解决「同一 Key 下的公平分配」。

#### 客户端维度限流接线与退避头（#623 / #624 / #625）

- **接线（#623）**：`RateLimitManager.tryAcquireClientIp` 长期「实现完整但主链路没有调用方」，配置与文档因此长期给出「已生效」的错觉。现在它被接进主链路（认证之后、服务级预扣与缓存读之前），拒绝时返回 429。
- **默认值反转（16 处 yml）**：仓库自带的 `client-ip-enable` 一律改为 `false` —— 集群 + 无 L7 反代时 `remoteAddress` 是节点 IP，按 IP 计数会把不同客户端合并成一个桶。**该开关此前不生效，所以这次默认值调整不改变任何实际放行行为**；要按 IP / Key 限流需运维显式开启。
- **退避头（#624）**：服务级 429 与实例全限 503 现在带 `Retry-After: 1`（滑动窗口窗格 1 秒，对令牌桶也是安全上界）。`X-RateLimit-*` 仍不提供 —— 该层限流器不暴露剩余量，硬编一个值会让客户端读错。
- **窗口表有界（#625）**：`auth/security/service/TokenBucketRateLimiter` 的窗口表由无界 `ConcurrentHashMap` 改为 Caffeine 有界缓存（10000 条、2×窗口过期）。代价是被淘汰的 Key 窗口会重置、可能带来一次额外突发；需要严格计数请用 `jairouter.quota.*`（javadoc 已写明）。

#### 文档与门闩

- 中英对称改写的页面：`configuration/rate-limiting.md`（新增「终端用户限流」一节、重写「客户端 IP 限流」的实现状态）、`deployment/multi-replica.md`（两条 Redis 计数路径与开关语义）、`deployment/kubernetes.md`（限流态那一行）、`reference/roadmap.md`（v3.5.2 块 + 「接线完成」更正）。
- `scripts/docs/check-capability-claims.py`：更新限流能力的展示名与 `EXTRA_ANCHORS`，让「路线图 ↔ 代码」双向对账继续成立。
- 新增两道守卫测试：`DimensionRateLimitDefaultGuardTest`（仓库 yml 不得再出现 `client-ip-enable: true`，带反空转断言）、`ServiceRequestHandlerDimensionRateLimitTest`（接线路径的 429 与退避头）。

#### 升级提示

- **无破坏性变更**：终端用户限流默认关闭；`client-ip-enable` 默认值调整不改变实际放行行为（此前该开关不生效）。
- 若你此前**以为** `client-ip-enable: true` 在生效，升级后需要显式保留该值才会按 IP / Key 限流；同时请确认拓扑能让真实客户端 IP 到达 Pod，否则请改用 `key-dimension: api-key` 或终端用户限流。
- 需要按终端用户限流时：设 `jairouter.ratelimit.end-user.enabled=true`，并让客户端在 `X-End-User-Id`（或 OpenAI 兼容的 `user` 字段）里带上稳定的用户标识。

### [3.5.1] - 2026-10-24 - 补丁发布（记录治理页 + 配置快照实时化 + 技术债批次 A～D）

#### 记录治理与 call-history 密钥来源（#617 / #618）

- **修掉一处「能设、能回显、永不生效」的配置**：`jairouter.call-history.encryption-key-source` 设成 `env` 也不生效 —— `RecordContentCipher` 是 `@Component` 但只有无参构造器，Spring 装配走的正是它（内部写死 `auto`，只读本地密钥文件）。改为 `@Autowired RecordContentCipher(CallHistoryProperties)` 按配置解析密钥来源；环境变量不可用时**回退 `auto` 并如实记录**「请求的来源 / 实际生效的来源 / 环境变量是否可用」，不再静默。
- 新增只读观测：`keySourceRequested()`、`keySourceEffective()`、`environmentKeyPresent()`、`keyFingerprint()`（SHA-256 前 8 位，不暴露密钥本体）、`algorithm()`。
- `GET /api/config/call-history` 新增 `encryptionKeySourceRequested`、`encryptionKeySourceEffective`、`encryptionKeySourceHonored`、`environmentKeyPresent`、`encryptionAlgorithm`、`encryptionKeyFingerprint`、`contentStoredEncrypted`、`maxRecords`（全部只读）。
- 控制台新增「记录治理」页 `/security/record-governance`（安全组第 6 项）：三档记录级别（切 `FULL` 需二次确认）、加密与存储只读卡（配置来源 vs 实际生效、回退警告、密钥指纹、内容上限、保留期、最大记录数）、解密审计入口。菜单 28 → 29 项（tab 总数 29 + 12 = 41），`menu.spec.ts` / `usePermission.spec.ts` / E2E 路由清单同步。

#### 配置快照与 API 路径口径（#605 / #619、#606 / #620）

- `GET /api/config/sanitization` 的 `gatewayResponseFilter` 不再返回写死的旧语义字符串，改为按当前配置实时拼装 `enabled=…;scopeMode=…;sanitizeSse=…;failOnError=…`（#605）—— 此前改过配置之后，该字段描述的行为与实际不一致。
- 文档把网关入口面统一写成真实前缀 `/api/v1/*`，并说明 `/v1/*` 只有 4 个 OpenAI 原生端点（#606）。`configuration/index.md` 的「默认路径」表与 `first-steps.md` 的 `instances[].path` 描述的是**上游服务路径**，刻意未改。

#### 技术债批次 A～D（#604 / #611 / #614 / #615 / #616）

- **A（#611）**：新增走真 HTTP 栈的「控制器 → `ReactiveGlobalExceptionHandler` → 400」端到端用例（请求体缺失，含 500 对照组），并落下裸捕获基线 `src/test/resources/techdebt/bare-catch-baseline.txt`（起点 835 处 / 257 个文件）与 `BareCatchCeilingTest` —— 新增裸捕获会立刻红。
- **B（#614）**：`QuotaLedgerService` 1268 → 1094 行，拆出 `QuotaUsageMapper`、`QuotaLedgerRepositoryGateway`、`QuotaDegradationState`、`QuotaDistributedWriter`；行为不变。
- **C（#615）**：`ServiceRequestHandler` 1027 → 785 行，缓存读侧抽出 `router/handler/ResponseCacheResolver`（220 行）。
- **D（#616）**：只处理两个热点文件 —— `AsyncMetricsCollector` 29 → 0、`MetricsManagementController` 20 → 0 处裸捕获（指标与监控边界只捕获非受检异常），基线 835 → **786**；**其余 786 处挂起**，按批次后续清理。

#### 文档门闩与素材（#607 / #621、#609 / #610）

- `scripts/docs/check-fence-parity.py` 接入 `docs-quality.yml`（自检 4 例 + 全量检查）；同批修掉跨盘符时 `os.path.relpath` 抛 `ValueError` 的崩溃（#607）。此前该脚本存在但从未在 CI 执行。
- 重拍控制台 10 张界面截图（v3.5.0 亮色主题，中英各一套）（#609 / #610）。

#### 升级提示

- 相对 `3.5.0` **无破坏性变更**：无接口删除、无配置键删除、无库结构迁移；`GET /api/config/call-history` 新增字段全部只读。
- `encryption-key-source: env` 现在**真的生效**（此前设了等于没设）：从 `auto` 切到 `env` 前请确认环境变量 `JAIR_CALL_HISTORY_KEY` 已配置且与历史密文所用密钥一致，否则既有记录无法解密。发生回退时接口与页面都会如实显示「请求的来源 ≠ 实际生效」。

### [3.5.0] - 2026-10-24 - 功能发布（响应脱敏覆盖面收口 + 熔断器治理 + 请求侧配置面移除）

> **版本语义追记（2026-10-24，随 3.5.1 补记）**：本版含破坏性变更（移除请求侧脱敏配置面 + Flyway `V5` 删除历史数据），按 semver 严格判定应为 `4.0.0`；当时为不打断 3.x 线按 `3.5.0` 发布，**tag 与 Release 保持原样不回改**。

#### 响应脱敏覆盖面（#560 系列）

- `/v1/**` 的**非流式 JSON** 响应纳入脱敏（#593）：`ExcludedPathsConfig` 删掉 `/v1/` 与 `/v1/**` 两条排除项；`/api/**`（含 `/api/v1/**`）、`/actuator/**`、`/health`、`/metrics`、Swagger 与静态资源仍排除。只改排除表、不改过滤器分支，流式行为当时零变化。
- 生效范围可配置（#595，A 档）：新增 `jairouter.security.sanitization.response.scope.{mode,patterns}`。`mode=exclude`（默认）时 `patterns` 是「不脱敏的例外」，留空回落内置集合（行为与改造前逐字一致）；`mode=include` 时只有命中 `patterns` 的路径脱敏，留空 = 一条都不脱敏（服务端 WARN、控制台显红条）。匹配规则：不带通配符按前缀（`/actuator` 命中 `/actuator/health`），带 `*` / `**` 按 Ant（`/v1/**` 同时命中 `/v1` 本身）。该范围**只作用于 HTTP 响应过滤器**，记录侧脱敏不受影响。
- 控制台与接口：`GET /api/config/sanitization` 的 `response` 增加 `scope`（含 `usingBuiltInDefaults` 与 `warning`）与顶层 `scopeSource`；新增 `POST /api/config/sanitization/scope/preview` 做路径预览；「PII 脱敏管理」页新增只读卡片。本期只读，改配置需重启。
- 响应缓冲上限（#594 / #597）：新增 `jairouter.security.sanitization.response.max-buffered-bytes`，默认 **1 MiB**、下限 1 KiB（配小于 1 KiB 会启动失败）。超限分两种：有 `Content-Length` ⇒ 跳过脱敏、原样放行并记 WARN 与审计事件；chunked（无长度）⇒ 原始字节已消费无法回放，按脱敏失败终止（错误体由中央处理器渲染），**不会输出半截内容**。同批修掉 `finally` 里重复释放 `DataBuffer`（Netty 池化缓冲可能抛 `IllegalReferenceCountException`）与 `switchIfEmpty` 二次写已消费 body 两个缺陷。
- SSE 逐帧脱敏（#560 第二阶段 / #598）：新增 `SseResponseSanitizer`，按行切分 SSE 流、只对 `data:` 负载调用 `sanitizeResponse(payload, "application/json")`；`event:` / `id:` / 注释 / 空行 / `[DONE]` 原样透传，跨块残行保留，单行超上限时该行原样直通并只告警一次，单帧脱敏失败只回退该帧、不中断整条流。`ResponseSanitizationFilter` 覆写 `writeAndFlushWith` 接入；另修「响应头未定类型时回落 `application/octet-stream` ⇒ SSE 被静默放行」的判定缺陷（改为返回 `null` 并用请求 `Accept: text/event-stream` 兜底）。新配置 `jairouter.security.sanitization.response.sanitize-sse`，默认 `true`。
- 默认 PII 规则修正（#561 / #591）：出厂 `pii-patterns` 换成 5 条带边界模式 —— 18 位身份证 `(?<!\d)\d{17}[\dXx](?!\d)`、无分隔 16/19 位卡号、4 位一组卡号、手机号 `(?<!\d)1[3-9]\d{9}(?!\d)`、邮箱。**列表顺序即执行顺序**，长号码必须排在手机号之前（否则前 11 位先被手机号规则吃掉），有测试钉住该顺序。敏感词表去掉 `key`（会命中 `press any key` 之类正常文案）。JSON 键 `traceId` / `spanId` / `requestId` / `traceparent` / `tracestate` 的值默认原样保留（键名大小写不敏感），其余键照旧脱敏。
- 同批修掉一个「测试全绿但生产没生效」的缺口（#591）：默认装配的 `OptimizedSanitizationRuleEngine`（`@Primary`）此前没有 JSON 键名豁免分支，而语料测试 `new` 的是 `DefaultSanitizationRuleEngine` ⇒ 生产上 `traceId` 仍会被打码。抽出 `JsonKeyExemption` 供两个引擎共用，新增 `SanitizationRuleEngineWiringTest`（断言默认装配的是 Optimized）与「同一份 28 条语料在 Optimized 引擎上重跑」。
- 性能警示（#591）：控制台**开启**脱敏前弹二次确认（关闭方向不拦），开启后两张卡片常驻提示；`security/data-sanitization.md` 新增「性能影响与容量评估」（响应侧只覆盖 `application/json`、开销随响应体大小 / 规则条数 / QPS 增长、`SafeRegexValidator` 只拦危险模式不保证性能）。

#### 破坏性变更：移除请求侧脱敏配置面（#601 / #602）

- 请求侧脱敏开关与白名单一直可配置，但入站链路从未调用（`sanitizeRequest` 零调用方，见 #592 / #600）。本版按维护者裁定**整体移除请求侧配置面**，只保留真正生效的响应侧与记录侧（`sanitizeForStorage`）：`SanitizationConfig` 删 `request` 字段与内部类，`SanitizationService` 删 `sanitizeRequest` / `isUserWhitelisted`，`SanitizationConfigStore` / `SanitizationConfigEntity` 收敛为 response-only。
- `GET /api/config/sanitization` 的 `data` 不再包含 `request`；`PUT` 只接受 `response`，只传 `request` 返回 400「需要指定 response 子配置」。保存时保留 `scope` / `maxBufferedBytes` / `sanitizeSse`，不会因为一次保存把 #560、#594 的配置重置为默认值。
- 新增 Flyway `V5__remove_request_sanitization_scope.sql`（H2 与 PostgreSQL 各一份）：删除历史 `request` 配置行、删除只服务于请求侧白名单的 `whitelist_users` 列。
- 控制台删除「请求侧配置」卡片与顶部 `requestEnabled` 指标，响应侧改为整行宽度，保存 payload 只提交 `response`。

#### 熔断器治理（#551 / #554 / #555 / #599）

- `POST /api/config/instance/circuit-breaker/clear-all` 改走完整重置：新增 `CircuitBreakerAdminService.resetAll(reason)`，对注册表里每个实例执行 `reset`（内存置 CLOSED + 删持久化 + 写 `MANUAL_RESET` 历史 + 清自适应阈值），空表返回 `matched=0`。该端点标 `@Deprecated`，建议改用可传 `serviceType` / `states` / `instanceIds` 的 `POST /api/v1/circuit-breaker-monitor/instances/reset`。
- force-open / force-close 的作用域可辨识（#555）：这三个端点操作的是**指标处理链路**的单例熔断器，与实例路由熔断器不是同一对象。新增规范路径 `GET/POST /api/monitoring/metrics-pipeline/circuit-breaker/{stats,force-open,force-close}`（`/actuator` 侧同理），旧路径保留为 `@Deprecated` 兼容别名；响应文案标明「仅影响监控指标处理，不影响实例路由熔断器」。
- 删除 `stateSyncIntervalMinutes`（#554）：可设置、可回显，但全仓没有任何定时任务读它。后端 DTO / Service / Repository 默认值与前端「同步」分组一并删除；实体字段保留并标 `@Deprecated`（`h2/V1__baseline.sql` 已发布不可回改，删列会触发基线漂移检查）。

#### 控制台修正（#584 / #585 / #586 / #589 / #590）

- 异常管理与异常统计两页去掉彩虹化（改 `MetricStrip` / `ChartCard` / `useChartSkin`），JWT 管理的筛选行内联，负载均衡监控页头把「暂停 / 恢复」与策略配置收进「更多」下拉（`清空历史` 保留为真按钮，E2E `05-traffic-governance` 依赖它）。
- 概览页「服务配置速览」的服务类型页签改回纯文本（此前被误当成筛选导致切页失效），补 `instanceTotal` / `viewInstances` 文案与 `03-overview` 的页签切换用例。
- 验收批次界面问题：筛选条间距、列表页卡片底色、浅色主题对比、菜单分组、权限语义化（`api/permission.ts` 与新增单测）。
- 清理项（#590）：`jwt-authentication.md` 里两个零消费方的环境变量与若干不存在的持久化 / 黑名单键改成真实键；中文界面的适配器能力标签统一为中文；`china-optimization.md` 的 Dockerfile 示例去掉过期版本号，并补「prod 缺密钥 fail-fast，`docker run` 注入 `JWT_SECRET` / `INITIAL_ADMIN_PASSWORD`」说明。

#### 安全与 CI

- `.github/workflows/frontend-tests.yml` 收敛权限为 `permissions: contents: read`（CodeQL `actions/missing-workflow-permissions` 告警 #82 / #84）。
- 依赖更新：`vite` 8.0.16 → 8.3.5；`follow-redirects` 1.16.0 → 1.16.1。

#### 升级提示

- **破坏性接口变更**：`GET/PUT /api/config/sanitization` 只处理 `response`（见上）。
- **数据库结构变更**：Flyway `V5__remove_request_sanitization_scope.sql` 会**删除**历史 `request` 配置行与 `whitelist_users` 列，不可自动回滚。曾保存过请求侧规则的部署：这些规则此前通过 `sanitizeForStorage` 影响调用历史 / 日志 / 追踪的落库脱敏，升级后不再生效 —— 需要保留的请迁移到 `response` 配置（响应规则同样用于记录侧脱敏）。
- **行为变化**：SSE 流式响应默认开始逐帧脱敏（`sanitize-sse: true`），长流会有额外 CPU 开销；需要原样透传可显式关掉。
- **生产默认已开启**：`application-prod.yml` / `application-staging.yml` 里 `sanitization.response.enabled` 本来就是 `true` ⇒ 升级后 `/v1/**` 的非流式 JSON 与 SSE 帧**立刻开始掩码**（客户端可见）。要原样返回的部署，请把路径加进 `response.scope.patterns`（`mode=exclude`）或关闭该开关。
- **行为变化**：默认 PII 规则与 JSON 键豁免变了 —— 原先会被打码的 `traceId` 等标识现在保留，原先漏检的 18 位身份证尾部与长卡号现在会被完整打码。
- **配置项移除**：`stateSyncIntervalMinutes` 不再可设（此前设了也不生效）。

### [3.4.0] - 2026-10-21 - 功能发布（控制台重构 + 权限语义化 + 脱敏配置持久化 + 配额小时/月限额）

#### 权限语义化：补齐 8 个只读码（TA4 / #567）

- 新增 8 个只读权限码（`lb:config:read`、`tracing:config:read`、`security:apikeys:read`、`security:sanitization:read`、`security:jwttokens:read`、`security:blacklist:read`、`system:accounts:read`、`system:permissions:read`），权限码总数 **55 → 63**。
- URL 规则表由 68 条增至 75 条：原先用 `any()` 把读请求绑定到写码的 7 条规则拆成「GET → read 码 / 写 → manage 码」；新增 `GET /api/loadbalancer/config/** → lb:config:read` 窄规则，插在 `/api/loadbalancer/**` 通配之前。
- 只读角色不再需要持写码就能看列表：`RolePermissionSeeder` 的增量收敛补一条不变式 —— **角色模板里持有某个 `:write`/`:manage` 时，必须同时持有对应的 `:read`**（升级后各内置角色的可见面不会变小；管理角色 63 码、操作员 46、普通用户 29、只读 27）。
- 控制台 9 个只挂写码的菜单入口改为「读或写」任一命中即可显示；前端路由守卫同步由「全部满足」改为「任一满足」，7 条路由的权限声明补成 `[read, manage]`。

#### 脱敏配置持久化（TA2）

- 控制台改的脱敏规则、敏感词、PII 模式现在**落库**（新表 `sanitization_config`，按 `config_scope`（request / response）自然主键，Flyway `V4` 双方言脚本），重启后由数据库优先装载，数据库无行时回落 yml —— 此前这些改动只存在内存里，重启即丢且规则 ID 会复用。
- 保存顺序改为「先落库、后重建规则」：落库失败时把内存配置回滚到本次更新前并返回 500，避免「运行态按新配置生效、重启后又回旧值」的不一致。
- `updated_at` / `updated_by` 记录最后一次修改时间与操作者（无认证上下文时记 `system`）。

#### 配额小时 / 月限额（TA3）

- API Key 新增 4 个限额：`hourlyRequestLimit`、`hourlyTokenLimit`、`monthlyRequestLimit`、`monthlyTokenLimit`（`0` = 不限制）。窗口枚举 `QuotaWindow` 本就支持 MINUTE/HOUR/DAY/MONTH，本次把限额模型与判定、账本写入、详情回显补齐。
- 判定顺序为 HOUR → DAY → MONTH → MINUTE，命中即拒并给出对应维度的限额违规；重置配额仍按 Key 清空全部窗口。
- 控制台 API Key 的「配额」抽屉与新建/编辑表单增加四个输入（小时请求/Token、月请求/Token）；没有账本数据时窗口百分比显示为空而不是 0%，避免把「不知道」画成「用了 0%」。

#### 控制台重构（P0-1 ～ P3，33 页 + 登录页 + 导航）

#### 控制台导航信息架构（P0-3）

- 侧栏菜单由 **9 组 40 项** 收敛为 **7 组 28 项**（概览 / 运行观测 / 流量治理 / 模型与实例 / 安全 / 系统 / 开发工具）。12 个页面降级为同组菜单项下的 tab，**URL 一律不变**，深链、书签与文档里的旧路径继续有效。无后端/接口变更，无数据迁移。
- 收起为 tab 的 12 项：调用历史仪表盘、追踪仪表盘、异常统计、慢查询分析、配额用量监控、负载均衡策略、熔断器历史、熔断器全局配置、试验场的向量生成/重排序/语音服务/图像服务。
- `menu.ts` 的 `MenuItem.permission` 支持 `string | string[]`（**数组为「或」**）；每个 tab 各自带权限并单独门控，点击菜单项落到「第一个有权限的 tab」。
- 侧栏高亮改由 `ROUTE_TO_MENU` 查表（由 tabs 派生，不手写），未命中的路由回退自身路径；组展开由当前路由反查，删除硬编码前缀表。
- 面包屑改为「组 → 菜单项 → 当前 tab」，最后一段不可点；详情页（如 `/exceptions/detail/:id`）末段追加 `#id`。
- 文档口径修正：异常管理实际由 `monitoring:exceptions:read` 控制（此前写成「无权限码」）。

#### 品牌与首屏（P0-1）

- 新增品牌资源目录 `frontend/src/assets/brand/`（`logo-mark-64.png`、`logo-badge-256.png`、`favicon-32.png`、`favicon-180.png`）；`frontend/index.html` 补 `<link rel="icon">` 与 `<link rel="apple-touch-icon">`；侧栏左上角由占位图标换成徽标（图片 `alt` 留空，名称仍由旁边的 `JAiRouter` 文本承担）。
- 新增中性阶与强调色令牌（`--ja-paper` / `--ja-surface` / `--ja-surface-2` / `--ja-ink` / `--ja-ink-2` / `--ja-ink-3`、`--ja-accent`、`--ja-accent-soft`）。**主色 `#409eff` 未改**，`--ja-border` 也未改（暗色边框校正留到后续批次）。
- 首屏启动动画去掉紫色渐变，改为中性底色 + 徽标 + 青色进度环，并带暗色分支。

#### 登录页（P0-2）

- 登录页改为左右分栏：左侧品牌墙（徽标、一句话介绍、三条事实、页脚版本），右侧表单；背景是 Canvas 拓扑动效。
- 两条退路：URL 带 `?static`，或系统设置 `prefers-reduced-motion: reduce` 时，只渲染一帧静态底图，不挂动效与视差。
- 表单契约不变：仍是 `.login-form` 容器、两个输入框（用户名 → 密码）与 `button.login-button`（`type=submit`）；登录失败只显示行内提示，不再额外弹 toast。

#### 观测组五页（P1-1）

- 调用记录、慢调用、Token 用量、链路搜索、异常列表统一到列表页骨架（标题与描述、操作、筛选、工具条、表格、分页、抽屉六个槽位）。
- 相对时间组件 `TimeText` 随界面语言切换（新增 `common.justNow`）；异常列表 0 条时不再渲染空的分页条。

#### 三张重页与图表皮肤（P1-2）

- 新增三个共享件：指标条 `MetricStrip`、图表卡 `ChartCard`（自带加载与空状态；默认插槽始终挂载，避免 ECharts 实例因容器消失而丢失）、图表皮肤 `useChartSkin`（色板、坐标轴、网格、提示框统一从设计令牌取色，暗色自动跟随）。
- API Key 页：4 个指标卡换指标条；「配额告警」无告警时改为页头一行摘要；权限列超过 3 项折叠为「N 项」并可弹层展开；行操作保留「配额」，其余收进「更多」。
- 审计日志页：4 个渐变卡换指标条；事件类型环形图改为横向 Top 5；补齐 12 个审计事件类型的本地化文案。

#### 侧栏折叠、暗色语义色与窄屏（P1-3）

- 侧栏可折叠（200px 与 64px 之间切换，状态记在 `localStorage['ja-sidebar-collapsed']`）；视口不超过 767px 时强制折叠，且不写回用户偏好。
- 暗色主题补全层级（页面底色深于卡片）与图表专用色（`--ja-chart-series-neutral`、`--ja-chart-axis`），修正此前「分界色被当作数据系列色」导致暗色下系列不可见的问题。
- 三个列表页在 767px 以下改为卡片列表（`TableCards` 组件），768–1024px 隐藏次要列、不产生横向滚动。

#### 全站去彩虹化（P2-1，三批，共 33 页）

- KPI 卡片统一为指标条、图表统一为图表卡与皮肤；装饰性渐变与多色标签收敛为中性，语义色只用于真语义（失败、超限、危险、进行中）。
- API Key 页由单文件 1696 行拆为 9 个子组件（表格、卡片、表单弹窗、配额抽屉、导入弹窗、告警卡、权限标签等），行为与文案不变。

#### 全局搜索与顶部状态条（P3）

- `⌘K` 或 `Ctrl+K` 打开全局搜索，可搜菜单、服务类型、实例、API Key、TraceID 与异常；方向键选择、回车打开、Esc 关闭。
- 顶部状态条显示「开放熔断数」与「24 小时异常数」，点击跳到对应监控页。

#### 配置与接口修正（#575）

- `GET /api/loadbalancer/config/{serviceType}` 在该服务类型没有专属负载均衡配置时，返回 **200 与全局默认配置**（`isGlobal: true`），不再是 500：策略配置页不再丢失「图像生成」「图像编辑」这类未单独配置的服务行，控制台也不再出现 500 红字。前端保留对 404 的兜底，以兼容旧版本后端。

#### 测试与代码卫生（TA1 / TA5）

- 新增试脱敏语料回归集（20 条语料，覆盖命中、漏检、误伤与原样透传四类）与响应脱敏覆盖面测试。
- 10 个没有调用方的后端类标注 `@Deprecated(forRemoval = true)` 并注明替代实现；删除两个从未生效的 Logback 转换器注册（`conversionRule` 指向的类包名不存在，且日志 pattern 从未使用 `%traceId`）。

#### 升级提示

- **有一处数据库结构变更**：Flyway `V4__sanitization_config.sql`（H2 与 PostgreSQL 各一份，只新增 `sanitization_config` 表，不改既有表）。按既有迁移流程启动即可，无需手工操作。
- **有一处授权语义变更**：写码不再隐含读权限的替代路径 —— 读接口改由 `:read` 码把关；升级时 `RolePermissionSeeder` 会为持有写码的内置角色补上对应读码，自定义角色若只配了写码且需要看列表，请在角色管理里补只读码。
- 无破坏性接口变更；旧 URL 全部有效，菜单结构变化不影响深链。
- 若有自动化脚本依赖菜单结构，请改为按 URL 或权限判断：菜单已由 9 组 40 项变为 7 组 28 项。

### [3.3.6] - 2026-10-19 - 补丁发布（库结构迁移 + 两处授权收紧 + 页内写门控与契约瘦身）

> ⚠️ **需要留意的行为变化**（逐条，客户端与运维请核对）：
>
> | # | 变化 | 谁受影响 |
> |---|---|---|
> | 1 | **Flyway V3** 把黑名单「原因」的 7 个历史中文预设值改写为稳定码（`MALICIOUS_LOGIN` 等），展示时按语言翻译 | 已有数据的部署；接口里该字段的取值形态变了（自由文本不受影响） |
> | 2 | **权限码 54 → 55**：新增 `monitoring:metrics:write`、`monitoring:slowquery:write` | 自定义角色需显式授予；内置 `OPERATOR` 按「所有 `:read`+`:write`」模板自动获得 |
> | 3 | `callhistory:view` **不再**放行 `POST /api/call-history/record` 与 `DELETE /api/call-history/cleanup` | 只持有 `callhistory:view` 的非 ADMIN 角色：这两个操作由「能」变 403 |
> | 4 | `POST /api/state-persistence/test/save-circuit-breaker/{id}` 在 `prod` 下**不注册** | 生产环境依赖该测试端点者（本不应存在） |
> | 5 | 恒空字段删除：`PerformanceIssue` / `activeIssues`、`ModelCallStats` 的 `p95ResponseTime` / `p99ResponseTime` / `peakQps` | 读这些字段的客户端与脚本 |
> | 6 | Prometheus 少 10 条序列（`sanitization.rule.matches` + `SanitizationMetrics` 的 9 条） | 按这些序列建的看板 —— 它们此前恒为 0 |

#### 数据：黑名单原因改稳定码 + Flyway V3（#455）

- 根因：`security_blacklist.reason` 是自由文本列，前端下拉把**中文文案本身**当 value 提交 ⇒ 切到英文界面后历史原因仍是中文。
- 修法：7 个预设值改为与语言无关的稳定码，渲染时按语言翻译；**存量数据**由 `V3__blacklist_reason_codes.sql` 幂等改写
  （H2 与 PostgreSQL 各一份；`WHERE` 匹配旧中文文本，重跑不二次命中；用户自填文本不动）。
- 回滚语句在 PR `#533` 描述里。

#### 授权：两处收紧（#514 / #483 / #487）

- `callhistory:view` 原来是 `any(...)` 规则（空方法集 = 不限制方法）⇒ **查看权限同时放行了写入与删除**。现在只给
  `GET` 一条规则；写/删不匹配任何规则，落 `RbacUnmatchedPolicy` 的 `DENY_ALL`（仅 ADMIN）。
- 状态持久化的**测试写端点**从管理控制器抽成独立类并标 `@Profile("!prod")`，生产 profile 下该端点不存在。
- 配额清理调度器原先读 `app.quota.cleanup.enabled`（本仓孤例、且没有任何 yml 设置它）⇒ 运维改 `jairouter.*` 关不掉。
  现在读 `jairouter.security.quota.cleanup.enabled`，并在 `security-base.yml` 补上该键（默认 `true`，与现状一致）。

#### 权限与门控（#454 / #468）

- `monitoring:metrics:write`：`/api/monitoring/metrics/**` 的 10 个写端点此前**没有任何规则**、只靠默认拒绝兜住；
  现在是一条可授的权限。
- `monitoring:slowquery:write`：`DELETE /api/monitoring/slow-queries/stats`（慢查询「重置统计」）同理。
- 控制台新增 `v-permission` 指令，9 个页面的 33 处写控件（含 `RuleManagement` 的拖拽排序）按写权限显隐；
  只读角色不再看到「点了必 403」的按钮。**前端只做显隐，后端裁决不变**（低权限调用仍 403，已由 E2E 断言）。

#### 契约瘦身：删掉「恒空」字段（#501）

- `PerformanceIssue` / `activeIssues`：`activeIssues` 从未被填充（全仓 `activeIssues.add` 命中 0）⇒ 恒 `[]`，删除。
- `ModelCallStats` 的 `p95ResponseTime` / `p99ResponseTime` / `peakQps`：百分位无法从聚合量反推、`currentQps` 从未被计算 ⇒ 删除。
- 黑名单统计的 5 个恒空字段改为**后端真算**；异常事件的 `lineNumber` 改为从堆栈取应用帧行号。

#### 可观测性（#456 / #495）

- 10 个安全指标接到真实入口：认证 4（attempts / successes / failures / duration）、JWT 4（validations / refreshes /
  expired / validation duration）、脱敏 2（operations / duration）。
- 删掉从不递增的 `jairouter.security.sanitization.rule.matches` 与零调用方的 `SanitizationMetrics` 类
  （另 9 条恒 0 序列）；新增登记面守卫测试，防止「注册了但没人写」的指标再加回来。

#### 文档与门闩（#457 / #547）

- `/v3/api-docs` 曾是**空文档**（springdoc 扫描的包不存在）⇒ 修正扫描范围并补守卫。
- 18 篇过期文档逐篇评审：修掉「版本号停在 v3.1.2」「`docker pull` 示例停在 v3.1.1」与一处 `v3.1.1x+` 笔误，
  其余按 ReviewedAt 记评审。
- 贡献指南补齐「发布节奏」与「合并前把 CI 门闩读对」两节。

### [3.3.5] - 2026-10-16 - 补丁发布（存储契约与健康判定修复 + 错误体形状口径更正）

> ⚠️ **一处对外可观察变更**（客户端请核对）：**`/api/**` 面上的错误体形状取决于「谁写的」**——
> 认证过滤器自己写出的响应（401 `AUTH_MISSING`、429 `RATE_LIMITED_API_KEY`）是协议形状
> `{"error":{"message":…,"type":…,"code":…}}`，授权层拦下的 403 是 `text/plain` 的 `Access Denied`，
> 只有 controller 抛出的错误才是 `RouterResponse`。**客户端判据 = 顶层有没有 `error` 字段**。
> 本版**不改变任何运行时行为与状态码**，这一条是把既有实现按实测写进文档（#448）。
>
> **已作为 GitHub Release `v3.3.5` 发布（2026-10-17）**，并触发多架构镜像（`v3.3.5` / `3.3.5` / `latest`）；本 Release 同时交付 `v3.3.2`–`v3.3.4` 的内容。
> 本条目覆盖 `v3.3.4` 之后合入的全部改动。

#### 存储契约：删除最后一个条目不再静默失败（#446）

- **现象**：对只剩一个条目的集合执行删除，接口返回 `200 {"success":true}`，但条目并未删除。资源池侧**立即复活**
  （控制器删完会 `reloadActivePools()` 从持久层重读），可配置 adapter 侧**当时看着删掉了、进程重启后复活**。
- **根因**：`JpaStoreManager.saveConfig` 对空表早退（`config.isEmpty()` → `return`），而 `PoolPersistenceService` /
  `AdapterDefinitionPersistenceService` / `RuleDefinitionPersistenceService` 都是「`loadAll()` → `removeIf()` → `saveAll()`」，
  删掉最后一个条目时正好传空表 ⇒ 落库被跳过，而旧值仍在库里。
- **这不是约定而是单方面偏离**：`BaseStoreManager` / `MemoryStoreManager` / `FileStoreManager.doSaveConfig`
  都按原样落库（含空表），只有 `JpaStoreManager` 早退。
- **修法**：去掉早退（只保留 `null` 保护并打 warn），并把「空表是合法输入」写进 `StoreManager.saveConfig` 的契约
  （表达「清除该键」请用 `deleteConfig`）。
- **测试守护**：新增 `JpaStoreManagerTest` 直接驱动真实实现（只把 JPA 仓库换成有状态替身），断言「库里最后留下了什么」；
  三个 `*PersistenceServiceTest` 的删除断言补上载荷检查，并各补一例真实 `MemoryStoreManager` 的「删到空 → 读回空」往返。
  原测试漏掉该缺陷的机制是：它们 **mock 了 `StoreManager`**，mock 上没有那段早退，「`saveConfig` 被调用过」恒真。
- 该缺陷自 `c86fe199`（2026-04-28，v2.7.6）起存在，**不是 v3.3.1 之后的回归**。

#### 健康判定：span 丢弃率不再让 `/actuator/health` 变成 503（#447）

- **现象**：**生命周期累计**的 span 丢弃率一旦超过 10%，聚合端点 `/actuator/health` 就返回 `503`，且越阈值后
  只能靠重启归零。三份 `docker-compose*.yml` 的容器健康检查用的正是该端点 ⇒ 容器被持续判 unhealthy，
  而重启并不解决丢 span。实测现场：`tracing=DOWN`（`issue=数据丢弃率过高: 50.44%`），其余组件全 `UP`。
- **修法**：丢弃率超阈值改记 `WARNING`（HTTP 仍 200，数值仍完整留在 details 供告警规则使用），
  只有「异步处理器未运行」「内存压力 CRITICAL」「性能监控自身 DOWN」才判 `DOWN`。
  顺带修掉同段「`healthBuilder = Health.down()...` 逐条覆盖」导致的问题项丢失（后者会连前者的状态与 details 一起丢掉），
  改为分别收集 `downIssues` / `warnings` 后统一定状态。
- **测试守护**：新增 `TracingHealthIndicatorTest`（该类此前**零覆盖**）共 8 例，含「丢弃率超阈值不得 DOWN」
  与「多条 DOWN 级问题不得互相覆盖」。
- K8s 探针面不受影响（`liveness` 只含 `livenessState,ping`，`readiness` 只含 `readinessState`）。
  该判定自 `deffede2`（2026-04-28，v2.7.5）起存在，非 v3.3.1 之后的回归。

#### 文档：`/api/**` 错误体形状按实测更正（#448）

- 认证过滤器是认证链状态的**唯一渲染点**（`SpringSecurityAuthenticationFilter:287-319`、`:339-383`），
  非 `/v1` 路径走硬编码形状分支 ⇒ `/api/**` 的 401 / 429 是协议形状；授权层 403 由 Spring Security 默认
  处理器写成 `text/plain`。而 controller 抛出的 403（如 `BUILTIN_READONLY`）确实是 `RouterResponse`。
- 更正位置：`api-reference/{error-codes,universal-api,index}.md` 与 `getting-started/claude-code.md`（中英对称）；
  后者原有「网关自身错误在 `/v1` 与 `/api` 两面上都是 `RouterResponse`」的说法，对 `/v1` 也是错的。

#### 其它

- **客户端可见状态修复（#432）**：请求体缺失不再变成 `500 + INTERNAL_ERROR`，三个 `@RequestBody` 端点改为前置校验返回 **400**。
  约束：校验必须放在方法自己的 `try` **之外**，否则会被兜底 `catch (Exception)` 吞掉再包成 500。
- **文档↔代码契约（#436）**：英文侧 TTS/STT 端点前缀纠正为 `/api/v1/audio/*`（`/v1/audio/*` 全无映射，错的是英文侧）。
- **门闩**：`快闸` 补 `src/main/resources/config/**` 与 `.github/workflows/**` 触发路径；工作流语法校验器修好后接入快闸（含反证自测）。
- **工程与工具**：分支清理脚本入库（squash 合并下改用内容判据，含合成仓库自检）。

#### 本轮发布前验证（本地）

冷启动全新 H2 库 → 前端构建 → 打包 → 起 8080：**前端全量 E2E 414/414 通过**（14 个 spec；修复前 404/407）；
**接口冒烟 51/51 通过**（覆盖 v3.3.1 以来全部对外语义变更：#404 / #405 / #432 / `/v1` 双协议错误体 / #340）。

### [3.3.4] - 2026-10-16 - 补丁发布（错误码语义裁决落地、收口与文档归置）

> ⚠️ **两处对外可观察变更**（客户端请核对）：
> ① **`PUT`/`DELETE /api/config/adapter/{name}` 命中内置 adapter 时由 `400` 改为 `403`**（`errorCode` 仍为 `BUILTIN_READONLY`）—— 授权语义应报 403（#405）；
> ② **API Key 每分钟限流由 `401` 改为 `429`**，并**新增错误码 `RATE_LIMITED_API_KEY`**（`/v1/**` 协议体的 `type` 随之由 `authentication_error` 变为 `rate_limit_error`）—— 客户端不再需要把 401 当限流处理（#404）。
> 除上述两处外，本版**不改变任何其它对外状态码**：注册表 62 → 63（新增 1 个），两张错误码表由门闩**双向对账**。
>
> **已打 tag `v3.3.4`**；其内容随 `v3.3.5` 的 GitHub Release 一并交付（2026-10-17）。
> 本条目覆盖 `v3.3.3` 之后合入的全部改动。

#### 错误码面：裁决落地与收口

- **限流拆码（#404）**：按「429 + 拆新码」把两条真实路径拆开 —— 管理面限流器保留 `RATE_LIMIT_EXCEEDED`（429 扁平体），
  API Key 校验链改用新增的 `RATE_LIMITED_API_KEY`（登记为 429）；认证过滤器不再硬编码 401，改为**透出异常携带的状态**，
  三处 error `type` 一律按状态经 `V1ErrorBodyMapper.errorTypeOf` 推导（与映射表同源）。`RATE_LIMIT_EXCEEDED` 的渲染路径
  相应改为 `ERROR_BODY`（此后只由管理面直写扁平体发出）。**401 形状逐字节不变**（三条老路径有字节级断言，并用改动前的实现做过对照）。
- **状态对齐（#405）**：`BUILTIN_READONLY` 两端均为 403（端点原为 400）、`RESTART_REQUIRED` 两端均为 400（规则链原推导 403）；
  两处 `@ApiResponse` 注解同步（改前与实现相反）。
- **死码删除与文档口径更正（#406 / #412 / #414）**：删除 7 个「只有常量与从未被调用的工厂、全仓无发出点」的码；
  文档把 `RESOURCE_FORBIDDEN` → `FORBIDDEN_RESOURCE` 的**内部常量改名**与对外契约变更分开写；
  `management-api` 两张表里 4 个从不发出的码换成注册表真名。

#### 仓库与文档卫生

- **内部文档归置（#418）**：会话记忆（`mimo-memory/` 393 文件、`session-digests/`）与两篇内部流程 SOP
  （`development/{doc-maintenance,knowledge-base-governance}.md`，中英各一对）移出公开文档站到 `innerdoc/`；
  随之修掉本地文档扫描的 10 处误报，并移除 `mkdocs` 导航里两个孤儿项。
- **版本与台账（#417）**：版本号 3.3.3 → 3.3.4；README / roadmap 的「未发布」台账同步。

#### 已知未闭环（台账）

- #413（30 处失败响应不带 `errorCode`，单参 `RouterResponse.error`）· #419（错误码文档门闩只覆盖两张主表）·
  #420（认证链两处按旧语义硬编码：entryPoint 401 与「限流打成认证失败」的日志口径）。

### [3.3.3] - 2026-10-15 - 补丁发布（错误码注册表贯通代码与文档、前端生成物卫生；`v3.3.2` 的内容一并发布）

> ⚠️ **对外契约变更（#403）**：`TOKEN_USAGE_FORBIDDEN` → **`FORBIDDEN_TOKEN_USAGE`** —— 该码写进令牌用量响应体，客户端可见；
> 类别一律写在**前缀位**（全表唯一历史后缀例外是 `*_NOT_FOUND`），客户端如硬编码了旧码请同步。
> 另有 `RESOURCE_FORBIDDEN` → **`FORBIDDEN_RESOURCE`**，那只是 `AuthorizationException` 的**内部常量改名**：该码全仓没有发出点
> （工厂方法只被单元测试调用），客户端不可能收到 ⇒ **不属于对外契约变更**（登记见 #406）。
> 除 `FORBIDDEN_TOKEN_USAGE` 这一处码名外，本版**不改变任何对外状态码与错误码集合**：阶段 3 的迁移经复核「发出点解出的码 = 注册表 62 个，逐个一致」。
>
> **已打 tag `v3.3.3`**；其内容随 `v3.3.5` 的 GitHub Release 一并交付（2026-10-17）。
> 本条目覆盖 `v3.3.1` 之后合入的全部改动 —— `v3.3.2` 曾打 tag 但**未单独发布**，已由本版取代（其内容见下一节）。

#### 错误码治理：注册表成为单一事实来源（#370 方案 A）

- **阶段 1（#402）**：新增 `common/constants/ErrorCode` 注册表，`ApiException.resolveStatus` 改为注册表优先、
  原规则链原样抽为 `legacyResolveStatus` 作兜底（**零行为变化**，由不变量测试钉住）。
- **阶段 2（#407）**：注册表补全到 **62 个「会真正发出的码」**，每项登记「码 + 客户端可见状态 + **渲染路径** + 说明」；
  `resolveStatus` **只对规则链路径（`API_EXCEPTION`）查表**（认证/脱敏/响应体直写/错误体直写四条路径的状态不由规则链决定，保持零行为变化）；
  中英错误码表按注册表重写（双向 0 差异：补 33 个漏列码、删 7 个「只有常量与未接线工厂」的历史码、
  登记 `DOWNSTREAM_SERVICE_ERROR`）；`scripts/docs/check-error-codes.py` 的权威来源由「源码字面量」换成注册表并**双向判红**
  （文档漏列 / 文档列了发不出的码 都失败），自测 11 项含 3 条反证。
- **阶段 3（#410）**：`src/main/java` 里**不再有裸码字面量** —— 约 175 处发出点统一写 `ErrorCode.X.code()`
  （含异常类常量改由注册表派生、`SecurityExceptionHandler` 的重复常量删除、限流 JSON 直写体、认证过滤器里变量中转的码）；
  新增 `ErrorCodeLiteralGuardTest`：注册表里的码**不得以裸字面量出现**（例外清单「恰好相等」，含理由），防复发。
- 由注册表**当场暴露**、并各立台账的三处既有语义问题（本版只登记、**不改行为**）：
  `RATE_LIMIT_EXCEEDED` 在管理面限流器（429）与 API Key 校验链（401）上是两个状态（#404）；
  `BUILTIN_READONLY` / `RESTART_REQUIRED` 端点实返 400 而命名规则推导 403（#405）；
  7 个码只有常量与未接线工厂、全仓无发出点（#406）。
- 顺带修掉错误码文档里 zh 侧被引用块**截断的表格**，并用真实的 `DOWNSTREAM_SERVICE_ERROR` 取代「`5xx`/`502`/`503`/`504` 模式」那组假码。

#### 仓库卫生

- **前端生成物不再改脏工作树（#408 / #409）**：提交 npm 11.2.0 归一化后的 `frontend/package-lock.json`，
  并给 `auto-imports.d.ts` / `components.d.ts` 加 `.gitattributes -text`（关掉行尾转换）⇒
  跑一次不跳前端的构建（`npm install` + `vue-tsc && vite build`）之后 `git status` 仍为空。

#### 一并发布：`v3.3.2` 的内容（曾打 tag、未单独发布）

> 见下一节 —— `/v1` 流式空体修复、告警与审计收口、配置诚实性第三批、死代码与形状收口、CI 与文档门闩、
> 依赖安全（Vue 3.5.21 → 3.5.44）等 40 项。

### [3.3.2] - 2026-10-14 - 补丁发布（`/v1` 流式空体修复、告警/审计收口、配置诚实性第三批、文档与门闩）

> 本条目覆盖 `v3.3.1`（10-10 ~ 10-11 切片）之后合入的 **40 项**改动（2026-10-12 → 2026-10-14）。
> **已打 tag `v3.3.2` 但未单独发布**；其内容随 `v3.3.3` 并入 `v3.3.5` 的 GitHub Release（2026-10-17）。

#### `/v1` 流式空体修复（本次最重要的可用性修复）

- **修复：`/v1` 面正常流返回 `200` + `text/event-stream` 但响应体 0 字节**（#356）：`/v1` 分支用
  `exchangeToMono` 把 `clientResponse.bodyToFlux(...)` 交回 exchange 作用域之外，`Mono.just(ResponseEntity)`
  立即终止 ⇒ WebClient 释放并排空响应体 ⇒ 框架订阅时拿不到任何 chunk。现改为 `retrieve()` + 状态保真的
  `onStatus`（正常流走与 legacy 面相同的 `bodyToFlux` 路径）
- **协议 error 帧改为「仅首块之后」补发**：首块之前失败时状态码尚未提交 ⇒ 异常原样上抛，
  按下游真实状态结束（429 仍是 429）；首块之后失败仍先补 error 帧再终止（不补 `[DONE]`）
- **回归钉**：`StreamingErrorPathRuntimeTest` 现在**同时驱动两个面**（legacy 与 `/v1`，含 Anthropic 面）——
  它此前把客户端路径硬编码成 `/gateway/stream`，因此**从未覆盖 `/v1` 分支**，这正是本缺陷逃过测试的原因
- 连带：`/v1/messages`（Anthropic 面）走同一分支，此前同样返回空体

#### 流式与协议基线

- 流式失败的客户端可见性基线固化为探针类，作为 #257 的实施依据与回归钉（#298）
- `/v1` 面流中失败补协议形状 error 帧后仍以异常终止，**不补 `[DONE]`**（#299）
- `/v1` 面在提交响应前按下游状态保真结束，legacy 面语义不变（#305）

#### 告警与审计口径

- 安全告警冷却改为**跨副本排他**，消除多副本重复触发与计数虚高（#306）
- 审计事件类型一律走**枚举名**，`parseEventType` 不再静默回退成 `SYSTEM_MAINTENANCE`（枚举 17 → 26；
  ⚠️ 修复前落库的 `SYSTEM_MAINTENANCE` 行混杂多个来源、**无法回溯拆分**）（#309）
- 删除无人消费的告警阈值与出口开关配置面（#313）

#### 配置诚实性（第三批，与前两批同一口径：能接线就接线、不能接线就删）

- 删除 `jairouter.security.audit` 树下 7 个无绑定子块与 2 个无人读的键（#319）
- 删除无绑定类的整棵 `jairouter.security.performance` 子树（#322）
- 删除 `audit.extended` 下 14 个无消费方键（`extended.enabled` 是活的，保留）（#323）
- 响应脱敏失败改为**只终止、不写体**，并把「错误体归中央处理器」钉进测试（#329）
- 启动校验的告警不再谎称「首次启动会生成随机密码」，改为描述真实回落与后果（#331）

#### 死代码与形状收口

- 删除无实现方与调用方的 `SecurityAuditApi`（#328）
- 删除**整层** `common/api` 模块边界层（16 个文件，全仓无实现方与调用方）（#332）
- 删除无生产方的 `SecurityStatisticsResponse` DTO（#311）
- 控制台 `DashboardOverview` 类型改为接口真实载荷，删掉只写不读的死 store 与变量（#333）
- 让响应脱敏测试真正驱动响应写入路径（修复前 `setUp()` 未 stub `isEnabled()` ⇒ 整个测试类空转）（#316）

#### 文档口径与治理

- README 重写为「事实优先」结构，补齐生产启动密钥要求（#315）；台账改为「链接 + 分类散文」（#330）
- 两棵已删配置树的文档口径收口（16 个文件里的失效示例）（#325）
- 贡献文档补「合并前：把 CI 门闩读对」小节（#326）；后补「发布节奏」判据与可执行的发布检查清单（#362）
- 错误码表按代码重写：en 侧对齐 zh、两侧速查表逐条回代码核对（#348）
- `dynamic-config` 的实例管理段与「配置文件管理 API」按真实接口重写，9 个不存在的端点已删（#349 / #351 / #353）
- quick-start 的实例管理示例改为真实可用（纠正路径 + 补认证），并逐条实测（#341）
- 撤掉写进文档的 `"status": "HEALTHY"` 示例（该取值会让实例不可路由）（#355）
- 文档复审批次：3 篇修正 + 1 篇缺陷另立 + 2 篇记录 `ReviewedAt`（#343 / #346）
- 修复 6 个文件 / 10 处 markdown 围栏错字，并新增可复用的围栏配平检查器（#337）

#### 工程与门闩

- 落地「CI 配额不可用时的本地替代门闩」（脚本 + 协议 + 依赖与忽略项修复）（#336）
- 镜像冷启动冒烟改用轮询容器健康状态，消除「应用已就绪但容器还没 healthy」的竞态（#338）
- 流式错误路径的端到端夹具落地：让**生产处理器**进链路（#347；它当天就抓出了 #354 与 #356）
- 版本管理脚本的输出文案改为单一事实来源、自测不再抄措辞；该 workflow 的路径过滤补上 `scripts/docs/**`
  （此前改脚本根本不会触发它，属 #352 能在 PR 阶段全身而过的第二个成因）（#359）
- 补上「重复写 `--mark-reviewed` 不得静默丢参」的回归钉（#360）
- 把 `v3.3.1` 的回切条目补进 master 的中英 changelog/roadmap（#364）

> **破坏性变更**：无公开 API / 路由的破坏性变更。**行为变化**提示：
> ① `/v1` 面首块前失败改为按下游真实状态结束（此前为空体/统一 500）；
> ② 审计事件类型未知名字不再静默回退；③ 脱敏失败时客户端拿到的是异常（错误体由中央处理器渲染）。

### [3.3.1] - 2026-10-14 - 补丁发布（审计整改：事件循环阻塞、SSRF 建连绑定、用量属主、告警接线）

> **本版本为回切发版**，内容取自 `v3.3.0` 之后的 **2026-10-10 ~ 10-11 批次**（切片点 `ea2b7bc2`），
> 共 **24 项实质改动**（4 项前端依赖更新 + 1 项文档注释修正 + 19 项审计整改）。
> 该批次之后的改动（`/v1` 流式错误语义保真、配置诚实性收口、文档与工程工具批次）将在 **`v3.3.2`** 交付。
> ⇒ 本版本不代表 master 在发布时刻的状态。

#### 事件循环与阻塞（可用性）

- API Key 用量统计写库不再阻塞事件循环（#267）
- 错误上报落库不再阻塞事件循环（#268），故障期不再放大延迟
- JWT 黑名单本地缓存同步改为**锁外批量核对**，不再逐条阻塞查询 Redis（#273）
- tracing 的 `TRACING_APPENDER` 改为经 `AsyncAppender` 挂载（#279）

#### 安全

- 出站校验把**解析结果与建连绑定**，堵住 DNS 重绑定绕过面（#282）
- 两处服务自建的 `WebClient` 收归 `WebClientPool`，使出站解析守卫覆盖到它们（#284）
- `/api/token-usage/record` 写入按主体**收敛属主**，拒绝跨主体上报（#280）
- 把 `SecurityAlertService` 接到认证失败路径上 —— 修复前它**零调用方**，四类安全告警实际不会触发（#277）

#### 安全告警与审计口径

- 告警判据对齐审计事件类型，计数下沉到存储侧（#286）
- 告警出口收敛为**指标 + 结构化日志**，窗口聚合改由定时排他驱动（#293）
- 安全告警配置面统一，删掉重复实现与「配了没人读」的通知配置（#294）
- 概览页接出**真实的近 24 小时安全告警数**（#296）

#### 控制台与追踪

- tracing 仪表盘趋势图改接真实统计，移除随机占位数据（#269）
- playground 流式解析补齐**跨 chunk 残行**缓冲，长回答不再缺字（#270）
- tracing 搜索页查询失败时改为空态，移除占位追踪数据（#271）
- 流式路径不再把响应内容写入控制台，并补上可取消能力（#274）

#### 清理与修正

- 删除不可达的 `ApiKeyAuthenticationProvider` 与 `AuthenticationEventListener`（#275）
- 删除无引用的 `useChatRequest`（#278）
- 修正 `StatePersistenceManagement` 中与实现不符的注释（#272）
- 修正熔断器实例标识符注释与代码逻辑相反的问题（#251）
- 前端依赖更新：axios 1.18.0 → 1.20.0（#173）、postcss-selector-parser 7.1.4 → 7.1.6（#225）、
  source-map-js 1.2.1 → 1.2.2（#226）、brace-expansion 5.0.9 → 5.0.12（#252）

> **破坏性变更**：无公开 API / 路由的破坏性变更。**有意的行为变化**四处：
> ① **安全告警会真的开始触发** —— 修复前 `SecurityAlertService` 零调用方，四类告警一条都不会响，
> 升级后运维会新看到告警指标（`jairouter.security.violations`）与 WARN 日志；
> ② `/api/token-usage/record` 的**跨主体上报会被拒绝**；
> ③ 上述写库路径的**延迟特征变化**（由事件循环内同步执行改为异步/批量）；
> ④ 出站 SSRF 校验更严（解析结果与建连绑定）。

### [3.3.0] - 2026-10-07 - 次版本发布（PostgreSQL 与版本化迁移、多副本集群能力、配置诚实性收口）

> 自 v3.2.2（2026-09-22）以来累计合入 **24 项新功能与 29 项修复**，跨度较大，三条主线：
> ① **持久化** —— 接入 PostgreSQL、引入 Flyway 版本化迁移（PG 切 `ddl-auto: validate`，H2 也接上），
> 随之删掉两个启动期补丁组件；② **多副本** —— 跨副本实时事件广播与限流计数、共享态启动自检、
> 定时任务按类处置；③ **配置诚实性** —— tracing 一批「能绑定但零消费方」的配置字段逐个接上消费方或删除。
>
> **破坏性变更**：无公开 API / 路由 / 配置键的破坏性变更。**有意的行为变化**有三处：
> ① 管理面失败响应在 v3.2.2 起已由 HTTP 200 改为 4xx / 5xx；
> ② RBAC 未命中的写方法与 GET 改为 **fail-closed**（默认 `DENY_ALL`，可回退，见 #128）；
> ③ tracing 的 `monitoring.health` 阈值改为**去抖动**语义（连续 N 次失败才判不健康）。
> **配置键**：删除了一批从未生效的键（见「配置诚实性」）——旧部署里配了它们的会静默失效，但它们本来就没有任何作用。

#### 持久化与版本化迁移

- 接入 PostgreSQL，方言 / 数据源 / 索引命名全部外化；修复 PG 下索引重名导致的**静默丢索引**（#160 阶段 A+B）
- 引入 Flyway 并以当前 schema 为基线，PostgreSQL 路径切 `ddl-auto: validate`（#190、#214）
- 老库补丁逻辑转为版本化迁移 V2；**H2 也接上版本化迁移**，两个启动期补丁组件随之整体删除（#192）
- 迁移专用入口（`migrate` profile）：退出码反映成败、非 Web 模式可启动、支持跑完自退（#193、#195）
- 补丁组件的 `INFORMATION_SCHEMA` 查询限定当前 schema，修掉同库多 schema 时的静默失效（#216）

#### 多副本与集群

- 跨副本**实时事件广播**，修复多副本下监控面板静默漏事件；事件与指标带上来源副本标识（#164、#181）
- 跨副本**滑动窗口计数**，放行量不再随副本数放大；限流键维度可配置、缺失维度显式可见（#161）
- 多副本共享态启动自检与缓存跨副本收敛（#162）
- 定时任务按类处置：外部副作用加跨副本排他锁，写文件的改为按副本命名（#163）
- 补跨副本事件广播的双实例端到端验证（#181）

#### 安全与鉴权

- RBAC 三阶段收口：端点覆盖自检 → 写方法未命中改 fail-closed（显式豁免清单）→ GET 也未命中改 fail-closed（默认 `DENY_ALL`，可回退）（#128）
- 客户端 IP 信任策略收敛到单一组件，修复伪造 `X-Forwarded-For` 污染审计与追踪（#151）
- SSRF 门闩下沉到 `WebClientPool` 出站收敛点（#114）
- JWT 强制校验 issuer + 黑名单不可用时可选 fail-closed（#117、#118）
- 取消 JWT 独立 Redis，消除全套多副本开关下的类型歧义与重名注册（#194、#196）
- 启动期安全检查：跳过开关的变量名收敛为单一来源（#201）；修复随机生成的密码被判弱而拒启动（#171）与随机强密钥被误判 `VERY_WEAK`（#169）
- 认证 / 授权异常改为回 401 / 403，不再落进 500 兜底（#205）；放行 `/actuator/health/**`，让 K8s 探针不再被鉴权拦住（#203）
- `RolePermissionSeeder` 改为增量收敛，修复已初始化部署的**静默权限回退**（#144）

#### 限流与配额

- 修复限流器的并发安全、无界增长与 XFF 绕过（#121–#124）
- 配额预留中段失败回滚；多窗口预留不再部分提交（#119、#120）
- 结算与用量查询不再在 Reactor 非阻塞线程上同步阻塞 Redis（#105）

#### 流式与前端

- 流式内容累积加上界（含缓存预算）+ 上游空闲看门狗（#126、#127）
- 流式完成回调的 JPA / 存储写入移出 EventLoop（#115、#125）
- 前端：流式回答按节流渲染与落盘（#135）；修复组件卸载后的 WS 重连僵尸循环与流未中止（#130–#132）；不再把请求头与令牌打印到控制台（#129）；修复追踪详情 / 检索图表实例未释放导致的 canvas 泄漏（#133、#134）

#### 配置诚实性（tracing）

- tracing 配置字段按「零消费方 / 只被 `/actuator/info` 回显」普查后分四批处理：批 A 删 24 个、批 B1 删 23 个；批 B2 接 3 个（`alerts.thresholds.memory-usage`、`export-latency-p99`、`metrics.traces.histogram-buckets`）并删 10 个；再删 6 个连回显都没有的 `components.*.capture-*`（#224）
- 采样策略（`ratio` / `rule` / `adaptive`）真正接线并可按 `strategy` 配置（#234）；控制台补上策略选择器，并修掉保存时清空 `sampling.rules` 与 `adaptive.*` 的缺陷（#242）
- `thread-pool.keep-alive` 接上消费方（#220）；`monitoring.health` 阈值接上并改为去抖动（#224 批 B2）
- `tracing-base.yml` 的死键逐个接上或删除，并加绑定守护测试（#215）
- 修复 Redis 滑动窗口门控测试的跨窗口边界假红（#227）；去除 `StatePersistencePerformanceTest` 的墙钟 flaky（#197）

#### 部署与日志

- 容器部署下 stdout 改为一行一条结构化 JSON（`json-logs` profile）（#211）
- 提供 Kustomize K8s 制品、补探针分组（#165）；修正 prod / dev compose 的端口映射、探活端口与数据卷路径，补优雅停机（#165）
- 出站 `WebClient` 连接参数与 tracing 监控调度器参数外部化（#182）
- CI：`java-tests` 增加 PostgreSQL 服务容器并扩展门控测试校验（#174）

#### 文档治理

- 新增 `ReviewedAt` 人工评审机制；过期判定改按文档类型阈值，修正 9 处误报与 10 处漏报（#101）
- 逐条核对并修正与代码不符的文档事实：tracing 10 篇（50 处键名）、`config-reference`、api-reference 系列与 tracing 入口页 —— 含英文版 `monitoring-api` 的**整段虚构端点**、约 20 个全库不存在的错误码、错误的 Prometheus 指标名（`model_router_*` 实为 `jairouter_*`）与不存在的 `modelRouter` 健康组件（#159、#231、#235）

### [3.2.2] - 2026-09-22 - 补丁发布（用户上报问题修复 + 管理面 HTTP 状态码语义校正）

> 修复用户上报的 API Key 配额回显（#84）与负载均衡监控计数（#83）两个问题，并连带收口配额接口不可用（#92）、管理面业务失败恒返 200（#94）、前端 e2e 断言假通过（#95）、告警阈值口径不一致（#96）、监控接口错误码不统一（#98）等相邻缺陷。纯缺陷修复：无新功能、无公开 API / 路由 / 配置键的破坏性变更；但**管理面失败响应由 HTTP 200 改为 4xx / 5xx**，属有意的行为变化（见下）。

#### API Key 配额

- **修复创建 / 编辑 API Key 时配额字段未完整提交**，导致创建时设置的配额在前端回显异常（#84）
- **修复配额更新 / 重置接口恒定失败**：两个接口在 Reactor 非阻塞线程上调用 `block()`（WebFlux 禁止），配额抽屉的保存、批量重置与全部重置 100% 失败（#92）
- **统一告警阈值口径为 `[0.05, 1]` 闭区间**：此前创建对话框为 `[0,1]`、抽屉为 `[0.05,1]`、服务端为 `(0,1)` 开区间；新增 `QuotaLimits` 作为单一事实来源（区间常量 + 校验方法），创建与更新两条写入路径统一调用，创建路径此前完全不校验（#96）
- 补前端 e2e 回归用例，断言在创建对话框中填写的配额确实落库且可读回

#### 负载均衡与路由监控

- **修复一条请求内实例被重复选择 3 次**：请求主链、`BaseAdapter.processRequest` 与 `BaseAdapter.getWebClient` 内部各选一次，致使「实例分布」的数字一条请求跳变 +3（用户观测 12 → 15）（#83）
  - 适配器改为复用已选实例构造 `WebClient`，删除内部那次重复选择（#87）
  - 新增 `SelectedInstanceHolder`（请求级 ThreadLocal），网关与适配器共享同一次实例选择，一条请求恰好选择一次（#88）
- 连带修复两个更严重的问题：适配器侧选择时未透传请求头，使**基于请求头的规则 / 标签路由在适配器侧不生效**（实际转发实例可能与规则指定不符）；以及负载均衡 `recordCall` 每请求推进 2 次导致轮询与负载均衡状态失真
- 说明计数口径：该数字统计的是**实例选中次数**而非请求数，故障转移等有效重选会额外计数，属有意保留的行为

#### 管理面 HTTP 状态码语义

- **修复管理面业务失败恒返回 HTTP 200**：控制器普遍自行 `onErrorResume` 把异常吞成成功响应，失败仅体现在响应体的 `success:false`，客户端（脚本 / SDK / e2e）无法用状态码判成败（#94）
  - 新增 `ApiException`（携带错误码与目标状态码，并以规则表把错误码映射为状态码）与 `ApiExceptions` 工具，全局异常处理器增加对应分支
  - 生产代码中 138 处「失败伪装为 200」的站点全部迁移；`onErrorResume` 的兜底分支按异常类型细化，不再一律映射为 500
  - **迁移保持响应体兼容**：失败响应体仍是逐字不变的 `RouterResponse.error(message, errorCode)`，仅 HTTP 状态码变化
  - 前端响应拦截器同步透出后端错误消息，避免返回 4xx 时只显示 HTTP 客户端库的英文提示
- 收紧前端 e2e 断言（#95）：5 处检查原本只断言状态码，接口实际失败时用例仍通过；现同时断言状态码与响应体的 `success` 字段
- 统一 `MonitoringController` 客户端参数校验错误码（#98）：10 处客户端输入校验由 `INTERNAL_ERROR`(500) 改为 `INVALID_REQUEST`(400)（真实服务端失败仍为 500），并补上自动模式接口此前缺失的测试覆盖

#### 行为变化（有意）

- **管理面接口业务失败现在返回 4xx / 5xx**，不再恒为 200。仅依赖「HTTP 200 + 响应体 `success`」判断成败的脚本需改为依据状态码，或同时判断两者
- 告警阈值不再接受 `0`：创建或更新 API Key 时，阈值越界（小于 `0.05` 或大于 `1`）返回 400

#### 工程与工具

- 新增 OpenAI 兼容的 mock 模型服务，供本地联调与端到端测试使用
- 忽略本地 `docker-ctx` 目录

### [3.2.1] - 2026-09-21 - 补丁发布（审计整改：并发/流式/配额/鉴权/SSRF/正则安全）

> v3.2.0 发布后合入的审计整改批次（PR #67–#72、#78–#81）。纯缺陷与安全修复：无新功能、无公开 API / 路由 / 配置键破坏性变更。

#### 并发与流式

- 健康 SSE 的 interval 快照移出 EventLoop（`subscribeOn(boundedElastic)`），去掉逐实例 JPA N+1 与 `tryEmitNext().orThrow()`
- 流式完成回调的 SUMMARY 脱敏不再 `block(5s)`；适配器指标与调用历史路径同样异步化
- 请求主链同步段移出 EventLoop（`Mono.defer(...).subscribeOn(boundedElastic())`）
- SSE / WebSocket Sink 加 `onBackpressureBuffer(256, DROP_OLDEST)` 背压上限
- 冷路径 `block()` 统一超时（`ReactorTimeouts`：普通 5s、启动 30s）

#### 配额与限流

- 修复单机 `evaluate` → `reserve` 的 TOCTOU（按 API Key 串行化「判定 + 预留」）
- 分布式跨实例竞态改为 Redis 原子 Lua CAS（HINCRBY + 上限检查 + 超限回滚）；429 与 `X-Quota-*` / `Retry-After` 语义不变

#### 认证与授权

- **修复伪 401**：认证过滤器 `switchIfEmpty` 误挂在含 `chain.filter` 的 Mono 上，认证成功也会返回 `AUTH_MISSING`（JWT 登录态下控制台 AI 面与 `/v1/**` 曾不可用）
- 控制台 JWT 登录态放行 AI 端点；追踪过滤器不再重复执行过滤器链
- JWT 黑名单存储不可用时降级收敛：首次告警 + 30s 短路窗口 + 启动期存储探测
- `/ws/**` 与健康 SSE 改为需认证（前端 WebSocket 改带 query token）
- 补齐 RBAC 缺口；调试端点默认关闭并在启用时脱敏；Swagger / OpenAPI 默认需认证
- 前端 SSE 重连定时器统一并在卸载时清理

#### 启动与配置

- 拒绝出厂默认 JWT 密钥；生产环境缺密钥或使用默认值启动即失败（`StartupSecurityGate`）

#### SSRF 与正则安全

- 实例 URL 新增 `SsrfGuard`：覆盖实例创建/更新、配置同步、出站 `WebClient`、适配器连通性测试
- 新增 `SafeRegexValidator`：用户自定义脱敏正则统一走安全闸门（长度上限 512、嵌套量词、被量词包裹的交替分支、反向引用、超大量词）；两个脱敏引擎的三条编译路径与配置面校验全部收口；检测器自身改为 O(n) 字符扫描，不再对用户输入运行正则
- 顺带修复 `OptimizedSanitizationRuleEngine.compileRules` 在 Reactor `map` 中返回 `null` 触发 NPE 的潜伏缺陷

#### 行为变化（有意）

- 含嵌套量词 / 反向引用 / 超长量词的**用户自定义**正则会：PUT `/api/config/sanitization` 返回 400；配置校验报错；运行时跳过并 WARN。响应脱敏默认关闭，出厂默认模式已回归覆盖

### [3.2.0] - 2026-09-19 - 次版本（PII 治理 + 配额操作 + 控制台 E2E/体验）

> 含 PR #60 的 PII 闭环、API Key 配额便捷操作（抽屉/预设/批量重置）、控制台卡顿修复、管理端 API 限流读写分桶、模块化前端 E2E 套件，以及账户/仪表板可发现性改进。版本号 3.2.0。

#### API Key 配额操作

- `PUT /auth/api-keys/{id}/quota`、批量重置、全量重置；详情返回剩余量
- 控制台配额抽屉与预设；列表 loading 与配额接口解耦；配额接口短超时
- 管理面账本读改内存聚合；JWT 黑名单 Redis 300ms fail-fast

#### 管理端体验（3.2.0 收口）

- **`AdminApiRateLimiter` 读写分桶**：GET/HEAD 默认 120/min·2000/h，写操作 30/min·200/h，POST 创建另限 10/h；避免控制台列表刷新打满配额
- 限额可配置：`jairouter.auth.admin-api-rate-limit.*`
- 账户管理：编辑/删除图标补充 `title`/`aria-label`；用户名提示「3–50 字符」
- 仪表板治理跳转文案：查看规则 / 监控限流 / 监控熔断 / 监控负载

#### 质量

- 前端 E2E 模块化套件：`frontend/e2e/`（`npm run test:e2e`）覆盖全路由冒烟、认证守卫、弹窗骨架、核心 CRUD（账户/资源池/API Key/黑名单）、API Key 配额与 PII 深测；兼容命令 `test:e2e:legacy` 保留 `console-v32.mjs`
- 权限码断言改为绑定 `PermissionCodes.ALL_PERMISSION_CODES.size()`（当前 49，含 `security:sanitization:manage`）
- vitest 单测/API 测试；配额操作 TDD 服务测试；`AdminApiRateLimiterReadWriteTest`

### [3.1.2] - 2026-09-18 - 补丁发布（Docker 启动与可用性修复）

#### 启动与密钥

- **JWT 密钥环境变量名统一为 `JWT_SECRET`**：`application-{prod,staging,dev}.yml` 改为嵌套占位符 `${JWT_SECRET:${PROD_JWT_SECRET:}}` 等，优先读 `JWT_SECRET`、回退旧变量名；两者皆缺仍解析为空串，**保留 prod「必须显式配置」的 fail-fast 语义**（刻意不内置默认密钥）。此前 prod 读 `PROD_JWT_SECRET`，而三个 compose 文件传的都是 `JWT_SECRET`，导致 `docker compose` 路径必然启动失败
- **`--generate-key` 修复**：生成逻辑移出 Spring 生命周期（`main()` 在 `SpringApplication.run` 之前拦截参数）。此前挂在 `CommandLineRunner` 上，而 JWT 绑定校验在上下文装配期即中止 → 恰在缺密钥、最需要该工具时它必然跑不起来；同时修复 5 个 Dockerfile 的 `ENTRYPOINT`，使 `docker run <镜像> --generate-key` 的参数能透传到应用层
- **`secret` 校验报错可自助**：四处报错文案追加环境变量名与生成方式（保留原前缀子串，既有测试无需修改）

#### 镜像与控制台

- **前端打包路径修复**：镜像构建脚本此前传 `-Pfast`（其 `frontend.build.skip=true`），`frontend/dist` 不生成 → `static/admin/` 从不产生 → 控制台 `GET /admin` 返回 500。现为构建脚本追加 `-Dfrontend.build.skip=false`，并在 release workflow 增加「jar 内须含 `BOOT-INF/classes/static/admin/index.html`」的构建期断言
- 清理仓库中 454 个入库的陈旧前端构建产物（它们会被 Maven 打进 `classes/static/` 根路径，静默顶替真实构建结果）

#### 可观测性

- **健康检查误报修复**：未部署 Redis 时 `/actuator/health` 恒 `DOWN`、容器恒 `unhealthy`。根因是 Spring Boot 自动装配的 Redis 探针（`spring-boot-starter-data-redis-reactive` 虽标 optional 但运行期在 classpath）默认探测 `localhost:6379`；现改为 `management.health.redis.enabled=${REDIS_ENABLED:false}`，并修正 `persistence-base.yml` 中硬编码 `enabled: true` 的覆盖源。使用 Redis 的部署请设置 `REDIS_ENABLED=true`

#### 文档与 CI

- 快速启动/安装指引改为 dev 方式启动（内置开发密钥、零配置）+ 生产环境需提供 `JWT_SECRET`；更正失效的 `--generate-key` 用法；文档落地页的裸 `docker run` 一并修正
- `README` 生产示例变量名对齐为 `JWT_SECRET`；修正「从源码构建」片段的目录与 jar 名
- 修正 `docs-version-management.yml` / `docs-content-sync.yml` 的分支过滤（原 `[main, develop]` 导致在 master 上永不触发），并修好两者暴露出的 `steps is not defined` 与 `--output` 参数错配缺陷
- **新增 `image-smoke-test.yml` 镜像冷启动冒烟测试**：构建含前端的 jar → 断言 `static/admin` 存在 → 构建镜像 → 校验 `--generate-key` 不启动项目即可出密钥、dev 冷启动后 health 为 UP 且 `/admin` 返回 200 且容器 healthy、prod 无密钥时 fail-fast 且报错可自助

#### 关联

主 issue #44 及其子问题 #46 / #47 / #48

### [3.1.1] - 2026-09-15 - 补丁发布（协议正确性 + 网关错误消息可读性 + 控制台 SSE 告警修复 + 文档纠正）

#### 协议正确性

- `/v1/messages` 的**认证失败 401** 改为 Anthropic 协议形状（`{"type":"error","error":{…}}`）；此前无论路径一律输出 OpenAI 形状，Anthropic-only 客户端（如 Claude Code）无法解析认证错误。`/v1/chat/completions` 等其它原生面保持 OpenAI 形状，`/api/**` 响应体逐字节不变
- `/v1/messages/count_tokens` 现在计入 `tools` 的 schema 文本与 `tool_use` / `tool_result` 块内容；此前均被忽略，导致大幅低估（Claude Code 对话主体为 `tool_result`，影响尤为明显）。`image` 块仍不计

#### 可读性

- `/v1/**` 的网关错误消息不再携带 legacy 中文包装（如 `请求处理失败: 429 TOO_MANY_REQUESTS "…"`）与冗余引号，直接输出可读 reason；`/api/**` 保持既有消息格式不变

#### 控制台

- 修正概览页 SSE 在**路由切换 / 页面刷新**时误报连接错误（新增拆毁标志与 `pagehide` 兜底，真实失败仍会告警并重连）——此前离开概览页时控制台会出现 `SSE连接失败` / `读取SSE流时出错`

#### 文档

- 纠正 `claude-code.md`（zh/en）关于原生面认证的错误声称：`/v1/**` **同时接受** `X-API-Key`（OpenAI 面）/ `x-api-key`（Anthropic 面）与 `X-Jairouter-Token`（JWT），两者同存时 JWT 优先；此前误称"仅支持 API Key 认证"

---

### [3.1.0] - 2026-09-14 - 功能发布（Token 配额账本 + 多协议入口：多维多窗限流 + Anthropic/工具调用 + 运行时配置与观测）

#### 配额账本（Quota）

- **多维多窗配额账本**：支持 MINUTE / HOUR / DAY / MONTH 四种时间窗口，基于 JPA 持久化存储配额规则与用量记录
- **主链 `reserve` 前置 + 429 语义**：请求进入主链前执行 `reserve` 预扣，超出配额返回 HTTP 429；流式与非流式路径均执行 `settle` 结算
- **Redis 分布式计数与断连降级**：`QuotaCounterBackend` 提供 Local（内存）与 Redis 双实现，Redis 不可用时自动降级到本地计数
- **默认关闭**（`jairouter.quota.enabled=false`），不影响现有部署

#### 控制台与观测

- **配额运行时配置面**（`GET/PUT /api/config/quota`）：可热改字段（`enabled`、`failOpen`、`windows`）；需重启字段（`distributed.*`、`retention`、`flushIntervalSeconds`）传入即拒，返回 400 `RESTART_REQUIRED`
- **配额观测面**：`GET /api/monitoring/quota/status`（配额状态）与 `GET /api/monitoring/quota/usage`（用量详情）
- **控制台新增 3 页**：配额运行时配置（`/config/quota`）、配额用量监控（`/monitoring/quota`）、客户端接入指南（`/tools/client-access`）
- **新增权限码**：`config:quota:read`、`config:quota:write`、`monitoring:quota:read`

#### 多协议入口

- **`GET /v1/models`**：OpenAI 原生模型列表端点
- **Anthropic `POST /v1/messages`**：支持非流式与流式 SSE 响应，兼容 `count_tokens`，Claude Code 可直连
- **工具调用**：`tools` / `tool_choice` / `tool_use` / `tool_result` 三套协议翻译，流式 `input_json_delta` 正确拼装
- **网关错误体协议化**：`/v1/**` 路径错误体按协议形状输出（Anthropic / OpenAI 双形状）；`SecurityExceptionHandler` 一并协议化
- **错误体字符集修复**：显式 UTF-8 编码，修复非 UTF-8 默认平台下中文乱码

#### 修复

- **流式路径实例级 headers 忽略**：`stream:true` 场景下实例级自定义 headers 未注入导致下游 401，已修复
- **`RoundRobinLoadBalancerTest` 统计型 flaky 修复**：消除测试中概率性失败
- **响应缓存 P1 已入库**

#### 升级提示

- 配额功能默认关闭，不影响现有部署；开启方式见 `configuration/quota` 文档

---

### [3.0.3] - 2026-09-13 - 功能发布（Web 完整流程验收与发布：旅程验收 + 素材重拍 + 冷启动深链修复）

#### 端到端旅程验收

- **10 条端到端旅程逐项通过**：接入（Onboarding 四步）→ 5 类 AI 试验场（对话/向量/重排序/语音/图像）→ Dashboard 治理面板 → 配置规则 → 调用历史/追踪回查；0 pageerror、0 个 5xx
- **权限冒烟**：登录 JWT 含 44 权限码；44 权限码与 47 条 URL 规则 + PermissionClosureTest 保持全绿

#### README 素材重拍

- **截图矩阵替换旧图**：`screenshots/` 由 6 张（2026-09-05）替换为 32 张（8 页 × 中/英 × 亮/暗），新增慢查询分析页与暗色主题展示
- **README.md / README-ZH.md 引用同步**：英文版引用 `-en-US-*`、中文版引用 `-zh-CN-*`，旧命名图删除

#### 修复

- **冷启动深链修复（重要）**：F5 / 新标签页直达 `/security/*` 与 `/system/*` 时，`userInfo`/`permissions` 未从既有 token 补齐，角色守卫（`meta.roles`）误判为无角色并重定向到仪表盘；改为 store 初始化时从 token 同源解析补齐
- **i18n 告警清理**：为 12 个父级路由补 `titleKey`（dashboard/config/loadBalancers/circuitBreakers/security/system/tracing/playground/exceptions/rateLimiters/monitoring/callHistory），消除 intlify 回退告警；`adapter.capability`、`adapter.test` 键名与嵌套对象遮蔽修复（改名 `capabilityColumn`、`testAction`）
- **语言切换器图标修复**：Element Plus 图标集无 `Globe`，原 `<Globe/>` 从未注册（控制台告警且图标不渲染），改用 `Coordinate` 并显式引入所用图标

#### 文档与计划

- roadmap / changelog 中英对称更新；`innerdoc` 开发计划回填 v2.10.x / v3.0.x 迭代与状态

#### 质量

- mvn 全量 **3202 用例全绿**；前端 `vue-tsc` 0 error + `vite build` 通过；markdownlint 0；Playwright 复验：i18n/图标告警 0、深链 6/6 直达

---

### [3.0.2] - 2026-09-07 - 功能发布（API 清理与权限收口：废弃控制器删除 + 权限规则补齐 + 前端死函数清理）

#### 废弃控制器与死方法清理

- **删除 4 个废弃控制器**：ServiceConfigController（旧 `/api/services`）、ServiceInstanceController（旧 `/api/instances`）、InstanceConfigController（旧 `/api/instance-configs`）、SecurityAuditController（旧 `/security/audit`）——v2.10.2 标注 @Deprecated，本版安全移除
- **TokenUsageController 5 个死方法删除**：去除无调用方的废弃端点及其对应测试
- **DTO 弃用项清理**：ServiceInstanceDTO.getInstanceId 废弃移除；ApiKey.keyValue 保留并注明契约原因（序列化兼容）
- **前端死函数清理**：tokenUsage.ts 零引用函数与 debugPlayground.ts 删除

#### 权限 URL 规则渐进补齐

- **PermissionRuleRegistry 清理**：废弃 services/instances/instance-configs 绑定移除，保留 ratelimit/circuitbreaker 子路径
- **权限 URL 规则登记 15 条**（累计 47 条规则）：为此前未覆盖的管理端点补齐 URL→权限码映射
- **PermissionClosureTest 35 断言**：新增权限闭包测试，验证全部 47 条 URL 规则的 401/403/200 冒烟

#### 质量

- mvn 全量 **3202 用例全绿**（0 失败/0 错误）；前端 vue-tsc + vite build 通过

---

### [3.0.1] - 2026-09-06 - 功能发布（Web 完整流程系列开篇：流程串联 - Onboarding 闭环 + 治理入口补全 + 统一骨架）

> 版本从 2.x 进入 3.0.x：无 breaking（对外 /api/v1 通用接口保持不变），按「Web 完整流程里程碑」语义升级主版本；本版主题 = Web 流程串联。

#### Onboarding 闭环

- 新增 `useRoutePreselect`（`playgroundTargetRoute` / `useRoutePreselect` / `preselectInstanceName` 三导出契约）；Onboarding 第 4 步依 serviceType 跳到对应容器路由
- 5 个 playground 容器（chat/embedding/rerank/audio/image）消费 `?serviceType=` 预选健康实例；audio/image 同步激活 tts/stt·imgGen/imgEdit 内部 Tab

#### 治理入口补全（跨页闭环）

- Dashboard 治理区新增 4 入口卡：响应缓存 / 慢查询分析 / Token 统计 / 链路追踪（name 路由直达）
- CB/LB 监控页补「去配置」反向跳转：全局配置 / 历史记录 / 策略配置
- 服务页 #actions 新增「版本历史」→ 版本管理页（版本页入站，消除孤岛）

#### 旧路由清理与统一骨架

- tracing/Dashboard 跳转改 name 引用；删除 8 处旧 redirect（/admin/tracing、playground/main、tracing/overview|performance 等），全仓旧路径 0 残留
- PageSkeleton 统一布局覆盖 18 个路由叶页（callHistory×3、config×2、cb×3、lb×2、rl、tracing×3、security×2、exception×3），新增对应 pageTitle keys（zh/en 成对）

#### 质量

- vue-tsc + vite build 通过；语言包 zh/en 全对等；Playwright 旅程冒烟通过（入口卡/版本历史/CB·LB 反向跳转/playground 预选路由）；后端零改动（3243 基线不变）；内嵌静态刷新并重启验证（36/37 页访问、warm 后无页面错误）

---

### [2.10.4] - 2026-09-06 - 功能发布（Web 体验收尾：服务类型显示名统一 + 图表热切换 + 死代码清理 + 暗色对比门禁 + 后端消息注记 + 代码块双主题高亮）

#### 服务类型显示名统一

- 全站收敛到顶层 `serviceTypes.*`（删除 callHistory / exception / dashboard 语言包内各自维护的嵌套字典，双源归一）
- ServiceManagement 类型列补中文显示（原渲染原始类型码）、新增服务下拉补 i18n（原渲染 key 字面量）；exception 页残留半英（Chat/TTS 等）修正；词汇统一对照：聊天 → 聊天模型、嵌入 → 嵌入模型、聊天服务 → 聊天模型 等，en 侧同步（去 Service 后缀等）

#### 图表与主题体验

- 新增 `useChartAutoRefresh`（监听语言与亮暗主题，flush post）：Dashboard / callHistory×2 / tracing×3 / 异常统计 / 审计日志共 8 页图表在切语言或切主题后即时重绘（纯前端重绘，不触发网络）

#### 清理与质量

- 死代码清理：删除零引用的 `utils/errorHandler.ts` 与 `utils/validators/{index,rules,useValidation}.ts`
- 暗色对比审计门禁：新增 `frontend/scripts/contrast-audit.mjs`（真实浏览器登录后对 36 个页面做暗色 DOM 对比度审计，WCAG ≥ 4.5，退出码门禁）；修复暗色违规根因与案例（`index.html` 首帧启动屏全局裸 `h2 #333 / p #666` 样式泄漏到 SPA、tracing/dashboard 标题、state-persistence info 按钮、response-cache alert 文字），暗色全站内容文字违规清零
- 代码块双主题：MarkdownRenderer / CodeBlock 的 hljs token 色收敛为语义分组 CSS 变量，`html.dark` 采用 GitHub Dark 近似配色，亮暗两态对比度达标（注释 ≥ 3，其余 ≥ 4.5）

#### 文档

- FAQ zh/en 新增 Q12.1：说明管理台已中英双语、后端直返 message 维持原文透传、错误码化后端改造另立项

#### 质量

- 前端 vue-tsc + vite build 通过；图表页切语言/主题浏览器冒烟通过；后端零改动（3243 基线不变）；内嵌静态刷新

---

### [2.10.3] - 2026-09-06 - 功能发布（Web 双语版：全量 zh/en i18n + 语言切换器 + Element Plus locale + 日期/数字本地化）

#### i18n 基建

- **语言包目录化**：`locales/<lang>/*.json` 按顶层命名空间分文件、glob 自动合并（新文件零注册）；zh/en 各 39 文件、2321 leaf keys、key 与 `{占位符}` 全对等、顶层命名空间零冲突；zh 文案逐字保留
- **语言切换器**：`LanguageSwitcher` 胶囊按钮（圆角/边框/悬停高亮主题令牌 + 箭头旋转）接入 Layout 头部与登录页；选择经 localStorage（`ja-locale`）持久化并同步 `<html lang>`；浏览器语言决定首次默认
- **Element Plus locale**：`el-config-provider` 联动 EP 组件内置文案（分页/表格/日期等）
- **标题体系**：menu.ts / 路由 `meta.titleKey` 全量 key 化；afterEach 依据路由标题同步浏览器标签页；登录页校验文案随语言即时更新

#### 全量迁移

- **~40 视图 + 共享组件**：Dashboard、服务/实例/Adapter 组、路由规则组、资源池/版本/状态持久化、响应缓存/慢查询、API Key、JWT×2、黑名单、审计日志、权限管理（含 `permission.ts`）、tracing×4、exception×3、callHistory×4、cb/lb/rl×6、playground（chat/embedding/rerank/audio/image/common×4）、共享弹窗 CircuitBreakerConfig/RateLimitConfig
- **共享字典**：`serviceTypes` 显示名、playground errors、user store 兜底、playgroundCache、api 层抛错均 i18n 化；死代码（`utils/errorHandler`、`validators/*`）核实无消费后保留
- **日期/数字本地化**：新增 `utils/format.ts`（locale 感知）；11 个页面关键表格日期/数字列委托接入（zh 输出逐字节保持，en 月份名/千分位）

#### 体验修复

- **暗色对比收口**：callHistory 统计卡硬编码 `#303133/#909399`、JwtAccount 角色描述与 ChatConfigPanel label 等 → 主题令牌；卡片头裸 `h2`（暗色呈 `#333` 不可见）与滑块刻度文字（EP `--el-color-info` 过暗）全局收口；DOM 对比度审计（ratio ≥ 5）覆盖 tracing/management、call-history/token-usage、call-history/slow-calls 等页清零

#### 质量

- 前端 vue-tsc + vite build 通过；后端零改动（3243 基线不变）；登录/暗色/中英切换冒烟通过；内嵌静态刷新并重启生效

---

### [2.10.2] - 2026-09-06 - 功能发布（Dashboard v2 治理指挥台 + 配置接入与能力补页）

> 本次发布合并 v2.10.1（治理指挥台）与 v2.10.2（配置接入与能力补页）两个开发批次。

#### 治理指挥台

- **Dashboard v2**：新增 `api/limitMetrics.ts`（限流/熔断/路由监控状态与指标封装，逐接口降级）；Dashboard 增治理链路面板（规则命中 / 限流 / 熔断 / LB 四维 + 跳转）+ 异常摘要（近 5 条）+ 服务配置表跳转（`serviceType` query）
- **Cross-link 跨页导航**：服务（类型 → 实例 / 适配器）、实例（读 query 切 Tab + 打开服务配置）、规则（动作目标可点跳转）、资源池（类型 / 成员 → 实例）、调用历史（服务 / 实例列跳转）、异常（大写枚举归一化后跳转）
- **骨架迁移与令牌化收尾**：AdapterManagement / PoolManagement / CallHistoryList / JwtToken / AuditLog / Blacklist / Permission 7 页接入 PageSkeleton；16 文件 ~102 处 `hex`→token；`tokens.css` 增 `--ja-space-1..8` 间距梯度（4 文件试点）

#### 配置接入与能力补页

- **「响应缓存管理」页** `/config/cache`：状态卡 + 全量 / 按服务 / 按模型定向失效 + 命中 / 未命中 / 命中率 StatCard
- **响应缓存 B 档（运行时开关 + 命中观测）**：后端累计 hits/misses 计数与 snapshot（`hitRatio` null = 暂无数据）；`PUT /api/config/cache/response/config` 部分更新（enabled / skipStreaming / onlyDeterministic / ttlSeconds，ttl 1~604800，非法返回 400 INVALID_REQUEST）；页面运行时配置面板 diff 仅传变更字段，标注重启还原 yaml；`maxSize` 保持只读（Caffeine 构造期）；缓存页 `hitRatio` 缺失字段判空（undefined → 暂无数据）
- **「慢查询分析」页** `/monitoring/slow-queries`：stats / hotspots / alerts
- **接入引导**：`OnboardingSteps.vue` 四步引导条（Adapter → 服务 → 实例 → Playground）接入 3 个配置页
- **治理增强**：CB 监控「清空 / 按实例重置」按钮（修复 states Map 解析 bug）；API Key 页「配额告警」区块
- **后端配套**：`ResponseCacheController` 增 GET 状态快照（enabled / ttl / maxSize / size / skipStreaming / onlyDeterministic）+ `ResponseCacheService.size()`；`@Deprecated` 标注 4 个整控制器（旧 `/api/services` `/api/instances` `/api/instance-configs` `/security/audit`）+ `TokenUsageController` 5 个死方法
- **权限 44→45**：新增第 45 码 `config:cache:read`（URL 规则子路径先于父路径）；前端静态清单 / 权限树 / 角色模板同步（角色计数 45 / 36 / 25 / 24）

#### 质量

- 后端全量 **3243 用例全绿**（自 v2.10.0 新增 18 例）；前端 vue-tsc + vite build 通过；内嵌静态资源刷新至最新构建；菜单子项去独立 icon 与兄弟项对齐

---

### [2.10.0] - 2026-09-05 - 功能发布（Web 前端地基：清理 + 统一组件 + 令牌化 + 暗色修复）

#### 前端地基

- **死代码清理**：删除 13 个零引用 .vue（旧 tracing/playground 群，11,726 行）+ `components/common/` 13 组件 + `tracing.ts` 16 个死导出（合计 -13.5k 行）
- **统一组件**：新建 `PageSkeleton.vue`（slot 化页面骨架）、`StatCard.vue`（统计卡，tone 令牌化）、`useChartTheme.ts`（亮/暗图表主题）；Dashboard / ServiceManagement / RuleManagement 试点接入
- **令牌化**：约 20 个页面 ~150 处硬编码 `hex`/`rgba` → `--ja-*` / `--el-*` 语义令牌（统计卡/表格/图表渐变/对话框）；统计卡统一为 StatCard（Dashboard/ApiKey/CallHistory/Exception/限流监控 22 卡）
- **暗色模式修复**：引入 Element Plus 官方 `theme-chalk/dark/css-vars.css`；暗色下 `--el-color-*-light-N` 与 `--ja-primary-light-N` 不再映射浅色值（改暗调，如 light-9 #18222b）——消除暗色近白块与刺眼高对比
- **细节**：Layout 微调（移除 logo 呼吸灯/侧边栏 hover 阴影、面包屑直链 `/dashboard/main`）；清除约 50 处 console 调试残留；熔断器监控 CLOSED/OPEN/HALF_OPEN 状态卡暗色适配
- **内嵌 UI 刷新**：最新前端构建同步至后端静态资源 `src/main/resources/static`

#### 质量

- 后端全量 **3225 用例全绿**（回归）；前端 vue-tsc + vite build 通过；亮/暗页面程序化白面探测通过

---

### [2.9.11] - 2026-09-05 - 功能发布（README 更新 + hallmark 设计审计 + 前端修复）

#### README 与文档

- **README / README-ZH 全面更新**：重拍并替换 7 张界面截图（含暗色主题与调用历史仪表盘，此前为 2026-08-26 旧 UI）；Core Features 补充响应缓存 P1、RBAC 44 权限码、暗色/亮色主题；Roadmap 权限码 43→44；示例认证头统一为 `X-Jairouter-Token`
- **rbac-permissions zh/en 同步 44 码**：全量清单新增 `config:cache:write`（config 模块 11 资源 = 21 码）；角色计数 ADMIN 44 / OPERATOR 35；接口与权限树描述同步

#### hallmark 设计审计（本地 innerdoc，v2.10.x 重构输入）

- 产出 `innerdoc/02-架构与设计/web-management-hallmark-audit.md`（474 行）：硬编码颜色 395 处、~5,300 行死代码、Dashboard 治理链路缺失、`components/common` 13 组件零引用、4 套 stat-card 重复等；含 v2.10.0（地基）/ v2.10.1（配置接入）/ v2.10.2（治理安全）落地要点

#### 前端修复

- 权限码静态清单同步 44（`permission.ts` / `menu.ts`，权限树可显示 `config:cache:write`）
- 登录页 i18n 补齐缺失 key（username/passwordPlaceholder、submitting），修复占位符直接渲染原始 key
- `stores/user.ts` jwt validate GET→POST（对齐后端契约，修复 405 静默失败）
- `BlacklistManagement` 移除不存在的 `suspicious-ips` 端点调用与 mock 回退（IP 列表改由活跃令牌提供）

#### 质量

- 后端全量 **3225 用例全绿**；前端 `vue-tsc` + `vite` build 通过

---

### [2.9.10] - 2026-09-05 - 功能发布（路由智能深化-5：响应缓存 P1）

#### 响应缓存（流式 SSE 拼接缓存 + 失效 API + 服务级限流提前短路）

- **流式 SSE 拼接缓存**：非流式之外，流式 chat 响应同样可缓存——transform 后逐块 + usage + finishReason 存入 `CachedStreamingResponse`，流正常结束写缓存；命中按裸 SSE（TEXT_EVENT_STREAM + [DONE]）回放；需显式配置 `jairouter.response-cache.skip-streaming: false` 开启
- **失效 API**：`CacheStore` 扩展 delete / deleteByPrefix / clear；新增 `DELETE /api/config/cache/response`（支持按 serviceType / model / 全部失效）；缓存键改三段式 `rc:{service}:{model}:{sha256}` 支持按前缀失效
- **服务级限流提前短路**：`RateLimitManager.tryAcquireService` + `ServiceRateLimitHolder`（ThreadLocal 恰一次防双扣）——缓存命中在实例选择前短路，429 硬边界语义不变
- **权限扩展**：第 44 码 `config:cache:write`（PermissionCodes + PermissionRuleRegistry URL 规则 + 角色模板同步）

#### 测试

- 新增 49（流式写/读回放/分桶/invalidate/键三段式/限流短路集成）；**全量 3225 用例全绿**

---

### [2.9.9] - 2026-09-03 - 功能发布（路由智能深化-4：响应缓存 P0）

#### 响应缓存（非流式精确匹配）

- **完整响应缓存**：相同请求（同租户 + 同服务/模型 + 规范化同请求体）直接复用缓存响应，**完全跳过下游**——降延迟、降成本；与 v2.9.0 前缀缓存（KV Cache 亲和，仍走下游省 prefill）可叠加
- **P0 范围**：非流式 chat + embedding + rerank（确定性请求：chat 需 temperature==0/null 且 n==1/null；embedding/rerank 天然确定性）；image/TTS/STT 二进制排除；流式缓存放后续版本
- **组件**：`ResponseCacheProperties`（`jairouter.response-cache`，默认关 opt-in）/ `CacheStore` 接口 + `CaffeineCacheStore`（±10% TTL 抖动防雪崩）/ `ResponseCacheService` 门面（enabled 短路 + 确定性门控）/ `ResponseCacheKeyBuilder`（chat/embedding/rerank 规范化）
- **缓存键**：`SHA-256(apiKeyId|user?|serviceType|model|规范化请求体)`——apiKeyId 入键防跨租户泄漏；user 可选入键（空则 apiKey 粒度，零接口破坏）；`cacheSalt` 显式绕过位；键无明文内容
- **会话语义**：无 sessionId、会话历史全量在 messages——键含完整 messages 天然区分上下文；通用问候单轮高频天然高命中，陈旧由 TTL 控制
- **挂载**：handler 读（selectInstance 后短路，服务级限流不绕过）；NonStreamingRequestProcessor 写（仅 2xx 确定性响应）
- **指标**：`jairouter_response_cache_hits_total / misses_total / hit_ratio`（tag service/model）
- **命中语义**：命中短路在下游执行前（不写调用历史、不耗 token 配额，仅累加命中指标）
- **配置文档**：新增 `configuration/response-cache.md`（zh/en）

#### 测试

- 新增 45：KeyBuilder 12 / CaffeineCacheStore 6 / ResponseCacheService 8 / processor 写 4 / 指标 3 / handler 集成 13（命中短路/未命中/禁用/流式与 temperature>0 绕过/租户隔离/embedding·rerank/写读闭环）；**全量 3176 用例全绿**；DeepSeek 真实下游端到端冒烟通过（命中/租户隔离/指标）

---

### [2.9.8] - 2026-09-02 - 功能发布（Web 菜单 RBAC 管理 + 用户/权限扩展）

#### 数据驱动权限体系

- **43 权限码**：`module:resource:action` 体系（overview/config×10/lb/cb/rl/callhistory/monitoring×5/tracing×3/security×4/system×2/ai/actuator）；`PermissionCodes` 常量 + 全量清单
- **4 角色模板**：ADMIN（43 全量）/ OPERATOR（34：read+write 排除 system/security:manage/actuator）/ USER（24：dashboard+config:read+lb/cb/rl+monitoring:read+tracing dashboard/search+playground）/ VIEWER（23：仅 :read）；`RolePermissionSeeder` 启动播种（表空幂等），role_permissions 表存储
- **JWT permissions claim**：登录 JWT 内嵌权限码（无 ROLE_ 前缀）；角色仍为 roles claim；refresh 自动保留

#### 数据驱动授权

- **PermissionRuleRegistry**（36 条 URL→权限码规则）+ **PermissionAuthorizationManager**（ReactiveAuthorizationManager：命中→查码；ADMIN 直通；无规则回退 authenticated）；SecurityConfiguration `/api/**` 接入
- 同步返回 controller 权限全走 URL 规则（遵守 RBAC 500 铁律：禁方法级 @PreAuthorize）；ModelCallStats `hasAdminPermission` stub 补 URL 规则
- **契约修复**：`/api/security/jwt/accounts/**` 映射统一为 `system:accounts:manage`

#### 管理 API 与 UI

- `GET /api/security/permissions`（全量码）/ `GET /api/security/permissions/roles`（角色→码）/ `PUT /api/security/permissions/roles/{roleName}`（改角色权限，invalidateCache）/ `GET /api/auth/permissions`（当前用户码）
- **权限管理 UI**：系统管理→权限管理（角色下拉 + 43 码权限树 + 保存；提示变更需重新登录）
- **菜单重分类**：11 组 → 8 组 34 项（概览/模型服务/流量治理/数据记录/链路追踪/安全管理/系统管理/AI 试验场）；menu.ts 数据驱动 + usePermission 过滤 + 路由守卫 meta.permissions

#### 登录链路修复

- **DB 账户 fallback**：`AccountManager` 登录认证支持 Web 账户管理创建的 DB 账户（YAML 静态账户优先，jwt_accounts 表兜底；enabled=null 按启用，与 JwtAccountService 约定一致）

#### 前端修复

- 侧边菜单滚动阶梯感修复（菜单区独立滚动容器 + 固定全高渐变列，滚动背景连续）

#### 测试

- 新增 50+：RolePermissionService/Seeder/PermissionAuthorizationManager（含 URL 规则矩阵）/PermissionManagementController/JWT permissions claim/AccountManager（DB fallback 13 例）等；**全量 3131 用例全绿**；权限冒烟（ADMIN 200 / 无 token 401 / USER/VIEWER 403 矩阵）通过

#### 文档

- 新增 `security/rbac-permissions.md`（zh/en）：权限码/角色模板/工作流/管理 API/权限 UI/菜单路由/升级注意

---

### [2.9.7] - 2026-09-01 - 功能发布（路由智能深化-3：标签路由）

#### 标签路由（tags）

- **实例标签**：`ModelInstance` 新增 `Map<String,String> tags`（如 `gpu_type: a100` / `region: cn-north` / `tier: premium`），YAML/API/持久化全链路支持（ConfigConverterHelper/ModelInstanceConfiguration/ServiceInstanceEntity JSON 列/ServiceInstanceManager）
- **规则动作 TARGET_TAGS**：路由规则新增「标签路由」动作，命中后按标签圈选实例（AND 语义——实例 tags 必须包含全部键值对才入选）；`RuleDefinition.Action` 新增 `tags` 字段
- **请求级 header 圈选**：`X-JAiRouter-Tags: key=value,key2=value2`（逗号分隔、容忍空格与空项）直接按标签过滤候选实例；规则 TARGET_TAGS 优先于 header
- **优先级**：TARGET_INSTANCE 锁定 > TARGET_TAGS > 资源池；标签过滤空候选 404；池路由与 auto-model 天然不受 tags 影响（池成员显式指定）
- **前端**：实例管理页「标签配置」key-value 编辑区（仿请求头）；规则表单新增 TARGET_TAGS 动作 + 标签编辑区；规则列表动作摘要展示

#### 修复

- **旧库升级兼容**：`CompatibilitySchemaMigrator` 登记 `service_instance.tags` 列（CLOB，方言适配）——修复旧 H2 库缺列导致实例查询 500
- **限流器实例标识**：`RateLimitManager.generateInstanceKey` 回退 `instanceId → name → baseUrl`，修复实例未配置 instance-id 时监控显示 null；指标解析按首个 `:` 切分兼容含冒号实例名
- **限流器监控指标**：`RateLimiterTracingWrapper` 补 `getRemainingCapacity()`/`getUsageRatio()` 委托转发——修复监控页使用率恒显示 -100%（此前 tracing 包装层未转发接口默认值 -1）
- **base 配置**：`model-services-base.yml` 9 个实例补 `instance-id`（消除 null 标识根因）
- **LB 策略下拉**：StrategyConfig.vue 下拉宽度 + 选项布局修复（延迟感知策略与说明不再贴字）+ fallback 补 latency 策略
- **规则模板复制**：`RuleTemplateService.copyAction` 补 TARGET_TAGS case（防未来模板复制丢 tags）

#### 测试

- 新增：SelectInstanceOptimizerTest（9 例）、ModelServiceRegistryTagRoutingIntegrationTest（10 例）、ModelInstanceConfigurationTest（6 例）、CompatibilitySchemaMigrator 迁移断言（3 例）、RateLimitManagerInstanceKeyTest（3 例）、RateLimiterTracingWrapperTest（2 例）；**全量 3069 用例全绿**

---

### [2.9.6] - 2026-08-30 - 功能发布（路由智能深化-2：请求级故障转移）

#### 请求级故障转移（failover）

- **换实例重试**：`BaseAdapter.processRequestWithRetry` 改造——可重试错误（连接错误/5xx/超时）时，当前实例加入本次请求失败黑名单（`baseUrl:path` 键），经正常选择链（健康/熔断过滤 + 负载均衡策略）**重新选择未失败实例**重试，替代此前"同一实例反复重试"
- **黑名单隔离**：请求内已失败实例不会被重复选择（`tryReselectInstance` 循环，上限 `failedKeys.size()+2` 防死循环）
- **安全回退**：单实例服务 / 全实例失败 / 重选耗尽 → 回退原实例重试（既有行为不变）；4xx 不可重试错误不换实例；重试次数仍由 `RetryPolicy` 控制
- **默认启用**：无需额外配置（重选用 null clientIp，LB 自动降级非 IP 感知；粘性路由在重选阶段自然旁路）
- 新 WebClient 按实例 baseUrl 获取（`getWebClientForInstance`），实例切换无需重建连接池语义

#### 测试

- 新增 `BaseAdapterFailoverTest`（5 用例：A 失败→B 成功 / 全失败回退 / 单实例无重选 / 4xx 不重试 / 重选 cap 防循环）；**全量 3034 用例全绿**（+5）

---

### [2.9.5] - 2026-08-30 - 功能发布（文档知识库治理）

#### 知识库治理机制（docs 155 + innerdoc 165）

- **工具集** `scripts/knowledge-governance/`：kg-scanner（清点+SHA-256+一次性分类）/ kg-duplicate-detector（SHA-256 精确 + 文件名近似）/ kg-staleness-detector（索引漂移/状态冲突/版本字面量）/ kg-archive-mover（--plan/--execute 归档，knowledge-base 与 16-版本发布 硬保护）/ kg-version-tracker（innerdoc/docs-versions.json + --regen-index）
- **治理工作流** `.mimocode/skills/knowledge-governance/SKILL.md`：5 步（扫描→LLM 提案→人工审批→执行→索引更新），每版本发布执行（开发计划版本条目含 checklist）
- **CI 增强**：`validate-nav-files.py`（mkdocs nav 完整性校验）+ docs-version-management.yml 增强（nav 校验步骤 + issue 附 docs 重复检测）
- **首次治理执行**：归档 61 文件（H2×23/security×16/开发指南×11/tracing×7 等 → `innerdoc/archive/`）；3 处唯一内容合并入 knowledge-base（JPA 迁移/API-Key 初始化修复/追踪验证清单）；索引三件套重建（README-INNERDOC/INDEX.json/00-索引，105 文件/18 分类）；修复状态冲突 1 处
- **SOP 文档**：`docs/{zh,en}/development/knowledge-base-governance.md`（10 节）；补齐缺失的 `docs/en/development/doc-maintenance.md`（修复 mkdocs strict 构建风险）
- **docs 修复**：8 个文档版本头 2.6.11 → 2.9.5；roadmap 当前稳定版 v2.7.11 → v2.9.5

#### 测试

- 治理工具实测通过（165 文件/3 精确重复组/22 近似集群/索引漂移检出）；全量 **3029 用例全绿**（无 Java 代码改动）

---

### [2.9.4] - 2026-08-30 - 功能发布（UI 设计系统重构 + RBAC 修复）

#### UI 设计系统

- **设计 Token**：新增 `src/styles/tokens.css`（40+ 语义化 `--ja-*` CSS 变量：主色/侧栏/主区/文本/边框/圆角/阴影/字体/登录渐变/仪表盘渐变色，含 `html.dark` 覆盖）
- **Element Plus 变量覆盖**：`src/styles/element-override.css` 将 `--el-color-primary` 家族、`--el-bg-color`、`--el-fill-color-*`、`--el-text-color-*`、`--el-border-color-*`、阴影映射到 token（亮/暗双套）
- **暗色模式**：`src/composables/useTheme.ts`（isDark/toggleTheme/initTheme，localStorage 持久化，默认跟随系统，启动前同步初始化防闪烁）；Layout 顶栏日/月切换按钮
- **硬编码色清理**：Layout.vue 侧栏/激活/主区、Login.vue 渐变、Dashboard.vue 统计卡渐变与图标色、index.html 渐变 → token 变量（保持原视觉）

#### RBAC 修复（500 回归）

- **根因**：`@EnableReactiveMethodSecurity` 下，同步返回类型 controller 的方法级 `@PreAuthorize` 要求 Publisher 返回（Reactor Context），真实请求抛 500（认证正常、授权拦截崩溃，非 401）
- **修复**：`ApiCallHistoryController` / `CallHistoryConfigController` / `TracingSecurityController`（3 个同步返回 controller）移除 `@PreAuthorize`，改由 `SecurityConfiguration` URL 规则保护（`/api/call-history/**`、`/api/config/call-history/**`、`/api/config/tracing/security/**` → ADMIN）
- 真实请求验证：ADMIN 200 / 无 token 401；本地 dev 库手动补齐 v2.9.2 新列（H2 `DATABASE_TO_UPPER=FALSE` 下 Hibernate ddl-auto update 大小写元数据不匹配导致无法自动加列）

#### 旧库升级兼容（自动迁移）

- **`CompatibilitySchemaMigrator`**（启动时幂等迁移）：旧版本（≤v2.9.1）升级的数据库若缺 `record_level` / `request_body_encrypted` / `response_body_encrypted` 列，应用启动时自动检测并 `ALTER TABLE ADD COLUMN` 补齐，无需人工干预；列类型按方言适配（H2=CLOB / MySQL=LONGTEXT / PostgreSQL=TEXT）；新库由 JPA 建表自动跳过；重复启动安全；新增实体列时在迁移清单登记即可扩展

#### 测试

- 更新 ApiCallHistoryControllerRbacTest / RecordLevelChangeAuditTest（RBAC 断言改为 URL 规则语义）；**全量 3023 用例全绿**

---

### [2.9.3] - 2026-08-30 - 功能发布（路由智能深化-1：EWMA 延迟感知路由）

#### 延迟感知负载均衡（`load-balance.type: latency`）

- **LatencyAwareLoadBalancer**：基于 EWMA（指数加权移动平均）的延迟感知策略，按实例历史调用延迟加权随机（`1/(1+ewma)`，延迟越低概率越高）；冷启动（无样本）等权重公平探索；失败调用按 30s 惩罚值更新
- **duration 链路接入**：`LoadBalancer` 接口新增带 durationMs 的 hook 重载（default 兼容，现有 6 策略零改动）；`AdapterMetricsRecorder → ModelServiceRegistry → LoadBalancer` 全链路传递调用耗时；`StickyLoadBalancer` 3 参透传（粘性包裹下 duration 不丢失）
- **配置**：`ewma-alpha`（默认 0.2，全局/服务级均可配）；ComponentFactory 注册 `latency` 类型；两个校验器 + DTO + 合并器/转换器全链路支持；`/api/loadbalancer/strategies` 含 latency
- 默认策略仍为 random，`type: latency` 配置选择开启，零默认行为变化

#### 测试

- 新增 LatencyAwareLoadBalancerTest（EWMA 收敛/选择分布/冷启动/失败惩罚/并发安全）、ModelServiceRegistryDurationFlowTest（duration 传递）；扩展 StickyLoadBalancerTest、LoadBalancerManagementControllerTest、ConfigValidatorHelperTest；**全量 3024 用例全绿**（+16）

---

### [2.9.2] - 2026-08-30 - 功能发布（记录治理）

#### 三档记录级别

- **METADATA_ONLY（默认）**：仅保存调用元数据，不保存请求/回复内容
- **SUMMARY**：经 SanitizationService 脱敏后保存前 N 字摘要（复用现有摘要列）
- **FULL**：AES-256-GCM 加密保存完整请求/回复内容（新 `RecordContentCipher`，密钥来自 `JAIR_CALL_HISTORY_KEY` 环境变量或自动生成持久化到 `~/.jairouter/call-history.key`）
- 新配置项：`jairouter.call-history.record-level` / `max-content-length`（默认 64KB）/ `encryption-key-source`

#### 内容捕获

- **非流式**：请求体（转换后序列化）与下游原始响应体（转换前）捕获，超限截断；`AdapterMetricsRecorder.recordCompleteCall` 新增含 body 重载
- **流式**：入口序列化请求 + `doOnComplete` 组装文本；补齐流式调用历史记录（此前流式不落历史）
- **去重修复**：BaseAdapter 成功路径改为仅更新统计，避免与 RequestProcessor 重复记录（每调用 2 行 → 1 行）

#### 安全

- **调用历史 API 全面 RBAC**：`ApiCallHistoryController` 全部端点 + 新配置端点 `GET/PUT /api/config/call-history` 均为 ADMIN-only
- **修复潜在安全缺口**：新增 `@EnableReactiveMethodSecurity`（此前 `@PreAuthorize` 实际未生效）
- **新端点** `GET /api/call-history/{id}/detail`：ADMIN 解密查看 FULL 记录内容
- **审计事件**：`RECORD_LEVEL_CHANGE`（记录级别变更）、`FULL_CONTENT_ACCESS`（解密访问 FULL 记录）

#### 前端

- 调用历史页新增记录级别设置（radio：仅元数据 / 摘要（脱敏） / 完整（加密））

#### 测试

- 全量 **3008 用例全绿**（0 失败/0 错误，新增 55）；新增 RecordContentCipherTest、ApiCallHistoryServiceRecordLevelTest、ApiCallHistoryControllerRbacTest、RecordLevelChangeAuditTest 等

---

### [2.9.1] - 2026-08-30 - 质量收口

#### 大文件务实拆分

- **15 → 5 个 >500 行文件**（务实豁免 5 个高内聚文件）：`TracingConfiguration` 608→307（提取 4 个嵌套配置类）、`TracingEncryptionService` 543→477、`ApiKeyBatchService` 608→459、`CircuitBreakerTracingWrapper` 570→243、`DefaultMetricsCollector` 629→379、`ConfigurationService` 653→410（实例管理提取为 `InstanceConfigService`）、`JwtBlacklistServiceImpl` 558→438、`ControllerTracingInterceptor` 595→237、`ExtendedSecurityAuditServiceImpl` 629→490、`NonStreamingRequestProcessor` 574→411
- 新增 16 个顶层类（纯 POJO 配置类/DTO + 普通 helper + `@Component`/`@Service` 委托类），行为零变更，全量测试无回归

#### 前端

- **资源池成员实例改为下拉选择**：按服务类型加载可用实例、已选去重、禁手输、已删实例兜底显示

#### 测试

- 全量 **2953 用例全绿**（0 失败/0 错误）；jacoco INSTRUCTION 覆盖率 **31%**（≥ 30% 目标达标，1175 类）

---

### [2.9.0] - 2026-08-28 - 功能发布

#### LLM KV 缓存增强:前缀缓存友好网关

- **自动租户粘性路由**：新增 `StickyLoadBalancer`（一致性哈希按 `apiKeyId|serviceType|modelName` 映射实例）+ `AffinityKeyResolver`（优先 apiKeyId，回退 clientIp）+ `AffinityContextHolder`（ThreadLocal 传递亲和性键）；`sticky.enabled` 配置感知，实例 >1 时自动包装粘性负载均衡；`affinityKeyScope` 支持 `tenant` / `tenant_model`（默认含 modelName）粒度，动态解析生效
- **缓存命中指标**：解析 DeepSeek 形态 `prompt_cache_hit_tokens` / `prompt_cache_miss_tokens` 与 OpenAI/vLLM 形态 `prompt_tokens_details.cached_tokens`；新增 `jairouter_cache_hit_tokens_total` / `cache_miss_tokens_total` 计数器 + `jairouter_cache_hit_ratio` Gauge（按 adapter+instance 聚合，基于累积计数 hitTotal/(hitTotal+missTotal)）
- **缓存参数透传**：`ChatDTO.Options` 新增 `prefixCacheHash` / `enablePrefixCaching` 字段；OpenAiRequestTransformer 扩展 extra_body 白名单放行 vLLM 前缀缓存参数
- **前缀卫生保障**：回归测试断言消息数组逐字透传（4 消息 + 6 消息两组），5 组缓存 token 解析容错测试
- **修复**：StickyLoadBalancer 并发安全（volatile 快照 + 指纹缓存替代每请求重建 hash ring，消除 TreeMap 并发读写风险并避免 O(instances×150) 重复计算）；cache_hit_ratio 累积语义修正；affinityKeyScope 真正生效；ApiKeyBatchServiceTest 到期统计时间边界 flaky 修复

#### 测试

- 新增：StickyLoadBalancerTest、AffinityKeyResolverTest、CacheMetricsTest、CacheTokenParsingTest、OpenAiRequestTransformerTest（回归）、StreamingRequestProcessorTest；**全量 2953 用例全绿**

---

### [2.8.9] - 2026-08-26 - 功能发布

#### 智能分流:资源池 + auto-model

- **资源池**:一组同服务类型实例的命名集合,可配置策略(weighted-random/round-robin/least-connections/ip-hash/consistent-hash)与成员权重;YAML(`model.pools`)+ StoreManager 持久化 + CRUD API(`/api/config/pools`)+ Web 管理页(配置管理 → 资源池)
- **auto-model 虚拟模型名**:请求 `model=auto-model`(或任意池名)时自动从池内健康实例中选择执行(健康/熔断过滤 + 池级权重 + 池策略);未配置池时 auto-model 回退为该服务全部健康实例;池成员缺失(实例被删)自动跳过
- **规则联动**:规则 `TARGET_MODEL` 可直接指向池名锁定资源池
- **响应回显**:池路由后,下游请求与响应(非流式)的 `model` 字段改写为实际实例模型名(流式出站请求同步改写,流式响应回显留待后续)
- **修复**:ApiKeyBatchServiceTest 到期统计时间边界 flaky(now+2h 深夜跨零点误判)

#### 测试

- 新增:PoolSelectorTest(POOL-001~007)、PoolPersistenceServiceTest(POOL-PERSIST-001~008)、PoolConfigControllerTest(POOL-API-001~013)、ModelServiceRegistryRuleIntegrationTest(POOL 路由 INTEG-018~021);**全量 2909 用例全绿**

---

### [2.8.8] - 2026-08-26 - 功能发布

#### 限流能力补齐

- **服务级限流热路径接入**：请求链新增服务级限流检查（每请求恰一次，无配置零开销），超限返回 `429 Too Many Requests`；实例级仍为"跳过换下一个实例"语义
- **按服务动态限流配置做实**：`PUT /api/services/{serviceType}/ratelimit` 由空实现改为 持久化（配置存储 `model-router-config`）+ 热生效（RateLimitManager）；GET 统一返回 canonical 格式（`enabled/algorithm/capacity/rate/scope/key`）；启用时 `capacity/rate` 必填且 > 0；配置**重启后自动生效**；服务管理页编辑对话框接入该端点
- **规则 RATE_LIMIT 动作**：规则引擎新增规则级限流动作（按规则 ID 独立限流，与命中统计同一决策生效点，不重复执行），命中后超限返回 429；删除规则/变更动作自动清理限流器；新增「限流保护」预置模板（模板总数 6 → 7，从模板创建自动预填限流参数）；dry-run 输出包含限流参数
- **修复**：API 调用历史统计测试过时断言（服务改用独立范围查询后测试未同步更新）；dev 模式 `VITE_API_BASE_URL` 修正为 `/api`（开发代理直连后端）

#### 测试

- 新增/更新：ServiceRateLimitControllerTest（RL-001~008）、ModelServiceRegistryRuleIntegrationTest（INTEG-014~017）、RuleConfigControllerTest（RULEC-029~034）、RateLimiterTest（规则级限流 3 例）、RuleTemplateServiceTest（限流模板）、RuleTemplateControllerTest（7 模板）；**全量 2876 用例全绿**（含顺带修复的 ApiCallHistoryServiceTest）

---

### [2.8.7] - 2026-08-25 - 功能发布

#### 规则引擎三件套

- **规则命中统计**：命中计数挂在决策生效点（不重复计数，dry-run 不计）；新增 Prometheus 指标 `jairouter_rule_hits_total`（tag: ruleId/actionType）+ `GET /api/config/rules/stats` 聚合端点；前端规则列表新增"命中"列与刷新
- **优先级拖拽**：规则列表支持拖拽排序（sortablejs），按行序批量提交优先级；`PUT /priority` 改为跳过未知 id（YAML 规则不再 404），返回 `{updated, skipped}`；规则新增 `source` 字段（YAML/PERSISTED），YAML 规则显示徽章且不可拖拽
- **场景模板**：新增 6 个预置规则模板（灰度发布/租户隔离/模型名重写/权重分流/适配器切换/VIP 实例锁定）；`GET /api/config/rules/templates` + `POST /{id}/create`；前端"从模板创建"向导，生成草稿预填表单后保存

#### 测试

- RuleConfigControllerTest 新增 RULEC-026~028（统计）；新增 RuleStatsServiceTest、RuleTemplateServiceTest、RuleTemplateControllerTest；规则相关测试全部通过；Checkstyle 0 violations

---

### [2.8.6] - 2026-08-25 - 功能增强

#### 规则引擎易用性增强

- **动作/条件值下拉化**：动作目标按类型下拉选择（模型名/实例/适配器，可搜索+自定义；LB 策略固定 5 选 1），条件值支持模型名/服务类型/常用请求头下拉与自动补全；服务类型变化时联动刷新模型与实例选项
- **规则模拟测试（dry-run）**：`POST /api/config/rules/validate` 用示例请求（modelName/IP/headers）验证规则命中，只读不改状态；Web 表单内置「模拟测试」面板
- **修复**：`serviceType` 大小写不敏感匹配（`imgGen/imgEdit` 等 camelCase 枚举可正常命中）

#### 测试

- RuleConfigControllerTest 新增 RULEC-025 等用例，规则引擎相关测试全部通过；Checkstyle 0 violations

---

### [2.8.5] - 2026-08-23 - 功能发布

#### 规则引擎（可视化条件路由）

实现可视化路由规则配置，让用户通过 Web 控制台**无需编写代码**即可配置基于条件的智能路由：

- **条件路由规则**：支持 5 种匹配条件（模型名/服务类型/请求头/来源 IP/权重）与 5 种运算符（等于/包含/前缀/正则/CIDR 匹配），命中后执行预设动作
- **动作类型**：TARGET_MODEL（模型重写）、TARGET_INSTANCE（锁定实例）、TARGET_ADAPTER（切换适配器）、LB_STRATEGY（负载均衡策略覆盖）
- **规则管理 API**：`/api/config/rules` 完整 CRUD + 启停 + 优先级批量调整
- **规则持久化**：StoreManager 持久化，重启自动恢复，YAML 定义优先合并
- **前端可视化配置**：规则管理页面 + 规则表单对话框（条件编辑/动作配置）
- **文档全面整理**：新增路由规则配置文档，docs 结构整理

#### 测试

- 规则引擎相关测试用例全部通过；Checkstyle 0 violations

---

### \[2.8.4] - 2026-08-15 - 功能发布

#### 插件系统（自定义适配器框架）

实现"插件系统"，让用户通过 Web 控制台**无需编写代码**即可创建、测试和管理自定义适配器：

- **适配器模板系统**：13 个预置模板（DeepSeek/智谱GLM/月之暗面Kimi/百川智能/通义千问/MiniMax/零一万物/阶跃星辰/硅基流动/Groq/OpenRouter/Together AI/本地 Ollama）
- **适配器测试 API**：PING 连通性测试 + CHAT 对话测试（独立 10 秒超时，API Key 不持久化）
- **增强前端向导**：4 步配置向导（模板选择/基本配置/高级配置/测试连接）+ 模板卡片 + 测试面板
- **适配器定义持久化**：StoreManager 持久化，重启自动恢复，YAML 定义优先合并策略

#### 新增组件

- `AdapterTemplateService`：模板服务（13 个预置模板）
- `AdapterTestService`：适配器连通性测试服务
- `AdapterDefinitionPersistenceService`：适配器定义持久化服务
- `AdapterTemplateController` / `AdapterTestController`：模板与测试 REST API

#### 测试

- 新增 49 个测试用例（TDD 先行），全部通过；Checkstyle 0 violations

---

### \[2.8.3] - 2026-07-15 - 功能发布

#### Gemini 适配器 + 适配器配置增强

- **Gemini 适配器**：新增 Google Gemini 适配器支持
- **adapter-config 阶段1-3**：支持 OpenAI 兼容 Adapter 配置、Ollama 兼容 Adapter 配置、继承+覆盖模式
- **测试覆盖提升**：ErrorResponseBuilder（15 用例）、StreamingRequestProcessor（14 用例）、NonStreamingRequestProcessor（11 用例）、Health 模块（覆盖率 0% → 68-71%）

---

### \[2.8.2] - 2026-07-17 - 代码质量

- Checkstyle 治理：修复 11 个警告

---

### \[2.8.1] - 2026-07-16 - 代码质量

- Checkstyle 治理：修复 66 个警告

---

### \[2.8.0] - 2026-07-15 - 功能发布

#### Anthropic Claude 适配器

新增 Anthropic Claude 适配器支持，使 JAiRouter 可以统一网关承载 Claude API 负载，与现有 OpenAI 兼容后端并存。

- **ClaudeAdapter**：Claude 适配器实现（+295 行）
- **ClaudeAdapterTest**：适配器测试（+404 行，覆盖请求转换、响应解析、错误处理）
- **文档清理与配置示例**：补充 Claude 适配器配置示例

---

### \[2.7.6] - 2026-06-30 - 功能发布

#### API Key 配额管理

新增全面的 API Key 配额管理功能：

- **每日 Token 限额**：跟踪和限制每个 API Key 的每日 Token 使用量
- **请求速率限制**：使用滑动窗口算法限制每分钟请求次数
- **告警阈值**：可配置的使用量百分比告警阈值
- **自动重置**：配额计数器每天午夜自动重置

#### 问题修复

- **API Key 序列化**：修复 `@JsonProperty(access = WRITE_ONLY)` 导致 `keyHash` 无法序列化到数据库的问题
- **Token 使用量跟踪**：改进流式和非流式请求的 Token 使用量跟踪

#### 新增组件

- `ApiKeyQuotaService`：配额检查与告警服务
- `TokenBucketRateLimiter`：滑动窗口限流器
- `ApiKeyQuotaCleanupScheduler`：定时清理过期配额数据

#### 数据库变更

在 `api_keys` 表中新增配额相关字段：
- `daily_token_limit`：每日 Token 使用限额
- `rate_limit_per_minute`：每分钟请求次数限制
- `quota_alert_threshold`：告警阈值百分比
- `today_token_usage`：当日 Token 使用量
- `today_request_count`：当日请求次数
- `last_reset_time`：最后重置时间

---

### \[2.7.7] - 2026-07-10 - 功能发布

#### ExceptionEvent 事件收集修复

修复异常事件收集链路中的多个问题：

- **Bean 冲突修复**：解决 `ExceptionEventService` Bean 初始化冲突
- **错误降级优化**：异常事件收集失败时不影响主流程
- **持久化链路修复**：确保异常事件正确写入数据库

#### API Key 服务级权限检查

- **服务级权限**：API Key 现在支持按服务类型（Chat/Embedding/Rerank 等）进行细粒度权限控制
- **前端权限修复**：修复权限管理页面的显示和交互问题

---

### \[2.7.8] - 2026-07-10 - 功能发布

#### 请求调用历史持久化

新增完整的 API 调用历史记录功能：

- **调用记录存储**：记录每次 API 调用的详细信息（模型、实例、耗时、状态等）
- **查询与统计**：支持按时间范围、模型、服务类型等维度查询和统计
- **前端仪表盘**：新增调用历史可视化页面，支持趋势图和明细表格
- **异常监控增强**：异常管理页面添加业务字段与前端筛选功能

#### 新增组件

- `ApiCallHistoryService`：调用历史记录服务
- `ApiCallHistoryController`：调用历史 REST API
- `CallHistoryDashboard`：前端调用历史仪表盘

---

### \[2.5.15] - 2026-05-11 - 封板版本

#### 超大类重构完成

本次版本完成了 4 个超大类的重构工作，总计减少 2011 行代码（-62%）。

| 文件 | 原行数 | 最终行数 | 减少 | 目标 |
|------|--------|----------|------|------|
| BaseAdapter | 1386 | 416 | -70% | 600 ✅ |
| TracingService | 764 | 483 | -37% | 400 ✅ |
| DefaultStructuredLogger | 945 | 365 | -61% | 400 ✅ |
| ConfigVersionManager | 746 | 387 | -48% | 400 ✅ |

#### 新增组件（12个）

- ConfigComparator、SpanAttributeHelper、ServiceNameResolver
- RequestLogBuilder、ResponseLogBuilder、BackendCallLogBuilder
- ErrorLogBuilder、SystemEventLogBuilder、VersionValidator
- VersionMetadataManager、VersionSyncService、ModelUtils

#### 质量检查

- Checkstyle: ✅ 通过
- SpotBugs: ✅ 通过
- 测试: 971 passed ✅

---

### \[1.7.3] - 2026-04-14

#### 问题修复

* **Playground Chat 流式响应修复**：修复流式响应时 AI 回复消息重复显示问题

  * 问题：流式响应时，AI 回复出现两个一模一样的对话

  * 原因：`MessageList.vue` 中 `displayMessages` 过滤逻辑不正确

  * 修复：流式响应期间，始终过滤最后一条助手消息，由额外的 `MessageBubble` 组件显示流式内容

#### 改进优化

* **端口配置恢复**：服务器端口恢复为默认 `8080`，与文档保持一致

#### 技术改进

* 更新前端静态资源构建产物

---

### \[1.7.2] - 2026-04-14

#### 新增功能

* **Playground 组件化重构**：大幅重构 Playground 模块，实现组件化拆分

  * Chat 模块：`ChatContainer`、`ChatConfigPanel`、`MessageInput`、`MessageList`

  * Audio 模块：`AudioContainer`、`TtsPanel`、`SttPanel`

  * Image 模块：`ImageContainer`、`ImageGeneratePanel`、`ImageEditPanel`

  * Embedding 模块：`EmbeddingContainer`

  * Rerank 模块：`RerankContainer`

  * Common 组件：`MessageBubble`、`MarkdownRenderer`、`CodeBlock`、`ModelSelector`、`ServiceLayout`、`LoadingIndicator`

* **新增 Composables**：

  * `useChatSession`：聊天会话管理（localStorage 持久化）

  * `useMarkdown`：Markdown 渲染处理

  * `useStreaming`：SSE 流式响应处理

#### 改进优化

* **健康检查 SSE 控制器优化**：优化 `HealthStatusSseController` 实现逻辑

* **实例管理功能扩展**：新增字段支持，扩展 `ServiceInstanceDTO` 和实体类

* **Adapter 基类调整**：统一各适配器基类处理逻辑

* **前端路由和布局优化**：优化路由配置和 Layout 组件

#### 新增文件

* `frontend/src/views/playground/components/` - 18 个组件文件

* `frontend/src/views/playground/composables/` - 4 个 composable 文件

* `src/main/resources/db/migration/V3__add_adapter_headers_fields.sql`

---

### \[1.7.1] - 2026-04-13

#### 问题修复

* **链路追踪修复**：

  * 修复 `TracingWebFilter` 重复创建 `traceId` 问题

  * 修复 `TraceQueryService` 的 `recentTraces` 合并时 `spanCount` 显示错误

  * 修复 `TracingService` 的 `serviceName` 分类，前端页面路由正确识别为 'front'

* **前端路由修复**：修复前端路由路径错误 (`/admin/admin/tracing` -> `/admin/tracing`)

#### 改进优化

* **ControllerTracingInterceptor 优化**：优化子 Span 同步记录逻辑

* **表格布局优化**：表格列宽度使用 `min-width` 实现自适应填充

#### 新增功能

* **TraceDetail 组件**：新增链路追踪详情展示组件

* **Tracing Dashboard 页面**：新增链路追踪仪表板页面

#### 新增文件

* `frontend/src/views/tracing/Dashboard.vue`

* `frontend/src/views/tracing/components/TraceDetail.vue`

* `docs/zh/development/tracing-full-chain-design.md`

---

### \[1.7.0] - 2026-04-10

#### 新增功能

* **安全黑名单管理**：新增安全黑名单管理功能，支持 IP/用户/令牌黑名单

* **审计日志增强**：增强审计日志查询和展示功能，支持高级搜索和统计分析

* **JWT账户状态切换**：实现账户启用/禁用状态切换功能

#### 改进优化

* **JWT账户管理**：修复编辑密码验证问题，优化账户管理界面

* **前端表格优化**：表格列使用自适应宽度（min-width），添加统计卡片和搜索功能

* **配置管理简化**：移除未实现的版本管理功能，简化界面

#### 问题修复

* 修复 JWT 账户编辑时的密码验证问题

* 修复账户管理页面数据展示问题

#### 技术改进

* `CreateJwtAccountRequest` 添加 `enabled` 字段

* `JwtAccountService` 实现 `toggleAccountStatus` 方法

* 新增 `SecurityBlacklistController` 和相关实体类

* 清理未使用的前端代码和类型定义

---

### \[1.6.2] - 2026-04-08

#### 新增功能

* **API Key 批量导入/导出**：支持批量导入导出 API Key

  * 新增导出端点 `GET /api/auth/api-keys/export`

  * 新增导入端点 `POST /api/auth/api-keys/import`

  * 支持 MERGE/REPLACE 两种导入模式

* **API Key 密钥轮换**：支持密钥自动轮换机制

  * 配置 `rotationPeriodDays` 设置轮换周期

  * 新增 `ApiKeyRotationScheduler` 自动执行轮换

* **过期密钥自动清理**：新增 `ApiKeyExpirationScheduler` 自动禁用过期密钥

#### 改进优化

* **创建者信息记录**：API Key 创建时记录 `createdBy` 和 `creatorIpAddress`

* **密钥使用统计持久化**：使用统计数据通过 `saveApiKeysToStore()` 持久化

#### 新增文件

* `ApiKeyBatchExportVO.java`

* `ApiKeyBatchImportRequest.java`

* `ApiKeyBatchImportResult.java`

* `ApiKeyRotationScheduler.java`

* `ApiKeyExpirationScheduler.java`

---

### \[1.6.1] - 2026-04-06

#### 安全修复 (P0)

* **API Key 哈希存储**：API Key 使用 SHA-256 + 盐值哈希存储，替代明文存储

* **管理接口速率限制**：添加速率限制 (30/min, 100/hour, 10 create/hour)

#### 新增功能

* **IP 白名单**：支持 IP 白名单功能 (`allowedIpAddresses`)

* **每日请求限制**：支持每日请求限制功能 (`dailyRequestLimit`)

* **密钥重置接口**：新增密钥重置接口 `/api/auth/api-keys/{keyId}/reset`

#### 改进优化

* **前端强类型**：使用强类型 DTO/VO 替代 Map 数据传递

* **表格布局优化**：优化表格布局和横向滚动支持

#### 新增文件

* `ApiKeyHashUtil.java` - SHA-256 哈希工具类

* `AdminApiRateLimiter.java` - 管理接口速率限制过滤器

* `ApiKeyVO/ApiKeyCreationVO/ApiKeyListVO/ApiKeyCreateRequest/ApiKeyUpdateRequest` - 强类型 DTO

---

### \[1.6.0] - 2026-04-04

#### 破坏性变更

* **移除配置合并功能**：移除 AutoMergeService 和 AutoMergeController

* **移除相关实体类**：移除 MergeResult 等 5 个相关实体类

* **移除前端页面**：移除 ConfigMergeManagement.vue 页面和相关 API

#### 改进优化

* **配置版本管理优化**：简化版本管理界面，保留核心版本切换功能

* **日志配置优化**：优化 logback-spring.xml 配置

* **文档更新**：移除配置合并相关内容

#### 保留功能

* `ConfigMergeService`：配置获取和合并核心功能

* `SecurityConfigMergeService`：安全配置合并服务

---

### \[1.5.7] - 2026-04-02

#### 新增功能

* **JWT 账户初始化**：JWT 账户从 YAML 配置自动初始化到数据库

* **账户管理 API 优化**：使用标准 RouterResponse 响应格式

#### 问题修复

* 修复系统启动时 JWT 账户未初始化到数据库的问题

* 修复账户管理页面无法显示数据的问题

* 修复 API 路径与前端不匹配的问题（`/api/admin/accounts` -> `/api/security/jwt/accounts`）

#### 新增文件

* `JwtAccountProperties.java` - 映射 YAML 账户配置

* `JwtConfig.accounts` 字段 - 支持账户列表配置

---

### \[1.5.6] - 2026-03-30

#### 新增功能

* **实例级别限流器独立存储**：新增 `instance_rate_limit` 表存储实例限流器配置

* **实例级别熔断器独立存储**：新增 `instance_circuit_breaker` 表存储实例熔断器配置

* **独立配置 API**：新增独立的限流器/熔断器配置 API 接口

* **强类型 DTO**：使用强类型 DTO 替代 Map 数据传递

#### API 变更

* `GET/PUT /api/config/instance/{type}/{id}/rate-limit`

* `GET/PUT /api/config/instance/{type}/{id}/circuit-breaker`

#### 新增文件

* `InstanceRateLimitEntity/InstanceCircuitBreakerEntity` - 实体类

* `InstanceRateLimitRepository/InstanceCircuitBreakerRepository` - 仓库

* `InstanceRateLimitDTO/InstanceCircuitBreakerDTO` - DTO 类

#### 改进优化

* `build-and-deploy.sh` 脚本自动清理旧编译文件

---

### \[1.5.2] - 2026-03-20

#### 新增功能

* **JPA 迁移完成**：完成 R2DBC 到 JPA 的激进迁移

* **DTO 结构优化**：所有核心功能恢复并优化为 DTO 结构

#### 问题修复

* 修复 JPA 迁移过程中的编译错误

* 修复服务配置功能恢复

---

### \[1.4.6] - 2026-03-10

#### 问题修复

* 修复前端独立配置功能

* 修复前端独立限流器和熔断器配置功能

* 修复数据返回完整性问题

* 修复 `buildInstanceMap` 和 `convertToVO` 方法

---

### \[1.4.4] - 2026-03-31

#### 问题修复

* 修复前端实例管理页面数据格式问题

* 优化数据展示逻辑

---

### \[1.4.3] - 2026-03-25

#### 问题修复

* 修复服务类型验证和异常处理逻辑

* 改进错误提示信息

---

### \[1.4.2] - 2026-03-25

#### 新增功能

* **Adapter 重构计划**：创建适配器重构计划文档，为后续架构优化做准备

---

### \[1.4.1] - 2026-03-24

#### 新增功能

* **值对象模式**：引入 InstanceId 值对象，提升代码类型安全性

---

### \[1.4.0] - 2026-03-24

#### 问题修复

* 优雅修复 ConfigMergeService 阻塞调用警告

* 优化响应式编程模型

---

### \[1.2.5] - 2025-11-26

#### 改进优化

* 合并远程分支更新

* 代码同步和稳定性改进

---

### \[1.1.2] - 2025-10-30

#### 改进优化

* 合并远程分支更新

* 代码稳定性改进

---

### \[1.1.1] - 2025-10-28

#### 改进优化

* **前端路由优化**：改进路由和认证流程

* 代码重构和清理

---

### \[1.1.0] - 2025-10-28

#### 改进优化

* 合并远程分支更新

* 功能稳定性改进

---

### \[1.0.0] - 2025-10-16

#### 新增功能

* **首个正式版本**：JAiRouter 项目首个正式发布版本

* 基础网关功能实现

* 核心适配器支持

---

### \[0.9.2] - 2025-09-30

#### 新增功能

* **ApiKey 模型统一**：合并 ApiKeyInfo 与 ApiKeyProperties 为统一 ApiKey 模型

---

### \[0.9.1] - 2025-09-12

#### 问题修复

* 修复合并错误

* 代码稳定性改进

---

### \[0.9.0] - 2025-09-10

#### 新增功能

* **Web Console 架构**：添加 Web Console 架构设计文档

* 前端管理控制台规划

---

### \[0.8.2] - 2025-09-05

#### 改进优化

* 合并远程分支更新

* 代码同步

---

### \[0.8.1] - 2025-09-03

#### 改进优化

* 更新项目版本号

* 版本管理规范化

---

### \[0.7.3] - 2025-08-27

#### 新增功能

* **JWT 认证**：实现 JWT 认证和用户管理功能

* 安全模块基础功能

---

### \[0.7.2] - 2025-08-27

#### 新增功能

* **分布式追踪文档**：添加分布式追踪系统文档

---

### \[0.7.1] - 2025-08-27

#### 新增功能

* **文档优化**：集成谷歌广告并优化文档样式

---

### \[0.7.0] - 2025-08-22

#### 新增功能

* **慢查询告警**：添加慢查询告警功能

* 监控模块增强

---

### \[0.6.1] - 2025-08-19

#### 新增功能

* **国际化支持**：添加国际化和代码压缩支持

* 文档系统增强

---

### \[0.6.0] - 2025-08-18

#### 新增功能

* **安全认证**：实现 API Key 和 JWT 认证功能

* 安全模块核心功能

---

### \[0.5.0] - 2025-08-18

#### 新增功能

* **文档管理**：重构文档管理流程并提供统一管理脚本

* 文档系统重构

---

### \[0.4.0] - 2025-08-15

#### 新增功能

* **Prometheus 告警规则**：添加 Prometheus 告警规则指南和配置

* 新增 ALERT\_RULES\_GUIDE.md 文件

* 添加 alertmanager.yml 配置

* 创建 docker-compose-monitoring.yml 监控栈配置

- **安全模块**：完整的企业级安全功能，包括API Key认证、JWT令牌支持和双向数据脱敏

- **多租户支持**：租户隔离、资源配额和基于租户的配置管理

- **认证鉴权**：API Key认证机制、JWT Token支持、OAuth 2.0集成和基于角色的访问控制(RBAC)

- **数据保护**：请求/响应数据脱敏、敏感信息加密存储和安全审计日志

- **H2数据库支持**：H2嵌入式数据库作为默认存储，支持配置数据、安全审计、API密钥和JWT账户的自动迁移

- **监控集成**：完整的Prometheus + Grafana监控栈，支持业务指标和基础设施指标收集

- **分布式追踪**：端到端分布式追踪，集成Jaeger/Zipkin实现完整的请求生命周期追踪

- 完善的文档体系和用户指南

- 多语言文档支持（中文/英文）

- 增强的监控和告警功能

- 更多的适配器支持

#### 改进优化

* **Spring Security集成**：与Spring Security框架完全集成，实现强大的认证和授权功能

* **缓存层优化**：Redis缓存优化以提升性能

* **数据库支持**：新增对PostgreSQL和MySQL数据库的支持

* **H2存储性能**：相比文件存储，配置和安全数据操作性能提升5-20倍

* **Docker构建优化**：为中国用户优化的Docker构建，使用阿里云Maven镜像，依赖下载速度提升5-10倍

* 性能优化和内存管理改进

* 更好的错误处理和日志记录

* 配置验证和用户体验提升

#### 问题修复

* 修复已知的内存泄漏问题

* 解决并发场景下的竞态条件

* 改进配置热更新的稳定性

* 安全扫描和漏洞修复

* 修复容器环境下的配置文件路径问题

* 解决Docker容器中的DNS解析问题

---

### \[0.3.2] - 2025-08-20

#### 新增功能

* **监控集成**: 完整的 Prometheus + Grafana 监控栈

* **性能指标**: 新增业务指标和基础设施指标收集

* **告警规则**: 预配置的告警规则和通知机制

* **监控仪表板**: 专业的 Grafana 仪表板模板

#### 改进优化

* **指标优化**: 优化指标收集性能，减少对主业务的影响

* **内存管理**: 改进指标数据的内存使用和清理机制

* **配置简化**: 简化监控相关的配置参数

#### 问题修复

* 修复监控指标在高并发下的数据不准确问题

* 解决长时间运行后的内存泄漏问题

* 修复 Prometheus 指标格式兼容性问题

#### 技术债务

* 重构监控模块的代码结构

* 改进单元测试覆盖率

* 优化构建和部署流程

---

### \[0.3.1] - 2025-08-15

#### 新增功能

* **中国加速构建**: 专门为中国用户优化的 Docker 构建

* **阿里云镜像**: 使用阿里云 Maven 镜像加速依赖下载

* **构建脚本**: 新增 `docker-build-china.sh` 构建脚本

* **Maven Profile**: 新增 `china` profile 支持

#### 改进优化

* **构建速度**: 中国用户构建速度提升 5-10 倍

* **网络优化**: 优化网络连接和超时配置

* **文档完善**: 添加中国用户专用的构建指南

#### 问题修复

* 修复在中国网络环境下的依赖下载超时问题

* 解决 Maven 仓库连接不稳定的问题

* 修复 Docker 构建过程中的网络错误

---

### \[0.3.0] - 2025-08-14

#### 新增功能

* **Docker 容器化**: 完整的 Docker 部署支持

* **多环境部署**: 支持开发、测试、生产环境配置

* **Docker Compose**: 提供完整的容器编排配置

* **健康检查**: 容器级别的健康检查机制

* **监控集成**: 基础的监控指标暴露

#### 改进优化

* **镜像优化**: 多阶段构建，生产镜像约 200MB

* **安全加固**: 非 root 用户运行，最小权限原则

* **性能调优**: 容器环境下的 JVM 参数优化

* **日志管理**: 容器化环境的日志收集和轮转

#### 问题修复

* 修复容器环境下的配置文件路径问题

* 解决容器重启后配置丢失的问题

* 修复网络连接在容器间的通信问题

#### 破坏性变更

* 默认配置文件路径从 `./config` 改为 `/app/config`

* 环境变量命名规范调整

---

### \[0.2.1] - 2025-08--12

#### 新增功能

* **定时清理任务**: 自动清理不活跃的限流器，防止内存泄漏

* **内存优化**: 改进内存使用模式，减少 GC 压力

* **客户端 IP 限流增强**: 更精确的客户端 IP 识别和限流

* **配置文件自动合并**: 支持多版本配置文件的智能合并

#### 改进优化

* **性能提升**: 限流器性能优化，减少锁竞争

* **监控增强**: 新增内存使用和清理任务的监控指标

* **日志优化**: 改进日志格式和性能

* **错误处理**: 更好的异常处理和错误恢复机制

#### 问题修复

* 修复长时间运行后的内存泄漏问题

* 解决高并发场景下的限流器竞态条件

* 修复配置热更新时的线程安全问题

* 解决客户端 IP 获取在代理环境下的问题

#### 技术改进

* 重构限流器清理机制

* 改进单元测试覆盖率到 85%

* 优化代码质量检查规则

---

### \[0.2.0] - 2025-08-11

#### 新增功能

* **限流机制**: 支持 Token Bucket、Leaky Bucket、Sliding Window、Warm Up 四种限流算法

* **熔断器**: 实现熔断器模式，支持失败阈值、恢复检测、降级策略

* **降级策略**: 支持默认响应和缓存降级

* **配置持久化**: 支持内存存储和文件存储两种后端

* **动态配置更新**: 运行时更新服务实例、权重、限流、熔断等配置

#### 改进优化

* **性能优化**: 响应式编程模型，支持高并发处理

* **配置管理**: 配置文件自动合并和版本管理

* **错误处理**: 完善的异常处理和错误恢复机制

* **监控指标**: 新增限流、熔断相关的监控指标

#### 问题修复

* 修复负载均衡器在实例变更时的线程安全问题

* 解决配置更新时的数据一致性问题

* 修复高并发场景下的内存泄漏问题

#### API 变更

* 新增动态配置管理 API (`/api/config/instance/*`)

* 新增配置版本管理 API (`/api/config/versions/*`)

* 扩展健康检查 API，包含更多状态信息

---

### \[0.1.0] - 2025-08-04

#### 新增功能

* **基础网关**: 统一 `/v1/*` API 网关，支持 OpenAI 兼容格式

* **服务类型支持**: Chat、Embedding、Rerank、TTS、STT、Image Generation、Image Editing

* **适配器模式**: 支持 GPUStack、Ollama、VLLM、Xinference、LocalAI、OpenAI 适配器

* **负载均衡**: 实现 Random、Round Robin、Least Connections、IP Hash 四种策略

* **健康检查**: 每服务独立状态接口，自动剔除不可用实例

* **配置管理**: 基于 YAML 的静态配置支持

#### 技术特性

* **Spring Boot 3.5.x**: 基于最新的 Spring Boot 框架

* **响应式编程**: 使用 Spring WebFlux 和 Reactor Core

* **代码质量**: 集成 Checkstyle、SpotBugs、JaCoCo 代码质量工具

* **API 文档**: 使用 SpringDoc OpenAPI 自动生成 API 文档

* **单元测试**: 包含负载均衡、健康检查等核心功能的单元测试

#### 项目结构

* 建立清晰的模块化架构

* 定义统一的编码规范和最佳实践

* 建立完整的构建和测试流程

---

## 升级指南

### 从 0.3.1 升级到 0.3.2

#### 配置变更

```yaml
# 新增监控配置
monitoring:
  metrics:
    enabled: true
    categories:
      - system
      - business
      - infrastructure
```

#### 部署变更

* 新增 Prometheus 和 Grafana 容器

* 更新 `docker-compose.yml` 配置

* 导入新的 Grafana 仪表板

#### 注意事项

* 监控功能默认启用，可能会增加少量性能开销

* 新增的监控端点需要相应的网络配置

### 从 0.2.1 升级到 0.3.0

#### 破坏性变更

* 配置文件路径变更：`./config` → `/app/config`

* 环境变量命名调整

#### 迁移步骤

1. 更新配置文件路径
2. 调整环境变量名称
3. 更新部署脚本和容器配置

### 从 0.1.0 升级到 0.2.0

#### 新增依赖

* 无需额外依赖，所有功能已内置

#### 配置扩展

```yaml
# 新增限流配置
model:
  services:
    chat:
      rate-limit:
        type: token-bucket
        capacity: 100
        refill-rate: 10

# 新增熔断配置
      circuit-breaker:
        failure-threshold: 5
        recovery-timeout: 30s
        success-threshold: 3
```

## 已知问题

### 当前版本 (0.3.2)

* 在极高并发场景下（>10k RPS），监控指标可能出现轻微延迟

* Docker 容器在某些网络环境下可能出现 DNS 解析缓慢

### 历史问题

* ~~0.3.1: 中国网络环境下构建超时~~ (已修复)

* ~~0.2.1: 长时间运行后内存泄漏~~ (已修复)

* ~~0.2.0: 高并发下配置更新竞态条件~~ (已修复)

## 贡献者

感谢所有为 JAiRouter 项目做出贡献的开发者：

* **核心团队**: 负责架构设计和核心功能开发

* **社区贡献者**: 提供功能建议、问题报告和代码贡献

* **文档团队**: 完善项目文档和用户指南

* **测试团队**: 进行功能测试和性能验证

## 反馈和建议

如果您在使用过程中遇到问题或有改进建议，欢迎通过以下方式反馈：

* **GitHub Issues**: [提交问题报告](https://github.com/Lincoln-cn/JAiRouter/issues)

* **GitHub Discussions**: [参与讨论](https://github.com/Lincoln-cn/JAiRouter/discussions)

* **邮件联系**: <jairouter@example.com>

我们重视每一个反馈，并会及时响应和处理。
