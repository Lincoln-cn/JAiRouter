# Troubleshooting

<!-- 版本信息 -->
> **Doc Version**: 1.0.2  
> **Last Updated**: 2026-05-21  
> **Git Commit**: 61384b4a  
> **Author**: Lincoln
<!-- /版本信息 -->



This section provides solutions and troubleshooting guides for common JAiRouter issues, helping users quickly identify and resolve various problems encountered during system operation.

## Troubleshooting Overview

When JAiRouter encounters issues, it is recommended to follow this systematic approach for troubleshooting:

### Troubleshooting Process
1. **Quick Diagnosis** - Check basic service status and connectivity
2. **Log Analysis** - Review application logs and error messages
3. **Performance Monitoring** - Analyze system resource usage and performance metrics
4. **Configuration Validation** - Verify configuration files and parameter settings
5. **In-depth Debugging** - Use professional tools for detailed analysis

### Diagnostic Tools
- **Health Check Endpoint**: `/actuator/health`
🔑 **Admin credentials are required**: the `/actuator/**` calls below go through the **normal authentication chain** — only
> `/actuator/health` (including the `liveness` / `readiness` sub-paths) and `/actuator/info` are anonymous
> (for k8s probes and readiness checks). `/actuator/prometheus` is **not anonymous by default**: like other
> non-exempt `/actuator/**` endpoints it needs the ADMIN role; only setting
> `jairouter.security.prometheus-public=true` explicitly allows anonymous access (for direct Prometheus scraping).
> **Without credentials you get `401 AUTH_MISSING`.**
> (Before the fix even a valid ADMIN JWT got 401: the auth chain was excluded while `hasRole("ADMIN")` was
> still required, so the two cancelled out — see issue #340.)
>
> Fetch a JWT and call the endpoint (verified locally):
>
> ```bash
> TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
>   -H 'Content-Type: application/json' \
>   -d '{"username":"admin","password":"<your admin password>"}' | jq -r .data.token)
> curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics | jq
> ```

- **Monitoring Metrics Endpoint**: `/actuator/metrics` — exposed in the base configuration and requires the ADMIN role; the `prod` profile does **not** include `metrics` by default, so add it explicitly to `management.endpoints.web.exposure.include`
- **Configuration Information Endpoint**: `/actuator/configprops` — **not exposed by default**. The base `management.endpoints.web.exposure.include` is
  `health,info,metrics,prometheus`; the `dev` profile uses `*`; the `prod` profile uses `health,info,prometheus,threaddump`
  (no `metrics`, `configprops`, `env`, or `loggers`). Add the endpoint explicitly to `include` and send ADMIN credentials
- **Log Files**: `logs/jairouter-all.log` (main log), `logs/jairouter-error.log` (ERROR only), `logs/jairouter-structured.log`
  (the `logback-spring.xml` `STRUCTURED_FILE` appender, a `PatternLayout` with `%msg%n` — message body only, **not JSON**).
  The JSON structured event stream is written to standard output by `TracingLogbackAppender` (`dev`/`test`/`json-logs` profiles) and does not go to the structured file; see `logback-spring.xml`

## Issue Classification

### By Severity
- **Critical Issues** - Service completely unavailable, affecting all users
- **Major Issues** - Partial functionality abnormal, affecting some users
- **Minor Issues** - Performance degradation or occasional exceptions
- **Trivial Issues** - Log warnings or configuration suggestions

### By Issue Type
- **Startup Issues** - Application fails to start or exits abnormally
- **Connection Issues** - Backend service connection failures or timeouts
- **Performance Issues** - Slow response, high resource usage, or low throughput
- **Configuration Issues** - Configuration errors, ineffectiveness, or conflicts
- **Functional Issues** - Load balancing, rate limiting, circuit breaker function abnormalities

## Troubleshooting Guides

### [Common Issues](common-issues.md)
Collects the most frequently encountered problems and their solutions during usage, including:
- Startup failures and configuration errors
- Connection timeouts and network issues
- Memory leaks and performance degradation
- Load balancing and rate limiting configuration problems

### [Performance Troubleshooting](performance.md)
Dedicated diagnostic and optimization guide for performance-related issues:
- Analysis and optimization of long response times
- Causes and solutions for insufficient throughput
- Handling of high memory and CPU usage
- JVM tuning and system optimization strategies

### [Debugging Guide](debugging.md)
Provides detailed debugging techniques and tool usage methods:
- Debugging configurations for development and production environments
- Log analysis and network debugging techniques
- JVM memory and thread debugging methods
- Reactive programming debugging strategies

## Quick Diagnosis Checklist

### Basic Checks
- [ ] Service started normally (`curl http://localhost:8080/actuator/health`)
- [ ] Port listening normally (`netstat -ano | findstr :8080` on Windows, `ss -tlnp | grep :8080` on Linux)
- [ ] Configuration file format is correct
- [ ] Java version meets requirements (Java 17+)

### Connection Checks
- [ ] Backend services are reachable
- [ ] Network firewall is not blocking connections
- [ ] DNS resolution is normal
- [ ] SSL certificates are valid

### Performance Checks
- [ ] CPU usage is normal (< 80%)
- [ ] Memory usage is normal (< 85%)
- [ ] Response time is within expected range
- [ ] Error rate is within acceptable range (< 1%)

### Configuration Checks
- [ ] Service instance configuration is correct
- [ ] Load balancing strategy is appropriate
- [ ] Rate limiting parameters are reasonable
- [ ] Circuit breaker thresholds are appropriate

## Monitoring and Alerting

### Key Monitoring Metrics

The `/actuator/metrics` examples below require the endpoint to be exposed (available in the base configuration; `prod` does not include `metrics` by default, so add it to `management.endpoints.web.exposure.include`) and an ADMIN JWT; see "Diagnostic Tools" above for obtaining `$TOKEN`.

```bash
# Service health status (anonymous)
curl http://localhost:8080/actuator/health

# Request statistics (needs ADMIN)
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jairouter_requests_total

# Response time
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jairouter_request_duration_seconds

# JVM memory usage
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/jvm.memory.used

# System CPU usage
curl -s -H "X-Jairouter-Token: $TOKEN" http://localhost:8080/actuator/metrics/system.cpu.usage
```

### Alert Threshold Recommendations
- **Response Time**: P95 > 5s alert, P95 > 10s critical alert
- **Error Rate**: > 1% alert, > 5% critical alert
- **CPU Usage**: > 80% alert, > 90% critical alert
- **Memory Usage**: > 85% alert, > 95% critical alert

## Incident Handling Process

### 1. Issue Reporting
- Collect detailed error information and environment description
- Record the time and frequency of issue occurrence
- Save relevant logs and configuration files

### 2. Initial Diagnosis
- Perform basic checks using the quick diagnosis checklist
- Review monitoring metrics to identify abnormal patterns
- Analyze log files to locate error causes

### 3. In-depth Analysis
- Select appropriate debugging tools based on issue type
- Conduct detailed performance analysis or network diagnosis
- Enable detailed logging when necessary

### 4. Solution Implementation
- Develop solutions based on analysis results
- Validate fix effectiveness in test environment
- Carefully implement fixes in production environment

### 5. Verification and Summary
- Verify that the issue is completely resolved
- Update monitoring and alerting strategies
- Document issues and solutions for future reference

## Preventive Measures

### Configuration Management
- Use version control to manage configuration files
- Establish configuration change review processes
- Regularly back up important configuration data

### Monitoring System
- Establish a comprehensive monitoring metrics system
- Set reasonable alert thresholds
- Regularly check monitoring system effectiveness

### Capacity Planning
- Regularly assess system capacity requirements
- Conduct performance stress testing
- Develop expansion and optimization plans

### Operations Procedures
- Establish standardized operations procedures
- Regularly conduct failure drills
- Continuously improve issue handling efficiency

## Getting Help

If you still cannot resolve the issue following this guide, you can get help through the following methods:

### Community Support
- Check [GitHub Issues](https://github.com/Lincoln-cn/JAiRouter/issues) for known issues
- Search related discussions and solutions
- Participate in community discussions for advice

### Issue Reporting
- Submit new Issues using the issue report template
- Provide detailed environment information and error logs
- Include reproduction steps and expected behavior description

### Documentation Resources
- View [API Reference Documentation](../api-reference/index.md)
- Read [Configuration Guide](../configuration/index.md)
- Refer to [FAQ](../reference/faq.md)

### Professional Support
- Contact the project maintenance team
- Seek professional technical support services
- Attend related training and workshops

Remember, most issues have solutions - the key is adopting a systematic approach for diagnosis and handling.
