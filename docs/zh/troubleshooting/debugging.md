# 调试指南

<!-- 版本信息 -->
> **文档版本**: 1.0.3  
> **最后更新**: 2026-09-15  
> **Git 提交**: 61384b4a  
> **作者**: Lincoln
<!-- /版本信息 -->



本文档提供 JAiRouter 的调试技巧、工具使用和问题定位方法。

## 调试环境配置

### 开发环境调试

#### 启用调试模式
```yaml
# application.yml（或使用环境变量 SPRING_PROFILES_ACTIVE=dev）
spring:
  profiles:
    active: dev
```

```yaml
# application-dev.yml（日志级别；debug 可选设为 true 以开启 Spring Boot 自动配置调试报告）
logging:
  level:
    org.unreal.modelrouter: DEBUG
    org.springframework.web: DEBUG
    reactor.netty: DEBUG

debug: true
```

#### IDE 调试配置

**IntelliJ IDEA**
```
Run/Debug Configurations:
- Main class: org.unreal.modelrouter.ModelRouterApplication
- VM options: -Dspring.profiles.active=dev -Xdebug -Xrunjdwp:transport=dt_socket,server=y,suspend=n,address=5005
- Program arguments: --debug
- Environment variables: SPRING_PROFILES_ACTIVE=dev
```

**VS Code**
```json
{
  "type": "java",
  "name": "Debug JAiRouter",
  "request": "launch",
  "mainClass": "org.unreal.modelrouter.ModelRouterApplication",
  "projectName": "model-router",
  "args": "--debug",
  "vmArgs": "-Dspring.profiles.active=dev",
  "env": {
    "SPRING_PROFILES_ACTIVE": "dev"
  }
}
```

### 远程调试

#### 启用远程调试
```bash
# 启动应用时添加调试参数
java -agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005 \
     -jar target/model-router-*.jar
```

#### Docker 远程调试
```yaml
# docker-compose-debug.yml
version: '3.8'
services:
  jairouter:
    image: sodlinken/jairouter:latest
    ports:
      - "8080:8080"
      - "5005:5005"  # 调试端口
    environment:
      - JAVA_OPTS=-agentlib:jdwp=transport=dt_socket,server=y,suspend=n,address=*:5005
      - SPRING_PROFILES_ACTIVE=dev
```

## 日志调试

### 日志级别配置

#### 全局日志配置
```yaml
# application.yml
logging:
  level:
    root: INFO
    org.unreal.modelrouter: DEBUG
    org.springframework: INFO
    reactor: DEBUG
```

日志文件、滚动策略和输出格式由 `src/main/resources/logback-spring.xml` 固定，`logging.pattern.*` / `logging.file.*` 不会改变本项目的日志输出。当前配置写出的文件：

- `logs/jairouter-all.log`（主日志）
- `logs/jairouter-error.log`（仅 ERROR）
- `logs/jairouter-structured.log`（`PatternLayout` 的 `%msg%n`，仅消息正文，**不是 JSON**）
- JSON 结构化事件流由 `TracingLogbackAppender` 写到标准输出（`dev`/`test`/`json-logs` profile）

#### 动态调整日志级别

`/actuator/loggers` **默认不在暴露列表**（基础配置的 `management.endpoints.web.exposure.include` 只有 `health,info,metrics,prometheus`）。`dev` profile 默认 `include: "*"`；其他环境需把 `loggers` 加入 `management.endpoints.web.exposure.include`。该端点位于 `/actuator/**` 下，还需携带 ADMIN 角色的 JWT（`$TOKEN` 的取法见 [故障排查索引](index.md)）。

```bash
# 运行时调整日志级别（先按索引取得 ADMIN JWT 并导出 TOKEN）
curl -X POST http://localhost:8080/actuator/loggers/org.unreal.modelrouter \
  -H "X-Jairouter-Token: $TOKEN" \
  -H "Content-Type: application/json" \
  -d '{"configuredLevel": "DEBUG"}'

# 查看当前日志级别
curl -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/loggers/org.unreal.modelrouter
```

