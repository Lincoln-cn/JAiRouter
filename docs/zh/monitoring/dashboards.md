# Grafana 仪表板使用指南

<!-- 版本信息 -->
> **文档版本**: 1.0.3  
> **最后更新**: 2026-09-15  
> **Git 提交**: 61384b4a  
> **作者**: Lincoln
<!-- /版本信息 -->



本指南详细介绍如何使用 JAiRouter 的 Grafana 仪表板进行系统监控、性能分析和故障诊断。

## 快速开始

### 访问 Grafana

1. **启动监控栈**
   ```bash
   # Windows
   .\scripts\monitoring\setup-monitoring.ps1
   
   # Linux/macOS
   ./scripts/monitoring/setup-monitoring.sh
   ```

2. **访问界面**
   - URL: http://localhost:3001
   - 用户名: admin
   - 密码: admin

3. **验证数据源**
   - 导航到 Configuration → Data Sources
   - 确认 Prometheus 数据源状态为绿色

## 仪表板概览

JAiRouter 提供以下预配置仪表板：

| 仪表板名称 | 用途 | 更新频率 | 适用人群 |
|-----------|------|----------|----------|
| 系统概览 | 整体系统健康状态和性能 | 未设置自动刷新（手动） | 运维人员、管理者 |
| 业务指标 | AI 模型服务使用情况 | 未设置自动刷新（手动） | 业务分析师、产品经理 |
| 基础设施监控 | 负载均衡、限流、熔断状态 | 未设置自动刷新（手动） | 系统工程师、运维人员 |
| 性能分析 | 详细性能指标和趋势分析 | 未设置自动刷新（手动） | 性能工程师、开发人员 |
| 告警概览 | 当前告警状态和历史 | 未设置自动刷新（手动） | 运维人员、值班人员 |
| 异常管理 | 异常事件与错误统计 | 30 秒 | 开发人员、运维人员 |

> 预置的 6 个仪表板中只有异常管理仪表板（`exception-management.json`）配置了 `refresh: 30s`；其余 5 个没有 `refresh` 字段，Grafana 不会自动刷新，可在界面右上角手动选择刷新间隔。
>
> 部分预置面板的查询依赖未发布的 `_bucket` 直方图桶或未注册的指标（系统概览的响应时间分布、业务指标的请求/响应大小分布、基础设施的限流器状态等），会显示 No data；下文对应章节给出基于 `_sum`/`_count` 或实际注册指标的替代查询。
>
> 另外，`exception-management.json` 的部分面板查询 `jairouter_errors_by_severity`、`jairouter_errors_by_error_code`、`jairouter_errors_by_module`、`jairouter_errors_by_model` 等名称（缺少 `_total` 后缀），而实际注册的是 `jairouter_errors_by_severity_total`、`jairouter_errors_by_error_code_total`、`jairouter_errors_by_module_total`、`jairouter_errors_by_model_total` 计数器，这些面板同样会显示 No data；在 Grafana 中为查询补上 `_total` 即可。

## 系统概览仪表板

### 主要面板

预置文件 `monitoring/grafana/dashboards/system-overview.json` 包含以下 5 个面板：

#### 1. 请求总览
- **总请求率**: `sum(rate(jairouter_requests_total[5m]))`
- **2xx 请求率**: `sum(rate(jairouter_requests_total{status=~"2.."}[5m]))`
- **4xx/5xx 请求率**: `sum(rate(jairouter_requests_total{status=~"4..|5.."}[5m]))`

#### 2. 错误率
- **查询**: `sum(rate(jairouter_requests_total{status=~"4..|5.."}[5m])) / sum(rate(jairouter_requests_total[5m]))`

#### 3. 响应时间分布
- 预置面板查询 `histogram_quantile(0.50/0.95/0.99, rate(jairouter_request_duration_seconds_bucket[5m]))`，试图展示 P50/P95/P99
- 但 `jairouter_request_duration_seconds` 只发布 `_sum` 与 `_count`，未开启直方图桶发布，`_bucket` 序列不存在，该面板会显示 No data
- **可靠替代（平均响应时间）**: `sum by (service) (rate(jairouter_request_duration_seconds_sum[5m])) / sum by (service) (rate(jairouter_request_duration_seconds_count[5m]))`

