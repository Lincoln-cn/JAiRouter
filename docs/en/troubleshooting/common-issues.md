# Common Issues

<!-- 版本信息 -->
> **Doc Version**: 1.0.2  
> **Last Updated**: 2026-05-21  
> **Git Commit**: 61384b4a  
> **Author**: Lincoln
<!-- /版本信息 -->



This document collects the most common issues encountered when using JAiRouter and their solutions.

## Startup Issues

### Issue 1: Application Startup Failure

#### Symptoms
```
Error starting ApplicationContext. To display the conditions report re-run your application with 'debug' enabled.
```

#### Possible Causes
1. Port is occupied
2. Configuration file format error
3. Dependency conflicts
4. Java version incompatibility

#### Solutions

**Check Port Usage**
```bash
# Windows
netstat -ano | findstr :8080

# Linux/macOS
lsof -i :8080
```

**Check Configuration Files**
```bash
# Validate YAML format
./mvnw spring-boot:run --debug
```

**Check Java Version**
```bash
java -version
# Ensure Java 17 or higher is used
```

### Issue 2: Configuration File Loading Failure

#### Symptoms
```
Could not resolve placeholder 'model.services.chat.instances[0].name' in value "${model.services.chat.instances[0].name}"
```

#### Solutions
```yaml
# Ensure application.yml format is correct
model:
  services:
    chat:
      instances:
        - name: "test-model"
          baseUrl: "http://localhost:9090"
          path: "/v1/chat/completions"
          weight: 1
```

### Issue 3: Insufficient Memory

#### Symptoms
```
java.lang.OutOfMemoryError: Java heap space
```

#### Solutions
```bash
# Increase heap memory size
java -Xms1g -Xmx2g -jar target/model-router-*.jar

# Or set environment variables
export JAVA_OPTS="-Xms1g -Xmx2g"
```

## Connection Issues

### Issue 4: Backend Service Connection Failure

#### Symptoms
```
Connection refused: localhost/127.0.0.1:9090
```

#### Diagnostic Steps
```bash
# 1. Check if backend service is running
curl -v http://localhost:9090/health

# 2. Check network connectivity
telnet localhost 9090

# 3. Check firewall settings
# Windows
netsh advfirewall show allprofiles

# Linux
sudo iptables -L
```

#### Solutions
1. Ensure backend service is running normally
2. Check if baseUrl in service configuration is correct
3. Verify network connectivity and firewall settings

### Issue 5: Request Timeout

#### Symptoms
```
Read timeout on GET http://localhost:9090/v1/chat/completions
```

#### Solutions
```yaml
# Adjust timeout configuration
spring:
  webflux:
    timeout: 60s

# Or set in configuration
model:
  services:
    chat:
      timeout: 30s
```

### Issue 6: SSL/TLS Connection Issues

#### Symptoms
```
PKIX path building failed: sun.security.provider.certpath.SunCertPathBuilderException
```

#### Solutions
```bash
# 1. Trust all certificates (development environment only)
java -Dcom.sun.net.ssl.checkRevocation=false \
     -Dtrust_all_cert=true \
     -jar target/model-router-*.jar

# 2. Import certificate to trust store
keytool -import -alias backend-cert -file backend.crt -keystore $JAVA_HOME/lib/security/cacerts
```

## Performance Issues

### Issue 7: Long Response Time

#### Symptoms
- API response time exceeds expectations
- Degraded user experience

#### Diagnostic Steps
🔑 **Admin credentials are required****: the `/actuator/**` calls below go through the **normal authentication chain** — only
> `/actuator/health` (including the `liveness` / `readiness` sub-paths), `/actuator/info` and
> `/actuator/prometheus` are anonymous (for k8s probes and Prometheus scraping); everything else needs the
> ADMIN role. **Without credentials you get `401 AUTH_MISSING`.**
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

```bash
# 1. Check application performance metrics
curl http://localhost:8080/actuator/metrics/http.server.requests

# 2. Check JVM performance
curl http://localhost:8080/actuator/metrics/jvm.gc.pause

# 3. Check backend service response time
time curl -X POST http://localhost:9090/v1/chat/completions \
  -H "Content-Type: application/json" \
  -d '{"model":"test","messages":[{"role":"user","content":"hello"}]}'
```

#### Solutions

**Optimize Connection Pool Configuration**
```yaml
spring:
  webflux:
    httpclient:
      pool:
        max-connections: 100
        max-idle-time: 30s
```

