# 故障排查

<!-- 版本信息 -->
> **文档版本**: 1.0.3  
> **最后更新**: 2026-09-15  
> **Git 提交**: 61384b4a  
> **作者**: Lincoln
<!-- /版本信息 -->



本节提供了 JAiRouter 常见问题的解决方案和故障排查指南，帮助用户快速定位和解决系统运行中遇到的各种问题。

## 故障排查概述

当 JAiRouter 出现问题时，建议按照以下系统化的方法进行排查：

### 排查流程
1. **快速诊断** - 检查服务基本状态和连通性
2. **日志分析** - 查看应用日志和错误信息
3. **性能监控** - 分析系统资源使用和性能指标
4. **配置验证** - 检查配置文件和参数设置
5. **深入调试** - 使用专业工具进行详细分析

### 诊断工具
- **健康检查端点**: `/actuator/health`
🔑 **这些运维端点需要管理员凭据**：下列 `/actuator/**` 调用走**正常认证链** —— 只有 `/actuator/health`（含
> `liveness` / `readiness` 子路径）和 `/actuator/info` 允许匿名（供 k8s 探针与就绪检查）。
> `/actuator/prometheus` **默认不匿名**：它和其他未豁免的 `/actuator/**` 一样需要 ADMIN 角色；只有显式设置
> `jairouter.security.prometheus-public=true` 才允许匿名（供 Prometheus 直接抓取）。
> **不带凭据会得到 `401 AUTH_MISSING`。**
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

- **监控指标端点**: `/actuator/metrics` —— 基础配置已暴露，需 ADMIN 角色；`prod` profile 默认**不含** `metrics`，需显式加入 `management.endpoints.web.exposure.include`
- **配置信息端点**: `/actuator/configprops` —— **默认不暴露**。基础配置的 `management.endpoints.web.exposure.include` 是
  `health,info,metrics,prometheus`；`dev` profile 是 `*`；`prod` profile 是 `health,info,prometheus,threaddump`
  （不含 `metrics`、`configprops`、`env`、`loggers`）。需显式加入 `include` 并携带 ADMIN 凭据
- **日志文件**: `logs/jairouter-all.log`（主日志）、`logs/jairouter-error.log`（仅 ERROR）、`logs/jairouter-structured.log`
  （`logback-spring.xml` 的 `STRUCTURED_FILE` appender，`PatternLayout` 的 `%msg%n`，仅消息正文、**不是 JSON**）。
  JSON 结构化事件流由 `TracingLogbackAppender` 写到标准输出（`dev`/`test`/`json-logs` profile），不写上述 structured 文件；见 `logback-spring.xml`

## 问题分类

### 按严重程度分类
- **严重问题** - 服务完全不可用，影响所有用户
- **重要问题** - 部分功能异常，影响部分用户
- **一般问题** - 性能下降或偶发异常
- **轻微问题** - 日志警告或配置建议

### 按问题类型分类
- **启动问题** - 应用启动失败或异常退出
- **连接问题** - 后端服务连接失败或超时
- **性能问题** - 响应慢、资源占用高或吞吐量低
- **配置问题** - 配置错误、不生效或冲突
- **功能问题** - 负载均衡、限流、熔断等功能异常

## 故障排查指南

### [常见问题](common-issues.md)
收集了使用过程中最常遇到的问题及其解决方案，包括：
- 启动失败和配置错误
- 连接超时和网络问题
- 内存泄漏和性能下降
- 负载均衡和限流配置问题

### [性能问题排查](performance.md)
专门针对性能相关问题的诊断和优化指南：
- 响应时间过长的分析和优化
- 吞吐量不足的原因和解决方案
- 内存和 CPU 使用过高的处理
- JVM 调优和系统优化策略

### [调试指南](debugging.md)
提供详细的调试技巧和工具使用方法：
- 开发和生产环境的调试配置
- 日志分析和网络调试技巧
- JVM 内存和线程调试方法
- 响应式编程的调试策略

## 快速诊断检查清单