### 结构化日志

#### 添加追踪 ID
```java
@Component
public class TraceIdFilter implements WebFilter {
    
    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        String traceId = UUID.randomUUID().toString().substring(0, 8);
        
        return chain.filter(exchange)
            .contextWrite(Context.of("traceId", traceId))
            .doOnEach(ReactiveUtils.addToMDC("traceId", traceId));
    }
}
```

#### 关键点日志记录
```java
@Service
public class LoadBalancerService {
    private static final Logger log = LoggerFactory.getLogger(LoadBalancerService.class);
    
    public ServiceInstance selectInstance(String serviceType, String clientInfo) {
        log.debug("Selecting instance for service: {}, client: {}", serviceType, clientInfo);
        
        List<ServiceInstance> instances = getAvailableInstances(serviceType);
        log.debug("Available instances: {}", instances.size());
        
        ServiceInstance selected = loadBalancer.selectInstance(instances, clientInfo);
        log.info("Selected instance: {} for service: {}", 
                selected != null ? selected.getName() : "null", serviceType);
        
        return selected;
    }
}
```

### 日志分析工具

#### 实时日志监控
```bash
# 实时查看主日志
tail -f logs/jairouter-all.log

# 过滤错误/异常
tail -f logs/jairouter-all.log | grep -i "error\|exception"

# 统计错误数量
grep -c "ERROR" logs/jairouter-all.log

# 查看最近的错误（jairouter-error.log 仅记录 ERROR）
tail -n 10 logs/jairouter-error.log
```

## 网络调试

### HTTP 请求调试

#### 使用 curl 调试

`/v1/**` 需要 API Key，默认头名 `X-API-Key`；`Authorization` 不参与网关认证（原样透传给下游）。下面的示例把 `<your-api-key>` 换成你的 API Key。

```bash
# 详细输出模式
curl -v -X POST http://localhost:8080/v1/chat/completions \
  -H "X-API-Key: <your-api-key>" \
  -H "Content-Type: application/json" \
  -d '{"model":"test","messages":[{"role":"user","content":"hello"}]}'

# 显示响应头
curl -I http://localhost:8080/actuator/health

# 测试连接时间（匿名健康端点）
curl -w "@curl-format.txt" -o /dev/null -s http://localhost:8080/actuator/health

# curl-format.txt
#      time_namelookup:  %{time_namelookup}s\n
#         time_connect:  %{time_connect}s\n
#      time_appconnect:  %{time_appconnect}s\n
#     time_pretransfer:  %{time_pretransfer}s\n
#        time_redirect:  %{time_redirect}s\n
#   time_starttransfer:  %{time_starttransfer}s\n
#                      ----------\n
#           time_total:  %{time_total}s\n
```

#### 使用 httpie 调试
```bash
# 安装 httpie
pip install httpie

# 发送请求
http POST localhost:8080/v1/chat/completions \
  'X-API-Key: <your-api-key>' \
  Content-Type:application/json \
  model=test \
  messages:='[{"role":"user","content":"hello"}]'

# 显示详细信息
http --print=HhBb POST localhost:8080/v1/chat/completions \
  'X-API-Key: <your-api-key>' \
  Content-Type:application/json \
  model=test \
  messages:='[{"role":"user","content":"hello"}]'
```

### 网络连接调试

#### 端口和连接检查
```bash
# 检查端口监听
netstat -tlnp | grep :8080

# 检查连接状态
ss -tuln | grep :8080

# 测试端口连通性
telnet localhost 8080

# 检查防火墙
# Ubuntu/Debian
sudo ufw status

# CentOS/RHEL
sudo firewall-cmd --list-all
```

