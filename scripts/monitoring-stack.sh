#!/bin/bash

# JAiRouter 监控栈启动脚本 v1.9.5
# 用于快速启动完整的监控体系（Prometheus + Grafana + AlertManager + Loki + Tempo）

set -e

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# 仓库根目录：compose 文件、.env 与 data/ 一律以仓库根为基准。
#（compose 从 compose 文件所在目录读 .env，命名卷也挂在该 project 下；
#  此前 cd 到 scripts/ 导致 .env 生成在 scripts/ 下、compose 根本读不到）
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
cd "$REPO_ROOT"
COMPOSE_FILE="$REPO_ROOT/docker-compose.monitoring.yml"

# 监控栈必须与主栈（docker-compose.yml）共享同一个 Docker 网络：
# 主栈 compose 创建的网络名是 <project>_jairouter-network（网络 key 为 jairouter-network），
# 监控栈以 external 方式引用它。project 名取值优先级：
# COMPOSE_PROJECT_NAME 环境变量 > .env > 仓库根目录名（与 compose 的取值一致）。
resolve_project_name() {
    if [ -n "${COMPOSE_PROJECT_NAME:-}" ]; then
        echo "$COMPOSE_PROJECT_NAME"
        return
    fi
    if [ -f "$REPO_ROOT/.env" ]; then
        local env_name
        env_name=$(sed -n 's/^COMPOSE_PROJECT_NAME=//p' "$REPO_ROOT/.env" | head -n 1 | tr -d '"' | tr -d "'" | tr -d '\r')
        if [ -n "$env_name" ]; then
            echo "$env_name"
            return
        fi
    fi
    basename "$REPO_ROOT"
}

PROJECT_NAME="$(resolve_project_name)"
NETWORK_NAME="${PROJECT_NAME}_jairouter-network"
# 供 docker-compose.monitoring.yml 的 external 网络 name: 使用
export JAIROUTER_NETWORK_NAME="$NETWORK_NAME"

# 解析 compose 命令（docker compose v2 或 docker-compose v1）
resolve_compose_command() {
    if docker compose version &> /dev/null; then
        COMPOSE_CMD="docker compose"
    else
        COMPOSE_CMD="docker-compose"
    fi
}

# 颜色定义
RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
NC='\033[0m' # No Color

# 日志函数
log_info() {
    echo -e "${BLUE}[INFO]${NC} $1"
}

log_success() {
    echo -e "${GREEN}[SUCCESS]${NC} $1"
}

log_warning() {
    echo -e "${YELLOW}[WARNING]${NC} $1"
}

log_error() {
    echo -e "${RED}[ERROR]${NC} $1"
}

# 检查 Docker 是否安装
check_docker() {
    if ! command -v docker &> /dev/null; then
        log_error "Docker 未安装，请先安装 Docker"
        exit 1
    fi
    
    if ! command -v docker-compose &> /dev/null && ! docker compose version &> /dev/null; then
        log_error "Docker Compose 未安装，请先安装 Docker Compose"
        exit 1
    fi
    
    log_success "Docker 环境检查通过"
}

# 检查网络是否存在
check_network() {
    local network_name="$NETWORK_NAME"
    
    if ! docker network ls --format '{{.Name}}' | grep -qx "$network_name"; then
        log_info "创建 Docker 网络：$network_name"
        # 打上 compose 管理标签：主栈 docker compose up 时复用该网络而不是报 incorrect label
        docker network create \
            --label "com.docker.compose.project=$PROJECT_NAME" \
            --label "com.docker.compose.network=jairouter-network" \
            --driver bridge \
            "$network_name"
    else
        log_info "Docker 网络已存在：$network_name"
    fi
}

