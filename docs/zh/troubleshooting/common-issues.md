# 常见问题

<!-- 版本信息 -->
> **文档版本**: 1.0.3  
> **最后更新**: 2026-09-15  
> **Git 提交**: 61384b4a  
> **作者**: Lincoln
<!-- /版本信息 -->



本文档收集了 JAiRouter 使用过程中最常见的问题及其解决方案。

## 启动问题

### 问题 1: 应用启动失败

#### 症状
```
Error starting ApplicationContext. To display the conditions report re-run your application with 'debug' enabled.
```

#### 可能原因
1. 端口被占用
2. 配置文件格式错误
3. 依赖冲突
4. Java 版本不兼容

#### 解决方案

**检查端口占用**
```bash
# Windows
netstat -ano | findstr :8080

# Linux/macOS
lsof -i :8080
```

**检查配置文件**
```bash
# 验证 YAML 语法（Maven 的 --debug 是 Maven 自身的开关，不会传给应用）
python -c "import yaml,sys; yaml.safe_load(open(sys.argv[1]))" application.yml

# 若要查看 Spring Boot 的条件装配报告
./mvnw spring-boot:run -Dspring-boot.run.arguments=--debug
```

**检查 Java 版本**
```bash
java -version
# 确保使用 Java 17 或更高版本
```

### 问题 2: 配置文件加载失败

#### 症状
```
Could not resolve placeholder 'model.services.chat.instances[0].name' in value "${model.services.chat.instances[0].name}"
```

#### 解决方案
```yaml
# 确保 application.yml 格式正确
model:
  services:
    chat:
      instances:
        - name: "test-model"
          base-url: "http://localhost:11434"
          path: "/v1/chat/completions"
          weight: 1
```

### 问题 3: 内存不足

#### 症状
```
java.lang.OutOfMemoryError: Java heap space
```

#### 解决方案
```bash
# 增加堆内存大小
java -Xms1g -Xmx2g -jar target/model-router-*.jar

# 或设置环境变量
# 仅 Docker 镜像内生效（Dockerfile 的入口用 java $JAVA_OPTS 启动）
export JAVA_OPTS="-Xms1g -Xmx2g"
```

## 连接问题

### 问题 4: 后端服务连接失败

#### 症状
```
Connection refused: localhost/127.0.0.1:11434
```

#### 诊断步骤
```bash
# 1. 检查后端服务是否运行
curl -v http://localhost:11434/

# 2. 检查网络连通性
telnet localhost 11434

# 3. 检查防火墙设置
# Windows
netsh advfirewall show allprofiles

# Linux
sudo iptables -L
```

#### 解决方案
1. 确保后端服务正常运行
2. 检查服务配置中的 baseUrl 是否正确
3. 验证网络连通性和防火墙设置

### 问题 5: 请求超时

#### 症状
```
Read timeout on GET http://localhost:11434/v1/chat/completions
```

#### 解决方案

```yaml
# 调整 WebClient 超时（config/common/webclient.yml）
jairouter:
  webclient:
    response-timeout-seconds: 60
```
`spring.webflux.timeout` 与 `model.services.chat.timeout` 都没有绑定字段，写了不生效。

### 问题 6: SSL/TLS 连接问题

#### 症状
```
PKIX path building failed: sun.security.provider.certpath.SunCertPathBuilderException
```

#### 解决方案

```bash
# 1. 导入后端证书到信任库（-Dtrust_all_cert 之类参数对 Reactor Netty 无效）
keytool -import -alias backend-cert -file backend.crt -keystore $JAVA_HOME/lib/security/cacerts

# 2. 或显式指定信任库启动
java -Djavax.net.ssl.trustStore=/path/to/truststore.jks -jar target/model-router-*.jar
```

## 性能问题

### 问题 7: 响应时间过长

#### 症状
- API 响应时间超过预期
- 用户体验下降

#### 诊断步骤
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
# 1. 检查应用性能指标
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/http.server.requests

