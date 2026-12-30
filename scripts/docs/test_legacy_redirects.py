#!/usr/bin/env python3
"""回归测试：已删除旧文档路径的静态跳转页（覆盖 GSC 404 里的旧文档 URL）。"""

from __future__ import annotations

import importlib.util
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
MODULE_PATH = ROOT / "scripts" / "tools" / "generate_legacy_redirects.py"

# 这些旧路径出现在 GSC 的 404 列表里（部分为 zh/en 成对）。
REQUIRED = {
    "/development/knowledge-base-governance/": "/docs/development/contributing/",
    "/en/development/knowledge-base-governance/": "/docs/en/development/contributing/",
    "/development/doc-maintenance/": "/docs/development/contributing/",
    "/en/troubleshooting/issue-fixes/": "/docs/en/troubleshooting/common-issues/",
    "/development/deployment-testing/": "/docs/development/testing/",
    "/en/development/deployment-testing/": "/docs/en/development/testing/",
    "/en/development/performance-optimization/": "/docs/en/development/contributing/",
}


def load_module():
    spec = importlib.util.spec_from_file_location("generate_legacy_redirects", MODULE_PATH)
    assert spec is not None and spec.loader is not None
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def main() -> int:
    module = load_module()
    sitemap = ROOT / "website" / "sitemap.xml"
    docs_pages = set(module.iter_docs_pages(sitemap))
    for target in set(module.REMOVED_PAGE_REDIRECTS.values()):
        assert target in docs_pages, f"redirect target not in sitemap: {target}"

    with tempfile.TemporaryDirectory() as tmp:
        site_dir = Path(tmp)
        created, skipped = module.generate_redirects(ROOT, site_dir, sitemap)
        assert created > 0
        for old_path, target_path in REQUIRED.items():
            out_file = site_dir / old_path.lstrip("/") / "index.html"
            assert out_file.is_file(), f"missing redirect page: {out_file}"
            html = out_file.read_text(encoding="utf-8")
            assert 'http-equiv="refresh"' in html, old_path
            assert 'rel="canonical"' in html, old_path
            assert f"https://jairouter.com{target_path}" in html, old_path
        assert "noindex" in html

    print("legacy redirect test OK: removed page redirects generated")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())