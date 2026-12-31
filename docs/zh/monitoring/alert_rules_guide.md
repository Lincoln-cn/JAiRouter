# JAiRouter告警规则指南

<!-- 版本信息 -->
> **文档版本**: 1.0.3  
> **最后更新**: 2026-09-15  
> **Git 提交**: 61384b4a  
> **作者**: Lincoln
<!-- /版本信息 -->

## 概述

本文档详细介绍了JAiRouter项目的Prometheus告警规则配置，包括告警类型、触发条件、处理建议等。

## 告警规则分类

### 1. 基础服务告警 (jairouter.basic)

#### JAiRouterServiceDown
- **描述**: JAiRouter服务不可用
- **触发条件**: `up{job="jairouter"} == 0`
- **持续时间**: 1分钟
- **严重级别**: Critical
- **处理建议**:
  1. 检查JAiRouter服务进程状态
  2. 查看应用启动日志
  3. 验证端口占用情况
  4. 检查系统资源是否充足

#### JAiRouterHighErrorRate
- **描述**: JAiRouter错误率过高
- **触发条件**: 4xx/5xx错误率超过10%
- **持续时间**: 2分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查应用错误日志
  2. 验证后端服务状态
  3. 检查网络连接
  4. 分析错误类型分布

#### JAiRouterCriticalErrorRate
- **描述**: JAiRouter严重错误率过高
- **触发条件**: 5xx错误率超过5%
- **持续时间**: 1分钟
- **严重级别**: Critical
- **处理建议**:
  1. 立即检查服务器状态
  2. 查看应用异常日志
  3. 检查数据库连接
  4. 验证依赖服务可用性

### 2. 性能告警 (jairouter.performance)

#### JAiRouterHighLatency
- **描述**: JAiRouter响应时间过高
- **触发条件**: 5分钟窗口平均响应时间超过2秒（由 `_sum`/`_count` 计算，非 P95）
- **持续时间**: 3分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查系统资源使用情况
  2. 分析慢查询和性能瓶颈
  3. 验证后端服务响应时间
  4. 检查网络延迟

#### JAiRouterCriticalLatency
- **描述**: JAiRouter响应时间严重过高
- **触发条件**: 5分钟窗口平均响应时间超过5秒（由 `_sum`/`_count` 计算，非 P95）
- **持续时间**: 1分钟
- **严重级别**: Critical
- **处理建议**:
  1. 立即检查系统负载
  2. 分析性能瓶颈
  3. 考虑临时限流
  4. 检查是否需要扩容

#### JAiRouterLowRequestVolume
- **描述**: JAiRouter请求量异常低
- **触发条件**: 请求率低于0.1 req/s
- **持续时间**: 5分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查客户端连接状态
  2. 验证负载均衡器配置
  3. 检查网络路由
  4. 确认是否为正常业务低峰

#### JAiRouterSlowQueriesDetected
- **描述**: JAiRouter检测到慢查询
- **触发条件**: 5分钟内慢查询数量超过5个
- **持续时间**: 1分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查慢查询日志
  2. 分析慢查询原因
  3. 优化相关查询或操作
  4. 考虑增加索引或缓存

#### JAiRouterHighSlowQueryRate
- **描述**: JAiRouter慢查询率过高
- **触发条件**: 慢查询速率超过1个/秒
- **持续时间**: 2分钟
- **严重级别**: Critical
- **处理建议**:
  1. 立即分析系统性能瓶颈
  2. 检查数据库连接和查询
  3. 评估是否需要扩容资源
  4. 考虑临时限流措施

### 3. 后端服务告警 (jairouter.backend)

#### JAiRouterBackendDown
- **描述**: JAiRouter后端服务不可用
- **触发条件**: `jairouter_backend_health == 0`
- **持续时间**: 1分钟
- **严重级别**: Critical
- **处理建议**:
  1. 检查后端服务状态
  2. 验证网络连接
  3. 检查服务配置
  4. 查看健康检查日志

#### JAiRouterBackendHighLatency
- **描述**: JAiRouter后端服务响应慢
- **触发条件**: 后端5分钟窗口平均响应时间超过3秒（由 `_sum`/`_count` 计算，非 P95）
- **持续时间**: 2分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查后端服务性能
  2. 分析网络延迟
  3. 验证后端资源使用
  4. 考虑调整超时配置

#### JAiRouterBackendHighErrorRate
- **描述**: JAiRouter后端服务错误率高
- **触发条件**: 后端错误率超过15%
- **持续时间**: 2分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查后端服务日志
  2. 验证API兼容性
  3. 检查认证配置
  4. 分析错误类型