# 2. 检查 JVM 性能
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jvm.gc.pause

# 3. 检查后端服务响应时间
time curl -X POST http://localhost:11434/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{"model":"test","messages":[{"role":"user","content":"hello"}]}'
```

#### 解决方案

**优化连接池配置**（`config/common/webclient.yml`）
```yaml
jairouter:
  webclient:
    max-connections: 100
    max-idle-time-seconds: 30
```

**调整负载均衡策略**
```yaml
model:
  services:
    chat:
      load-balance:
        type: least-connections  # 使用最少连接策略
```

### 问题 8: 内存使用过高

#### 症状
- JVM 堆内存持续增长
- 频繁的垃圾回收

#### 诊断步骤
```bash
# 1. 检查内存使用情况
curl http://localhost:8080/actuator/metrics/jvm.memory.used

# 2. 生成堆转储分析
jcmd <pid> GC.run_finalization
jmap -dump:format=b,file=heap.hprof <pid>

# 3. 分析 GC 日志
java -XX:+PrintGC -XX:+PrintGCDetails -Xloggc:gc.log -jar target/model-router-*.jar
```

#### 解决方案

**优化 JVM 参数**
```bash
java -Xms2g -Xmx4g \
     -XX:+UseG1GC \
     -XX:MaxGCPauseMillis=200 \
     -jar target/model-router-*.jar
```

**限流器无需手工清理**：限流的桶由 Caffeine 缓存托管、按过期策略自动回收（`RateLimitManager` 的清理方法注释即「Caffeine cache auto-expires, no manual cleanup needed」），没有 `model.rate-limit.cleanup.*` 这组旋钮。

### 问题 9: CPU 使用率过高

#### 症状
- CPU 使用率持续超过 80%
- 系统响应缓慢

#### 诊断步骤
```bash
# 1. 检查线程状态
jstack <pid> > threads.dump

# 2. 分析 CPU 热点（-XX:+PrintCompilation 仅用于排查 JIT 编译）
java -XX:+PrintCompilation -jar target/model-router-*.jar

# 3. 使用性能分析工具（-XX:+FlightRecorder 自 JDK 13 起已废弃，直接给 StartFlightRecording 即可）
java -XX:StartFlightRecording=duration=60s,filename=profile.jfr \
     -jar target/model-router-*.jar
```

#### 解决方案

**优化线程池配置**
```yaml
spring:
  task:
    execution:
      pool:
        core-size: 4
        max-size: 16
        queue-capacity: 100
```

**启用异步处理**
异步能力由 Spring 的 `@EnableAsync` 与默认 `applicationTaskExecutor` 提供，调整线程池请改前一段的 `spring.task.execution.pool.*`；`model.async.*` 没有绑定字段，写了不生效。

## 配置问题

### 问题 10: 动态配置不生效

#### 症状
- 通过 API 更新配置后不生效
- 配置持久化失败

#### 诊断步骤
```bash
# 1. 检查配置存储状态
curl -s http://localhost:8080/api/config/version

# 2. 检查配置文件权限
ls -la config/

# 3. 查看应用日志
tail -f logs/jairouter-all.log | grep -i config
```

#### 解决方案

**检查存储配置**
```yaml
# 存储只支持 jpa / h2；store.type=file 会告警并回退到 JPA
store:
  type: jpa
