# Deployment Guide

<!-- 版本信息 -->
> **Doc Version**: 1.0.2  
> **Last Updated**: 2026-05-21  
> **Git Commit**: 61384b4a  
> **Author**: Lincoln
<!-- /版本信息 -->



This guide covers various deployment options for JAiRouter, from simple standalone deployment to production-ready containerized environments.

> Start with the application topology: [Single-Node Deployment](single-node.md) (the repository
> default: local state, persistence, and backup) or [Multi-Replica Deployment](multi-replica.md)
> (shared-state prerequisites, required settings, and limits).

## Deployment Options

JAiRouter supports multiple deployment strategies:

1. **[Docker Deployment](docker.md)** - Containerized deployment (recommended)
2. **[Kubernetes Deployment](kubernetes.md)** - Orchestrated container deployment
3. **[Production Environment](production.md)** - Production-ready configurations
4. **[China Optimization](china-optimization.md)** - Optimized deployment for China

## Quick Deployment

### Docker (Recommended)

The fastest way to deploy JAiRouter:

The image starts with the `prod` profile, and the startup gate requires `JWT_SECRET` and
`INITIAL_ADMIN_PASSWORD`. If either is missing (or still the factory default), the container exits
immediately with `Exited (1)` and the log shows the reason reported by `StartupSecurityGate`.

```bash
# Pull the latest image
docker pull sodlinken/jairouter:latest

# Generate the two secrets required by the startup gate
# (JWT_SECRET needs at least 32 characters, the admin password at least 12)
# Use -base64, not -hex: a random hex string is rejected as a weak key by the startup gate
export JWT_SECRET="$(openssl rand -base64 48)"
export INITIAL_ADMIN_PASSWORD="ChangeMe-To-A-Strong-Password"

# Start the container (-e without a value reads the variable from the current shell)
docker run -d \
  --name jairouter \
  -p 8080:8080 \
  -e JWT_SECRET \
  -e INITIAL_ADMIN_PASSWORD \
  sodlinken/jairouter:latest
```

To mount custom configuration and logs, create the host directories first and make `logs` writable
by the container user (uid 10010): `mkdir -p config logs && sudo chown 10010:10010 logs`.

### Standalone JAR

For simple deployments without Docker:

```bash
# Download from Releases page
# https://github.com/Lincoln-cn/JAiRouter/releases

# Or use wget (replace VERSION with actual version number)
wget https://github.com/Lincoln-cn/JAiRouter/releases/download/vVERSION/model-router-VERSION.jar

# Run the application
java -jar model-router-VERSION.jar
```

## Configuration for Deployment

### Environment Variables

Configure JAiRouter using environment variables:

```bash
# Server configuration
export SERVER_PORT=8080
export SPRING_PROFILES_ACTIVE=prod

# Required for production startup (the gate fails fast without them)
export JWT_SECRET="<at-least-32-characters>"
export INITIAL_ADMIN_PASSWORD="<your-strong-admin-password>"

# Service configuration
export MODEL_SERVICES_CHAT_LOAD_BALANCE_TYPE=least-connections
export MODEL_SERVICES_CHAT_RATE_LIMIT_CAPACITY=1000

# Storage configuration
export STORE_TYPE=file
export STORE_PATH=/app/config
```

### Configuration Files

Mount configuration files for persistent settings:

```yaml
# docker-compose.yml
version: '3.8'
services:
  jairouter:
    image: sodlinken/jairouter:latest
    ports:
      - "8080:8080"
    volumes:
      - ./config:/app/config:ro
      - ./logs:/app/logs
    environment:
      - SPRING_PROFILES_ACTIVE=prod
      - JWT_SECRET=${JWT_SECRET:?set a strong jwt secret}
      - INITIAL_ADMIN_PASSWORD=${INITIAL_ADMIN_PASSWORD:?set a strong password}
    restart: unless-stopped
```

## Health Checks

Configure health checks for deployment orchestration:

### Docker Health Check

```dockerfile
HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=3 \
  CMD curl -f http://localhost:8080/actuator/health/liveness || exit 1
```

### Kubernetes Health Check

```yaml
apiVersion: v1
kind: Pod
spec:
  containers:
  - name: jairouter
    image: sodlinken/jairouter:latest
    livenessProbe:
      httpGet:
        path: /actuator/health
        port: 8080
      initialDelaySeconds: 60
      periodSeconds: 30
    readinessProbe:
      httpGet:
        path: /actuator/health/readiness
        port: 8080
      initialDelaySeconds: 30
      periodSeconds: 10
```

## Monitoring Setup

### Prometheus Integration

JAiRouter exposes metrics for Prometheus:

```yaml
# prometheus.yml
scrape_configs:
  - job_name: 'jairouter'
    static_configs:
      - targets: ['jairouter:8080']
    metrics_path: '/actuator/prometheus'
    scrape_interval: 15s
```

### Log Management

Configure structured logging for production:

```yaml
# application-prod.yml
logging:
  level:
    org.unreal.modelrouter: INFO
    org.springframework.web: WARN
  pattern:
    console: "%d{yyyy-MM-dd HH:mm:ss} [%thread] %-5level %logger{36} - %msg%n"
    file: "%d{yyyy-MM-dd HH:mm:ss} [%thread] %-5level %logger{36} - %msg%n"
  file:
    name: /app/logs/jairouter.log
    max-size: 100MB
    max-history: 30
```

## Security Configuration Guide

JAiRouter provides multi-layered security mechanisms to protect your deployment:

