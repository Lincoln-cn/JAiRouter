# 监控故障排查指南

<!-- 版本信息 -->
> **文档版本**: 1.0.3  
> **最后更新**: 2026-09-15  
> **Git 提交**: 61384b4a  
> **作者**: Lincoln
<!-- /版本信息 -->



本文档提供 JAiRouter 监控系统常见问题的诊断和解决方案，帮助快速定位和修复监控相关问题。

## 快速诊断

### 监控健康检查

仓库中没有专门的健康检查脚本，可使用自带的监控测试脚本，或直接探测应用端点：

```bash
# Windows：自带的监控测试脚本
.\scripts\monitoring\run-monitoring-tests.ps1

# Linux/macOS
./scripts/monitoring/run-monitoring-tests.sh

# 直接探测应用（health 与 info 为匿名端点；prometheus 默认也需要 ADMIN，$TOKEN 获取方式见下文问题 2）
curl http://localhost:8080/actuator/health
curl -o /dev/null -w '%{http_code}\n' -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/prometheus
```

> 仅当显式设置 `jairouter.security.prometheus-public: true` 时，`/actuator/prometheus` 才无需凭据。

### 手动检查步骤

```bash
# 1. 检查 JAiRouter 服务状态
curl http://localhost:8080/actuator/health

# 2. 检查指标端点（默认需要 ADMIN，$TOKEN 获取方式见问题 2）
curl -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/prometheus

# 3. 检查 Prometheus 状态
curl http://localhost:9090/-/healthy

# 4. 检查 Grafana 状态
curl http://localhost:3001/api/health

# 5. 检查 AlertManager 状态
curl http://localhost:9093/-/healthy
```

## 常见问题分类

### 指标收集问题

#### 问题 1: 指标端点无法访问

**症状**:
- 访问 `/actuator/prometheus` 返回 404
- 未带管理员凭据访问时返回 `401`（默认配置需要 `ADMIN` 凭据，见下文问题 2）
- Prometheus targets 页面显示 JAiRouter 为 down 状态

**诊断步骤**:
```bash
# 检查应用状态
curl http://localhost:8080/actuator/health

# 检查端点配置（/actuator 需要 ADMIN 权限，先按问题 2 获取令牌）
curl -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator

# 检查应用日志
docker logs jairouter | grep -i actuator
```

**解决方案**:
```yaml
# application.yml
management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,prometheus
      base-path: /actuator
  endpoint:
    prometheus:
      enabled: true
```

#### 问题 2: 指标数据为空或不完整

**症状**:
- Prometheus 端点返回空数据
- 某些指标缺失

**诊断步骤**:
🔑 **这些运维端点需要管理员凭据**：下列 `/actuator/**` 调用走**正常认证链** —— 默认只有 `/actuator/health`（含
> `liveness` / `readiness` 子路径）与 `/actuator/info` 允许匿名；`/actuator/prometheus` 默认同样需要 ADMIN 角色，
> 只有显式设置 `jairouter.security.prometheus-public: true` 才匿名（`security-base.yml` 默认 `prometheus-public: false`），其余 actuator 端点也都需要 ADMIN 角色。**不带凭据会得到 `401 AUTH_MISSING`。**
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
# 以下 /actuator/** 诊断命令需要 ADMIN（使用上面获取的 $TOKEN）；
# configprops 默认未暴露，需先加入 management.endpoints.web.exposure.include
# （仅 dev 的 "*" 默认可用）
curl -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/configprops | jq '.contexts.application.beans.monitoringProperties'

# 检查指标注册表（需要 ADMIN）
curl -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics

# 检查特定指标（需要 ADMIN）
curl -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jairouter_requests_total
```

**可能原因和解决方案**:

**原因 1: 指标收集被禁用**
```yaml
monitoring:
  enabled: true
  enabled-categories:
    - system
    - business
    - infrastructure
```

**原因 2: 采样率过低**
```yaml
monitoring:
  sampling:
    request-metrics: 1.0
    backend-metrics: 1.0
```

**原因 3: 异步处理队列满**
```yaml
monitoring:
  performance:
    buffer-size: 2000
    batch-size: 500