**Adjust Load Balancing Strategy**
```yaml
model:
  services:
    chat:
      load-balance:
        type: least-connections  # Use least connections strategy
```

### Issue 8: High Memory Usage

#### Symptoms
- JVM heap memory continuously growing
- Frequent garbage collection

#### Diagnostic Steps
```bash
# 1. Check memory usage
curl http://localhost:8080/actuator/metrics/jvm.memory.used

# 2. Generate heap dump for analysis
jcmd <pid> GC.run_finalization
jmap -dump:format=b,file=heap.hprof <pid>

# 3. Analyze GC logs
java -XX:+PrintGC -XX:+PrintGCDetails -Xloggc:gc.log -jar target/model-router-*.jar
```

#### Solutions

**Optimize JVM Parameters**
```bash
java -Xms2g -Xmx4g \
     -XX:+UseG1GC \
     -XX:MaxGCPauseMillis=200 \
     -jar target/model-router-*.jar
```

**Enable Rate Limiter Cleanup**
```yaml
model:
  rate-limit:
    cleanup:
      enabled: true
      interval: 5m
      inactive-threshold: 30m
```

### Issue 9: High CPU Usage

#### Symptoms
- CPU usage consistently above 80%
- Slow system response

#### Diagnostic Steps
```bash
# 1. Check thread status
jstack <pid> > threads.dump

# 2. Analyze CPU hotspots
java -XX:+PrintCompilation -jar target/model-router-*.jar

# 3. Use performance analysis tools
java -XX:+FlightRecorder \
     -XX:StartFlightRecording=duration=60s,filename=profile.jfr \
     -jar target/model-router-*.jar
```

#### Solutions

**Optimize Thread Pool Configuration**
```yaml
spring:
  task:
    execution:
      pool:
        core-size: 4
        max-size: 16
        queue-capacity: 100
```

**Enable Asynchronous Processing**
```yaml
model:
  async:
    enabled: true
    thread-pool-size: 8
```

## Configuration Issues

### Issue 10: Dynamic Configuration Not Taking Effect

#### Symptoms
- Configuration updates via API not taking effect
- Configuration persistence failure

#### Diagnostic Steps
```bash
# 1. Check configuration storage status
curl http://localhost:8080/api/config/store/status

# 2. Check configuration file permissions
ls -la config/

# 3. View application logs
tail -f logs/jairouter-debug.log | grep -i config
```

#### Solutions

**Check Storage Configuration**
```yaml
model:
  store:
    type: file
    path: config/
    auto-save: true
```

**Ensure File Permissions**
```bash
# Ensure application has write permissions
chmod 755 config/
chmod 644 config/*.json
```

### Issue 11: Uneven Load Balancing

#### Symptoms
- Some backend instances have high load
- Other instances are idle

#### Diagnostic Steps
```bash
# 1. Check instance weight configuration
curl http://localhost:8080/api/config/instance/chat

# 2. Check instance health status
curl http://localhost:8080/actuator/health

# 3. Analyze request distribution
curl http://localhost:8080/actuator/metrics/jairouter.requests.total
```

#### Solutions

**Adjust Weight Configuration**
```yaml
model:
  services:
    chat:
      instances:
        - name: "model-1"
          baseUrl: "http://server1:9090"
          weight: 2  # Increase weight
        - name: "model-2"
          baseUrl: "http://server2:9090"
          weight: 1
```

**Change Load Balancing Strategy**
```yaml
model:
  services:
    chat:
      load-balance:
        type: round-robin  # Or least-connections
```

### Issue 12: Improper Rate Limiting Configuration

#### Symptoms
- Normal requests being rate limited
- Or rate limiting not working

#### Diagnostic Steps
```bash
# 1. Check rate limiting configuration
curl http://localhost:8080/api/config/rate-limit/status

# 2. Check rate limiting metrics
curl http://localhost:8080/actuator/metrics/jairouter.rate.limit.rejected

# 3. Test rate limiting behavior
for i in {1..20}; do
  curl -w "%{http_code}\n" http://localhost:8080/v1/chat/completions
done
```

#### Solutions

**Adjust Rate Limiting Parameters**
```yaml
model:
  services:
    chat:
      rate-limit:
        type: token-bucket
        capacity: 100      # Increase capacity
        refill-rate: 10    # Increase refill rate
        client-ip-enable: true
```

**Check Client IP Retrieval**
```yaml
server:
  forward-headers-strategy: framework  # Support proxy headers
```

## Monitoring Issues

