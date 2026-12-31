# 监控设置指南

<!-- 版本信息 -->
> **文档版本**: 1.0.3  
> **最后更新**: 2026-09-15  
> **Git 提交**: 61384b4a  
> **作者**: Lincoln
<!-- /版本信息 -->



本文档介绍如何设置和配置 JAiRouter 的监控功能，包括基础配置、监控栈部署和验证步骤。

## 环境要求

### 系统要求
- **操作系统**: Windows 10+, Linux, macOS
- **Java**: 17+
- **Docker**: 20.10+ (用于监控栈部署)
- **内存**: 至少 4GB 可用内存
- **磁盘**: 至少 10GB 可用空间

### 网络端口
- **JAiRouter**: 8080（应用端口；actuator 与管理端点同端口 8080）
- **Prometheus**: 9090
- **Grafana**: 3001
- **AlertManager**: 9093

## 快速部署

### 方法一：一键部署脚本（当前有已知限制）

> **注意**：当前 `scripts/monitoring/setup-monitoring.ps1` / `setup-monitoring.sh` 在配置校验中要求
> `monitoring/grafana/provisioning/datasources/prometheus.yml` 与
> `monitoring/grafana/provisioning/dashboards/jairouter-dashboards.yml`，但仓库实际文件名是
> `datasources.yml` 与 `dashboards.yml`。因此不带参数执行部署会在配置校验阶段失败并以非零状态退出。
> 在脚本修正前请使用下方「方法二：手动部署」。

#### Windows PowerShell
```powershell
# 脚本仅支持 -Help / -Clean / -Status 三个参数
.\scripts\monitoring\setup-monitoring.ps1 -Status

# 查看帮助
.\scripts\monitoring\setup-monitoring.ps1 -Help
```

#### Linux/macOS
```bash
# 给脚本执行权限
chmod +x scripts/monitoring/setup-monitoring.sh

# 脚本仅支持 --help/-h、--clean、--status 三个选项
./scripts/monitoring/setup-monitoring.sh --status

# 查看帮助
./scripts/monitoring/setup-monitoring.sh --help
```

### 方法二：手动部署

监控栈的 `docker-compose.monitoring.yml` **不包含 `jairouter` 服务**；`jairouter` 定义在根目录的 `docker-compose.yml` 中（服务名与容器名均为 `jairouter`）。监控栈通过外部网络 `jairouter-network` 与主栈互通，该网络必须先存在。

#### 1. 启动主应用栈（创建网络）
```bash
# 主栈要求设置以下两个环境变量（见 docker-compose.yml 注释）
export JWT_SECRET="<至少 32 个字符的 JWT 密钥>"
export INITIAL_ADMIN_PASSWORD="<管理员密码>"

docker-compose -f docker-compose.yml up -d
```

#### 2. 设置主栈创建的网络名
```bash
# 查看主栈创建的网络（Compose 会加项目名前缀）
docker network ls --filter name=jairouter-network

# 监控栈默认查找不带前缀的 jairouter-network，需显式指定实际名称
export JAIROUTER_NETWORK_NAME="<主栈项目名>_jairouter-network"
```
Windows PowerShell 使用 `$env:JAIROUTER_NETWORK_NAME = "<主栈项目名>_jairouter-network"`。

#### 3. 启动监控栈
```bash
docker-compose -f docker-compose.monitoring.yml up -d
```

#### 4. 验证服务状态
```bash
# 检查服务状态
docker-compose -f docker-compose.monitoring.yml ps

# 检查服务日志
docker-compose -f docker-compose.monitoring.yml logs
```

## 基础配置

### JAiRouter 应用配置

在 `application.yml` 中启用监控功能：

```yaml
# 监控指标配置
monitoring:
  # 启用监控配置（绑定到 MonitoringProperties）
  enabled: true
  
  # 指标前缀
  prefix: "jairouter"
  
  # 指标收集间隔
  collection-interval: 10s
  
  # 启用的指标类别
  enabled-categories:
    - system      # 系统指标
    - business    # 业务指标
    - infrastructure  # 基础设施指标
  
  # 自定义标签
  custom-tags:
    environment: "${spring.profiles.active:default}"
    version: "@project.version@"

# Spring Actuator 配置
management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,prometheus
      base-path: /actuator
  
  endpoint:
    health:
      show-details: always
    prometheus:
      cache:
        time-to-live: 10s
  
  metrics:
    export:
      prometheus:
        enabled: true
        descriptions: true
        step: 10s
```

