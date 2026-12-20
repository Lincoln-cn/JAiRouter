# 配置校验规则

<!-- 版本信息 -->
> **文档版本**: 1.0.0
> **最后更新**: 2026-07-17
> **Git 提交**: ca98a2ee
> **作者**: Lincoln
<!-- /版本信息 -->

---

## 概述

JAiRouter 的配置校验分**两类**，时机与后果都不同：

| 时机 | 触发点 | 校验器 | 出错的后果 |
|---|---|---|---|
| **启动期** | `ApplicationReadyEvent` | `ConfigIntegrityValidator` · `SensitiveConfigValidator` · `AdapterReferenceValidator` | 完整性校验：**有错误即启动失败**；敏感值体检：**仅严格模式下**才失败；adapter 引用：默认只记录错误，严格模式才阻断 |
| **运行时 / 启动体检** | 保存/应用配置时，或 `@PostConstruct` | `ConfigurationValidator`（服务与实例）· `SamplingConfigurationValidator`（追踪采样）· `MonitoringConfigurationValidator`（启动体检，只记日志） | 由各调用点决定（见下节清单）；`SecurityConfigurationValidator` 目前无生产调用方，仅单测直接调用 |

> ⚠️ **本页已按代码重写（issue #374）**。此前的版本列了 7 条具名规则（`rate-limit-capacity`、
> `circuit-breaker-threshold`、`jwt-expiration`、`thread-pool-size` 等）、对应的 `export RATE_LIMIT_*`
> 示例，以及一个 `ConfigurationValidationRule` 扩展接口 —— **这三类内容在本仓都不存在**。
> 现在本页的每一条都能指到具体 `file:line`。

---

## 一、启动期校验

启动期校验由三个 `ApplicationListener<ApplicationReadyEvent>` 在**应用就绪后**各跑一次
（即校验失败时容器已经起来了，失败表现为**进程退出**）。另有 `MonitoringConfigurationValidator`
在 `@PostConstruct` 阶段做一次只记日志的启动体检（见第二节）。

### 总开关

| 键 | 默认值 | 作用范围 |
|---|---|---|
| `jairouter.config.validation.enabled` | `true` | 三个监听器都会读它；**读法略有差异**（见下） |
| `jairouter.config.validation.strict-mode` | `false` | 影响 `SensitiveConfigValidator` 与 `AdapterReferenceValidator` |

```yaml
jairouter:
  config:
    validation:
      enabled: true       # false ⇒ 三个启动期监听器都不工作
      strict-mode: false  # true ⇒ 敏感值体检与 adapter 引用校验的「错误」升级为启动失败
```

### 1. `ConfigIntegrityValidator` —— 发现错误即启动失败

`config/core/validator/ConfigIntegrityValidator.java`（`:36` 是类声明，`:70-71` 读开关）。
它把问题分成两个桶，然后（`:96-102`）：

- **有任何 error** ⇒ 逐条 `log.error` 后 **抛 `IllegalStateException("配置校验失败，存在 N 个错误")`**
  ⇒ 应用**启动失败**；
- **只有 warning** ⇒ 只打印日志，**不影响启动**。

规则表（取值集合与边界**逐条取自代码**，见 `:120-200`；白名单值来自 `ConfigurationValidator` 的单一真相源 `SUPPORTED_LOAD_BALANCER_TYPES` / `SUPPORTED_RATE_LIMIT_ALGORITHMS`）：