#### 网络抓包分析
```bash
# 使用 tcpdump 抓包
sudo tcpdump -i any -w jairouter.pcap port 8080

# 使用 wireshark 分析
wireshark jairouter.pcap

# 分析 HTTP 流量
sudo tcpdump -i any -A -s 0 port 8080
```

## JVM 调试

### 内存调试

#### 堆内存分析
```bash
# 查看堆内存使用
jstat -gc <pid>

# 生成堆转储
jmap -dump:format=b,file=heap.hprof <pid>

# 分析堆转储
# 使用 VisualVM 或 Eclipse MAT（jhat 自 JDK 9 起已移除）

# 查看对象统计
jmap -histo <pid> | head -20
```

#### 内存泄漏检测
```bash
# 启用内存泄漏检测
java -XX:+HeapDumpOnOutOfMemoryError \
     -XX:HeapDumpPath=/tmp/heapdump.hprof \
     -Xlog:gc:gc.log \
     -jar target/model-router-*.jar

# 分析 GC 日志
# 使用 GCViewer 或在线工具分析 gc.log
```

### 线程调试

#### 线程转储分析
```bash
# 生成线程转储
jstack <pid> > threads.dump

# 或使用 jcmd
jcmd <pid> Thread.print > threads.dump

# 分析死锁
grep -A 5 -B 5 "deadlock" threads.dump

# 分析线程状态
grep "java.lang.Thread.State" threads.dump | sort | uniq -c
```

#### 线程监控
```java
@Component
public class ThreadMonitor {
    private static final Logger log = LoggerFactory.getLogger(ThreadMonitor.class);
    
    @Scheduled(fixedRate = 60000) // 每分钟检查一次
    public void monitorThreads() {
        ThreadMXBean threadBean = ManagementFactory.getThreadMXBean();
        
        long[] deadlockedThreads = threadBean.findDeadlockedThreads();
        if (deadlockedThreads != null) {
            log.error("检测到死锁线程: {}", Arrays.toString(deadlockedThreads));
        }
        
        int threadCount = threadBean.getThreadCount();
        int peakThreadCount = threadBean.getPeakThreadCount();
        
        log.debug("当前线程数: {}, 峰值线程数: {}", threadCount, peakThreadCount);
        
        if (threadCount > 200) {
            log.warn("线程数过多: {}", threadCount);
        }
    }
}
```

### 性能调试

#### CPU 性能分析
```bash
# 使用 Java Flight Recorder
java -XX:+FlightRecorder \
     -XX:StartFlightRecording=duration=60s,filename=profile.jfr \
     -jar target/model-router-*.jar

# 分析 JFR 文件
jfr print --events CPULoad profile.jfr
jfr print --events JavaMonitorEnter profile.jfr

# 使用 async-profiler
java -jar async-profiler.jar -d 60 -f profile.html <pid>
```

#### 方法级性能分析
```java
@Component
public class PerformanceMonitor {
    private static final Logger log = LoggerFactory.getLogger(PerformanceMonitor.class);
    
    @Around("@annotation(Monitored)")
    public Object monitor(ProceedingJoinPoint joinPoint) throws Throwable {
        long startTime = System.currentTimeMillis();
        String methodName = joinPoint.getSignature().getName();
        
        try {
            Object result = joinPoint.proceed();
            long duration = System.currentTimeMillis() - startTime;
            
            if (duration > 1000) {
                log.warn("方法 {} 执行时间过长: {}ms", methodName, duration);
            } else {
                log.debug("方法 {} 执行时间: {}ms", methodName, duration);
            }
            
            return result;
        } catch (Exception e) {
            long duration = System.currentTimeMillis() - startTime;
            log.error("方法 {} 执行失败，耗时: {}ms", methodName, duration, e);
            throw e;
        }
    }
}

@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
public @interface Monitored {
}
```

## 响应式调试

### Reactor 调试

