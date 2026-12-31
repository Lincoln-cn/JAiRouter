# JAiRouter Alert Rules Guide

<!-- Version Information -->
> **Version**: 1.1.1
> **Last Updated**: 2026-09-15
> **Applicable Version**: v3.1.1+
> **Git Commit**: 135f9a60
> **Author**: Lincoln
<!-- /Version Information -->

## Overview

This document details the Prometheus alert rules configuration for the JAiRouter project, including alert types, trigger conditions, and handling recommendations.

## Alert Rule Categories

### 1. Basic Service Alerts (jairouter.basic)

#### JAiRouterServiceDown
- **Description**: JAiRouter service unavailable
- **Trigger Condition**: `up{job="jairouter"} == 0`
- **Duration**: 1 minute
- **Severity**: Critical
- **Handling Recommendations**:
  1. Check JAiRouter service process status
  2. Review application startup logs
  3. Verify port usage
  4. Check system resources availability

#### JAiRouterHighErrorRate
- **Description**: JAiRouter error rate too high
- **Trigger Condition**: 4xx/5xx error rate exceeds 10%
- **Duration**: 2 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check application error logs
  2. Verify backend service status
  3. Check network connectivity
  4. Analyze error type distribution

#### JAiRouterCriticalErrorRate
- **Description**: JAiRouter critical error rate too high
- **Trigger Condition**: 5xx error rate exceeds 5%
- **Duration**: 1 minute
- **Severity**: Critical
- **Handling Recommendations**:
  1. Immediately check server status
  2. Review application exception logs
  3. Check database connections
  4. Verify dependency service availability

### 2. Performance Alerts (jairouter.performance)

#### JAiRouterHighLatency
- **Description**: JAiRouter response time too high
- **Trigger Condition**: 5-minute average response time exceeds 2 seconds (computed from `_sum`/`_count`, not P95)
- **Duration**: 3 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check system resource usage
  2. Analyze slow queries and performance bottlenecks
  3. Verify backend service response times
  4. Check network latency

#### JAiRouterCriticalLatency
- **Description**: JAiRouter response time critically high
- **Trigger Condition**: 5-minute average response time exceeds 5 seconds (computed from `_sum`/`_count`, not P95)
- **Duration**: 1 minute
- **Severity**: Critical
- **Handling Recommendations**:
  1. Immediately check system load
  2. Analyze performance bottlenecks
  3. Consider temporary rate limiting
  4. Check if scaling is needed

#### JAiRouterLowRequestVolume
- **Description**: JAiRouter request volume abnormally low
- **Trigger Condition**: Request rate below 0.1 req/s
- **Duration**: 5 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check client connection status
  2. Verify load balancer configuration
  3. Check network routing
  4. Confirm if it's normal business low period

#### JAiRouterSlowQueriesDetected
- **Description**: JAiRouter detected slow queries
- **Trigger Condition**: More than 5 slow queries in 5 minutes
- **Duration**: 1 minute
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check slow query logs
  2. Analyze slow query causes
  3. Optimize related queries or operations
  4. Consider adding indexes or caching

#### JAiRouterHighSlowQueryRate
- **Description**: JAiRouter slow query rate too high
- **Trigger Condition**: Slow query rate exceeds 1/second
- **Duration**: 2 minutes
- **Severity**: Critical
- **Handling Recommendations**:
  1. Immediately analyze system performance bottlenecks
  2. Check database connections and queries
  3. Evaluate if resource scaling is needed
  4. Consider temporary rate limiting measures

### 3. Backend Service Alerts (jairouter.backend)

#### JAiRouterBackendDown
- **Description**: JAiRouter backend service unavailable
- **Trigger Condition**: `jairouter_backend_health == 0`
- **Duration**: 1 minute
- **Severity**: Critical
- **Handling Recommendations**:
  1. Check backend service status
  2. Verify network connectivity
  3. Check service configuration
  4. Review health check logs

#### JAiRouterBackendHighLatency
- **Description**: JAiRouter backend service responding slowly
- **Trigger Condition**: Backend 5-minute average response time exceeds 3 seconds (computed from `_sum`/`_count`, not P95)
- **Duration**: 2 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check backend service performance
  2. Analyze network latency
  3. Verify backend resource usage
  4. Consider adjusting timeout configuration

#### JAiRouterBackendHighErrorRate
- **Description**: JAiRouter backend service error rate high
- **Trigger Condition**: Backend error rate exceeds 15%
- **Duration**: 2 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check backend service logs
  2. Verify API compatibility
  3. Check authentication configuration
  4. Analyze error types

