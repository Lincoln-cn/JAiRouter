# Security Features

<!-- 版本信息 -->
> **Doc Version**: 1.0.2  
> **Last Updated**: 2027-01-01  
> **Git Commit**: 61384b4a  
> **Author**: 
<!-- /版本信息 -->



JAiRouter provides enterprise-grade security features, including authentication, data sanitization, security auditing, and monitoring. These features ensure that your AI model services not only deliver high-performance routing but also meet strict security and compliance requirements.

## Feature Overview

### 🔐 Authentication
- **API Key Authentication**: Supports multi-level permission control and expiration management
- **JWT Authentication**: Supports standard JWT tokens and refresh mechanisms
- **Dual Authentication**: API Key and JWT can be used simultaneously
- **Cache Optimization**: Supports Redis and local caching for performance improvement

### 🛡️ Data Sanitization
- **Response Sanitization**: Sanitizes outbound HTTP responses and call-history/log records
- **Smart Recognition**: Automatically identifies PII data and sensitive keywords
- **Multiple Strategies**: Supports masking, replacement, deletion, hashing, and other sanitization strategies

### 📊 Security Auditing
- **Comprehensive Logging**: Records all security-related events
- **Real-time Alerts**: Supports real-time alerts for abnormal situations
- **Long-term Storage**: Supports long-term storage and archiving of audit logs
- **Compliance Support**: Meets data protection regulatory requirements

### 📈 Security Monitoring
- **Performance Metrics**: Provides detailed performance metrics for security functions
- **Health Checks**: Real-time monitoring of security function status
- **Alert Output**: Alerts are emitted as Micrometer metrics and WARN logs; external notifications are handled by Prometheus Alertmanager or log platforms

## Quick Start

### 1. Enable Security Features

Enable security features in `application.yml`:

```yaml
jairouter:
  security:
    enabled: true
```

### 2. Configure API Key Authentication

```yaml
jairouter:
  security:
    api-key:
      enabled: true
      keys:
        - key-id: "admin-key"
          key-value: "${ADMIN_API_KEY}"
          permissions: ["admin", "read", "write"]
          expires-at: "2027-12-31T23:59:59"
```

API Key authentication uses the `X-API-Key: <key>` request header (configurable via `jairouter.security.api-key.header-name`). JWT authentication (including the management API) uses `X-Jairouter-Token` (configurable via `jairouter.security.jwt.jwt-header`, with legacy underscore-separated header names still accepted). The `Authorization` header is not used for gateway authentication and is passed through unchanged to downstream AI services.

### 3. Configure Data Sanitization

```yaml
jairouter:
  security:
    sanitization:
      response:
        enabled: true
        sensitive-words: ["password", "secret"]
        pii-patterns: ["\\d{11}", "[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}"]
```

### 4. Test Security Features

```bash
curl -H "X-API-Key: your-api-key" \
     -X POST \
     -H "Content-Type: application/json" \
     -d '{"model": "gpt-3.5-turbo", "messages": [...]}' \
     http://localhost:8080/v1/chat/completions
```

## Documentation Navigation

- [API Key Management](api-key-management.md) - Configuration and management of API Keys
- [JWT Authentication](jwt-authentication.md) - Configuration and usage of JWT authentication
- [RBAC Permission Management](rbac-permissions.md) - Data-driven permission system based on permission codes (v2.9.8)
- [Data Sanitization](data-sanitization.md) - Configuration of data sanitization features
- [Troubleshooting](troubleshooting.md) - Solutions to common issues

## Architecture Overview

```mermaid
graph TB
    Client[Client] --> Gateway[API Gateway Layer]
    Gateway --> Auth[Authentication Filter]
    Auth --> Sanitize[Data Sanitization Filter]
    Sanitize --> Controller[Controller Layer]
    Controller --> Service[Service Layer]
    Service --> Backend[Backend AI Service]
    Backend --> Service
    Service --> ResponseSanitize[Response Sanitization Filter]
    ResponseSanitize --> Client
    
    Auth --> SecurityConfig[Security Configuration]
    Auth --> TokenValidator[Token Validator]
    Sanitize --> SanitizeConfig[Sanitization Configuration]
    
    SecurityConfig --> ConfigStore[Configuration Store]
    SanitizeConfig --> ConfigStore
    
    Auth --> AuditLogger[Audit Logger]
    Sanitize --> AuditLogger
    AuditLogger --> Monitoring[Monitoring System]
```

## Configuration Examples

### Development Environment

```yaml
jairouter:
  security:
    enabled: true
    api-key:
      enabled: true
      keys:
        - key-id: "dev-admin"
          key-value: "dev-admin-key-12345"
          permissions: ["admin", "read", "write"]
    sanitization:
      response:
        enabled: true
    audit:
      enabled: true
      log-level: "DEBUG"
```

### Production Environment

```yaml
jairouter:
  security:
    enabled: true
    api-key:
      enabled: true
      keys:
        - key-id: "prod-admin"
          key-value: "${PROD_ADMIN_API_KEY}"
          permissions: ["admin", "read", "write"]
    jwt:
      enabled: true
      secret: "${JWT_SECRET}"
    sanitization:
      response:
        enabled: true
        sensitive-words: ["password", "secret", "token"]
    audit:
      enabled: true
      retention-days: 365
```

## Best Practices

### Authentication Security
- Use strong API Keys (at least 32 characters)
- Rotate API Keys and JWT secrets regularly
- Set reasonable expiration times
- Enable caching for performance improvement

### Data Protection
- Configure sanitization rules according to business needs
- Regularly review and update sanitization patterns
- Ensure compliance

### Operations Security
- Enable detailed audit logs
- Configure real-time alerts
- Backup configurations regularly
- Monitor system performance

## Environment Variables

```bash
# API Key Configuration
export ADMIN_API_KEY="your-admin-api-key-here"
export USER_API_KEY="your-user-api-key-here"

# JWT Configuration
export JWT_SECRET="your-jwt-secret-key-here"

# Production also requires the initial admin password (a missing or weak value fails fast)
export INITIAL_ADMIN_PASSWORD="your-strong-admin-password"
# Note: only JWT_SECRET is read (the legacy PROD_JWT_SECRET name was removed, #674); binding and gate agree

# Redis Configuration (if enabled; Spring Boot binds spring.data.redis.* to the following environment variables by default)
export SPRING_DATA_REDIS_HOST="localhost"
export SPRING_DATA_REDIS_PORT="6379"
export SPRING_DATA_REDIS_PASSWORD="your-redis-password"
```

## Monitoring Metrics

### Authentication Metrics
- `jairouter_security_authentication_attempts_total`: Total authentication attempts
- `jairouter_security_authentication_successes_total`: Total successful authentications
- `jairouter_security_authentication_failures_total`: Total authentication failures

### Sanitization Metrics
- `jairouter_security_sanitization_operations_total`: Total sanitization operations
- `jairouter_security_sanitization_duration_seconds`: Sanitization operation duration

## Next Steps

1. Read the [API Key Management Guide](api-key-management.md) to understand detailed authentication configuration
2. Review the [Data Sanitization Configuration](data-sanitization.md) to learn how to protect sensitive data
3. Refer to the [Troubleshooting Guide](troubleshooting.md) to resolve common issues
4. Configure monitoring and alerts to ensure secure system operation