> **条件装配开关**：`monitoring.metrics.enabled`（默认 `true`）只由 `MonitoringEnabledCondition` 读取，用于决定监控相关 `@Conditional` beans 是否注册；它不是 `MonitoringProperties` 的字段，与上面的 `monitoring.enabled` 是两个独立开关。

### Prometheus 配置

仓库已提供 `monitoring/prometheus/prometheus.yml`，核心抓取配置如下：

```yaml
global:
  scrape_interval: 15s
  evaluation_interval: 15s

rule_files:
  - "rules/*.yml"

scrape_configs:
  - job_name: 'jairouter'
    static_configs:
      - targets: ['jairouter:8080']
    metrics_path: '/actuator/prometheus'
    scrape_interval: 10s
    scrape_timeout: 5s
    honor_labels: true

alerting:
  alertmanagers:
    - static_configs:
        - targets:
          - alertmanager:9093
```

> 抓取认证：默认 `jairouter.security.prometheus-public: false` 时 `/actuator/prometheus` 需要 ADMIN 凭据，上面的 `jairouter` job 未携带认证信息，抓取会得到 401。要让抓取成功，需在 JAiRouter 配置中显式设置 `jairouter.security.prometheus-public: true` 使该端点匿名（指标标签可能暴露敏感信息，仅建议在受控网络内使用），或让抓取请求携带 `ADMIN` 角色 JWT 的 `X-Jairouter-Token` 请求头（例如经能注入该请求头的反向代理；Prometheus 原生的 `authorization` Bearer 头不被本项目识别，网关 JWT 认证默认只读取 `X-Jairouter-Token` 请求头）。

### Grafana 配置

#### 数据源自动配置

使用仓库中的 `monitoring/grafana/provisioning/datasources/datasources.yml`：

```yaml
apiVersion: 1

datasources:
  - name: Prometheus
    type: prometheus
    access: proxy
    url: http://prometheus:9090
    isDefault: false
    editable: true
```

#### 仪表板自动导入

使用仓库中的 `monitoring/grafana/provisioning/dashboards/dashboards.yml`：

```yaml
apiVersion: 1

providers:
  - name: 'JAiRouter Dashboards'
    orgId: 1
    folder: 'JAiRouter'
    folderUid: 'jairouter'
    type: file
    disableDeletion: false
    updateIntervalSeconds: 30
    allowUiUpdates: true
    options:
      path: /var/lib/grafana/dashboards
      foldersFromFilesStructure: false
```

## Docker Compose 配置

### 实际部署结构

仓库的 `docker-compose.monitoring.yml` 只包含监控组件（`prometheus`、`grafana`、`alertmanager`、`loki`、`promtail`、`tempo`、`node-exporter`、`redis`、`mysqld-exporter`、`blackbox-exporter`），**不包含 `jairouter` 服务**；`jairouter` 在主栈 `docker-compose.yml` 中定义。

监控栈的网络配置为：

```yaml
networks:
  jairouter-network:
    external: true
    name: ${JAIROUTER_NETWORK_NAME:-jairouter-network}
```

因此 `jairouter-network` 必须由主栈先创建（或手工创建）。主栈 `docker-compose.yml` 定义的是不带固定 `name` 的 `jairouter-network`，Compose 会加项目名前缀；请用 `docker network ls --filter name=jairouter-network` 确认实际名称，并在启动监控栈前设置 `JAIROUTER_NETWORK_NAME`。启动顺序见上文「方法二：手动部署」。

## 验证安装

### 1. 检查服务状态

```bash
# 检查所有服务状态
docker-compose -f docker-compose.monitoring.yml ps

# 检查 JAiRouter 健康状态
curl http://localhost:8080/actuator/health

# 检查 Prometheus 目标状态
curl http://localhost:9090/api/v1/targets
```

### 2. 验证指标收集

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
# 检查指标端点（默认需要 ADMIN，使用上面获取的 $TOKEN；
# 仅当显式设置了 jairouter.security.prometheus-public: true 时才可匿名访问）
curl -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/prometheus

# 检查特定指标（需要 ADMIN，使用上面获取的 $TOKEN）
curl -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jairouter_requests_total
```

### 3. 验证 Grafana 仪表板

1. 访问 http://localhost:3001
2. 使用 admin/admin 登录
3. 检查数据源连接状态
4. 验证仪表板是否正常显示数据

## 环境特定配置

### 开发环境

```yaml
# application-dev.yml
monitoring:
  enabled: true
  sampling:
    request-metrics: 1.0
    backend-metrics: 1.0
  performance:
    async-processing: false