#### 启用调试模式
```java
@SpringBootApplication
public class ModelRouterApplication {
    
    public static void main(String[] args) {
        // 启用 Reactor 调试
        Hooks.onOperatorDebug();
        
        SpringApplication.run(ModelRouterApplication.class, args);
    }
}
```

#### 响应式流调试
```java
@Service
public class ChatService {
    private static final Logger log = LoggerFactory.getLogger(ChatService.class);
    
    public Mono<String> processChat(String request) {
        return Mono.fromCallable(() -> request)
            .doOnSubscribe(s -> log.debug("开始处理聊天请求"))
            .doOnNext(req -> log.debug("处理请求: {}", req))
            .flatMap(this::callBackend)
            .doOnSuccess(response -> log.debug("后端响应: {}", response))
            .doOnError(error -> log.error("处理失败", error))
            .doFinally(signal -> log.debug("处理完成: {}", signal));
    }
    
    private Mono<String> callBackend(String request) {
        return webClient.post()
            .uri("/v1/chat/completions")
            .bodyValue(request)
            .retrieve()
            .bodyToMono(String.class)
            .timeout(Duration.ofSeconds(30))
            .onErrorMap(TimeoutException.class, 
                ex -> new ServiceException("后端服务超时", ex));
    }
}
```

#### 背压调试
```java
@Component
public class BackpressureMonitor {
    private static final Logger log = LoggerFactory.getLogger(BackpressureMonitor.class);
    
    public Flux<String> processStream(Flux<String> input) {
        return input
            .onBackpressureBuffer(1000, 
                dropped -> log.warn("背压缓冲区满，丢弃元素: {}", dropped))
            .doOnRequest(n -> log.debug("请求 {} 个元素", n))
            .doOnCancel(() -> log.debug("流被取消"))
            .map(this::processItem);
    }
}
```

## 配置调试

### 配置验证

#### 配置属性检查

`/actuator/configprops` 与 `/actuator/env` **默认不在暴露列表**（基础配置的 `management.endpoints.web.exposure.include` 只有 `health,info,metrics,prometheus`）；需先把它们加入 `management.endpoints.web.exposure.include`（`dev` profile 的 `*` 已包含），并携带 ADMIN 角色的 JWT（`$TOKEN` 的取法见 [故障排查索引](index.md)）。

```bash
# 查看所有配置属性
curl -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/configprops | jq

# 查看环境变量
curl -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/env | jq

# 查看特定配置
curl -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/env/model.services | jq
```

#### 配置绑定调试
```java
@ConfigurationProperties(prefix = "model")
@Validated
@Data
public class ModelConfiguration {
    
    @PostConstruct
    public void validate() {
        log.info("模型配置加载完成: {}", this);
        
        if (services == null || services.isEmpty()) {
            throw new IllegalStateException("至少需要配置一个服务");
        }
        
        services.forEach((type, config) -> {
            if (config.getInstances() == null || config.getInstances().isEmpty()) {
                throw new IllegalStateException("服务 " + type + " 至少需要一个实例");
            }
        });
    }
}
```

### 动态配置调试

#### 配置更新追踪
```java
@Component
public class ConfigurationChangeListener {
    private static final Logger log = LoggerFactory.getLogger(ConfigurationChangeListener.class);
    
    @EventListener
    public void handleConfigurationChange(ConfigurationChangeEvent event) {
        log.info("配置变更: 类型={}, 键={}, 旧值={}, 新值={}", 
                event.getType(), event.getKey(), event.getOldValue(), event.getNewValue());
    }
}
```

## 调试工具集成

### Spring Boot Actuator

#### 启用调试端点
```yaml
management:
  endpoints:
    web:
      exposure:
        include: "*"
  endpoint:
    health:
      show-details: always
    env:
      show-values: always
```