| 配置键 | 判定 | 级别 |
|---|---|---|
| `server.port` | 不在 `1`–`65535` | **错误** |
| `server.port` | `< 1024`（特权端口，可能需要 root） | 警告 |
| `model.load-balance.type` | 不在 `round-robin` · `weighted` · `least-connections` · `ip-hash` · `random` · `latency` · `consistent-hash` · `cost-aware` | **错误** |
| `model.rate-limit.algorithm`（仅当 `model.rate-limit.enabled=true`） | 不在 `token-bucket` · `leaky-bucket` · `sliding-window` · `warm-up` | **错误** |
| `model.circuit-breaker.failureThreshold`（仅当 `model.circuit-breaker.enabled=true`） | `≤ 0` | **错误** |
| 同上 | `> 100`（熔断器可能难以触发） | 警告 |
| `model.circuit-breaker.timeout`（仅当 `model.circuit-breaker.enabled=true`） | `≤ 0` | **错误** |
| 同上 | `> 300000`（毫秒，恢复可能缓慢） | 警告 |
| `store.type` | 不在 `jpa` · `h2` | **错误** |
| `monitoring.enabled` | `false`（建议生产启用监控） | 警告 |
| `jairouter.tracing.enabled` | `false`（建议生产启用追踪） | 警告 |

开关读法：它用 `@Value("${jairouter.config.validation.enabled:true}")` 注入（`:70-71`），
`false` 时打印一行「配置校验已禁用」后直接返回（`:75-78`）。

> 📌 该类的 javadoc 里也有一份规则清单。负载均衡类型（8 种）与限流算法（4 种）已与代码一致；
> 存储类型一行曾残留旧列表（`redis` · `memory`），已在本次审阅中改为 `jpa` · `h2`。本页按**代码**写。

### 2. `SensitiveConfigValidator` —— 敏感值体检（**默认只告警**）

`config/core/validator/SensitiveConfigValidator.java`。它是
`@ConditionalOnProperty(name = "jairouter.config.validation.enabled", havingValue = "true", matchIfMissing = true)`
（`:35`）—— 注意与上一个校验器的差异：**这一个在开关缺失时默认启用**。

检查三个**环境变量**（通过 Spring 占位符读，`${JWT_SECRET:}` 这种形态，`:40`、`:43`、`:46`）：

| 变量 | 未设置 | 长度不足 | 看起来是硬编码值 |
|---|---|---|---|
| `JWT_SECRET` | 严格模式：**错误**；否则：警告 | 建议 ≥32 字符，不足 ⇒ **错误**（严格模式）/ 警告 | **错误** |
| `INITIAL_ADMIN_PASSWORD` | 严格模式：**错误**；否则：警告（文案说明非生产环境首次初始化时会随机生成管理员口令、只在建库那次启动日志打印一次；生产 profile 下缺该环境变量会被启动门闩直接拒绝） | 建议 ≥8 字符，不足 ⇒ 警告 | 警告 |
| `GPUSTACK_API_TOKEN` | 警告（模型服务将无法认证） | — | 警告 |

「看起来是硬编码值」的判据（`isHardcodedSecret`，`:167`）：包含 `your-` / `placeholder` / `example` / `test` / `demo` /
`changeme`，或整值等于 `secret` / `password`（大小写不敏感）。

**失败语义（容易误解，按代码写清）**：`errors` 桶**一律打印**，但**只有 `strict-mode=true` 才阻断启动**
（打印与阻断解耦，issue #381 起）。也就是说：

- `strict-mode=false`（默认）：`warnings` 与 `errors` **都会打印**（错误级发现例如 `JWT_SECRET` 看起来是硬编码值
  现在**可见**），但**不阻止启动**；
- `strict-mode=true`：`errors` 非空 ⇒ 逐条 `log.error` + **启动失败**。

> 📌 **与生产启动门闩的关系**：`prod` / `production` profile 下，`JWT_SECRET` 与
> `INITIAL_ADMIN_PASSWORD` 的更严格判定发生得**更早**（`auth/security/config/StartupSecurityGate.java`
> 在 `CommandLineRunner` 阶段就 fail-fast，缺失、出厂默认值或强度不足都会让进程起不来）
> ⇒ 生产环境通常**跑不到**这个校验器。开发/测试环境才主要靠它给提示。

### 3. `AdapterReferenceValidator` —— adapter 引用体检（默认只报错、不拦启动）

`router/adapter/AdapterReferenceValidator.java`（`#638` 起）。在 `ApplicationReadyEvent` 阶段扫描
`model.adapter`（全局）、`model.services.*.adapter`（服务级）、`model.services.*.instances[].adapter`
（实例级），把每个名字与**已注册**的 adapter 清单比对一次。

