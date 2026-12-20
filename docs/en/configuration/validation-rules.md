# Configuration Validation Rules

<!-- 版本信息 -->
> **Doc Version**: 1.0.0
> **Last Updated**: 2026-07-17
> **Git Commit**: ca98a2ee
> **Author**: Lincoln
<!-- /版本信息 -->

---

## Overview

Configuration validation in JAiRouter comes in **two kinds**, with different timing and consequences:

| Timing | Trigger | Validators | Consequence of a finding |
|---|---|---|---|
| **Startup** | `ApplicationReadyEvent` | `ConfigIntegrityValidator` · `SensitiveConfigValidator` · `AdapterReferenceValidator` | Integrity: **any error fails startup**; sensitive values: fails **only in strict mode**; adapter references: errors logged, blocked only in strict mode |
| **Runtime / startup check-up** | when configuration is saved/applied, or `@PostConstruct` | `ConfigurationValidator` (services & instances) · `SamplingConfigurationValidator` (tracing) · `MonitoringConfigurationValidator` (startup check-up, logs only) | Decided by each call site (see the inventory below); `SecurityConfigurationValidator` currently has no production callers (only tests) |

> ⚠️ **This page was rewritten from the code (issue #374).** The previous version listed 7 named rules
> (`rate-limit-capacity`, `circuit-breaker-threshold`, `jwt-expiration`, `thread-pool-size`, …), matching
> `export RATE_LIMIT_*` examples, and a `ConfigurationValidationRule` extension interface — **none of those
> three exist in this repository**. Every statement below can be traced to a `file:line`.

---

## 1. Startup validation

Three `ApplicationListener<ApplicationReadyEvent>` beans run **once the context is
ready** (so a failure shows up as the **process exiting**). In addition, `MonitoringConfigurationValidator`
performs a log-only startup check-up at `@PostConstruct` (see section 2).

### Master switches

| Property | Default | Scope |
|---|---|---|
| `jairouter.config.validation.enabled` | `true` | Read by all three listeners; **read slightly differently** (see below) |
| `jairouter.config.validation.strict-mode` | `false` | Governs whether findings block startup in `SensitiveConfigValidator` and `AdapterReferenceValidator` |

```yaml
jairouter:
  config:
    validation:
      enabled: true       # false => none of the three startup listeners runs
      strict-mode: false  # true  => sensitive-value and adapter-reference findings become startup failures
```

### 1.1 `ConfigIntegrityValidator` — any error fails the startup

`config/core/validator/ConfigIntegrityValidator.java` (class at `:36`, switch read at `:70-71`).
Findings go into two buckets and then (`:96-102`):

- **any error** ⇒ log each one, then **throw `IllegalStateException("配置校验失败，存在 N 个错误")`**
  ⇒ the application **fails to start**;
- **warnings only** ⇒ logged, **startup is unaffected**.

Rules (value sets and bounds are taken **from the code**, `:120-200`; the whitelists come from the single source of truth in `ConfigurationValidator`: `SUPPORTED_LOAD_BALANCER_TYPES` / `SUPPORTED_RATE_LIMIT_ALGORITHMS`):

| Property | Check | Level |
|---|---|---|
| `server.port` | outside `1`–`65535` | **error** |
| `server.port` | `< 1024` (privileged port, may need root) | warning |
| `model.load-balance.type` | not in `round-robin` · `weighted` · `least-connections` · `ip-hash` · `random` · `latency` · `consistent-hash` · `cost-aware` | **error** |
| `model.rate-limit.algorithm` (only when `model.rate-limit.enabled=true`) | not in `token-bucket` · `leaky-bucket` · `sliding-window` · `warm-up` | **error** |
| `model.circuit-breaker.failureThreshold` (only when `model.circuit-breaker.enabled=true`) | `≤ 0` | **error** |
| same | `> 100` (the breaker may be hard to trip) | warning |
| `model.circuit-breaker.timeout` (only when `model.circuit-breaker.enabled=true`) | `≤ 0` | **error** |
| same | `> 300000` (ms; recovery may be slow) | warning |
| `store.type` | not in `jpa` · `h2` | **error** |
| `monitoring.enabled` | `false` (monitoring is recommended in production) | warning |
| `jairouter.tracing.enabled` | `false` (tracing is recommended in production) | warning |

How it reads the switch: `@Value("${jairouter.config.validation.enabled:true}")` (`:70-71`); when `false` it logs
one line and returns immediately (`:75-78`).

> 📌 The class javadoc also carries its own rule list. The load-balancer types (8) and rate-limit algorithms (4)
> now match the code; the store-type line still had the old list (`redis` · `memory`) and was corrected to
> `jpa` · `h2` during this review. This page follows the **code**.

### 1.2 `SensitiveConfigValidator` — sensitive-value check-up (**warnings only by default**)

`config/core/validator/SensitiveConfigValidator.java`. It is
`@ConditionalOnProperty(name = "jairouter.config.validation.enabled", havingValue = "true", matchIfMissing = true)`
(`:35`) — note the difference from the validator above: **this one is enabled when the switch is absent**.

It checks three **environment variables** (read through Spring placeholders of the form `${JWT_SECRET:}`,
`:40`, `:43`, `:46`):

| Variable | Missing | Too short | Looks hard-coded |
|---|---|---|---|
| `JWT_SECRET` | strict mode: **error**; otherwise: warning | ≥32 chars recommended; shorter ⇒ **error** (strict) / warning | **error** |
| `INITIAL_ADMIN_PASSWORD` | strict mode: **error**; otherwise: warning (the message states that a non-production first start generates a random admin password and prints it only once at account-creation time; the production profile is rejected by the startup gate when this variable is missing) | ≥8 chars recommended; shorter ⇒ warning | warning |
| `GPUSTACK_API_TOKEN` | warning (model services cannot authenticate) | — | warning |

"Looks hard-coded" (`isHardcodedSecret`, `:167`): contains `your-` / `placeholder` / `example` / `test` / `demo` / `changeme`,
or equals `secret` / `password` (case-insensitive).

**Failure semantics (easy to misread — this is what the code does)**: the `errors` bucket is **always printed**,
but it only blocks startup when `strict-mode=true` (printing and blocking are decoupled, since issue #381).
Therefore:

- `strict-mode=false` (default): both `warnings` and `errors` **are printed** (error-level findings such as a
  hard-coded-looking `JWT_SECRET` are now **visible**), but they do **not** block startup;
- `strict-mode=true`: a non-empty `errors` bucket ⇒ each entry is logged with `log.error` and the
  **startup fails**.

> 📌 **Relation to the production startup gate**: under the `prod` / `production` profile, stricter checks on
> `JWT_SECRET` and `INITIAL_ADMIN_PASSWORD` happen **earlier** — `auth/security/config/StartupSecurityGate.java`
> fails fast during the `CommandLineRunner` phase (missing value, factory default, or weak strength all abort
> the process). Production therefore usually **never reaches** this validator; it mainly helps in
> dev/test environments.

### 1.3 `AdapterReferenceValidator` — adapter-reference check-up (**errors logged, startup not blocked by default**)

`router/adapter/AdapterReferenceValidator.java` (since `#638`). During `ApplicationReadyEvent` it walks
`model.adapter` (global), `model.services.*.adapter` (service level) and
`model.services.*.instances[].adapter` (instance level) and compares every name against the **registered**
adapter list exactly once.

**Why it exists**: before this, adapters were only resolved on the request path
(`AdapterRegistry.getAdapter`). A typo therefore left startup, health checks and `/v1/models` all healthy and
surfaced as a 500 **only when real traffic hit that service/instance**; with several instances under one
service, only the misconfigured ones failed, which looks like random upstream flakiness.

| Switch | Default | Effect |
|---|---|---|
| `jairouter.config.validation.enabled` | `true` | turn it off to skip this validator entirely |
| `jairouter.config.validation.strict-mode` | `false` | `true`: an unknown reference **fails the startup**; `false`: one `ERROR` line per finding and startup continues |

Log/exception entries carry the location, e.g.
`scope=instance service=chat instance=qwen3:4b adapter=openai-compat`, and the request-time exception now
includes context too (`Unsupported adapter: xxx (service=chat, instance=qwen3:4b; registered=[...])`).

> Not blocking startup by default is deliberate: bricking an existing deployment over a single typo during an
> upgrade costs more than starting up and reading the log. For production, enable `strict-mode` in staging, or
> watch for the `adapter 引用校验通过` `INFO` line as part of the startup check.

---

## 2. Runtime validation (configuration-API path)

Most of these validators are wired into **configuration-change** call sites; `MonitoringConfigurationValidator` is a startup check-up, and `SecurityConfigurationValidator` currently has no production callers in the source tree (only two unit tests call it directly):

| Validator | Call sites | Notes |
|---|---|---|
| `config/core/ConfigurationValidator.java` (`:31`) | `config/controller/ServiceTypeController.java` (injected at `:59`, calls `validateServiceConfig` at `:165`) · `router/factory/ComponentFactory.java` (injected at `:35`, `validateRateLimitConfig` at `:141` / `validateLoadBalanceConfig` at `:169`) | Service / instance / load-balance / rate-limit validation; public methods: `validateRateLimitConfig(RateLimitConfig)` `:77`, `validateLoadBalanceConfig(LoadBalanceConfig)` `:131`, `validateServiceAddress` `:161`, `validateServiceConfig` `:511` |
| `auth/security/config/SecurityConfigurationValidator.java` (`:24`) | No production callers (only `SecurityConfigurationValidatorTest` / `SecurityConfigurationValidatorDefaultSecretTest`) | Security configuration validation (`validateConfiguration(SecurityProperties)` `:58` returns `ValidationResult`), not wired into any save or startup path yet |
| `monitor/monitoring/config/MonitoringConfigurationValidator.java` (`:17`) | `@PostConstruct validateConfiguration()` (no save-path call site) | Monitoring configuration check-up: `log.warn` / `log.error` only, exceptions are caught and do **not** block startup |
| `monitor/tracing/config/SamplingConfigurationValidator.java` (`:21`) | `config/core/manager/TracingConfigManager.java` (called at `:182`) | Tracing sampling-rule validation; `config/core/ConfigurationService.java` only holds the field (`:105` / `:134` / `:149`) and never calls it |

What each call site does with a validation result (reject the save / return an error / just warn) is decided by
that call site; this page is an **inventory** only. Per-rule consequences follow each validator's javadoc and
call-site code.

---

## 3. Disabling validation / enabling strict mode

```yaml
# Turn off all three startup listeners (not recommended: you lose the startup check-up)
jairouter:
  config:
    validation:
      enabled: false

# Enable strict mode only (let the sensitive-value findings actually block startup)
jairouter:
  config:
    validation:
      strict-mode: true
```

Environment-variable form (Spring Boot relaxed binding — framework behavior, equivalent to the YAML above):

```bash
export JAIRouter_CONFIG_VALIDATION_ENABLED=true
export JAIRouter_CONFIG_VALIDATION_STRICT_MODE=true
```

> ⚠️ `strict-mode` affects two validators — `SensitiveConfigValidator` (whether sensitive-value findings
> block startup) and `AdapterReferenceValidator` (whether adapter-reference findings block startup). The
> errors of `ConfigIntegrityValidator` are always fatal for startup; there is no strict-mode switch for them.

---

## 4. Extending validation (the **real** shape)

There is **no** `ConfigurationValidationRule` interface in this repository. To add a startup check, follow the
shape of `ConfigIntegrityValidator`:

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
        // collect errors / warnings yourself; to block startup on an error, throw
        // (template: ConfigIntegrityValidator:102)
        log.info("✓ custom validation finished");
    }
}
```

**Key points**:

1. Register with `@Component` + `ApplicationListener<ApplicationReadyEvent>` (all three real listeners do this);
2. Throw `IllegalStateException` when an error must block startup (`ConfigIntegrityValidator`'s approach);
   `log.warn` when it is informational only;
3. Please **read `jairouter.config.validation.enabled`** as well, so the master switch applies to your check.

---

## 5. Troubleshooting

| Symptom | Cause and fix |
|---|---|
| Startup fails with a `配置错误` block in the log | `ConfigIntegrityValidator`'s error bucket is non-empty — fix the listed properties (`:101` prints the count) |
| Startup fails with `敏感配置校验失败` | `strict-mode=true` and `SensitiveConfigValidator`'s error bucket is non-empty (missing `JWT_SECRET` / too short / hard-coded-looking) |
| `⚠️` lines but no startup failure | the warnings bucket is informational only (integrity check and sensitive-value check-up) |
| `JWT_SECRET` is set yet reported as missing | the value is read from the **environment** via `${JWT_SECRET:}`; setting an equivalent YAML property does not satisfy it (same as the production gate) |
| Env vars changed but the result did not | the sensitive-value check-up runs once, at `ApplicationReadyEvent` ⇒ restart the process |
| Want to downgrade validation to a hint | drop `strict-mode` (the sensitive-value check-up warns by default); `ConfigIntegrityValidator` errors cannot be downgraded — fix the configuration or disable everything with `enabled=false` |

---

## Related code

| File | Purpose |
|---|---|
| `config/core/validator/ConfigIntegrityValidator.java` | Startup integrity validation; an error fails startup |
| `config/core/validator/SensitiveConfigValidator.java` | Startup sensitive-value check-up; warnings by default, fatal in strict mode |
| `config/core/ConfigurationValidator.java` | Runtime configuration validation (service/instance/load-balance/rate-limit); its static whitelists are also the single source of truth for the startup validator |
| `config/core/manager/TracingConfigManager.java` · `monitor/tracing/config/SamplingConfigurationValidator.java` | Tracing sampling-rule validation |
| `monitor/monitoring/config/MonitoringConfigurationValidator.java` | `@PostConstruct` startup check-up, logs only |
| `auth/security/config/SecurityConfigurationValidator.java` | Security configuration validation (only called by tests today, not wired into production paths) |
| `auth/security/config/StartupSecurityGate.java` · `StartupSecretKeyChecker.java` | Production-profile startup gate (earlier and stricter than the check-up above) |

## Related documentation

- [Configuration reference](index.md)
- [Deployment · Production](../deployment/production.md)
- [Troubleshooting · Common issues](../troubleshooting/common-issues.md)