### 4. 基础设施告警 (jairouter.infrastructure)

#### JAiRouterCircuitBreakerOpen
- **描述**: JAiRouter熔断器开启
- **触发条件**: `jairouter_circuit_breaker_state >= 1`（状态 1=OPEN、2=HALF_OPEN 均会触发）
- **持续时间**: 30秒
- **严重级别**: Warning
- **处理建议**:
  1. 检查下游服务状态
  2. 分析失败率原因
  3. 验证熔断器配置
  4. 考虑手动恢复

#### JAiRouterRateLimitTriggered
- **描述**: JAiRouter限流器频繁触发
- **触发条件**: 限流拒绝率超过10 req/s
- **持续时间**: 1分钟
- **严重级别**: Warning
- **处理建议**:
  1. 分析请求来源
  2. 检查限流配置
  3. 评估是否需要调整阈值
  4. 考虑增加容量

#### JAiRouterLoadBalancerImbalance
- **描述**: JAiRouter负载均衡不均匀
- **触发条件**: 实例间请求量差异超过50%
- **持续时间**: 5分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查负载均衡策略
  2. 验证实例健康状态
  3. 分析实例性能差异
  4. 考虑调整权重配置

### 5. 资源告警 (jairouter.resources)

#### JAiRouterHighMemoryUsage
- **描述**: JAiRouter内存使用率高
- **触发条件**: JVM堆内存使用率超过80%
- **持续时间**: 2分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查内存泄漏
  2. 分析GC日志
  3. 考虑调整JVM参数
  4. 评估是否需要扩容

#### JAiRouterCriticalMemoryUsage
- **描述**: JAiRouter内存使用率严重过高
- **触发条件**: JVM堆内存使用率超过90%
- **持续时间**: 1分钟
- **严重级别**: Critical
- **处理建议**:
  1. 立即检查内存使用
  2. 考虑重启服务
  3. 增加内存配置
  4. 分析内存泄漏原因

#### JAiRouterHighGCRate
- **描述**: JAiRouter GC频率过高
- **触发条件**: GC频率超过0.2次/秒
- **持续时间**: 3分钟
- **严重级别**: Warning
- **处理建议**:
  1. 分析GC日志
  2. 优化JVM参数
  3. 检查内存分配模式
  4. 考虑调整堆大小

#### JAiRouterHighThreadCount
- **描述**: JAiRouter线程数过多
- **触发条件**: 当前线程数超过200
- **持续时间**: 2分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查线程池配置
  2. 分析线程堆栈
  3. 查找线程泄漏
  4. 优化并发处理

### 6. 业务指标告警 (jairouter.business)

#### JAiRouterModelCallFailureRate
- **描述**: JAiRouter模型调用失败率高
- **触发条件**: 模型调用失败率超过20%
- **持续时间**: 2分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查AI模型服务状态
  2. 验证API密钥和配置
  3. 分析失败原因
  4. 检查网络连接

#### JAiRouterLargeRequestSize
- **描述**: JAiRouter请求大小异常
- **触发条件**: 5分钟窗口平均请求大小超过1MB（由 `_sum`/`_count` 计算，非 P95）
- **持续时间**: 3分钟
- **严重级别**: Warning
- **处理建议**:
  1. 分析请求内容
  2. 检查客户端行为
  3. 考虑添加大小限制
  4. 优化数据传输

#### JAiRouterLargeResponseSize
- **描述**: JAiRouter响应大小异常
- **触发条件**: 5分钟窗口平均响应大小超过5MB（由 `_sum`/`_count` 计算，非 P95）
- **持续时间**: 3分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查响应内容
  2. 优化数据格式
  3. 考虑分页处理
  4. 检查是否有数据泄漏

#### JAiRouterHighConcurrentConnections
- **描述**: JAiRouter并发连接数过高
- **触发条件**: `jairouter_sse_active_connections > 100`（SSE 活跃连接数超过100）
- **持续时间**: 2分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查各端点的 SSE 活跃连接数
  2. 确认客户端连接正常释放、无连接泄漏
  3. 评估服务端连接与线程资源
  4. 考虑扩容或限制单端点连接数

### 7. 安全告警 (jairouter.security)

#### JAiRouterHighAuthFailureRate
- **描述**: JAiRouter认证失败率高
- **触发条件**: 401错误率超过5%
- **持续时间**: 2分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查认证系统状态
  2. 分析失败原因
  3. 验证密钥配置
  4. 检查是否有暴力破解