#### 4. 后端服务健康状态
- **查询**: `jairouter_backend_health`（1 健康 / 0 不健康，标签含 `adapter`、`instance`）

#### 5. 活跃连接数
- 预置面板查询 `jairouter_active_connections`，该指标当前没有注册，面板会显示 No data
- **可靠替代**: `sum(jairouter_sse_active_connections)`（SSE 活跃连接数，按 `endpoint` 分组）

> JVM 内存、CPU、GC、线程与类加载面板不在系统概览仪表板中，而在性能分析仪表板的预置文件 `performance-analysis.json` 中（见下文「性能分析仪表板」）。

### 使用技巧

#### 时间范围选择
```
常用时间范围：
- Last 5 minutes: 实时监控
- Last 1 hour: 短期趋势分析
- Last 24 hours: 日常运营分析
- Last 7 days: 周期性分析
```

#### 数据刷新设置
- **自动刷新**: 选择 5s、10s、30s 等间隔
- **手动刷新**: 点击刷新按钮
- **暂停刷新**: 点击暂停按钮冻结当前数据

#### 面板交互
- **缩放**: 在图表上拖拽选择时间范围
- **图例**: 点击图例项隐藏/显示对应数据系列
- **详细信息**: 悬停在数据点上查看具体数值

## 业务指标仪表板

### 核心业务指标

#### 1. 服务类型分布
**查询**: `sum by (service) (rate(jairouter_requests_total[5m]))`

显示各种 AI 服务的使用情况：
- **Chat 服务**: 聊天对话请求统计
- **Embedding 服务**: 向量化请求统计
- **Rerank 服务**: 重排序请求统计
- **其他服务**: TTS、STT、图像生成等

#### 2. 模型调用成功率
**查询**: `sum(rate(jairouter_backend_calls_total{status="success"}[5m])) / sum(rate(jairouter_backend_calls_total[5m])) * 100`

- 显示各个后端适配器（模型调用）的成功率，`status` 取值为 `success` / `failure`
- 按时间趋势显示成功率变化
- 设置告警阈值（通常 < 95% 需要关注）

#### 3. 请求大小分布
**查询（平均请求大小）**: `sum by (service) (rate(jairouter_request_size_bytes_sum[5m])) / sum by (service) (rate(jairouter_request_size_bytes_count[5m]))`

> `jairouter_request_size_bytes` 与 `jairouter_response_size_bytes` 只发布 `_sum` / `_count`，未开启直方图桶发布，因此无法计算 P50/P95/P99；预置 `business-metrics.json` 的请求/响应大小分布面板使用 `_bucket`，会显示 No data。

- 各服务类型的窗口平均请求大小
- 识别平均请求大小异常升高的服务
- 对比不同时间段的趋势

#### 4. 响应时间分析
**查询（平均响应时间）**: `sum by (service) (rate(jairouter_request_duration_seconds_sum[5m])) / sum by (service) (rate(jairouter_request_duration_seconds_count[5m]))`

> `jairouter_request_duration_seconds` 只发布 `_sum` / `_count`，未开启直方图桶发布，无法计算 P95；预置面板中的 `_bucket` 查询会显示 No data。

- 各服务类型的平均响应时间
- 识别性能瓶颈
- 对比不同时间段的性能表现

### 业务洞察面板

#### 使用模式分析
- **峰值时间**: 识别业务高峰期
- **服务偏好**: 分析用户最常使用的服务类型
- **地域分布**: 基于客户端 IP 的地域统计

#### 容量规划
- **增长趋势**: 请求量的长期增长趋势
- **资源需求**: 基于使用模式预测资源需求
- **扩容建议**: 根据历史数据提供扩容建议

## 基础设施监控仪表板

### 负载均衡监控

#### 1. 负载均衡策略分布
**查询**: `sum by (strategy) (jairouter_loadbalancer_selections_total)`