### 4. Infrastructure Alerts (jairouter.infrastructure)

#### JAiRouterCircuitBreakerOpen
- **Description**: JAiRouter circuit breaker opened
- **Trigger Condition**: `jairouter_circuit_breaker_state >= 1` (triggers for both 1=OPEN and 2=HALF_OPEN)
- **Duration**: 30 seconds
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check downstream service status
  2. Analyze failure rate causes
  3. Verify circuit breaker configuration
  4. Consider manual recovery

#### JAiRouterRateLimitTriggered
- **Description**: JAiRouter rate limiter frequently triggered
- **Trigger Condition**: Rate limit rejection rate exceeds 10 req/s
- **Duration**: 1 minute
- **Severity**: Warning
- **Handling Recommendations**:
  1. Analyze request sources
  2. Check rate limit configuration
  3. Evaluate if threshold adjustment needed
  4. Consider capacity increase

#### JAiRouterLoadBalancerImbalance
- **Description**: JAiRouter load balancing uneven
- **Trigger Condition**: Instance request volume difference exceeds 50%
- **Duration**: 5 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check load balancing strategy
  2. Verify instance health status
  3. Analyze instance performance differences
  4. Consider adjusting weight configuration

### 5. Resource Alerts (jairouter.resources)

#### JAiRouterHighMemoryUsage
- **Description**: JAiRouter memory usage high
- **Trigger Condition**: JVM heap memory usage exceeds 80%
- **Duration**: 2 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check memory leaks
  2. Analyze GC logs
  3. Consider adjusting JVM parameters
  4. Evaluate if scaling needed

#### JAiRouterCriticalMemoryUsage
- **Description**: JAiRouter memory usage critically high
- **Trigger Condition**: JVM heap memory usage exceeds 90%
- **Duration**: 1 minute
- **Severity**: Critical
- **Handling Recommendations**:
  1. Immediately check memory usage
  2. Consider restarting service
  3. Increase memory configuration
  4. Analyze memory leak causes

#### JAiRouterHighGCRate
- **Description**: JAiRouter GC frequency too high
- **Trigger Condition**: GC frequency exceeds 0.2/second
- **Duration**: 3 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Analyze GC logs
  2. Optimize JVM parameters
  3. Check memory allocation patterns
  4. Consider adjusting heap size

#### JAiRouterHighThreadCount
- **Description**: JAiRouter thread count too high
- **Trigger Condition**: Current thread count exceeds 200
- **Duration**: 2 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check thread pool configuration
  2. Analyze thread stacks
  3. Find thread leaks
  4. Optimize concurrent handling

### 6. Business Metric Alerts (jairouter.business)

#### JAiRouterModelCallFailureRate
- **Description**: JAiRouter model call failure rate high
- **Trigger Condition**: Model call failure rate exceeds 20%
- **Duration**: 2 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check AI model service status
  2. Verify API keys and configuration
  3. Analyze failure causes
  4. Check network connectivity

#### JAiRouterLargeRequestSize
- **Description**: JAiRouter request size abnormal
- **Trigger Condition**: 5-minute average request size exceeds 1MB (computed from `_sum`/`_count`, not P95)
- **Duration**: 3 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Analyze request content
  2. Check client behavior
  3. Consider adding size limits
  4. Optimize data transfer

#### JAiRouterLargeResponseSize
- **Description**: JAiRouter response size abnormal
- **Trigger Condition**: 5-minute average response size exceeds 5MB (computed from `_sum`/`_count`, not P95)
- **Duration**: 3 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check response content
  2. Optimize data format
  3. Consider pagination handling
  4. Check for data leaks

#### JAiRouterHighConcurrentConnections
- **Description**: JAiRouter concurrent connections too high
- **Trigger Condition**: `jairouter_sse_active_connections > 100` (active SSE connections exceed 100)
- **Duration**: 2 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check active SSE connections per endpoint
  2. Confirm client connections are released properly without leaks
  3. Evaluate server connection and thread resources
  4. Consider scaling or limiting connections per endpoint

### 7. Security Alerts (jairouter.security)

#### JAiRouterHighAuthFailureRate
- **Description**: JAiRouter authentication failure rate high
- **Trigger Condition**: 401 error rate exceeds 5%
- **Duration**: 2 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check authentication system status
  2. Analyze failure causes
  3. Verify key configuration
  4. Check for brute force attempts