```

**确保文件权限**
```bash
# 确保应用有写权限
chmod 755 config/
chmod 644 config/*.json
```

### 问题 11: 负载均衡不均匀

#### 症状
- 某些后端实例负载过高
- 其他实例空闲

#### 诊断步骤
```bash
# 1. 检查实例权重配置
curl http://localhost:8080/api/config/instance/chat

# 2. 检查实例健康状态
curl http://localhost:8080/actuator/health

# 3. 分析请求分布
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jairouter_requests_total
```

#### 解决方案

**调整权重配置**
```yaml
model:
  services:
    chat:
      instances:
        - name: "model-1"
          base-url: "http://server1:11434"
          weight: 2  # 增加权重
        - name: "model-2"
          base-url: "http://server2:11434"
          weight: 1
```

**更换负载均衡策略**
```yaml
model:
  services:
    chat:
      load-balance:
        type: round-robin  # 或 least-connections
```

### 问题 12: 限流配置不当

#### 症状
- 正常请求被限流
- 或者限流不起作用

#### 诊断步骤
```bash
# 1. 检查限流配置
curl -s http://localhost:8080/api/config/ratelimit

# 2. 检查限流指标
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jairouter_rate_limit_events_total

# 3. 测试限流行为
for i in {1..20}; do
  curl -w "%{http_code}\n" http://localhost:8080/v1/chat/completions
done
```

#### 解决方案

**调整限流参数**
```yaml
model:
  services:
    chat:
      rate-limit:
        algorithm: token-bucket  # 默认即 token-bucket
        capacity: 100            # 增加容量
        rate: 10                 # 增加补充速率
        client-ip-enable: true
```

**检查客户端 IP 获取**
```yaml
server:
  forward-headers-strategy: framework  # 支持代理头
```

## 监控问题

### 问题 13: 监控指标缺失

#### 症状
- Prometheus 无法抓取指标
- Grafana 显示 "No data"

#### 诊断步骤
```bash
# 1. 检查监控端点
curl http://localhost:8080/actuator/prometheus

# 2. 检查 Prometheus 配置
curl http://prometheus:9090/api/v1/targets

# 3. 检查网络连通性
telnet localhost 8080
```

#### 解决方案

**启用监控端点**
```yaml
management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,prometheus,jairouter-metrics,error-tracking
  endpoint:
    prometheus:
      access: read-only   # Boot 4 用 access；旧的 enabled 已不再生效
```

**检查 Prometheus 配置**
```yaml
# prometheus.yml
scrape_configs:
  - job_name: 'jairouter'
    static_configs:
      - targets: ['jairouter:8080']
    metrics_path: '/actuator/prometheus'
    scrape_interval: 30s
```

### 问题 14: 日志级别过高

#### 症状
- 日志文件过大
- 重要信息被淹没

#### 解决方案
```yaml
# application.yml
logging:
  level:
    org.unreal.modelrouter: INFO
    org.springframework: WARN
    reactor.netty: WARN
```
日志轮转由项目自带的 `logback-spring.xml` 决定（`jairouter-all.log` 100MB/30 份、`jairouter-error.log` 50MB/60 份），
`logging.logback.rollingpolicy.*` 对自定义 XML 不生效——要改轮转请改该 XML 里的 `maxFileSize` / `maxHistory`。

## 部署问题

### 问题 15: Docker 容器启动失败

#### 症状
```
docker: Error response from daemon: driver failed programming external connectivity
```

#### 解决方案
```bash
# 1. 检查端口冲突
docker ps -a

# 2. 清理无用容器
docker container prune

# 3. 重启 Docker 服务
# Windows/macOS: 重启 Docker Desktop
# Linux:
sudo systemctl restart docker
```

### 问题 16: 容器内存限制

#### 症状
- 容器被 OOM Killer 终止
- 应用异常退出

#### 解决方案
```yaml
# docker-compose.yml
services:
  jairouter:
    image: sodlinken/jairouter:latest
    deploy:
      resources:
        limits:
          memory: 2G
        reservations:
          memory: 1G
    environment:
      - JAVA_OPTS=-Xms1g -Xmx1800m
```

## 故障排查工具

### 健康检查脚本
```bash
#!/bin/bash
# health-check.sh

echo "=== JAiRouter 健康检查 ==="

# 检查服务状态
echo "1. 服务状态检查..."
if curl -f http://localhost:8080/actuator/health > /dev/null 2>&1; then
    echo "✅ 服务正常运行"
else
    echo "❌ 服务不可用"
    exit 1
fi

# 检查后端连接
echo "2. 后端连接检查..."
BACKEND_COUNT=$(curl -s http://localhost:8080/api/config/instance/chat | jq '.data | length')
echo "后端实例数量: $BACKEND_COUNT"

# 检查内存使用
echo "3. 内存使用检查..."
MEMORY_USED=$(curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jvm.memory.used | jq -r '.measurements[0].value')
MEMORY_MAX=$(curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jvm.memory.max | jq -r '.measurements[0].value')
MEMORY_USAGE=$(echo "scale=2; $MEMORY_USED / $MEMORY_MAX * 100" | bc)
echo "内存使用率: ${MEMORY_USAGE}%"

if (( $(echo "$MEMORY_USAGE > 85" | bc -l) )); then
    echo "⚠️  内存使用率过高"
fi

echo "=== 健康检查完成 ==="
```

### 日志分析脚本
```bash
#!/bin/bash
# log-analysis.sh

LOG_FILE="logs/jairouter-all.log"

echo "=== 日志分析 ==="

# 错误统计
echo "1. 错误统计..."
ERROR_COUNT=$(grep -c "ERROR" $LOG_FILE)
echo "错误数量: $ERROR_COUNT"

# 最近的错误
echo "2. 最近的错误..."
grep "ERROR" $LOG_FILE | tail -5

# 性能警告
echo "3. 性能警告..."
grep -i "timeout\|slow\|performance" $LOG_FILE | tail -5

# 连接问题
echo "4. 连接问题..."
grep -i "connection\|refused\|timeout" $LOG_FILE | tail -5

echo "=== 日志分析完成 ==="
```

## JWT 令牌持久化问题

### 问题 17: JWT 令牌持久化不生效

#### 症状
- 重启后令牌管理接口返回空列表
- 已吊销的令牌又能用（黑名单没落盘）
- `security_audit` 表与令牌表一直是空的

#### 诊断步骤
```bash
# 下面用到的 /actuator/** 与 /api/** 接口都需要 ADMIN 角色
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"<你的管理员密码>"}' | jq -r .data.token)

# 1. 持久化健康状态（不存在 /actuator/health/jwt-persistence 这个组件）
curl -s -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/actuator/jwt-persistence-health | jq

# 2. 存储里到底有什么
curl -s -H "X-Jairouter-Token: $TOKEN" \
  "http://localhost:8080/api/auth/jwt/tokens?page=0&size=10" | jq '.data.totalElements'

# 3. Redis 连通性（只在 persistence.redis.enabled=true 时有意义）
redis-cli -h "${REDIS_HOST:-localhost}" -p "${REDIS_PORT:-6379}" ping

# 4. 日志（随包日志文件名是 jairouter-all.log，不是 jairouter-debug.log）
tail -f logs/jairouter-all.log | grep -i "jwt\|persist"
```

> `/actuator/configprops` **默认不暴露**（`management.endpoints.web.exposure.include` 为
> `health,info,metrics,prometheus,jairouter-metrics,error-tracking`，只有 `dev` profile 开了 `*`），
> 别用它读这些开关。直接看 `config/security/persistence-base.yml`。

#### 解决方案

**打开持久化。** 下面的键都属于 `jairouter.security.jwt.persistence.*`，第一个是总开关，默认 `false`：

```yaml
jairouter:
  security:
    jwt:
      persistence:
        enabled: true          # 总开关，默认 false
        composite:
          enabled: true        # Redis + 存储的复合策略，默认 true
        sync:
          enabled: true        # 双向同步，默认 true
        startup-recovery:
          enabled: true        # 启动时恢复已持久化的令牌，默认 true
        redis:
          enabled: true        # 默认 false；还需要一个可达的 Redis
```

没有 `primary-storage` / `fallback-storage` 这两个键：复合实现是「同时写 Redis 与存储、读时先
Redis 再回落存储」。存储侧只有 JPA 一种实现 —— `store.type` 只接受 `jpa` 或 `h2`，写别的值
（例如 `file`）会打一条警告并回退到 JPA。

**让 Redis 指向正确的地址。** 连接信息在 `spring.data.redis.*` 下（旧前缀 `spring.redis.*`
本项目不绑定）：

```yaml
spring:
  data:
    redis:
      host: ${REDIS_HOST:localhost}
      port: ${REDIS_PORT:6379}
      password: ${REDIS_PASSWORD:}
      database: ${REDIS_DATABASE:0}
      timeout: 5000ms
```

### 问题 18: 令牌存储无限增长

#### 症状
- 活跃用户数没变，内存或表体积却持续增长
- 过期令牌仍能被 `/api/auth/jwt/tokens` 查出来
- 日志里看不到清理任务执行

#### 诊断步骤
```bash
# 1. 清理统计（含最后一次执行时间）
curl -s -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/api/auth/jwt/cleanup/stats | jq

# 2. 当前存了多少令牌
curl -s -H "X-Jairouter-Token: $TOKEN" \
  "http://localhost:8080/api/auth/jwt/tokens?page=0&size=1" | jq '.data.totalElements'

# 3. JVM 侧
curl -s -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/actuator/metrics/jvm.memory.used | jq '.measurements[0].value'
```

#### 解决方案

**调整清理任务。** 下面四个键都真实存在，没有 `memory.*` 子树：

```yaml
jairouter:
  security:
    jwt:
      persistence:
        cleanup:
          enabled: true
          schedule: "0 0 2 * * ?"   # 每天 02:00
          retention-days: 30
          batch-size: 1000
```

**需要立即清理时手动触发。** 该接口不读请求体，带 body 没有作用：

```bash
curl -s -X POST -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/api/auth/jwt/cleanup | jq
```

令牌存储是「Redis + JPA」，没有内存层，因此也没有
`max-tokens` / `cleanup-threshold` / `lru-enabled` 这类开关可调。

### 问题 19: Redis 连接失败

#### 症状
- 日志里出现 Redis 超时或连接被拒
- 令牌操作变慢，或者静默回落到 JPA 存储
- `redis-cli ping` 正常，但应用仍报错

#### 诊断步骤
```bash
# 1. Redis 本身是否可达
redis-cli -h "${REDIS_HOST:-localhost}" -p "${REDIS_PORT:-6379}" info server | head -5

# 2. 应用实际用的是哪个地址/端口
grep -i "redis" logs/jairouter-all.log | tail -20

# 3. 核对 JWT 相关键
redis-cli keys "jwt:*"
```

#### 解决方案

**检查共享的 Redis 配置。** 本项目读 `spring.data.redis.*`；`spring.redis.*` 与
`spring.redis.lettuce.pool.*` 都不会被绑定：

```yaml
spring:
  data:
    redis:
      host: ${REDIS_HOST:localhost}
      port: ${REDIS_PORT:6379}
      timeout: 5000ms
      lettuce:
        pool:
          max-active: 8
          max-idle: 8
          min-idle: 0
          max-wait: -1ms
        shutdown-timeout: 100ms
```

**JWT 侧没有重试开关。** `jairouter.security.jwt.persistence.redis` 下只有 `enabled`；超时来自
`spring.data.redis.timeout`。重试行为取决于客户端库的默认策略，本项目没有提供对应配置项。

**Redis 不可用时，关掉 Redis 存储，而不是把它指向别处：**

```yaml
jairouter:
  security:
    jwt:
      persistence:
        redis:
          enabled: false   # 只保留 JPA 存储
```

### 问题 20: 安全审计事件没有落库

#### 症状
- 登录成功或 API Key 校验失败后，`security_audit` 表里没有新行
- 全环境找不到 `logs/security-audit.log`
- 扩展审计接口返回空页

#### 诊断步骤
```bash
# 1. 审计是否开启（jairouter.security.audit.enabled，默认 true）
grep -n "audit:" -A4 src/main/resources/config/security/persistence-base.yml

# 2. 查已经写入的事件（扩展审计控制器默认启用）
curl -s -H "X-Jairouter-Token: $TOKEN" \
  "http://localhost:8080/api/security/audit/extended/security-events?page=0&size=10" | jq

# 3. 扩展统计
curl -s -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/api/security/audit/extended/statistics/extended | jq
```

#### 解决方案

**打开审计并保留留存窗口：**

```yaml
jairouter:
  security:
    audit:
      enabled: true       # 默认 true
      retentionDays: 30   # 已存事件的清理窗口
```

审计事件写入数据库（表 `security_audit`），**不写日志文件**：`logback-audit.xml` 没有被
`logback-spring.xml` 引用，所以 `logs/security-audit.log` 永远不会产生。若还需要落盘，请在
`logback-spring.xml` 里自己加 appender —— 不存在 `jairouter.security.audit.file` 这类开关。

**审计日志轮转属于 Logback 的事，不是配置键。** 随包的 `logback-spring.xml` 已经为
`jairouter-all.log` / `jairouter-error.log` / `jairouter-structured.log` 配好了轮转；要改就改这个
文件，别去找 `logging.logback.rollingpolicy.*`，它对自定义 XML 不生效。

## 上游响应格式问题

### 问题 21: 上游返回 200 但响应体不可解析（502 `UPSTREAM_RESPONSE_INVALID`）

**现象**：调用返回 `502`，错误码 `UPSTREAM_RESPONSE_INVALID`，消息「无法解析下游服务响应」。

**原因**：上游实例返回了 HTTP 200，但响应体不是合法 JSON —— 典型是 WAF 拦截页、网关错误页、
HTML 登录跳转页插在了模型 API 前面。网关无法把它变成模型响应，按「响应格式错误」处理。

**行为语义**（issue #1435）：

- 对调用方固定返回 `502` + 错误码 `UPSTREAM_RESPONSE_INVALID`；
- 最多换实例重试 **1 次**（首次失败可能只是单实例被拦截）；第二次仍失败立即返回，不再换实例；
- **不计入实例熔断**（不会把健康实例打进熔断），但有独立指标
  `jairouter_upstream_format_errors_total`（标签 `adapter`、`instance`）；
- 出于安全考虑（#1352），错误体不回显上游内容；正文摘要只进服务端日志（只记长度与摘要，#725）。

**怎么查**：

1. 在服务端日志搜「无法解析下游服务的响应体」—— 摘要行给出正文长度与前缀摘要（原文不入日志）；
2. 看指标 `jairouter_upstream_format_errors_total` 是否增长，按 `adapter` / `instance` 标签
   定位是单个实例还是全部实例；
3. 直接对实例的 `baseUrl` 发同样的请求（curl），看返回的到底是不是 JSON —— 若是 HTML / 纯文本，
   检查该实例前是否有 WAF 或反向代理改写了响应；
4. 若所有实例都返回非 JSON，多半是全局性问题（网关错误页、上游认证跳转），与网关的实例选择无关。

**与熔断的关系**：这类失败不计入熔断失败计数，所以连续多次也不会把实例打进 OPEN 状态；
坏实例的摘除依赖健康检查或手工摘除，而不是熔断器。

## 获得帮助

如果以上解决方案无法解决您的问题，请：

1. **查看详细日志**: 启用 DEBUG 级别日志获取更多信息
2. **搜索已知问题**: 在 [GitHub Issues](https://github.com/Lincoln-cn/JAiRouter/issues) 中搜索类似问题
3. **提交新问题**: 创建新的 Issue，包含详细的错误信息和环境描述
4. **参与社区讨论**: 在项目讨论区寻求帮助

### 问题报告模板
```markdown
## 问题描述
简要描述遇到的问题

## 环境信息
- Java 版本: 
- 操作系统: 
- JAiRouter 版本: 
- 部署方式: (Docker/直接运行)

## 复现步骤
1. 
2. 
3. 

## 期望行为
描述期望的正常行为

## 实际行为
描述实际发生的异常行为

## 错误日志
```
粘贴相关的错误日志
```

## 其他信息
任何其他可能有用的信息
```