显示不同策略的使用情况：
- **Random**: 随机策略使用次数
- **Round Robin**: 轮询策略使用次数
- **Least Connections**: 最少连接策略使用次数
- **IP Hash**: IP 哈希策略使用次数

#### 2. 后端实例健康状态
**查询**: `jairouter_backend_health`

- 实时显示各后端实例的健康状态
- 健康实例数量统计
- 故障实例告警

#### 3. 请求分发均匀度
**查询**: `sum by (instance) (rate(jairouter_backend_calls_total[5m]))`

> `instance` 标签的取值是「实例名@主机:端口」（例如 `qwen3:4b@10.0.0.1:8000`）。
> 同一模型的多个副本通常共用实例名，只看名字无法区分副本，所以标签里带上了主机。
> 升级到 3.6.1 之后，凡按 `instance` 精确匹配的告警规则需要同步更新。


- 各实例接收请求的分布
- 识别负载不均衡问题
- 评估负载均衡策略效果

### 限流器监控

#### 1. 限流器状态
**查询**: `jairouter_rate_limit_remaining`

- 各服务的剩余可用令牌数（Gauge，标签含 `service`、`scope`、`algorithm`）
- 结合限流事件统计观察拒绝情况
- 预置 `infrastructure.json` 的限流器状态面板仍查询未注册的 `jairouter_rate_limit_tokens`，会显示 No data；请在 Grafana 中改为本查询

#### 2. 限流事件统计
**查询**: `sum by (result) (rate(jairouter_rate_limit_events_total[5m]))`

- 通过的请求数
- 被限流的请求数
- 限流通过率

### 熔断器监控

#### 1. 熔断器状态
**查询**: `jairouter_circuit_breaker_state`

状态说明：
- **CLOSED (0)**: 正常状态
- **OPEN (1)**: 熔断开启状态
- **HALF_OPEN (2)**: 半开状态

#### 2. 熔断事件
**查询**: `sum by (event) (rate(jairouter_circuit_breaker_events_total[5m]))`

- 成功调用
- 失败调用
- 熔断触发
- 熔断恢复

## 性能分析仪表板

### 响应时间分析

#### 1. 响应时间热力图
- 显示响应时间的分布密度
- 识别性能异常时间段
- 对比不同服务的性能表现

> 预置 `performance-analysis.json` 的热力图面板基于 `jairouter_request_duration_seconds_bucket`；该指标未发布直方图桶，面板会显示 No data。请改用基于 `_sum` / `_count` 的平均响应时间趋势。

#### 2. 响应时间趋势
- 长期响应时间趋势分析
- 性能退化检测
- 优化效果验证

### 吞吐量分析

#### 1. 请求吞吐量
**查询**: `sum(rate(jairouter_requests_total[1m]))`

- 每分钟处理的请求数
- 峰值吞吐量记录
- 容量利用率分析

#### 2. 后端调用吞吐量
**查询**: `sum by (adapter) (rate(jairouter_backend_calls_total[1m]))`

- 各适配器的调用频率
- 后端服务负载分析
- 瓶颈识别

### 资源使用分析

#### 1. 内存使用趋势
- JVM 堆内存使用情况
- 内存泄漏检测
- GC 影响分析

#### 2. 连接池监控
- 活跃连接数
- 连接池使用率
- 连接超时统计

## 告警概览仪表板

### 当前告警状态

#### 1. 告警汇总
- 严重告警数量
- 警告告警数量
- 告警趋势图

#### 2. 告警详情表格
显示信息：
- 告警名称
- 触发时间
- 严重程度
- 影响范围
- 处理状态

### 告警历史分析

#### 1. 告警频率统计
- 各类告警的触发频率
- 告警模式识别
- 系统稳定性评估

#### 2. 平均恢复时间 (MTTR)
- 各类告警的平均恢复时间
- 故障处理效率分析
- 运维团队绩效评估

## 自定义仪表板

### 创建自定义面板

#### 1. 添加新面板
1. 点击仪表板右上角的 "Add panel"
2. 选择面板类型（Graph、Stat、Table 等）
3. 配置查询和显示选项
4. 保存面板

#### 2. 常用查询示例

