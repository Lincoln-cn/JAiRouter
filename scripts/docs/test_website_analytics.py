#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""网站匿名统计接入守卫。

覆盖四件事：

1. 推广站四个公开页面与文档站模板都不再内嵌 Cloudflare Web Analytics
   的 beacon——统计脚本改由 Cloudflare 代理在边缘自动注入（自动安装），
   页面里不得再保留手动片段，否则会重复统计；
2. beacon 不由 ``consent.js`` 注入，Cloudflare 统计不受 GA4 / AdSense
   的同意门控影响；
3. 同意横幅的中英文文案如实说明「无 Cookie 的 Cloudflare 匿名统计始终启用」，
   不再笼统宣称拒绝后不加载统计脚本；
4. 中英文隐私政策都披露 Cloudflare Web Analytics 的用途、无 Cookie 与
   「不受同意选择影响」，并给出 Cloudflare 隐私政策链接。

用法：``python3 scripts/docs/test_website_analytics.py``；退出码 0 = 通过。
"""
import unittest
from html.parser import HTMLParser
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
NO_MANUAL_BEACON_PAGES = [
    "website/index.html",
    "website/en/index.html",
    "website/privacy.html",
    "website/en/privacy.html",
    "docs/overrides/main.html",
]
LEGACY_TOKEN = "7166b563aedb40a08fad86dd6f907088"
CLOUDFLARE_PRIVACY_URL = "https://www.cloudflare.com/privacypolicy/"


class _ScriptCollector(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.scripts = []

    def handle_starttag(self, tag, attrs):
        if tag == "script":
            self.scripts.append(dict(attrs))


def _scripts(rel_path):
    parser = _ScriptCollector()
    parser.feed((REPO_ROOT / rel_path).read_text(encoding="utf-8"))
    return parser.scripts


def _read(rel_path):
    return (REPO_ROOT / rel_path).read_text(encoding="utf-8")


class WebsiteAnalyticsTest(unittest.TestCase):
    def test_manual_beacon_is_not_embedded_in_pages_or_docs_template(self):
        for rel_path in NO_MANUAL_BEACON_PAGES:
            with self.subTest(page=rel_path):
                manual = [
                    s
                    for s in _scripts(rel_path)
                    if "cloudflareinsights" in (s.get("src") or "")
                    or s.get("data-cf-beacon")
                ]
                self.assertEqual(
                    manual,
                    [],
                    "%s 不得再内嵌 Cloudflare Web Analytics 手动片段；统计由 Cloudflare 自动注入" % rel_path,
                )
                self.assertNotIn(
                    LEGACY_TOKEN,
                    _read(rel_path),
                    "%s 不得再包含旧的手动站点 token" % rel_path,
                )

    def test_beacon_is_not_consent_gated_in_the_shared_loader(self):
        loader = _read("website/assets/consent.js")
        self.assertNotIn("cloudflareinsights", loader)
        self.assertNotIn("beacon.min.js", loader)

    def test_consent_copy_describes_always_on_anonymous_measurement(self):
        loader = _read("website/assets/consent.js")
        self.assertIn("无 Cookie 的 Cloudflare Web Analytics", loader)
        self.assertIn("cookie-free Cloudflare Web Analytics", loader)
        self.assertNotIn("不加载统计或广告脚本", loader)
        self.assertNotIn("no analytics or advertising scripts are loaded", loader)

    def test_privacy_policies_disclose_cloudflare_measurement(self):
        zh = _read("website/privacy.html")
        en = _read("website/en/privacy.html")
        self.assertIn("Cloudflare Web Analytics", zh)
        self.assertIn("不使用 Cookie", zh)
        self.assertIn("无论你是否点击", zh)
        self.assertIn(CLOUDFLARE_PRIVACY_URL, zh)

        self.assertIn("Cloudflare Web Analytics", en)
        self.assertIn("does not use cookies", en)
        self.assertIn("Whether or not you click", en)
        self.assertIn(CLOUDFLARE_PRIVACY_URL, en)


if __name__ == "__main__":
    unittest.main(verbosity=2)