**为什么需要它**：旧实现只在请求路径上解析 adapter（`AdapterRegistry.getAdapter`），名字写错时启动、
健康检查、`/v1/models` 全部正常，**只有真实流量命中才 500**；一个服务下多个实例只有个别写错时，
表现为「按权重随机一部分请求 500」，很容易被误判成上游抖动。

| 开关 | 默认 | 效果 |
|---|---|---|
| `jairouter.config.validation.enabled` | `true` | 关掉则本校验器整体跳过 |
| `jairouter.config.validation.strict-mode` | `false` | `true`：存在未注册引用 ⇒ **启动失败**；`false`：只逐条打 `ERROR` 日志并继续启动 |

日志/异常里的定位信息形如
`scope=instance service=chat instance=qwen3:4b adapter=openai-compat`，而请求期的异常消息也补齐了上下文
（`Unsupported adapter: xxx (service=chat, instance=qwen3:4b; registered=[...])`），可以直接看到可用取值。

> 默认不拦启动是刻意的取舍：升级瞬间因为一个拼写错误把存量部署拦在门口，代价高于「先起、再看日志」。
> 生产环境建议在预发就把 `strict-mode` 打开，或把 `adapter 引用校验通过` 这条 `INFO` 日志纳入启动检查。

---

## 二、运行时校验（配置 API 路径）

这些校验器多数挂在**配置变更**的调用点上；`MonitoringConfigurationValidator` 是启动期体检，
`SecurityConfigurationValidator` 目前在源码中没有任何生产调用方（仅两个单测直接调用）：

| 校验器 | 调用点 | 说明 |
|---|---|---|
| `config/core/ConfigurationValidator.java`（`:31`） | `config/controller/ServiceTypeController.java`（`:59` 注入，`:165` 调用 `validateServiceConfig`）· `router/factory/ComponentFactory.java`（`:35` 注入，`:141` `validateRateLimitConfig` / `:169` `validateLoadBalanceConfig`） | 服务/实例/负载均衡/限流配置校验；公开方法：`validateRateLimitConfig(RateLimitConfig)` `:77`、`validateLoadBalanceConfig(LoadBalanceConfig)` `:131`、`validateServiceAddress` `:161`、`validateServiceConfig` `:511` |
| `auth/security/config/SecurityConfigurationValidator.java`（`:24`） | 生产代码无调用方（仅单测 `SecurityConfigurationValidatorTest` / `SecurityConfigurationValidatorDefaultSecretTest`） | 安全配置的校验（`validateConfiguration(SecurityProperties)` `:58` 返回 `ValidationResult`），当前未接入保存或启动路径 |
| `monitor/monitoring/config/MonitoringConfigurationValidator.java`（`:17`） | `@PostConstruct validateConfiguration()`（无保存路径调用点） | 监控配置体检：只 `log.warn` / `log.error`，异常被捕获，**不阻断启动** |
| `monitor/tracing/config/SamplingConfigurationValidator.java`（`:21`） | `config/core/manager/TracingConfigManager.java`（`:182` 调用） | 追踪采样规则校验；`config/core/ConfigurationService.java` 只在 `:105` / `:134` / `:149` 持有该字段，未调用 |

各调用点如何处置校验结果（拒绝保存 / 返回错误 / 仅告警）由调用点自己决定，本页只做**清单**；
逐条后果以各自 `javadoc` 与调用点代码为准。

---

## 三、如何禁用 / 如何开启严格模式

```yaml
# 关闭三个启动期监听器（不推荐：等于放弃启动期体检）
jairouter:
  config:
    validation:
      enabled: false

# 只开启严格模式（让敏感值体检的「错误」真正阻止启动）
jairouter:
  config:
    validation:
      strict-mode: true
```

环境变量形态（Spring Boot 的宽松绑定，等价于上面的 YAML）：

```bash
export JAIRouter_CONFIG_VALIDATION_ENABLED=true
export JAIRouter_CONFIG_VALIDATION_STRICT_MODE=true
```