management:
  endpoints:
    web:
      exposure:
        include: "*"
```

### 生产环境

```yaml
# application-prod.yml
monitoring:
  enabled: true
  sampling:
    request-metrics: 0.1
    backend-metrics: 0.5
  performance:
    async-processing: true
    batch-size: 500

management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,prometheus
```

### 测试环境

```yaml
# application-test.yml
monitoring:
  enabled: false
  # 条件装配开关（默认 true）：不是 MonitoringProperties 的字段
  metrics:
    enabled: false

management:
  endpoints:
    web:
      exposure:
        include: health
```

## 安全配置

### 端点安全

- actuator 与应用同端口 `8080`：`monitoring-base.yml` 未设置 `management.server.port`，Prometheus 抓取 `jairouter:8080/actuator/prometheus`。
- 不要设置 `management.server.port: 8081`、`management.endpoints.web.path-mapping.prometheus: /metrics` 或 `management.security.enabled`：会把 actuator 移出文档和 Prometheus 使用的 `8080` 与默认路径，导致抓取和健康检查失效；`management.security.enabled` 自 Spring Boot 2 起已移除，`spring.security.user.*` 的 Basic 认证示例也不适用于本项目当前的安全配置。
- 当前认证方式：默认只有 `/actuator/health`（含 `liveness`/`readiness` 子路径）与 `/actuator/info` 允许匿名；`/actuator/prometheus` 与其余 actuator 端点默认需要 `ADMIN` 角色的 JWT（`X-Jairouter-Token` 请求头），只有显式设置 `jairouter.security.prometheus-public: true` 时该指标端点才匿名（`security-base.yml` 默认 `prometheus-public: false`）；`/api/**` 需要 JWT 或 API Key，并按权限规则校验。

### 网络安全

```yaml
# 限制 Prometheus 访问
networks:
  monitoring:
    driver: bridge
    ipam:
      config:
        - subnet: 172.20.0.0/16
```

## 性能优化

### 指标采样配置

```yaml
monitoring:
  sampling:
    request-metrics: 0.1    # 10% 采样
    backend-metrics: 0.5    # 50% 采样
    infrastructure-metrics: 0.1
```

### 异步处理配置

```yaml
monitoring:
  performance:
    async-processing: true
    batch-size: 100
    buffer-size: 1000
```

## 故障排查

### 常见问题

#### 1. 指标端点无法访问
**症状**: 访问 `/actuator/prometheus` 返回 404

**解决方案**:
```yaml
management:
  endpoints:
    web:
      exposure:
        include: prometheus
```

#### 2. Grafana 无法连接 Prometheus
**症状**: 仪表板显示 "No data"

**解决方案**:
```bash
# 检查网络连通性
docker exec grafana curl http://prometheus:9090/api/v1/query?query=up

# 检查 Prometheus 配置
docker exec prometheus cat /etc/prometheus/prometheus.yml
```

#### 3. 监控数据为空
**症状**: Prometheus 端点返回空数据

**解决方案**:
```yaml
monitoring:
  enabled: true
  enabled-categories:
    - system
    - business
    - infrastructure
```

### 日志检查

```bash
# 检查 JAiRouter 日志
docker logs jairouter

# 检查 Prometheus 日志
docker logs prometheus

# 检查 Grafana 日志
docker logs grafana
```

## 维护操作

### 备份配置

```bash
# 备份配置文件
tar -czf monitoring-config-backup-$(date +%Y%m%d).tar.gz monitoring/

# 备份 Grafana 数据
docker exec grafana tar -czf /tmp/grafana-backup.tar.gz /var/lib/grafana
docker cp grafana:/tmp/grafana-backup.tar.gz ./grafana-backup-$(date +%Y%m%d).tar.gz
```

### 更新监控栈

```bash
# 拉取最新镜像
docker-compose -f docker-compose.monitoring.yml pull

# 重启服务
docker-compose -f docker-compose.monitoring.yml up -d
```

### 清理旧数据

```bash
# 清理 Docker 未使用的卷
docker volume prune

# 清理 Prometheus 旧数据（谨慎操作）
docker exec prometheus rm -rf /prometheus/01*
```

## 下一步

设置完成后，您可以：

1. [配置 Grafana 仪表板](dashboards.md)
2. [设置告警规则](alerts.md)
3. [了解可用指标](metrics.md)
4. [进行性能优化](performance.md)

---

**注意**: 在生产环境中部署前，请确保已经配置了适当的安全措施和资源限制。
