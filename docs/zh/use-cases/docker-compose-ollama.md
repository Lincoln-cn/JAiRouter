# Docker Compose 一键部署 Ollama + JAiRouter

<!-- 版本信息 -->
> **文档版本**: 1.0.0
> **最后更新**: 2026-12-30
> **适用版本**: v3.12.x
> **Git 提交**: 664d88ad8
> **作者**: Lincoln
<!-- /版本信息 -->

本文给出一份可直接使用的 `docker-compose.yml`：一个容器跑 Ollama，一个容器跑 JAiRouter，两者在同一 Docker 网络内通过服务名互相访问。完成后你会得到一个对外的 OpenAI 兼容入口 `http://localhost:8080/v1`。

## 前置条件

- 已安装 Docker 和 Docker Compose v2（`docker compose version` 可用）。
- 本机有 `curl` 和（可选）`jq`。
- 如果希望 Ollama 使用 NVIDIA GPU，宿主机需装好驱动与 NVIDIA Container Toolkit，并在下面 `ollama` 服务里加 `deploy.resources.reservations.devices`（纯 CPU 也能跑，只是慢）。

## 第 1 步：准备 compose 文件

新建目录并写入 `docker-compose.yml`：

```yaml
services:
  ollama:
    image: ollama/ollama:latest
    container_name: jairouter-ollama
    ports:
      - "127.0.0.1:11434:11434"
    volumes:
      - ollama_data:/root/.ollama
    restart: unless-stopped

  jairouter:
    image: sodlinken/jairouter:latest
    container_name: jairouter
    depends_on:
      - ollama
    ports:
      - "127.0.0.1:8080:8080"
    environment:
      SPRING_PROFILES_ACTIVE: dev
    restart: unless-stopped

volumes:
  ollama_data:
```

说明：

- 这里使用 `SPRING_PROFILES_ACTIVE: dev`，方便本地零配置试跑。**生产环境请把 profile 改为 `prod`，并设置 `JWT_SECRET` 与 `INITIAL_ADMIN_PASSWORD`**，详见 [生产环境部署](../deployment/production.md)。
- 两个端口都只绑定到 `127.0.0.1`，避免直接暴露到局域网。
- **不要在容器内使用 `localhost` 访问对方**：JAiRouter 访问 Ollama 的地址应是 `http://ollama:11434`（服务名），这是下一步配置实例时的 `baseUrl`。
- JAiRouter 镜像以非 root 用户（UID/GID 10010）运行；如果你额外给它挂了配置/日志卷，需要 `chown -R 10010:10010` 授权，否则会写不进去。

## 第 2 步：启动并拉取模型

```bash
docker compose up -d
docker compose ps
```

等 JAiRouter 健康检查通过（日志出现启动完成）：

```bash
curl http://localhost:8080/actuator/health
```

拉取一个示例模型到 Ollama 卷：

```bash
docker compose exec ollama ollama pull qwen2.5:7b
docker compose exec ollama ollama list
```

## 第 3 步：在 JAiRouter 中登记 Ollama 实例

获取管理员 JWT：

```bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"ChangeMeOnFirstStartup123456"}' \
  | jq -r .data.token)
```

登记实例（`baseUrl` 使用 compose 服务名 `ollama`）：

```bash
curl -X POST http://localhost:8080/api/config/instance/chat \
  -H "X-Jairouter-Token: $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{
    "name": "qwen2.5:7b",
    "baseUrl": "http://ollama:11434",
    "path": "/api/chat",
    "adapter": "ollama",
    "weight": 1
  }'
```

## 第 4 步：创建 API Key 并端到端验证

在控制台 `http://localhost:8080` 的「API Key 管理」中创建一把 Key（详见 [API Key 管理](../security/api-key-management.md)），然后验证：

```bash
curl http://localhost:8080/v1/chat/completions \
  -H 'Content-Type: application/json' \
  -H 'X-API-Key: <JAIRouter-API-Key>' \
  -d '{
    "model": "qwen2.5:7b",
    "messages": [{"role": "user", "content": "用一句话介绍 JAiRouter"}],
    "max_tokens": 64
  }'
```

返回 `choices[0].message.content` 即表示链路打通：`客户端 → jairouter 容器 → ollama 容器`。

> 注意：网关凭据在 `X-API-Key` 头里；`Authorization` 是透传给下游推理服务的头，不用于网关鉴权。

## 常用运维命令

```bash
docker compose logs -f jairouter        # 查看网关日志
docker compose logs -f ollama           # 查看推理引擎日志
docker compose restart jairouter        # 重启网关
docker compose down                     # 停止并删除容器（保留 ollama_data 卷）
docker compose down -v                  # 连同模型卷一起删除（慎用）
```

## 常见问题

| 现象 | 原因与处理 |
| --- | --- |
| `502` / 连不上上游 | `baseUrl` 写成了 `localhost:11434`；在容器网络里改成 `http://ollama:11434` |
| 模型拉取失败或很慢 | `docker compose exec ollama ollama pull qwen2.5:7b` 查看进度；磁盘空间不足时先清理 |
| 端口被占用 | 改宿主机端口，如 `8080:8080` → `18080:8080`；容器内端口不变 |
| 网关起不来且日志提示权限被拒 | 挂载的目录没有给 UID 10010 写权限；`chown -R 10010:10010 <目录>` |
| 上游返回模型不存在 | 实例 `name` 必须与 `ollama list` 中的模型 tag 一致 |
| 语音或命令提示 `docker compose` 不存在 | 使用旧版 `docker-compose`，或升级到 Docker Compose v2 |

更多错误码见 [错误码对照表](../api-reference/error-codes.md)。

## 下一步

- 不只想用 Ollama？继续阅读 [用 Ollama 提供 OpenAI 兼容 API](./ollama-openai-gateway.md) 了解 OpenAI SDK 适配。
- 多副本 / 多模型分流：[vLLM 多实例负载均衡](./vllm-load-balancing.md)。
- 把实例加到编程助手里：[Cline / Continue 接入本地模型](./coding-assistant-integration.md)。