> ⚠️ 注意：`strict-mode` 影响两个校验器 —— `SensitiveConfigValidator`（敏感值的「错误」是否阻断启动）
> 与 `AdapterReferenceValidator`（adapter 引用错误是否阻断启动）。`ConfigIntegrityValidator` 的错误
> 一直是「启动失败」，没有严格模式开关。

---

## 四、如何扩展（按**真实**形态）

本仓**没有** `ConfigurationValidationRule` 之类的接口。要加一个启动期校验，可照 `ConfigIntegrityValidator` 的形态写：

```java
@Component
public class MyConfigValidator implements ApplicationListener<ApplicationReadyEvent> {

    private static final Logger log = LoggerFactory.getLogger(MyConfigValidator.class);

    @Value("${jairouter.config.validation.enabled:true}")
    private boolean validationEnabled;

    @Override
    public void onApplicationEvent(ApplicationReadyEvent event) {
        if (!validationEnabled) {
            return;
        }
        // 自行收集 errors / warnings；要在错误时阻止启动，就抛异常（模板见 ConfigIntegrityValidator:102）
        log.info("✓ 自定义校验完成");
    }
}
```

**要点**：

1. 用 `@Component` + `ApplicationListener<ApplicationReadyEvent>` 注册（本仓三个真实监听器都是这个形态）；
2. 需要「错误即启动失败」时抛 `IllegalStateException`（`ConfigIntegrityValidator` 的做法）；
   只提示不阻断就只 `log.warn`；
3. 请**顺手读一下 `jairouter.config.validation.enabled`**，让总开关对自定义校验同样有效。

---

## 五、排查

| 现象 | 原因与处置 |
|---|---|
| 启动失败，日志里 `配置错误` 段列出条目 | `ConfigIntegrityValidator` 的 error 桶非空 —— 按条目修配置（`:101` 会给出条数） |
| 启动失败，日志里 `敏感配置校验失败` | `strict-mode=true` 且 `SensitiveConfigValidator` 的 error 桶非空（缺 `JWT_SECRET` / 长度不足 / 硬编码值） |
| 日志有 `⚠️` 但没有启动失败 | warning 桶只提示不阻断（完整性校验与敏感值体检都是） |
| 设置了 `JWT_SECRET` 却仍报「未设置」 | 该值通过 `${JWT_SECRET:}` 读**环境变量**；只在 YAML 里写等价属性不会命中它（生产门闩同理，见「与生产启动门闩的关系」） |
| 改了环境变量但校验结果没变 | 敏感值体检只在 `ApplicationReadyEvent` 跑一次 ⇒ 需重启进程 |
| 想把校验降级为提示 | 去掉 `strict-mode`（敏感值体检默认就只告警）；`ConfigIntegrityValidator` 的错误无法降级，只能改对配置或用 `enabled=false` 整体关闭 |

---

## 相关代码

| 文件 | 作用 |
|---|---|
| `config/core/validator/ConfigIntegrityValidator.java` | 启动期完整性校验；错误 ⇒ 启动失败 |
| `config/core/validator/SensitiveConfigValidator.java` | 启动期敏感值体检；默认只告警，严格模式下失败 |
| `config/core/ConfigurationValidator.java` | 运行时配置校验（服务/实例/负载均衡/限流）；其静态白名单也是启动期校验的单一真相源 |
| `config/core/manager/TracingConfigManager.java` · `monitor/tracing/config/SamplingConfigurationValidator.java` | 追踪采样规则校验 |
| `monitor/monitoring/config/MonitoringConfigurationValidator.java` | `@PostConstruct` 启动体检，只记日志 |
| `auth/security/config/SecurityConfigurationValidator.java` | 安全配置校验（目前仅单测调用，未接入生产路径） |
| `auth/security/config/StartupSecurityGate.java` · `StartupSecretKeyChecker.java` | 生产 profile 的启动门闩（比上述体检更早、更严） |

## 相关文档

- [配置参考](index.md)
- [部署 · 生产环境](../deployment/production.md)
- [故障排查 · 常见问题](../troubleshooting/common-issues.md)