### Issue 13: Missing Monitoring Metrics

#### Symptoms
- Prometheus cannot scrape metrics
- Grafana shows "No data"

#### Diagnostic Steps
```bash
# 1. Check monitoring endpoint
curl http://localhost:8080/actuator/prometheus

# 2. Check Prometheus configuration
curl http://prometheus:9090/api/v1/targets

# 3. Check network connectivity
telnet localhost 8080
```

#### Solutions

**Enable Monitoring Endpoints**
```yaml
management:
  endpoints:
    web:
      exposure:
        include: health,info,metrics,prometheus
  endpoint:
    prometheus:
      enabled: true
```

**Check Prometheus Configuration**
```yaml
# prometheus.yml
scrape_configs:
  - job_name: 'jairouter'
    static_configs:
      - targets: ['jairouter:8080']
    metrics_path: '/actuator/prometheus'
    scrape_interval: 30s
```

### Issue 14: Excessive Log Level

#### Symptoms
- Log files too large
- Important information buried

#### Solutions
```yaml
# application.yml
logging:
  level:
    org.unreal.modelrouter: INFO
    org.springframework: WARN
    reactor.netty: WARN
  
  # Log rotation configuration
  logback:
    rollingpolicy:
      max-file-size: 100MB
      max-history: 30
```

## Deployment Issues

### Issue 15: Docker Container Startup Failure

#### Symptoms
```
docker: Error response from daemon: driver failed programming external connectivity
```

#### Solutions
```bash
# 1. Check port conflicts
docker ps -a

# 2. Clean up unused containers
docker container prune

# 3. Restart Docker service
# Windows/macOS: Restart Docker Desktop
# Linux:
sudo systemctl restart docker
```

### Issue 16: Container Memory Limitations

#### Symptoms
- Container terminated by OOM Killer
- Application exits abnormally

#### Solutions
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

## Troubleshooting Tools

### Health Check Script
```bash
#!/bin/bash
# health-check.sh

echo "=== JAiRouter Health Check ==="

# Check service status
echo "1. Service status check..."
if curl -f http://localhost:8080/actuator/health > /dev/null 2>&1; then
    echo "✅ Service running normally"
else
    echo "❌ Service unavailable"
    exit 1
fi

# Check backend connections
echo "2. Backend connection check..."
BACKEND_COUNT=$(curl -s http://localhost:8080/api/config/instance/chat | jq length)
echo "Backend instance count: $BACKEND_COUNT"

# Check memory usage
echo "3. Memory usage check..."
MEMORY_USED=$(curl -s http://localhost:8080/actuator/metrics/jvm.memory.used | jq -r '.measurements[0].value')
MEMORY_MAX=$(curl -s http://localhost:8080/actuator/metrics/jvm.memory.max | jq -r '.measurements[0].value')
MEMORY_USAGE=$(echo "scale=2; $MEMORY_USED / $MEMORY_MAX * 100" | bc)
echo "Memory usage: ${MEMORY_USAGE}%"

if (( $(echo "$MEMORY_USAGE > 85" | bc -l) )); then
    echo "⚠️  High memory usage"
fi

echo "=== Health Check Complete ==="
```

### Log Analysis Script
```bash
#!/bin/bash
# log-analysis.sh

LOG_FILE="logs/jairouter-debug.log"

echo "=== Log Analysis ==="

# Error statistics
echo "1. Error statistics..."
ERROR_COUNT=$(grep -c "ERROR" $LOG_FILE)
echo "Error count: $ERROR_COUNT"

# Recent errors
echo "2. Recent errors..."
grep "ERROR" $LOG_FILE | tail -5

# Performance warnings
echo "3. Performance warnings..."
grep -i "timeout\|slow\|performance" $LOG_FILE | tail -5

# Connection issues
echo "4. Connection issues..."
grep -i "connection\|refused\|timeout" $LOG_FILE | tail -5

echo "=== Log Analysis Complete ==="
```

## JWT Token Persistence Issues

### Issue 17: JWT Token Persistence Not Working

#### Symptoms
- Token management APIs return empty results right after a restart
- A revoked token is accepted again (the blacklist was not persisted)
- The `security_audit` table and the token tables stay empty