#### JAiRouterHighClientErrorRate
- **Description**: JAiRouter client error rate high
- **Trigger Condition**: 4xx error rate exceeds 20%
- **Duration**: 3 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Analyze client requests
  2. Check API documentation consistency
  3. Verify parameter validation logic
  4. Provide better error information

### 8. Capacity Planning Alerts (jairouter.capacity)

#### JAiRouterRequestVolumeGrowth
- **Description**: JAiRouter request volume significant growth
- **Trigger Condition**: Growth exceeds 50% compared to 24 hours ago
- **Duration**: 5 minutes
- **Severity**: Info
- **Handling Recommendations**:
  1. Analyze growth causes
  2. Evaluate system capacity
  3. Consider scaling plans
  4. Monitor resource usage

#### JAiRouterLowDiskSpace
- **Description**: JAiRouter server disk space insufficient
- **Trigger Condition**: Available disk space below 20%
- **Duration**: 5 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Clean temporary files
  2. Archive historical logs
  3. Check disk usage
  4. Consider expansion

#### JAiRouterHighCPUUsage
- **Description**: JAiRouter server CPU usage high
- **Trigger Condition**: CPU usage exceeds 80%
- **Duration**: 3 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Analyze CPU usage
  2. Check process status
  3. Optimize performance bottlenecks
  4. Consider scaling

### 9. Dependency Service Alerts (jairouter.dependencies)

#### JAiRouterLowCacheHitRate
- **Description**: JAiRouter cache hit rate low
- **Trigger Condition**: Cache hit rate below 70%
- **Duration**: 5 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Analyze caching strategy
  2. Check cache configuration
  3. Optimize cache key design
  4. Consider cache warming

### 10. Exception Management Alerts (jairouter.exception)

> These rules use the `jairouter.errors.*` counters (exception management, added in v1.9.4).

#### JAiRouterFrequentErrorCode
- **Description**: JAiRouter error code appearing frequently
- **Trigger Condition**: `sum(rate(jairouter_errors_by_error_code_total[5m])) by (error_code) > 10` (error rate for a single error code exceeds 10/s)
- **Duration**: 2 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Review detailed logs and context for the error code
  2. Locate the module raising this error code
  3. Fix the root cause and confirm the error rate drops

#### JAiRouterFatalException
- **Description**: JAiRouter detected a fatal error
- **Trigger Condition**: `jairouter_errors_by_severity_total{severity="FATAL"} > 0`
- **Duration**: Immediate (0 minutes)
- **Severity**: Critical
- **Handling Recommendations**:
  1. Investigate FATAL-level error logs immediately
  2. Assess service impact and contain the issue
  3. Verify the error no longer occurs after the fix

#### JAiRouterHighSeverityErrorRate
- **Description**: JAiRouter high severity error rate too high
- **Trigger Condition**: `sum(rate(jairouter_errors_by_severity_total{severity="ERROR"}[5m])) > 5` (ERROR-level error rate exceeds 5/s)
- **Duration**: 2 minutes
- **Severity**: Critical
- **Handling Recommendations**:
  1. Check ERROR-level error logs
  2. Analyze the modules and error codes where errors concentrate
  3. Verify the error rate drops after the fix

#### JAiRouterModuleHighErrorRate
- **Description**: JAiRouter adapter module error rate high
- **Trigger Condition**: `sum(rate(jairouter_errors_by_module_total{module="adapter"}[5m])) > 20` (adapter module error rate exceeds 20/s)
- **Duration**: 3 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check adapter module logs
  2. Verify downstream model service status
  3. Analyze error code distribution and fix

#### JAiRouterModelErrorRate
- **Description**: JAiRouter model call error rate high
- **Trigger Condition**: `sum(rate(jairouter_errors_by_model_total[5m])) by (model) > 10` (error rate for a single model exceeds 10/s)
- **Duration**: 2 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check the backend service status for the model
  2. Verify API keys and model configuration
  3. Analyze error types and contact the model provider

#### JAiRouterAuthErrorSpike
- **Description**: JAiRouter authentication error spike
- **Trigger Condition**: `sum(rate(jairouter_errors_by_error_code_total{error_code=~"AUTH_.*"}[5m])) > 50` (AUTH_ prefixed error rate exceeds 50/s)
- **Duration**: 1 minute
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check authentication logs and failure sources
  2. Determine whether brute force attempts or expired credentials are involved
  3. Rate-limit or block suspicious sources if necessary