**自定义业务指标**:
```promql
# 各服务的请求速率
sum by (service) (rate(jairouter_requests_total[5m]))

# 特定时间段的错误率
sum(rate(jairouter_requests_total{status=~"4..|5.."}[1h])) / sum(rate(jairouter_requests_total[1h])) * 100

# 各适配器后端服务平均响应时间对比（指标未发布直方图桶，只能计算均值）
sum by (adapter) (rate(jairouter_backend_call_duration_seconds_sum[5m])) / sum by (adapter) (rate(jairouter_backend_call_duration_seconds_count[5m]))
```

### 仪表板模板变量

#### 1. 环境变量
```
名称: environment
类型: Query
查询: label_values(jairouter_requests_total, environment)
```

#### 2. 服务类型变量
```
名称: service
类型: Query
查询: label_values(jairouter_requests_total, service)
```

#### 3. 时间范围变量
```
名称: time_range
类型: Interval
选项: 1m,5m,15m,1h,6h,24h
```

### 面板配置最佳实践

#### 1. 颜色配置
- 使用一致的颜色方案
- 绿色表示正常状态
- 红色表示错误或告警
- 黄色表示警告状态

#### 2. 阈值设置
- 设置合理的告警阈值
- 使用渐变色显示不同严重程度
- 配置阈值线便于快速识别

#### 3. 单位和格式
- 时间使用 seconds、milliseconds
- 大小使用 bytes、KB、MB
- 百分比使用 percent (0-100)
- 速率使用 ops/sec、req/sec

## 仪表板管理

### 导入和导出

#### 导出仪表板
1. 打开要导出的仪表板
2. 点击设置图标 → Export
3. 选择导出格式（JSON）
4. 保存文件

#### 导入仪表板
1. 点击 "+" → Import
2. 上传 JSON 文件或输入仪表板 ID
3. 选择数据源
4. 点击 Import

### 权限管理

#### 设置仪表板权限
1. 打开仪表板设置
2. 选择 Permissions 标签
3. 添加用户或团队权限
4. 设置权限级别（View、Edit、Admin）

### 版本控制

#### 仪表板版本管理
- Grafana 自动保存仪表板版本
- 可以查看历史版本和变更
- 支持版本回滚功能

## 故障排查

### 常见问题

#### 1. 仪表板显示 "No data"
**解决方案**:
1. 检查 Prometheus 数据源连接
2. 验证查询语法
3. 确认时间范围设置
4. 检查 JAiRouter 指标收集是否正常

#### 2. 图表加载缓慢
**解决方案**:
1. 减少查询时间范围
2. 简化查询表达式
3. 增加刷新间隔
4. 使用 recording rules

#### 3. 告警不触发
**解决方案**:
1. 检查告警规则配置
2. 验证阈值设置
3. 确认 Alertmanager 配置
4. 检查通知渠道设置

### 性能优化

#### 1. 查询优化
- 使用适当的时间范围
- 避免过于复杂的查询
- 使用 recording rules 预计算常用指标

#### 2. 仪表板优化
- 限制面板数量（建议 < 20 个）
- 使用合理的刷新间隔
- 避免高基数标签

## 最佳实践

### 监控策略

#### 1. 分层监控
- **L1**: 系统级监控（可用性、性能）
- **L2**: 业务级监控（功能、用户体验）
- **L3**: 基础设施监控（资源、组件状态）

#### 2. 仪表板组织
- 使用文件夹组织仪表板
- 按角色和用途分类
- 定期清理无用仪表板

### 团队协作

#### 1. 知识共享
- 为仪表板添加描述和文档
- 创建操作手册和故障处理流程
- 定期进行监控培训

#### 2. 标准化
- 使用统一的命名规范
- 保持一致的颜色和样式
- 建立仪表板模板

## 下一步

掌握仪表板使用后，您可以：

1. [配置告警规则](alerts.md)
2. [了解详细指标](metrics.md)
3. [进行故障排查](troubleshooting.md)
4. [优化监控性能](performance.md)

---

**提示**: 建议定期备份重要的仪表板配置，并建立仪表板变更的审核流程。