#### Diagnostic Steps
```bash
# The /actuator/** and /api/** endpoints below need a user with the ADMIN role.
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"<your admin password>"}' | jq -r .data.token)

# 1. Persistence health (there is no /actuator/health/jwt-persistence component)
curl -s -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/actuator/jwt-persistence-health | jq

# 2. What the store actually holds
curl -s -H "X-Jairouter-Token: $TOKEN" \
  "http://localhost:8080/api/auth/jwt/tokens?page=0&size=10" | jq '.data.totalElements'

# 3. Redis connectivity (only matters when persistence.redis.enabled=true)
redis-cli -h "${REDIS_HOST:-localhost}" -p "${REDIS_PORT:-6379}" ping

# 4. Logs (the packaged file is jairouter-all.log, not jairouter-debug.log)
tail -f logs/jairouter-all.log | grep -i "jwt\|persist"
```

> `/actuator/configprops` is **not** exposed by default (`management.endpoints.web.exposure.include`
> is `health,info,metrics,prometheus,jairouter-metrics,error-tracking`; only the `dev` profile opens `*`),
> so do not use it to read these switches. Read `config/security/persistence-base.yml` instead.

#### Solutions

**Turn persistence on.** All keys below belong to `jairouter.security.jwt.persistence.*`; the first
one is the master switch and defaults to `false`:

```yaml
jairouter:
  security:
    jwt:
      persistence:
        enabled: true          # master switch, default false
        composite:
          enabled: true        # Redis + store composite, default true
        sync:
          enabled: true        # keep both stores in sync, default true
        startup-recovery:
          enabled: true        # reload persisted tokens on boot, default true
        redis:
          enabled: true        # default false; also needs a reachable Redis
```

There is no `primary-storage` / `fallback-storage` key: the composite service writes Redis and the
store together, reads Redis first, and falls back to the store. The store itself is JPA only —
`store.type` accepts `jpa` or `h2`, and any other value (for example `file`) logs a warning and
falls back to JPA.

**Point Redis at the right host.** Connection settings live under `spring.data.redis.*` (the older
`spring.redis.*` prefix is not bound by this project):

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

### Issue 18: Token Storage Growing Without Bound

#### Symptoms
- Memory or table size keeps growing while the number of active users is flat
- Expired tokens are still returned by `/api/auth/jwt/tokens`
- Cleanup runs never appear in the logs

#### Diagnostic Steps
```bash
# 1. Cleanup statistics (also shows the last run)
curl -s -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/api/auth/jwt/cleanup/stats | jq

# 2. How many tokens are stored
curl -s -H "X-Jairouter-Token: $TOKEN" \
  "http://localhost:8080/api/auth/jwt/tokens?page=0&size=1" | jq '.data.totalElements'

# 3. JVM side
curl -s -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/actuator/metrics/jvm.memory.used | jq '.measurements[0].value'
```

#### Solutions

**Tune the cleanup job.** All four keys below exist; there is no `memory.*` sub-tree:

```yaml
jairouter:
  security:
    jwt:
      persistence:
        cleanup:
          enabled: true
          schedule: "0 0 2 * * ?"   # daily at 02:00
          retention-days: 30
          batch-size: 1000
```

**Clean up on demand.** The endpoint takes no request body — sending one has no effect:

```bash
curl -s -X POST -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/api/auth/jwt/cleanup | jq
```

Token storage is Redis plus JPA; there is no in-memory tier and therefore no
`max-tokens` / `cleanup-threshold` / `lru-enabled` switch to tune.

### Issue 19: Redis Connection Failures

#### Symptoms
- Warnings about Redis timeouts or refused connections in the logs
- Token operations get slower, or silently fall back to the JPA store
- `redis-cli ping` works but the application still reports errors

#### Diagnostic Steps
```bash
# 1. Is Redis reachable at all?
redis-cli -h "${REDIS_HOST:-localhost}" -p "${REDIS_PORT:-6379}" info server | head -5

# 2. Which host/port did the application actually use?
grep -i "redis" logs/jairouter-all.log | tail -20

# 3. Sanity check the JWT keys
redis-cli keys "jwt:*"
```

#### Solutions

**Check the shared Redis settings.** The project reads `spring.data.redis.*`;
`spring.redis.*` and `spring.redis.lettuce.pool.*` are not bound:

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

**There is no retry switch on the JWT side.** `jairouter.security.jwt.persistence.redis` only has
`enabled`; timeouts come from `spring.data.redis.timeout`. Retry behaviour is whatever the client
library does by default, not something this project configures.

**If Redis is not available, turn the Redis store off instead of pointing it elsewhere:**

```yaml
jairouter:
  security:
    jwt:
      persistence:
        redis:
          enabled: false   # keep the JPA store only
```

### Issue 20: Security Audit Events Not Recorded