#### JAiRouterDownstreamErrorSpike
- **Description**: JAiRouter downstream service error spike
- **Trigger Condition**: `sum(rate(jairouter_errors_by_error_code_total{error_code=~"DOWN_.*"}[5m])) > 30` (DOWN_ prefixed error rate exceeds 30/s)
- **Duration**: 2 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check downstream model services and network connectivity
  2. Inspect the distribution of DOWN_ prefixed error codes
  3. Work with the provider or operations team after confirming the downstream issue

#### JAiRouterTimeoutErrorRate
- **Description**: JAiRouter timeout error rate high
- **Trigger Condition**: `sum(rate(jairouter_errors_by_error_code_total{error_code=~"TIME_.*"}[5m])) > 5` (TIME_ prefixed error rate exceeds 5/s)
- **Duration**: 3 minutes
- **Severity**: Warning
- **Handling Recommendations**:
  1. Check network and downstream service latency
  2. Evaluate whether timeout configuration is appropriate
  3. Investigate slow-responding instances

#### JAiRouterValidationErrorRate
- **Description**: JAiRouter validation error rate high
- **Trigger Condition**: `sum(rate(jairouter_errors_by_error_code_total{error_code=~"VAL_.*"}[5m])) > 100` (VAL_ prefixed error rate exceeds 100/s)
- **Duration**: 5 minutes
- **Severity**: Info
- **Handling Recommendations**:
  1. Check client request format and parameters
  2. Compare API documentation with parameter validation rules
  3. Adjust validation logic or error messages if the rule misjudges

#### JAiRouterSystemErrorDetected
- **Description**: JAiRouter system errors
- **Trigger Condition**: `sum(rate(jairouter_errors_by_error_code_total{error_code=~"SYS_.*"}[5m])) > 5` (SYS_ prefixed error rate exceeds 5/s)
- **Duration**: 1 minute
- **Severity**: Critical
- **Handling Recommendations**:
  1. Check system stability and key dependencies
  2. Review logs for SYS_ prefixed error codes
  3. Verify the error rate drops after the fix

## Alert Handling Process

### 1. Alert Reception
- Receive alert notifications via email, Slack, DingTalk, etc.
- View alert details and severity level
- Confirm alert authenticity and urgency

### 2. Initial Diagnosis
- Access Grafana dashboards for detailed metrics
- Check Prometheus alert page for related alerts
- Review application and system logs

### 3. Problem Handling
- Execute corresponding handling steps based on alert type
- Record handling process and results
- Contact relevant teams if necessary

### 4. Recovery Verification
- Confirm problem resolved
- Verify related metrics return to normal
- Wait for alert auto-resolution

### 5. Post-analysis
- Analyze problem root cause
- Evaluate if alert rule adjustments needed
- Improve preventive measures and handling procedures

## Alert Rule Maintenance

### Regular Checks
- Monthly check of alert rule effectiveness
- Adjust thresholds based on business changes
- Clean outdated or invalid alert rules

### Threshold Tuning
- Analyze reasonable thresholds based on historical data
- Avoid excessive false positives and negatives
- Consider business characteristics and user experience

### Documentation Updates
- Timely update alert handling documentation
- Record common issues and solutions
- Share best practices and lessons learned

## Testing and Validation

### Syntax Check
```bash
# Linux/macOS
./monitoring/prometheus/test-alerts.sh

# Windows
.\monitoring\prometheus\test-alerts.ps1
```

### Complete Validation
```bash
# Linux/macOS
./monitoring/prometheus/validate-alerts.sh

# Windows
.\monitoring\prometheus\validate-alerts.ps1
```

### Manual Testing
- Simulate failure scenarios to trigger alerts
- Verify notification channels are working
- Test alert recovery mechanism

## Related Links

- [Prometheus Alert Rules Documentation](https://prometheus.io/docs/prometheus/latest/configuration/alerting_rules/)
- [AlertManager Configuration Documentation](https://prometheus.io/docs/alerting/latest/configuration/)
- [Grafana Dashboards](http://localhost:3001/d/jairouter-system-overview)
- [Prometheus Web Interface](http://localhost:9090/alerts)

## Contact Information

For questions or suggestions, contact:
- Operations Team: https://github.com/Lincoln-cn/JAiRouter/issues
- Development Team: https://github.com/Lincoln-cn/JAiRouter/issues
- JAiRouter Team: https://github.com/Lincoln-cn/JAiRouter/issues