### 基础检查
- [ ] 服务是否正常启动 (`curl http://localhost:8080/actuator/health`)
- [ ] 端口是否正常监听（Windows：`netstat -ano | findstr :8080`；Linux：`ss -tlnp | grep :8080`）
- [ ] 配置文件格式是否正确
- [ ] Java 版本是否符合要求 (Java 17+)

### 连接检查
- [ ] 后端服务是否可达
- [ ] 网络防火墙是否阻止连接
- [ ] DNS 解析是否正常
- [ ] SSL 证书是否有效

### 性能检查
- [ ] CPU 使用率是否正常 (< 80%)
- [ ] 内存使用率是否正常 (< 85%)
- [ ] 响应时间是否在预期范围内
- [ ] 错误率是否在可接受范围内 (< 1%)

### 配置检查
- [ ] 服务实例配置是否正确
- [ ] 负载均衡策略是否合适
- [ ] 限流参数是否合理
- [ ] 熔断阈值是否适当

## 监控和告警

### 关键监控指标

以下 `/actuator/metrics` 示例要求该端点已暴露（基础配置可用；`prod` 默认不含 `metrics`，需先把它加入 `management.endpoints.web.exposure.include`）且携带 ADMIN JWT；`$TOKEN` 的取法见上文“诊断工具”。

```bash
# 服务健康状态（匿名）
curl http://localhost:8080/actuator/health

# 请求统计（需要 ADMIN）
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jairouter_requests_total

# 响应时间
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jairouter_request_duration_seconds

# JVM 内存使用
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jvm.memory.used

# 系统 CPU 使用率
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/system.cpu.usage
```

### 告警阈值建议
- **响应时间**: P95 > 5s 告警，P95 > 10s 严重告警
- **错误率**: > 1% 告警，> 5% 严重告警
- **CPU 使用率**: > 80% 告警，> 90% 严重告警
- **内存使用率**: > 85% 告警，> 95% 严重告警

## 故障处理流程

### 1. 问题报告
- 收集详细的错误信息和环境描述
- 记录问题发生的时间和频率
- 保存相关的日志和配置文件

### 2. 初步诊断
- 使用快速诊断检查清单进行基础检查
- 查看监控指标识别异常模式
- 分析日志文件定位错误原因

### 3. 深入分析
- 根据问题类型选择合适的调试工具
- 进行详细的性能分析或网络诊断
- 必要时启用详细日志记录

### 4. 解决方案实施
- 根据分析结果制定解决方案
- 在测试环境验证修复效果
- 在生产环境谨慎实施修复

### 5. 验证和总结
- 验证问题是否完全解决
- 更新监控和告警策略
- 记录问题和解决方案供后续参考

## 预防措施

### 配置管理
- 使用版本控制管理配置文件
- 建立配置变更审核流程
- 定期备份重要配置数据

### 监控体系
- 建立完善的监控指标体系
- 设置合理的告警阈值
- 定期检查监控系统的有效性

### 容量规划
- 定期评估系统容量需求
- 进行性能压力测试
- 制定扩容和优化计划

### 运维流程
- 建立标准化的运维流程
- 定期进行故障演练
- 持续改进问题处理效率

## 获取帮助

如果按照本指南仍无法解决问题，可以通过以下方式获得帮助：

### 社区支持
- 查看 [GitHub Issues](https://github.com/Lincoln-cn/JAiRouter/issues) 中的已知问题
- 搜索相关的讨论和解决方案
- 参与社区讨论获得建议

### 问题报告
- 使用问题报告模板提交新的 Issue
- 提供详细的环境信息和错误日志
- 包含复现步骤和期望行为描述

### 文档资源
- 查看 [API 参考文档](../api-reference/index.md)
- 阅读 [配置指南](../configuration/index.md)
- 参考 [常见问题解答](../reference/faq.md)

### 专业支持
- 联系项目维护团队
- 寻求专业的技术支持服务
- 参加相关的培训和研讨会

记住，大多数问题都有解决方案，关键是采用系统化的方法进行诊断和处理。
