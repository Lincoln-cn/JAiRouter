# GitHub Pages 部署配置

<!-- 版本信息 -->
> **文档版本**: 1.0.3  
> **最后更新**: 2026-09-15  
> **Git 提交**: 61384b4a  
> **作者**: Lincoln
<!-- /版本信息 -->



## 概述

JAiRouter 官网与文档站点通过同一个 GitHub Pages 部署提供。发布产物是一棵合并后的站点树：

- 站点根（`/` 与 `/en/`）：仓库 `website/` 目录下的静态推广页（无构建依赖）
- 文档（`/docs/` 与 `/docs/en/`）：由 MkDocs 构建到 `site/docs/`，再由 `docs.yml` 与推广页合并

`docs.yml` 在推送到 `master` / `main` 且改动涉及 `docs/**`、`website/**`、站点地图/跳转页生成脚本、`mkdocs.yml` 或工作流自身时触发。

## 配置步骤

### 1. 启用 GitHub Pages

1. 进入 GitHub 仓库设置页面
2. 滚动到 "Pages" 部分
3. 在 "Source" 下选择 "GitHub Actions"
4. 保存设置

### 2. 自定义域名配置（可选）

如果需要使用自定义域名：

1. 在 `website/CNAME` 文件中配置域名（构建时会被复制到发布产物根目录）
2. 在域名提供商处配置 DNS 记录：
   - 根域名 `jairouter.com`：按 GitHub Pages 文档配置 A 记录与 CNAME（示例）
   - 类型：A，值：185.199.108.153、185.199.109.153、185.199.110.153、185.199.111.153
   - 类型：CNAME，名称：www，值：lincoln-cn.github.io
   - 子域名场景：类型 CNAME，名称：子域名，值：lincoln-cn.github.io

页面 canonical 与 hreflang 的来源：

- 推广页：`https://jairouter.com/` 与 `https://jairouter.com/en/`（写在 `website/` 的 HTML 中）
- 文档：`site_url` = `https://jairouter.com/docs/`（zh 默认语言），英文文档在 `/docs/en/`
- 站点地图：`https://jairouter.com/sitemap.xml`（由 `scripts/tools/generate_sitemap.py` 生成到 `website/sitemap.xml`）

### 3. 自动部署流程

文档或推广页修改后会自动触发部署：

1. 推送到 `master`（默认分支；`docs.yml` 同时监听 `main` / `master`）
2. `mkdocs build --strict --verbose -d site/docs` 构建文档
3. 将 `website/` 复制到 `site/` 根，合并推广页、文档、CNAME、robots.txt、sitemap.xml
4. 为迁移前的旧文档路径生成静态跳转页（`scripts/tools/generate_legacy_redirects.py`，指向 `/docs/` 下的新地址）
5. 部署合并后的 `site/` 到 GitHub Pages

## 访问地址

- **默认地址**：https://lincoln-cn.github.io/JAiRouter
- **自定义域名**：`jairouter.com`（需要配置 DNS）
- **中文官网**：https://jairouter.com/
- **English site**：https://jairouter.com/en/
- **中文文档**：https://jairouter.com/docs/
- **English docs**：https://jairouter.com/docs/en/

## 部署状态检查

可以在以下位置检查部署状态：

1. GitHub 仓库的 "Actions" 标签页
2. GitHub 仓库的 "Settings" > "Pages" 页面
3. 部署完成后会显示绿色的 ✅ 状态

## 故障排查

### 部署失败

1. 检查 GitHub Actions 日志
2. 确认 `mkdocs.yml` 中 `site_url`、`extra.alternate` 与 `/docs/` 前缀一致
3. 验证 `website/index.html`、`website/en/index.html`、`site/docs/index.html` 与 `site/docs/en/index.html` 均存在
4. 验证 `docs/javascripts/language-switcher.js` 的文档前缀为 `/docs/` 与 `/docs/en/`

### 自定义域名无法访问

1. 检查 DNS 配置是否正确
2. 等待 DNS 传播（可能需要几小时）
3. 确认 `website/CNAME` 文件内容正确，且合并后的发布产物根目录存在 `CNAME`

### 页面显示异常

1. 清除浏览器缓存
2. 检查文档中的链接是否正确
3. 验证图片和资源文件路径