#### JAiRouterHighClientErrorRate
- **描述**: JAiRouter客户端错误率高
- **触发条件**: 4xx错误率超过20%
- **持续时间**: 3分钟
- **严重级别**: Warning
- **处理建议**:
  1. 分析客户端请求
  2. 检查API文档一致性
  3. 验证参数校验逻辑
  4. 提供更好的错误信息

### 8. 容量规划告警 (jairouter.capacity)

#### JAiRouterRequestVolumeGrowth
- **描述**: JAiRouter请求量显著增长
- **触发条件**: 相比24小时前增长超过50%
- **持续时间**: 5分钟
- **严重级别**: Info
- **处理建议**:
  1. 分析增长原因
  2. 评估系统容量
  3. 考虑扩容计划
  4. 监控资源使用

#### JAiRouterLowDiskSpace
- **描述**: JAiRouter服务器磁盘空间不足
- **触发条件**: 可用磁盘空间低于20%
- **持续时间**: 5分钟
- **严重级别**: Warning
- **处理建议**:
  1. 清理临时文件
  2. 归档历史日志
  3. 检查磁盘使用
  4. 考虑扩容

#### JAiRouterHighCPUUsage
- **描述**: JAiRouter服务器CPU使用率高
- **触发条件**: CPU使用率超过80%
- **持续时间**: 3分钟
- **严重级别**: Warning
- **处理建议**:
  1. 分析CPU使用情况
  2. 检查进程状态
  3. 优化性能瓶颈
  4. 考虑扩容

### 9. 依赖服务告警 (jairouter.dependencies)

#### JAiRouterLowCacheHitRate
- **描述**: JAiRouter缓存命中率低
- **触发条件**: 缓存命中率低于70%
- **持续时间**: 5分钟
- **严重级别**: Warning
- **处理建议**:
  1. 分析缓存策略
  2. 检查缓存配置
  3. 优化缓存键设计
  4. 考虑预热缓存

### 10. 异常管理告警 (jairouter.exception)

> 以下规则基于 `jairouter.errors.*` 系列计数器（异常管理，v1.9.4 新增）。

#### JAiRouterFrequentErrorCode
- **描述**: JAiRouter错误代码频繁出现
- **触发条件**: `sum(rate(jairouter_errors_by_error_code_total[5m])) by (error_code) > 10`（单个错误代码错误速率超过 10 次/秒）
- **持续时间**: 2分钟
- **严重级别**: Warning
- **处理建议**:
  1. 查看该错误代码的详细日志与上下文
  2. 定位触发该错误代码的模块
  3. 修复根因并观察错误速率下降

#### JAiRouterFatalException
- **描述**: JAiRouter检测到致命错误
- **触发条件**: `jairouter_errors_by_severity_total{severity="FATAL"} > 0`
- **持续时间**: 立即（0分钟）
- **严重级别**: Critical
- **处理建议**:
  1. 立即排查 FATAL 级别错误日志
  2. 评估服务是否受影响并止损
  3. 修复后验证错误不再出现

#### JAiRouterHighSeverityErrorRate
- **描述**: JAiRouter严重错误率过高
- **触发条件**: `sum(rate(jairouter_errors_by_severity_total{severity="ERROR"}[5m])) > 5`（ERROR 级别错误速率超过 5 次/秒）
- **持续时间**: 2分钟
- **严重级别**: Critical
- **处理建议**:
  1. 检查 ERROR 级别错误日志
  2. 分析错误集中出现的模块与错误代码
  3. 修复后验证错误速率回落

#### JAiRouterModuleHighErrorRate
- **描述**: JAiRouter适配器模块错误率高
- **触发条件**: `sum(rate(jairouter_errors_by_module_total{module="adapter"}[5m])) > 20`（适配器模块错误速率超过 20 次/秒）
- **持续时间**: 3分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查适配器模块日志
  2. 验证下游模型服务状态
  3. 分析错误代码分布并修复

#### JAiRouterModelErrorRate
- **描述**: JAiRouter模型调用错误率高
- **触发条件**: `sum(rate(jairouter_errors_by_model_total[5m])) by (model) > 10`（单个模型错误速率超过 10 次/秒）
- **持续时间**: 2分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查该模型的后端服务状态
  2. 验证 API 密钥与模型配置
  3. 分析错误类型并联系模型提供方

#### JAiRouterAuthErrorSpike
- **描述**: JAiRouter认证错误突增
- **触发条件**: `sum(rate(jairouter_errors_by_error_code_total{error_code=~"AUTH_.*"}[5m])) > 50`（AUTH_ 前缀错误速率超过 50 次/秒）
- **持续时间**: 1分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查认证日志与失败来源
  2. 确认是否存在暴力破解或凭据失效
  3. 必要时限流或封禁异常来源

