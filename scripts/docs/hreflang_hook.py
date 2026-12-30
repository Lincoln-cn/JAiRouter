"""MkDocs post-page hook: ``hreflang`` links as absolute, complete URLs.

MkDocs Material renders ``extra.alternate`` through its ``url`` filter and
mkdocs-static-i18n rewrites it per page, so the emitted ``<link>`` tags use
relative hrefs (``./`` or ``../../en/...``) and ``hreflang="zh"``. Google
requires fully-qualified URLs for hreflang annotations, and the rest of the
site (homepage and sitemaps) already uses ``zh-CN`` plus ``x-default``.

This hook post-processes each rendered docs page to:

* resolve every alternate-link href against the page's canonical URL;
* normalise ``zh`` to ``zh-CN``;
* add ``x-default`` pointing at the zh-CN URL when it is missing.

It also runs before or after mkdocs-minify-plugin: the regex accepts quoted,
single-quoted and unquoted attribute values.
"""

from __future__ import annotations

import re
from urllib.parse import urljoin

_ALTERNATE_LINK_RE = re.compile(
    r"""<link\s+rel=["']?alternate["']?\s+"""
    r"""href=(?:"([^"]*)"|'([^']*)'|([^\s>]+))\s+"""
    r"""hreflang=["']?([A-Za-z0-9_-]+)["']?\s*/?>"""
)

_ZH_LINK_RE = re.compile(
    r"""<link rel="alternate" href="([^"]+)" hreflang="zh-CN">"""
)


def normalize_hreflang(html: str, canonical_url: str) -> str:
    """Return ``html`` with absolute, normalised hreflang link tags."""
    if "hreflang=" not in html or not canonical_url:
        return html

    def _replace(match: re.Match[str]) -> str:
        href = match.group(1) or match.group(2) or match.group(3)
        lang = match.group(4)
        if lang.lower() == "zh":
            lang = "zh-CN"
        return (
            f'<link rel="alternate" href="{urljoin(canonical_url, href)}" '
            f'hreflang="{lang}">'
        )

    html = _ALTERNATE_LINK_RE.sub(_replace, html)
    if 'hreflang="x-default"' not in html:
        zh = _ZH_LINK_RE.search(html)
        if zh:
            x_default = (
                f'<link rel="alternate" href="{zh.group(1)}" '
                f'hreflang="x-default">'
            )
            html = html.replace(zh.group(0), zh.group(0) + x_default, 1)
    return html


def on_post_page(output: str, page, config, **kwargs) -> str:
    """MkDocs hook entry point."""
    if not output or "hreflang=" not in output:
        return output
    canonical_url = getattr(page, "canonical_url", "") or ""
    return normalize_hreflang(output, canonical_url)