```

#### 问题 3: 指标数据不准确

**症状**:
- 指标值与实际情况不符
- 指标更新延迟

**诊断步骤**:
```bash
# 需先按「问题 2」获取具备所需权限的 JWT 并导出为 $TOKEN
# 检查时间同步
date
curl -s http://localhost:9090/api/v1/query?query=time() | jq '.data.result[0].value[1]'

# 检查采样配置（/api/monitoring/config 需要认证；GET /api/monitoring/** 需要 monitoring:metrics:read 权限码）
curl -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/api/monitoring/config

# 检查异步处理状态（同样需要认证与 monitoring:metrics:read）
curl -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/api/monitoring/config/snapshot
```

**解决方案**:
```yaml
monitoring:
  # 提高采样率
  sampling:
    request-metrics: 1.0

  # 减少批处理延迟
  performance:
    batch-size: 100
```

### Prometheus 问题

#### 问题 4: Prometheus 无法抓取指标

**症状**:
- Prometheus targets 页面显示错误
- 指标查询返回空结果

**诊断步骤**:
```bash
# 1. 检查 Prometheus 配置
cat monitoring/prometheus/prometheus.yml | grep -A 10 jairouter

# 2. 检查网络连通性
# （默认需要 ADMIN；$TOKEN 获取方式见问题 2）
docker exec prometheus curl -H "X-Jairouter-Token: $TOKEN" http://jairouter:8080/actuator/prometheus

# 3. 检查 Prometheus 日志
docker logs prometheus | grep -i error
```

**解决方案**:

**网络问题**:
```yaml
# docker-compose.monitoring.yml
networks:
  monitoring:
    driver: bridge

services:
  jairouter:
    networks:
      - monitoring
  prometheus:
    networks:
      - monitoring
```

**配置问题**:
```yaml
# prometheus.yml
scrape_configs:
  - job_name: 'jairouter'
    static_configs:
      - targets: ['jairouter:8080']  # 使用服务名而不是 localhost
    metrics_path: '/actuator/prometheus'
    scrape_interval: 10s
    scrape_timeout: 5s
```

> 上面这个抓取配置没有携带认证信息；默认 `jairouter.security.prometheus-public: false` 时 `/actuator/prometheus` 会返回 401。需要让抓取请求携带 `ADMIN` 角色 JWT 的 `X-Jairouter-Token` 请求头（例如经能注入该请求头的反向代理；Prometheus 原生的 `authorization` Bearer 头不被本项目识别，网关 JWT 认证默认只读取 `X-Jairouter-Token` 请求头），或在 JAiRouter 中显式设置 `jairouter.security.prometheus-public: true` 使该端点匿名（仅建议在受控网络内使用）。

#### 问题 5: Prometheus 存储空间不足

**症状**:
- Prometheus 日志显示存储错误
- 查询响应缓慢

**诊断步骤**:
```bash
# 检查存储使用情况
docker exec prometheus df -h /prometheus

# 检查数据保留配置
docker exec prometheus cat /etc/prometheus/prometheus.yml | grep retention
```

**解决方案**:
```yaml
# prometheus.yml 或启动参数
command:
  - '--storage.tsdb.retention.time=15d'
  - '--storage.tsdb.retention.size=5GB'
  - '--storage.tsdb.path=/prometheus'
```

### Grafana 问题

#### 问题 6: Grafana 仪表板显示 "No data"

**症状**:
- 仪表板面板显示 "No data"
- 查询返回空结果

**诊断步骤**:
```bash
# 1. 检查数据源连接（Grafana 默认账号 admin/admin，按实际环境替换）
curl -u admin:admin http://localhost:3001/api/datasources/proxy/1/api/v1/query?query=up

# 2. 检查查询语法
curl "http://localhost:9090/api/v1/query?query=jairouter_requests_total"

# 3. 检查时间范围
# 在 Grafana 中调整时间范围到最近 5 分钟
```

**解决方案**:

**数据源配置**:
```yaml
# monitoring/grafana/provisioning/datasources/datasources.yml
apiVersion: 1

datasources:
  - name: Prometheus
    type: prometheus
    access: proxy
    url: http://prometheus:9090
    isDefault: false