#### 自定义健康检查
```java
@Component
public class BackendHealthIndicator implements HealthIndicator {
    
    @Override
    public Health health() {
        try {
            // 检查后端服务健康状态
            boolean isHealthy = checkBackendHealth();
            
            if (isHealthy) {
                return Health.up()
                    .withDetail("backend", "All services are healthy")
                    .build();
            } else {
                return Health.down()
                    .withDetail("backend", "Some services are unhealthy")
                    .build();
            }
        } catch (Exception e) {
            return Health.down(e)
                .withDetail("error", e.getMessage())
                .build();
        }
    }
}
```

### 外部调试工具

#### Zipkin 链路追踪

项目使用 OpenTelemetry 导出追踪数据，不依赖 Spring Cloud Sleuth。在 `config/tracing/tracing-base.yml` 中通过 `jairouter.tracing.*` 配置（下例开启 Zipkin 导出并全采样）：

```yaml
jairouter:
  tracing:
    sampling:
      ratio: 1.0   # 开发环境可按需调高；仓库默认值 0.1
    exporter:
      type: zipkin
      zipkin:
        endpoint: http://zipkin:9411/api/v2/spans
```

#### Prometheus 监控
```java
@Component
public class CustomMetrics {
    private final Counter requestCounter;
    private final Timer requestTimer;
    
    public CustomMetrics(MeterRegistry meterRegistry) {
        this.requestCounter = Counter.builder("jairouter.requests.custom")
            .description("自定义请求计数器")
            .register(meterRegistry);
            
        this.requestTimer = Timer.builder("jairouter.request.duration.custom")
            .description("自定义请求耗时")
            .register(meterRegistry);
    }
    
    public void recordRequest(String serviceType, Duration duration) {
        requestCounter.increment(Tags.of("service", serviceType));
        requestTimer.record(duration, Tags.of("service", serviceType));
    }
}
```

## 调试最佳实践

### 1. 分层调试策略

#### 网络层调试
- 使用网络抓包工具分析请求/响应
- 检查 DNS 解析和连接建立
- 验证 SSL/TLS 握手过程

#### 应用层调试
- 添加关键路径的日志记录
- 使用断点调试业务逻辑
- 监控方法执行时间

#### 数据层调试
- 检查配置数据的加载和解析
- 验证数据转换和序列化
- 监控缓存命中率

### 2. 问题定位流程

#### 快速定位
1. 检查应用健康状态
2. 查看最近的错误日志
3. 验证配置是否正确
4. 测试网络连通性

#### 深入分析
1. 启用详细日志记录
2. 使用性能分析工具
3. 分析内存和线程状态
4. 进行压力测试验证

### 3. 调试环境管理

#### 开发环境
```yaml
# application-dev.yml
logging:
  level:
    org.unreal.modelrouter: DEBUG
    
management:
  endpoints:
    web:
      exposure:
        include: "*"
```

Reactor Netty 访问日志不是 Spring YAML 配置键，而是 JVM 系统属性：在启动参数加 `-Dreactor.netty.http.server.accessLogEnabled=true`（Docker 场景可放进 `JAVA_OPTS`）。

#### 测试环境
```yaml
# application-test.yml
logging:
  level:
    org.unreal.modelrouter: INFO
    
management:
  endpoints:
    web:
      exposure:
        include: "health,info,metrics"
```

#### 生产环境
```yaml
# application-prod.yml
logging:
  level:
    org.unreal.modelrouter: WARN
    
management:
  endpoints:
    web:
      exposure:
        include: "health,info,prometheus,threaddump"
```

### 4. 调试工具箱

#### 必备工具
- **curl/httpie**: HTTP 请求测试
- **jstack/jmap**: JVM 调试
- **tcpdump/wireshark**: 网络分析
- **ab/wrk**: 性能测试

#### 推荐工具
- **VisualVM**: JVM 性能分析
- **Eclipse MAT**: 内存分析
- **async-profiler**: CPU 性能分析
- **Arthas**: 在线诊断工具

通过掌握这些调试技巧和工具，可以快速定位和解决 JAiRouter 运行中遇到的各种问题。