# 创建必要的目录
create_directories() {
    log_info "创建监控配置目录..."
    mkdir -p monitoring/loki
    mkdir -p monitoring/tempo
    mkdir -p monitoring/promtail
    mkdir -p monitoring/blackbox
    mkdir -p monitoring/alertmanager
    mkdir -p monitoring/grafana/provisioning/datasources
    mkdir -p monitoring/grafana/provisioning/dashboards
    mkdir -p monitoring/grafana/dashboards
    mkdir -p monitoring/prometheus/rules
    mkdir -p data/prometheus
    mkdir -p data/grafana
    mkdir -p data/loki
    mkdir -p data/tempo
    mkdir -p data/redis
    
    log_success "目录创建完成"
}

# 生成环境变量文件
generate_env() {
    if [ ! -f "$REPO_ROOT/.env" ]; then
        log_info "生成 .env 环境变量文件..."
        cat > "$REPO_ROOT/.env" << EOF
# JAiRouter 监控栈环境变量配置

# Grafana 配置
GRAFANA_USER=admin
GRAFANA_PASSWORD=admin

# Redis 配置
REDIS_PASSWORD=jairouter_redis_password_2026

# MySQL Exporter 配置（可选）
MYSQL_EXPORTER_USER=exporter
MYSQL_EXPORTER_PASSWORD=exporter

# JAiRouter 配置
SPRING_PROFILES_ACTIVE=prod
SERVER_PORT=8080
EOF
        log_success ".env 文件已生成：$REPO_ROOT/.env（compose 从仓库根读取）"
    else
        log_info ".env 文件已存在，跳过生成"
    fi
}

# 生成 blackbox-exporter 默认配置（仓库不带该文件时）
# blackbox profile 起不来的直接根因：compose 把 ./monitoring/blackbox 挂成 /etc/blackbox，
# 目录为空时 --config.file=/etc/blackbox/blackbox.yml 找不到，容器直接退出
generate_blackbox_config() {
    mkdir -p "$REPO_ROOT/monitoring/blackbox"
    if [ ! -f "$REPO_ROOT/monitoring/blackbox/blackbox.yml" ]; then
        log_info "生成 blackbox-exporter 默认配置..."
        cat > "$REPO_ROOT/monitoring/blackbox/blackbox.yml" << 'EOF'
modules:
  http_2xx:
    prober: http
    timeout: 5s
    http:
      valid_http_versions: ["HTTP/1.1", "HTTP/2.0"]
      valid_status_codes: [200]
      method: GET
      follow_redirects: true
  tcp_connect:
    prober: tcp
    timeout: 5s
EOF
        log_success "blackbox.yml 已生成：$REPO_ROOT/monitoring/blackbox/blackbox.yml"
    fi
}

# 启动监控栈
start_monitoring() {
    log_info "启动 JAiRouter 监控栈..."

    # 检测 docker compose 命令
    resolve_compose_command

    # 使用项目根目录的 docker-compose 文件
    $COMPOSE_CMD -f "$COMPOSE_FILE" up -d

    log_success "监控栈启动完成"
}

# 显示访问信息
show_access_info() {
    echo ""
    log_success "=========================================="
    log_success "   JAiRouter 监控栈已启动"
    log_success "=========================================="
    echo ""
    echo "访问地址:"
    echo "  ${BLUE}Prometheus:${NC}      http://localhost:9090"
    echo "  ${BLUE}Grafana:${NC}         http://localhost:3001 (默认 admin/admin，可用 GRAFANA_USER/GRAFANA_PASSWORD 覆盖)"
    echo "  ${BLUE}AlertManager:${NC}    http://localhost:9093"
    echo "  ${BLUE}Loki:${NC}            http://localhost:3100"
    echo "  ${BLUE}Tempo:${NC}           http://localhost:3200"
    echo "  ${BLUE}Zipkin (Tempo):${NC}  http://localhost:9411"
    echo "  ${BLUE}Node Exporter:${NC}   http://localhost:9100"
    echo "  ${BLUE}MySQL Exporter:${NC}  http://localhost:9104"
    echo "  ${BLUE}Blackbox Exporter:${NC} http://localhost:9115"
    echo "  ${BLUE}Redis:${NC}           localhost:6379"
    echo "  ${BLUE}Docker 网络:${NC}      $NETWORK_NAME（监控栈与主栈共享）"
    echo ""
    echo "使用说明:"
    echo "  1. 访问 Grafana 配置 Prometheus 数据源"
    echo "  2. 导入异常管理仪表盘 (monitoring/grafana/dashboards/exception-management.json)"
    echo "  3. 在 Prometheus 中验证指标：jairouter_errors_*"
    echo ""
    echo "停止监控栈:"
    echo "  $0 stop"
    echo ""
    echo "查看日志:"
    echo "  $0 logs [service_name]"
    echo ""
}