### Authentication and Authorization
- **API Key Authentication**: Simple authentication mechanism suitable for service-to-service communication
- **JWT Authentication**: Complete solution for user authentication
- **Role-Based Access Control**: Fine-grained access control based on roles

### Network Security
- **HTTPS Support**: Protect data transmission through TLS encryption
- **Firewall Configuration**: Restrict unnecessary port access
- **Request Filtering**: Prevent malicious requests and attacks

### Application Security
- **Input Validation**: Prevent injection attacks and malicious input
- **Sensitive Information Protection**: Configuration encryption and key management
- **Security Header Settings**: Prevent common web attacks

## Logging Configuration Guide

JAiRouter supports flexible logging configuration, including:

### Log Levels
- **TRACE**: Most detailed log information for debugging
- **DEBUG**: Detailed debugging information
- **INFO**: General informational messages
- **WARN**: Warning information
- **ERROR**: Error information

### Log Formats
- **Console Output**: Concise format suitable for development environments
- **File Logs**: Detailed format suitable for production environments
- **Structured Logs**: JSON format for easy log analysis and processing

### Log Management
- **Log Rotation**: Automatic management of log file size and quantity
- **Log Compression**: Save storage space
- **Log Archiving**: Long-term storage of important logs

## Security Considerations

### Network Security

- Use HTTPS in production
- Implement proper firewall rules
- Consider VPN or private networks for backend services

### Access Control

```yaml
# Example nginx configuration for authentication
server {
    listen 443 ssl;
    server_name jairouter.example.com;
    
    # SSL configuration
    ssl_certificate /path/to/cert.pem;
    ssl_certificate_key /path/to/key.pem;
    
    # Basic authentication
    auth_basic "JAiRouter Access";
    auth_basic_user_file /etc/nginx/.htpasswd;
    
    location / {
        proxy_pass http://jairouter:8080;
        proxy_set_header Host $host;
        proxy_set_header X-Real-IP $remote_addr;
        proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
        proxy_set_header X-Forwarded-Proto $scheme;
    }
}
```

## Performance Tuning

### JVM Configuration

```bash
# Production JVM settings
java -Xms512m -Xmx2g \
     -XX:+UseG1GC \
     -XX:MaxGCPauseMillis=200 \
     -XX:+HeapDumpOnOutOfMemoryError \
     -XX:HeapDumpPath=/app/logs/ \
     -jar jairouter.jar
```

### Connection Pooling

```yaml
# application-prod.yml
server:
  tomcat:
    threads:
      max: 200
      min-spare: 10
    connection-timeout: 20000
    max-connections: 8192
```

## Backup and Recovery

### Configuration Backup

```bash
# Backup configuration
tar -czf jairouter-config-$(date +%Y%m%d).tar.gz config/

# Automated backup script
#!/bin/bash
BACKUP_DIR="/backup/jairouter"
DATE=$(date +%Y%m%d_%H%M%S)
mkdir -p $BACKUP_DIR
tar -czf $BACKUP_DIR/config-$DATE.tar.gz config/
find $BACKUP_DIR -name "config-*.tar.gz" -mtime +30 -delete
```

### Database Backup (if using external storage)

```bash
# Example for PostgreSQL
pg_dump -h postgres-host -U username -d jairouter > jairouter-db-$(date +%Y%m%d).sql
```

## Scaling Strategies

### Horizontal Scaling

Deploy multiple JAiRouter instances behind a load balancer:

```yaml
# docker-compose.yml for multiple instances
version: '3.8'
services:
  jairouter-1:
    image: sodlinken/jairouter:latest
    ports:
      - "8081:8080"
    volumes:
      - ./config:/app/config:ro
  
  jairouter-2:
    image: sodlinken/jairouter:latest
    ports:
      - "8082:8080"
    volumes:
      - ./config:/app/config:ro
  
  nginx:
    image: nginx:alpine
    ports:
      - "80:80"
    volumes:
      - ./nginx.conf:/etc/nginx/nginx.conf:ro
    depends_on:
      - jairouter-1
      - jairouter-2
```

### Vertical Scaling

Increase resources for single instance:

```yaml
# docker-compose.yml with resource limits
services:
  jairouter:
    image: sodlinken/jairouter:latest
    deploy:
      resources:
        limits:
          cpus: '2.0'
          memory: 4G
        reservations:
          cpus: '1.0'
          memory: 2G
```

## Troubleshooting Deployment

### Common Issues

**Port Already in Use**:
```bash
# Check what's using the port
netstat -tulpn | grep :8080
# or
lsof -i :8080
```

**Permission Issues**:
```bash
# Fix file permissions
chmod -R 755 config/
chown -R 1000:1000 logs/
```

**Memory Issues**:
```bash
# Monitor memory usage
docker stats jairouter
# Increase memory limits
docker run -m 2g sodlinken/jairouter:latest
```

### Log Analysis

```bash
# View application logs
docker logs jairouter

# Follow logs in real-time
docker logs -f jairouter

# Search for errors
docker logs jairouter 2>&1 | grep ERROR
```

## Next Steps

Choose your deployment method:

1. **[Docker Deployment](docker.md)** - Start with containerized deployment
2. **[Kubernetes Deployment](kubernetes.md)** - For orchestrated environments
3. **[Production Environment](production.md)** - Production-ready configurations
4. **[China Optimization](china-optimization.md)** - Optimized for China networks
5. **[JWT Persistence Deployment Checklist](jwt-persistence-deployment-checklist.md)** - Complete checklist for JWT persistence deployment