```

**查询优化**:
```promql
# 确保查询语法正确
sum(rate(jairouter_requests_total[5m]))

# 检查标签是否存在
label_values(jairouter_requests_total, service)
```

#### 问题 7: Grafana 仪表板加载缓慢

**症状**:
- 仪表板加载时间过长
- 查询超时

**诊断步骤**:
```bash
# 检查查询复杂度
# 在 Grafana Query Inspector 中查看查询执行时间

# 检查 Prometheus 性能
curl "http://localhost:9090/api/v1/query?query=prometheus_tsdb_head_samples_appended_total"
```

**解决方案**:

**查询优化**:
```promql
# 使用 recording rules 预聚合数据
# rules/jairouter-recording-rules.yml
groups:
  - name: jairouter.recording
    rules:
      - record: jairouter:request_rate_5m
        expr: sum(rate(jairouter_requests_total[5m]))
```

**面板优化**:
- 减少面板数量（< 20 个）
- 增加刷新间隔
- 使用合适的时间范围

### AlertManager 问题

#### 问题 8: 告警未触发

**症状**:
- 满足告警条件但未收到通知
- Prometheus 显示告警但 AlertManager 未收到

**诊断步骤**:
```bash
# 1. 检查告警规则状态
curl http://localhost:9090/api/v1/rules

# 2. 检查 AlertManager 接收状态
curl http://localhost:9093/api/v1/alerts

# 3. 检查告警规则语法
promtool check rules monitoring/prometheus/rules/jairouter-alerts.yml
```

**解决方案**:

**规则配置**:
```yaml
# prometheus.yml
rule_files:
  - "rules/*.yml"

alerting:
  alertmanagers:
    - static_configs:
        - targets:
          - alertmanager:9093
```

**网络连接**:
```bash
# 检查 Prometheus 到 AlertManager 的连接
docker exec prometheus curl http://alertmanager:9093/-/healthy
```

#### 问题 9: 告警通知未发送

**症状**:
- AlertManager 收到告警但未发送通知
- 通知渠道无响应

**诊断步骤**:
```bash
# 检查 AlertManager 配置
amtool config show

# 检查通知历史
curl http://localhost:9093/api/v1/alerts

# 检查静默规则
amtool silence query
```

**解决方案**:

**邮件配置**:
```yaml
# alertmanager.yml
global:
  smtp_smarthost: 'smtp.example.com:587'
  smtp_from: 'alerts@jairouter.com'
  smtp_auth_username: 'alerts@jairouter.com'
  smtp_auth_password: 'your-password'
```

**路由配置**:
```yaml
route:
  group_by: ['alertname']
  group_wait: 10s
  group_interval: 10s
  repeat_interval: 1h
  receiver: 'default'
```

## 性能问题

### 问题 10: 监控影响应用性能

**症状**:
- 应用响应时间增加
- CPU 使用率上升
- 内存使用量增加

**诊断步骤**:
```bash
# 需先按「问题 2」获取 ADMIN JWT 并导出为 $TOKEN
# 检查监控开销
curl -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jvm.gc.pause

# 检查异步处理状态（监控缓冲区没有专用指标，改看执行器线程数）
curl -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jvm.threads.live

# 对比启用/禁用监控的性能差异
```

**解决方案**:

#### 性能优化配置
```yaml
monitoring:
  # 启用异步处理
  performance:
    async-processing: true
    batch-size: 500
    buffer-size: 2000

  # 降低采样率
  sampling:
    request-metrics: 0.1
    backend-metrics: 0.5
    infrastructure-metrics: 0.1
```

### 问题 11: Prometheus 查询性能差

**症状**:
- 查询响应时间长
- Grafana 仪表板加载缓慢

**诊断步骤**:
```bash
# 检查 Prometheus 指标
curl "http://localhost:9090/api/v1/query?query=prometheus_tsdb_head_series"

# 检查查询复杂度
# 在 Prometheus Web UI 中查看查询执行时间
```

**解决方案**:

**优化 Prometheus 配置**:
```yaml
# monitoring/prometheus/prometheus.yml
global:
  scrape_interval: 30s  # 增加抓取间隔
  evaluation_interval: 30s

scrape_configs:
  - job_name: 'jairouter'
    scrape_interval: 15s  # 针对重要服务保持较短间隔
