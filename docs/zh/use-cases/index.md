# 场景教程

<!-- 版本信息 -->
> **文档版本**: 1.0.0
> **最后更新**: 2026-12-30
> **适用版本**: v3.12.x
> **Git 提交**: 664d88ad8
> **作者**: Lincoln
<!-- /版本信息 -->

本栏目按「拿到可运行结果」的目标组织：每篇教程都从一条常见需求出发，给出可复制粘贴的配置、验证命令和排查思路。

## 教程列表

| 场景 | 你会得到什么 | 适合谁 |
| --- | --- | --- |
| [用 Ollama 提供 OpenAI 兼容 API](./ollama-openai-gateway.md) | 通过一个 OpenAI 兼容入口调用本地 Ollama 模型 | 本机跑模型、想让 OpenAI SDK 直接调用的开发者 |
| [vLLM 多实例负载均衡](./vllm-load-balancing.md) | 多个 vLLM 实例组成资源池，按策略分流并在实例故障时自动切换 | 有多张 GPU / 多个推理节点的团队 |
| [Docker Compose 一键部署 Ollama + JAiRouter](./docker-compose-ollama.md) | 一份 compose 文件启动网关和推理引擎 | 想快速试跑的开发者 |
| [Cline / Continue 接入本地模型](./coding-assistant-integration.md) | 把编程助手指向 JAiRouter，用本地模型对话与补全 | 使用 VS Code / JetBrains 的开发者 |
| [多租户 API Key、配额与限流](./multi-tenant-api-keys.md) | 给不同团队分配 API Key，并按 key 设置额度与速率 | 平台管理员 / 运维 |
| [Prometheus + Grafana 监控](./prometheus-grafana-monitoring.md) | 抓取 `/actuator/prometheus`，拿到请求量、错误率与延迟看板 | 运维 / SRE |
| [OpenAI SDK 迁移清单](./openai-sdk-migration.md) | 把已有 OpenAI SDK 应用的 base_url 切到 JAiRouter | 应用开发者 |

> 每篇教程都假设 JAiRouter 已在本地 `8080` 端口运行。第一次使用请先看 [快速开始](../getting-started/quick-start.md)；完整配置项见 [配置指南](../configuration/index.md)。
