# vLLM 多实例负载均衡：JAiRouter 实战

<!-- 版本信息 -->
> **文档版本**: 1.0.0
> **最后更新**: 2026-12-30
> **适用版本**: v3.12.x
> **Git 提交**: 664d88ad8
> **作者**: Lincoln
<!-- /版本信息 -->

单卡跑不动、单实例扛不住，或者你有两台以上的 GPU 服务器都在提供同一个模型时，常见的诉求是：**把多个 vLLM 实例合成一个模型名**，由网关按权重分流，并对故障实例自动摘除。JAiRouter 的「资源池」正是为此设计的。

## 目标架构

```text
             ┌──► vLLM 实例 A :8000  (--served-model-name qwen-vllm-a)
OpenAI 客户端 ──► JAiRouter ──┤
             └──► vLLM 实例 B :8000  (--served-model-name qwen-vllm-b)
             （池名 auto-model，strategy: weighted-random）
```

客户端只需要知道池名 `auto-model`，不关心后面有几台机器、哪个实例被选中。

## 前置条件

- 1–2 台能运行 vLLM 的 GPU 机器（本文假设两台各有一个实例，地址分别为 `http://gpu-a:8000`、`http://gpu-b:8000`；单机也可以起两个端口练手）。
- JAiRouter 已启动，并且能访问上面两个地址。
- 已有一个可用的网关 API Key（[API Key 管理](../security/api-key-management.md)）。

## 第 1 步：启动 vLLM 实例

在每个节点上启动 vLLM。**`--served-model-name` 要记录好，后面 JAiRouter 的实例 `name` 要与它一致。**

节点 A：

```bash
docker run --rm --gpus all \
  -p 8000:8000 \
  vllm/vllm-openai:latest \
  --model Qwen/Qwen2.5-7B-Instruct \
  --served-model-name qwen-vllm-a
```

节点 B：

```bash
docker run --rm --gpus all \
  -p 8000:8000 \
  vllm/vllm-openai:latest \
  --model Qwen/Qwen2.5-7B-Instruct \
  --served-model-name qwen-vllm-b
```

验证每个实例自身可用：

```bash
curl http://gpu-a:8000/v1/models
curl http://gpu-b:8000/v1/models
```

## 第 2 步：在 JAiRouter 中登记两个 vLLM 实例

用管理员 JWT 调用配置接口。每个实例的 `adapter` 填 `vllm`，`path` 填 `/v1/chat/completions`：

```bash
TOKEN=$(curl -s -X POST http://localhost:8080/api/auth/jwt/login \
  -H 'Content-Type: application/json' \
  -d '{"username":"admin","password":"ChangeMeOnFirstStartup123456"}' \
  | jq -r .data.token)

curl -X POST http://localhost:8080/api/config/instance/chat \
  -H "X-Jairouter-Token: $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{
    "name": "qwen-vllm-a",
    "baseUrl": "http://gpu-a:8000",
    "path": "/v1/chat/completions",
    "adapter": "vllm",
    "weight": 1
  }'

curl -X POST http://localhost:8080/api/config/instance/chat \
  -H "X-Jairouter-Token: $TOKEN" \
  -H 'Content-Type: application/json' \
  -d '{
    "name": "qwen-vllm-b",
    "baseUrl": "http://gpu-b:8000",
    "path": "/v1/chat/completions",
    "adapter": "vllm",
    "weight": 1
  }'
```

记下每个实例响应里的 `instanceId`（实例管理中的 `instanceId`），下一步配置资源池成员要用它。查看实例列表：

```bash
curl -H "X-Jairouter-Token: $TOKEN" \
  http://localhost:8080/api/config/instance/chat
```

> 也可以直接在 `config/router/services.yml` 的 `model.services.chat.instances` 中写两条声明，并用 `instance-id` 指定成员 ID。动态配置 API 的好处是修改立即生效，不必改文件。

## 第 3 步：定义资源池

资源池有两种配置方式：**控制台**（配置管理 → 资源池，热生效）或 **配置文件** `config/router/pools.yml`。

配置文件示例：

```yaml
model:
  pools:
    - pool-name: auto-model
      name: Qwen 双实例池
      service-type: chat
      enabled: true
      strategy: weighted-random
      members:
        - instance-id: <实例A的instanceId>
          weight: 2
        - instance-id: <实例B的instanceId>
          weight: 1
```

说明：

- `pool-name` 就是客户端请求中的 `model`（这里是 `auto-model`，也可以取一个更具体的名字，如 `qwen-pool`）。
- `members[].instance-id` 填第 2 步记下的真实 `instanceId`。
- `weight` 是**池级权重**（成员之间的比例）；实例自身的 `weight` 仍作用于池内二次选路。示例表示 A 分摊约 2/3 流量、B 约 1/3。
- 可选字段 `model-name`：指定响应回显的模型名（缺省用实例名）。
- 支持的 `strategy`：`weighted-random`（默认）/ `round-robin` / `least-connections` / `ip-hash`。

如果走配置文件，保存后重启（或按你的部署方式触发配置重载）JAiRouter；如果走控制台，保存即生效。

## 第 4 步：验证负载均衡

用 API Key 向池名 `auto-model` 连续发 6 次请求，观察响应体中的 `model` 字段：

```bash
for i in 1 2 3 4 5 6; do
  curl -s http://localhost:8080/v1/chat/completions \
    -H 'Content-Type: application/json' \
    -H 'X-API-Key: <JAIRouter-API-Key>' \
    -d '{"model":"auto-model","messages":[{"role":"user","content":"hi"}],"max_tokens":8}' \
    | jq -r '.model'
done
```

预期：

- 请求全部成功（`choices` 非空）。
- 响应中的 `model` 可能出现 `qwen-vllm-a` 或 `qwen-vllm-b`——这是**池路由后实际被选中的实例模型名**，不是 bug；非流式和流式出站请求的 `model` 都会改写为实际实例名。
- 权重 2:1 时，多次请求中 A 的次数大致为 B 的 2 倍（随机策略下样本量小会有波动）。

### 故障切换验证

把节点 B 的 vLLM 停掉（或改一个连不上的地址），再重复上面的循环：

- 网关的健康检查/熔断会把 B 标为不可用，请求应全部落到 A 上且仍然成功。
- 恢复 B 后，选路会重新纳入 B（健康恢复后自动重新参与）。

如果请求报 503，先确认池里至少有一个健康实例；确认方法见 [资源池与负载均衡配置](../configuration/load-balancing.md)。

## 常见问题

| 现象 | 排查 |
| --- | --- |
| 请求 `model` 用池名返回 404 | 检查 `pool-name` 拼写、`service-type` 是否为 `chat`、池是否 `enabled` |
| 池总选不到某实例 | 检查 `instance-id` 是否与实例管理里的 `instanceId` 完全一致；重量为 0 的成员不会分流 |
| 上游 vLLM 返回模型不存在 | 实例 `name` 与 vLLM `--served-model-name` 不一致；两者改成同一个值 |
| 想要会话粘性 | 请求里带上 `X-Session-ID` 与用户 ID，负载均衡器会按会话粘性选择实例 |
| 503 较多 | 查熔断状态和实例健康；见 [故障排除](../troubleshooting/common-issues.md) |

## 下一步

- 配置更大范围的全局限流：[限流配置](../configuration/rate-limiting.md)。
- 观察每个实例的调用量与错误率：[Prometheus + Grafana 监控](./prometheus-grafana-monitoring.md)。
- 资源池字段的完整说明：[负载均衡](../configuration/load-balancing.md)。
