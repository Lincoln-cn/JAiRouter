#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""为文档迁移到 /docs/ 之前的旧文档路径生成静态跳转页。

背景：jairouter.com 以前把 MkDocs 文档直接放在站点根目录（例如
/getting-started/quick-start/）。推广页上线后文档搬到 /docs/，旧的书签与外链
需要落到新位置。GitHub Pages 是纯静态托管，不能配置 301，因此在构建产物里
为每个旧文档页面写一个带 canonical、noindex 与 meta refresh/JS 跳转的小页面。

只认 website/sitemap.xml 里 https://jairouter.com/docs/... 的页面 URL：
- /docs/ -> / 与 /docs/en/ -> /en/ 不生成跳转，这两个位置现在是推广页；
- 目标位置已存在文件时跳过（绝不覆盖推广页或新文档）。
"""

from __future__ import annotations

import json
import xml.etree.ElementTree as ET
from html import escape
from pathlib import Path

PROJECT_ROOT = Path(__file__).resolve().parents[2]
BASE_URL = "https://jairouter.com"

# 已删除的旧文档路径（迁入 innerdoc 或并入现有页面后不再公开）。
# 键为旧站点路径，值为当前公开文档路径；这些页面不在 sitemap 里，需显式登记。
REMOVED_PAGE_REDIRECTS = {
    "/development/knowledge-base-governance/": "/docs/development/contributing/",
    "/en/development/knowledge-base-governance/": "/docs/en/development/contributing/",
    "/development/doc-maintenance/": "/docs/development/contributing/",
    "/en/development/doc-maintenance/": "/docs/en/development/contributing/",
    "/troubleshooting/issue-fixes/": "/docs/troubleshooting/common-issues/",
    "/en/troubleshooting/issue-fixes/": "/docs/en/troubleshooting/common-issues/",
    "/development/deployment-testing/": "/docs/development/testing/",
    "/en/development/deployment-testing/": "/docs/en/development/testing/",
    "/development/performance-optimization/": "/docs/development/contributing/",
    "/en/development/performance-optimization/": "/docs/en/development/contributing/",
}
SITEMAP_NS = "{http://www.sitemaps.org/schemas/sitemap/0.9}"

TEMPLATE = """<!doctype html>
<html lang="{lang}">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <title>{title}</title>
  <meta name="robots" content="noindex, follow">
  <link rel="canonical" href="{target}">
  <meta http-equiv="refresh" content="0; url={target}">
  <script>
    window.location.replace({js_target} + window.location.search + window.location.hash);
  </script>
</head>
<body>
  <p>{message} <a href="{target}">{target}</a></p>
</body>
</html>
"""


def iter_docs_pages(sitemap_path: Path) -> list[str]:
    """返回站点地图里的文档新路径，例如 /docs/en/getting-started/。"""
    tree = ET.parse(sitemap_path)
    paths: list[str] = []
    for url in tree.getroot().findall(f"{SITEMAP_NS}url"):
        loc = url.findtext(f"{SITEMAP_NS}loc")
        if not loc or not loc.startswith(BASE_URL + "/docs/"):
            continue
        paths.append(loc[len(BASE_URL):])
    return paths


def build_redirect_page(new_path: str) -> str:
    is_en = new_path.startswith("/docs/en/")
    lang = "en" if is_en else "zh-CN"
    title = "Redirecting to JAiRouter Docs" if is_en else "正在跳转到 JAiRouter 文档"
    message = "This page has moved to" if is_en else "此页面已迁移到"
    target = BASE_URL + new_path
    # 新路径来自站点地图（仓库自己的文档路径），用 JSON 字符串安全嵌入脚本。
    js_target = json.dumps(new_path).replace("</", "<\\/")
    return TEMPLATE.format(
        lang=lang,
        title=escape(title),
        target=escape(target, quote=True),
        js_target=js_target,
        message=escape(message),
    )


def generate_redirects(project_root: Path, site_dir: Path, sitemap_path: Path) -> tuple[int, int]:
    created = 0
    skipped = 0
    for new_path in iter_docs_pages(sitemap_path):
        old_path = new_path[len("/docs"):]
        if old_path in ("/", "/en/"):
            skipped += 1
            continue
        if not old_path.startswith("/") or not old_path.endswith("/"):
            skipped += 1
            continue

        old_rel = old_path.lstrip("/")
        out_file = site_dir / old_rel / "index.html"
        if out_file.resolve() != site_dir.resolve() and site_dir.resolve() not in out_file.resolve().parents:
            raise ValueError(f"refusing to write outside site dir: {out_file}")
        if out_file.exists():
            skipped += 1
            continue

        out_file.parent.mkdir(parents=True, exist_ok=True)
        out_file.write_text(build_redirect_page(new_path), encoding="utf-8")
        created += 1

    for old_path, new_path in REMOVED_PAGE_REDIRECTS.items():
        old_rel = old_path.lstrip("/")
        out_file = site_dir / old_rel / "index.html"
        if out_file.resolve() != site_dir.resolve() and site_dir.resolve() not in out_file.resolve().parents:
            raise ValueError(f"refusing to write outside site dir: {out_file}")
        if out_file.exists():
            skipped += 1
            continue
        out_file.parent.mkdir(parents=True, exist_ok=True)
        out_file.write_text(build_redirect_page(new_path), encoding="utf-8")
        created += 1
    return created, skipped


def main() -> int:
    sitemap_path = PROJECT_ROOT / "website" / "sitemap.xml"
    site_dir = PROJECT_ROOT / "site"
    if not sitemap_path.exists():
        raise SystemExit(f"sitemap not found: {sitemap_path}（先运行 scripts/tools/generate_sitemap.py）")
    if not site_dir.is_dir():
        raise SystemExit(f"site dir not found: {site_dir}（先构建文档并合并推广站）")

    created, skipped = generate_redirects(PROJECT_ROOT, site_dir, sitemap_path)
    print(f"Legacy redirect pages generated: {created} (skipped: {skipped})")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