# 停止监控栈
stop_monitoring() {
    log_info "停止 JAiRouter 监控栈..."

    resolve_compose_command

    $COMPOSE_CMD -f "$COMPOSE_FILE" down
    log_success "监控栈已停止"
}

# 查看日志
view_logs() {
    local service=$1

    resolve_compose_command

    if [ -z "$service" ]; then
        log_info "查看所有服务日志..."
        $COMPOSE_CMD -f "$COMPOSE_FILE" logs -f
    else
        log_info "查看 $service 服务日志..."
        $COMPOSE_CMD -f "$COMPOSE_FILE" logs -f "$service"
    fi
}

# 清理数据
clean_data() {
    log_warning "警告：此操作将删除所有监控数据（compose 命名卷）并删除监控栈容器！"
    read -p "确定要继续吗？(y/N): " confirm
    
    if [ "$confirm" = "y" ] || [ "$confirm" = "Y" ]; then
        log_info "清理监控数据（compose 命名卷 + data/ 遗留目录）..."
        resolve_compose_command
        # 监控数据实际存放在 compose 命名卷（driver: local）里，必须连卷一起删
        $COMPOSE_CMD -f "$COMPOSE_FILE" down -v --remove-orphans
        # 仓库根 data/ 下的遗留目录（历史版本把数据生成在此）
        rm -rf data/prometheus/*
        rm -rf data/grafana/* data/loki/* data/tempo/* data/redis/*
        # 旧版本生成在 scripts/data 下的死目录（基准错误时代留下的）
        rm -rf "$SCRIPT_DIR/data/prometheus" "$SCRIPT_DIR/data/grafana" "$SCRIPT_DIR/data/loki" "$SCRIPT_DIR/data/tempo" "$SCRIPT_DIR/data/redis"
        log_success "数据清理完成"
    else
        log_info "操作已取消"
    fi
}

# 显示帮助
show_help() {
    echo "JAiRouter 监控栈管理脚本 v1.9.5"
    echo ""
    echo "用法：$0 [command]"
    echo ""
    echo "命令:"
    echo "  start       启动监控栈"
    echo "  stop        停止监控栈"
    echo "  restart     重启监控栈"
    echo "  logs        查看日志 (可指定服务名)"
    echo "  clean       清理所有数据"
    echo "  status      查看服务状态"
    echo "  help        显示此帮助信息"
    echo ""
    echo "示例:"
    echo "  $0 start                    # 启动监控栈"
    echo "  $0 logs prometheus          # 查看 Prometheus 日志"
    echo "  $0 stop                     # 停止监控栈"
    echo ""
}

# 查看状态
check_status() {
    log_info "服务状态:"

    resolve_compose_command

    $COMPOSE_CMD -f "$COMPOSE_FILE" ps
}

# 主函数
main() {
    case "${1:-start}" in
        start)
            check_docker
            check_network
            create_directories
            generate_env
            generate_blackbox_config
            start_monitoring
            show_access_info
            ;;
        stop)
            stop_monitoring
            ;;
        restart)
            stop_monitoring
            sleep 2
            start_monitoring
            ;;
        logs)
            view_logs "$2"
            ;;
        clean)
            clean_data
            ;;
        status)
            check_status
            ;;
        help|-h|--help)
            show_help
            ;;
        *)
            log_error "未知命令：$1"
            show_help
            exit 1
            ;;
    esac
}

main "$@"
