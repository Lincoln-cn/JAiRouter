# 参考资料

<!-- 版本信息 -->
> **文档版本**: 1.0.3  
> **最后更新**: 2027-01-01  
> **Git 提交**: 61384b4a  
> **作者**: Lincoln
<!-- /版本信息 -->



本节包含 JAiRouter 的参考资料和补充信息，为用户提供全面的项目背景、发展历程和专业术语解释。

## 参考资料概述

这里提供了项目的各种参考资料，帮助用户更好地理解和使用 JAiRouter：

### 📋 项目信息
- **更新日志** - 详细的版本历史和功能变更记录
- **发展路线图** - 未来功能规划和技术演进方向
- **常见问题** - 用户最关心的问题和详细解答
- **术语表** - 专业术语和概念的准确定义

### 🎯 使用场景
- 了解项目发展历程和版本特性
- 规划技术选型和升级路径
- 快速解决常见使用问题
- 学习相关技术概念和术语

## 参考章节

### [更新日志](changelog.md)
记录了 JAiRouter 从初始版本到当前版本的所有重要变更：
- **版本历史**: 详细的版本发布记录
- **功能变更**: 新增功能、改进优化和问题修复
- **升级指南**: 版本间的迁移说明和注意事项
- **已知问题**: 当前版本的限制和解决方案

### [发展路线图](roadmap.md)
展示了 JAiRouter 的未来发展规划和技术愿景：
- **版本规划**: 未来版本的功能规划和时间安排
- **技术演进**: 架构升级和技术栈发展方向
- **功能特性**: 计划中的新功能和改进点
- **社区发展**: 开源社区建设和生态系统规划

### [常见问题解答](faq.md)
收集了用户在使用过程中最常遇到的问题：
- **基础问题**: 项目介绍、功能特性、系统要求
- **安装部署**: 环境配置、部署方式、配置管理
- **功能使用**: 负载均衡、限流、熔断、监控
- **故障排查**: 常见错误、性能问题、调试技巧
- **开发集成**: 代码集成、自定义开发、贡献指南

### [术语表](glossary.md)
定义了项目中使用的专业术语和技术概念：
- **核心概念**: API 网关、负载均衡、限流、熔断等
- **技术术语**: 响应式编程、服务发现、配置管理等
- **缩写词汇**: 常用技术缩写的完整解释
- **概念关系**: 术语间的关联和层次结构

### [适配器更新文档](adapter-updates.md)
记录了适配器的更新与配置示例。JAiRouter 内置 13 个适配器：
- **VllmAdapter**: 支持最新的 vLLM OpenAI 兼容 API
- **GpuStackAdapter**: 支持最新的 GPUStack API 特性
- **LocalAiAdapter**: 支持最新的 LocalAI API 特性
- **NormalOpenAiAdapter**: 支持完整的 OpenAI API 特性
- **OllamaAdapter**: 支持最新的 Ollama API 特性
- **XinferenceAdapter**: 支持最新的 Xinference API 特性
- **ClaudeAdapter**: Anthropic Claude 协议适配
- **GeminiAdapter**: Google Gemini 协议适配
- **CohereAdapter**: Cohere 协议适配
- **NvidiaAdapter**: NVIDIA NIM OpenAI 兼容 API 适配
- **LmStudioAdapter**: LM Studio 本地 OpenAI 兼容 API 适配
- **LlamaCppAdapter**: llama.cpp `llama-server` OpenAI 兼容 API 适配
- **StrataAdapter**: Strata 终端服务 OpenAI 兼容 API 适配

更新文档目前提供前 6 个适配器的详细参数与配置说明，并给出新增 4 个 OpenAI 兼容适配器的能力与配置示例。

## 快速导航

### 🆕 新用户推荐阅读顺序
1. [常见问题解答](faq.md) - 了解项目基本信息
2. [术语表](glossary.md) - 学习相关技术概念
3. [更新日志](changelog.md) - 了解当前版本特性
4. [发展路线图](roadmap.md) - 了解未来发展方向

### 🔧 运维人员关注重点
- [更新日志](changelog.md) - 版本升级和兼容性信息
- [常见问题解答](faq.md) - 部署、监控、故障排查
- [术语表](glossary.md) - 监控指标和系统概念

### 👨‍💻 开发人员关注重点
- [发展路线图](roadmap.md) - 技术演进和 API 变更
- [常见问题解答](faq.md) - 集成开发和自定义扩展
- [术语表](glossary.md) - 架构设计和技术实现

## 相关资源

### 官方资源
- **GitHub 仓库**: [https://github.com/Lincoln-cn/JAiRouter](https://github.com/Lincoln-cn/JAiRouter)
- **问题反馈**: [GitHub Issues](https://github.com/Lincoln-cn/JAiRouter/issues)
- **功能讨论**: [GitHub Discussions](https://github.com/Lincoln-cn/JAiRouter/discussions)
- **版本发布**: [GitHub Releases](https://github.com/Lincoln-cn/JAiRouter/releases)

### 社区资源
- **用户案例**: 真实的使用场景和经验分享
- **技术博客**: 深度技术文章和最佳实践
- **视频教程**: 安装配置和使用演示
- **社区论坛**: 用户交流和问题讨论

### 技术文档
- **API 参考**: [API 文档](../api-reference/index.md)
- **配置指南**: [配置说明](../configuration/index.md)
- **部署指南**: [部署文档](../deployment/index.md)
- **监控指南**: [监控配置](../monitoring/index.md)

## 贡献和反馈

### 文档贡献
我们欢迎社区贡献来完善参考资料：
- **内容补充**: 添加遗漏的信息和案例
- **错误修正**: 修复文档中的错误和过时信息
- **翻译工作**: 提供多语言版本的文档
- **用户体验**: 改进文档结构和可读性

### 反馈渠道
如果您在使用参考资料时有任何建议或发现问题：
- **GitHub Issues**: 报告文档问题或提出改进建议
- **GitHub Discussions**: 参与文档相关的讨论
- **邮件联系**: jairouter@example.com
- **社区群组**: 加入用户交流群

### 更新频率
- **更新日志**: 每个版本发布时更新
- **发展路线图**: 每季度更新一次
- **常见问题**: 根据用户反馈持续更新
- **术语表**: 随着功能发展逐步完善

我们致力于提供准确、及时、有用的参考资料，帮助用户更好地使用 JAiRouter。

---

**维护团队**: JAiRouter 文档团队  
**联系方式**: jairouter@example.com