```

**使用 Recording Rules**:
```yaml
# rules/jairouter-recording-rules.yml
groups:
  - name: jairouter.recording
    interval: 30s
    rules:
      - record: jairouter:request_rate_5m
        expr: sum(rate(jairouter_requests_total[5m]))
      
      - record: jairouter:error_rate_5m
        expr: sum(rate(jairouter_requests_total{status=~"4..|5.."}[5m])) / sum(rate(jairouter_requests_total[5m]))
```

## 数据一致性问题

### 问题 12: 指标数据不一致

**症状**:
- 不同时间查询同一指标结果不同
- Grafana 和 Prometheus 显示数据不一致

**诊断步骤**:
```bash
# 检查时间同步
ntpdate -q pool.ntp.org

# 检查 Prometheus 数据完整性
curl "http://localhost:9090/api/v1/query?query=up{job=\"jairouter\"}"

# 检查 Grafana 缓存设置
```

**解决方案**:

**时间同步**:
```bash
# 同步系统时间
sudo ntpdate -s pool.ntp.org

# 配置自动时间同步
sudo systemctl enable ntp
```

**缓存配置**:
```yaml
# application.yml
management:
  endpoint:
    prometheus:
      cache:
        time-to-live: 10s
```

## 日志分析

### 收集诊断信息

创建诊断脚本 `scripts/collect-monitoring-logs.sh`：

```bash
#!/bin/bash

TIMESTAMP=$(date +%Y%m%d_%H%M%S)
LOG_DIR="monitoring-logs-${TIMESTAMP}"

mkdir -p ${LOG_DIR}

echo "收集监控诊断信息..."

# 收集服务状态
echo "=== 服务状态 ===" > ${LOG_DIR}/service-status.log
docker-compose -f docker-compose.monitoring.yml ps >> ${LOG_DIR}/service-status.log

# 收集配置信息
echo "=== 配置信息 ===" >> ${LOG_DIR}/config.log
# configprops 需要 ADMIN；先导出 JWT，例如：
# TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
#   -H 'Content-Type: application/json' \
#   -d '{"username":"admin","password":"<你的管理员密码>"}' | jq -r .data.token)
curl -s -H "X-Jairouter-Token: ${TOKEN}" http://localhost:8080/actuator/configprops | jq '.contexts.application.beans.monitoringProperties' >> ${LOG_DIR}/config.log

# 收集指标信息（prometheus 默认需要 ADMIN，$TOKEN 获取方式见上）
echo "=== 指标信息 ===" > ${LOG_DIR}/metrics.log
curl -s -H "X-Jairouter-Token: ${TOKEN}" http://localhost:8080/actuator/prometheus | head -100 >> ${LOG_DIR}/metrics.log

# 收集应用日志
docker logs jairouter > ${LOG_DIR}/jairouter.log 2>&1
docker logs prometheus > ${LOG_DIR}/prometheus.log 2>&1
docker logs grafana > ${LOG_DIR}/grafana.log 2>&1
docker logs alertmanager > ${LOG_DIR}/alertmanager.log 2>&1

# 收集系统信息
echo "=== 系统信息 ===" > ${LOG_DIR}/system-info.log
df -h >> ${LOG_DIR}/system-info.log
free -h >> ${LOG_DIR}/system-info.log
docker stats --no-stream >> ${LOG_DIR}/system-info.log

echo "诊断信息已收集到 ${LOG_DIR} 目录"
```

### 日志分析技巧

#### 1. JAiRouter 应用日志
```bash
# 查看监控相关错误
docker logs jairouter | grep -i "metric\|monitor\|prometheus"

# 查看性能相关日志
docker logs jairouter | grep -i "performance\|slow\|timeout"

# 查看配置加载日志
docker logs jairouter | grep -i "config\|property"
```

#### 2. Prometheus 日志
```bash
# 查看抓取错误
docker logs prometheus | grep -i "scrape\|target"

# 查看存储相关问题
docker logs prometheus | grep -i "storage\|tsdb"

# 查看规则评估错误
docker logs prometheus | grep -i "rule\|alert"
```

#### 3. Grafana 日志
```bash
# 查看数据源连接问题
docker logs grafana | grep -i "datasource\|proxy"