#### Symptoms
- No rows in the `security_audit` table after a login or a failed API key check
- No `logs/security-audit.log` file anywhere
- The extended audit endpoints return empty pages

#### Diagnostic Steps
```bash
# 1. Is auditing enabled? (jairouter.security.audit.enabled, default true)
grep -n "audit:" -A4 src/main/resources/config/security/persistence-base.yml

# 2. Query what has been written (the extended controller is enabled by default)
curl -s -H "X-Jairouter-Token: $TOKEN" \
  "http://localhost:8080/api/security/audit/extended/security-events?page=0&size=10" | jq

# 3. Extended statistics
curl -s -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/api/security/audit/extended/statistics/extended | jq
```

#### Solutions

**Turn auditing on and keep the retention window:**

```yaml
jairouter:
  security:
    audit:
      enabled: true       # default true
      retentionDays: 30   # cleanup window for stored events
```

Audit events are written to the database (table `security_audit`), **not** to a log file:
`logback-audit.xml` is not referenced by `logback-spring.xml`, so `logs/security-audit.log` is never
produced. If you need them on disk as well, add your own appender to `logback-spring.xml` — there is
no `jairouter.security.audit.file` switch to turn one on.

**Audit log rotation is a Logback concern, not a configuration key.** The packaged
`logback-spring.xml` already rotates `jairouter-all.log` / `jairouter-error.log` /
`jairouter-structured.log`; edit that file rather than looking for
`logging.logback.rollingpolicy.*`, which does not affect a custom XML configuration.

## Upstream Response Format Issues

### Issue 21: Upstream Returns 200 with an Unparseable Body (502 `UPSTREAM_RESPONSE_INVALID`)

**Symptom**: The call returns `502` with error code `UPSTREAM_RESPONSE_INVALID` and the message
"无法解析下游服务响应" (unable to parse the downstream service response).

**Cause**: The upstream instance returned HTTP 200, but the body is not valid JSON — typically a
WAF block page, a gateway error page, or an HTML login redirect page placed in front of the model
API. The gateway cannot turn it into a model response and treats it as a response format error.

**Behavioral semantics** (issue #1435):

- The caller always gets `502` plus error code `UPSTREAM_RESPONSE_INVALID`;
- The gateway retries **at most once** on a different instance (the first failure may just be one
  instance being blocked); on the second failure it returns immediately without switching again;
- These failures **do not count toward instance circuit breaking** (a healthy instance is never
  tripped by them), but they feed a dedicated metric `jairouter_upstream_format_errors_total`
  (tags `adapter` and `instance`);
- For safety (#1352), the error body never echoes upstream content; the body digest goes only to
  the server log (length and digest only, #725).

**How to diagnose**:

1. Search the server log for "无法解析下游服务的响应体" — the digest line records body length and a
   prefix digest (the raw body never enters the log);
2. Check whether the metric `jairouter_upstream_format_errors_total` is growing, and use the
   `adapter` / `instance` tags to tell a single bad instance from a fleet-wide problem;
3. Send the same request (curl) directly to the instance's `baseUrl` and see whether the response
   is really JSON — if it is HTML or plain text, look for a WAF or reverse proxy rewriting
   responses in front of that instance;
4. If every instance returns non-JSON, it is most likely a global problem (gateway error page,
   upstream authentication redirect) and has nothing to do with instance selection.

**Relation to circuit breaking**: These failures never increment the circuit breaker failure
count, so repeated occurrences cannot trip an instance into the OPEN state; removing a bad
instance relies on health checks or manual removal rather than the circuit breaker.

## Getting Help

If the above solutions don't resolve your issue, please:

1. **Check detailed logs**: Enable DEBUG level logging for more information
2. **Search known issues**: Search for similar issues in [GitHub Issues](https://github.com/Lincoln-cn/JAiRouter/issues)
3. **Submit a new issue**: Create a new Issue with detailed error information and environment description
4. **Participate in community discussions**: Seek help in the project discussion area

### Issue Report Template
```markdown
## Issue Description
Briefly describe the problem encountered

## Environment Information
- Java Version: 
- Operating System: 
- JAiRouter Version: 
- Deployment Method: (Docker/Direct execution)

## Reproduction Steps
1. 
2. 
3. 

## Expected Behavior
Describe the expected normal behavior

## Actual Behavior
Describe the actual abnormal behavior

## Error Logs
```
Paste relevant error logs
```

## Additional Information
Any other potentially useful information
```