#### JAiRouterDownstreamErrorSpike
- **描述**: JAiRouter下游服务错误突增
- **触发条件**: `sum(rate(jairouter_errors_by_error_code_total{error_code=~"DOWN_.*"}[5m])) > 30`（DOWN_ 前缀错误速率超过 30 次/秒）
- **持续时间**: 2分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查下游模型服务与网络连通性
  2. 查看 DOWN_ 前缀错误代码的分布
  3. 确认下游问题后与提供方或运维协同处理

#### JAiRouterTimeoutErrorRate
- **描述**: JAiRouter超时错误率高
- **触发条件**: `sum(rate(jairouter_errors_by_error_code_total{error_code=~"TIME_.*"}[5m])) > 5`（TIME_ 前缀错误速率超过 5 次/秒）
- **持续时间**: 3分钟
- **严重级别**: Warning
- **处理建议**:
  1. 检查网络与下游服务响应延迟
  2. 评估超时配置是否合理
  3. 排查慢响应实例

#### JAiRouterValidationErrorRate
- **描述**: JAiRouter验证错误率高
- **触发条件**: `sum(rate(jairouter_errors_by_error_code_total{error_code=~"VAL_.*"}[5m])) > 100`（VAL_ 前缀错误速率超过 100 次/秒）
- **持续时间**: 5分钟
- **严重级别**: Info
- **处理建议**:
  1. 检查客户端请求格式与参数
  2. 核对 API 文档与参数校验规则
  3. 如有误判，调整校验逻辑或提示信息

#### JAiRouterSystemErrorDetected
- **描述**: JAiRouter系统错误
- **触发条件**: `sum(rate(jairouter_errors_by_error_code_total{error_code=~"SYS_.*"}[5m])) > 5`（SYS_ 前缀错误速率超过 5 次/秒）
- **持续时间**: 1分钟
- **严重级别**: Critical
- **处理建议**:
  1. 检查系统稳定性与关键依赖
  2. 查看 SYS_ 前缀错误代码的日志
  3. 修复后验证错误速率回落

## 告警处理流程

### 1. 告警接收
- 通过邮件、Slack、钉钉等渠道接收告警通知
- 查看告警详细信息和严重级别
- 确认告警的真实性和紧急程度

### 2. 初步诊断
- 访问Grafana仪表板查看详细指标
- 检查Prometheus告警页面了解相关告警
- 查看应用日志和系统日志

### 3. 问题处理
- 根据告警类型执行相应的处理步骤
- 记录处理过程和结果
- 必要时联系相关团队协助

### 4. 验证恢复
- 确认问题已解决
- 验证相关指标恢复正常
- 等待告警自动解除

### 5. 事后分析
- 分析问题根本原因
- 评估是否需要调整告警规则
- 完善预防措施和处理流程

## 告警规则维护

### 定期检查
- 每月检查告警规则的有效性
- 根据业务变化调整阈值
- 清理过时或无效的告警规则

### 阈值调优
- 基于历史数据分析合理阈值
- 避免过多的误报和漏报
- 考虑业务特点和用户体验

### 文档更新
- 及时更新告警处理文档
- 记录常见问题和解决方案
- 分享最佳实践和经验教训

## 测试和验证

### 语法检查
```bash
# Linux/macOS
./monitoring/prometheus/test-alerts.sh

# Windows
.\monitoring\prometheus\test-alerts.ps1
```

### 完整验证
```bash
# Linux/macOS
./monitoring/prometheus/validate-alerts.sh

# Windows
.\monitoring\prometheus\validate-alerts.ps1
```

### 手动测试
- 模拟故障场景触发告警
- 验证通知渠道是否正常
- 测试告警恢复机制

## 相关链接

- [Prometheus告警规则文档](https://prometheus.io/docs/prometheus/latest/configuration/alerting_rules/)
- [AlertManager配置文档](https://prometheus.io/docs/alerting/latest/configuration/)
- [Grafana仪表板](http://localhost:3001/d/jairouter-system-overview)
- [Prometheus Web界面](http://localhost:9090/alerts)

## 联系方式

如有问题或建议，请联系：
- 运维团队: https://github.com/Lincoln-cn/JAiRouter/issues
- 开发团队: https://github.com/Lincoln-cn/JAiRouter/issues
- JAiRouter团队: https://github.com/Lincoln-cn/JAiRouter/issues