# 查看查询错误
docker logs grafana | grep -i "query\|timeout"

# 查看认证问题
docker logs grafana | grep -i "auth\|login"
```

## 恢复程序

### 监控服务恢复

#### 1. 完全重启监控栈
```bash
# 停止所有服务
docker-compose -f docker-compose.monitoring.yml down

# 清理数据（谨慎操作）
docker volume prune

# 重新启动
docker-compose -f docker-compose.monitoring.yml up -d
```

#### 2. 单个服务重启
```bash
# 重启 JAiRouter（jairouter 服务在根目录 docker-compose.yml 中定义，监控 compose 没有该服务）
docker-compose -f docker-compose.yml restart jairouter

# 重启 Prometheus
docker-compose -f docker-compose.monitoring.yml restart prometheus

# 重启 Grafana
docker-compose -f docker-compose.monitoring.yml restart grafana
```

#### 3. 配置重载
```bash
# 重载 Prometheus 配置
curl -X POST http://localhost:9090/-/reload

# 重载 AlertManager 配置
curl -X POST http://localhost:9093/-/reload
```

### 数据恢复

#### 1. Prometheus 数据恢复
```bash
# 从备份恢复数据
docker cp prometheus-backup.tar.gz prometheus:/tmp/
docker exec prometheus tar -xzf /tmp/prometheus-backup.tar.gz -C /prometheus/
```

#### 2. Grafana 配置恢复
```bash
# 恢复仪表板
docker cp grafana-dashboards-backup.tar.gz grafana:/tmp/
docker exec grafana tar -xzf /tmp/grafana-dashboards-backup.tar.gz -C /var/lib/grafana/
```

## 预防措施

### 监控监控系统

#### 1. 元监控配置
```yaml
# 监控 Prometheus 自身
- alert: PrometheusDown
  expr: up{job="prometheus"} == 0
  for: 1m

# 监控 AlertManager
- alert: AlertManagerDown
  expr: up{job="alertmanager"} == 0
  for: 1m
```

> **注意**：当前 `monitoring/prometheus/prometheus.yml` 没有 `grafana` 抓取 job，不要为 Grafana 编写 `up{job="grafana"}` 告警（没有该 job 的时序，规则不会触发）。当前配置的 job 为：`prometheus`、`jairouter`、`alertmanager`、`node-exporter`、`jairouter-health`、`jairouter-jwt-persistence`。

#### 2. 监控数据质量
```yaml
# 监控指标收集延迟
- alert: MetricsCollectionDelay
  expr: time() - prometheus_tsdb_head_max_time / 1000 > 300
  for: 2m

# 监控告警规则评估
- alert: AlertRuleEvaluationFailure
  expr: increase(prometheus_rule_evaluation_failures_total[5m]) > 0
  for: 1m
```

### 定期维护

#### 1. 健康检查计划
```bash
# 每日健康检查
0 9 * * * /path/to/monitoring-health-check.sh

# 每周性能检查
0 10 * * 1 /path/to/monitoring-performance-check.sh

# 每月配置审查
0 10 1 * * /path/to/monitoring-config-review.sh
```

#### 2. 备份计划
```bash
# 每日配置备份
0 2 * * * /path/to/backup-monitoring-config.sh

# 每周数据备份
0 3 * * 0 /path/to/backup-monitoring-data.sh
```

## 联系支持

### 问题升级流程

1. **自助排查**: 使用本文档进行初步诊断
2. **收集信息**: 运行诊断脚本收集相关信息
3. **社区支持**: 在项目 Issues 中搜索相似问题
4. **技术支持**: 联系开发团队，提供诊断信息

### 提交问题时请包含

- 问题详细描述和复现步骤
- 错误日志和截图
- 系统环境信息
- 配置文件内容
- 诊断脚本输出

## 相关文档

- [监控设置指南](setup.md)
- [Grafana 仪表板使用指南](dashboards.md)
- [告警配置指南](alerts.md)
- [性能优化指南](performance.md)

---

**提示**: 建议建立监控问题处理的知识库，记录常见问题和解决方案，提高团队的问题处理效率。
