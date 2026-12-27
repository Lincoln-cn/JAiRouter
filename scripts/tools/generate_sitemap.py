#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
Generate sitemap.xml for the JAiRouter site (marketing pages + documentation).

Output: website/sitemap.xml — the file must live at the published site root,
right next to CNAME / robots.txt.

Published URL layout (see .github/workflows/docs.yml):
  /                 Chinese marketing page
  /en/              English marketing page
  /privacy.html     Chinese privacy policy
  /en/privacy.html  English privacy policy
  /docs/...         Chinese documentation (mkdocs default locale)
  /docs/en/...      English documentation
"""

import subprocess
import sys
from datetime import datetime
from pathlib import Path
from xml.sax.saxutils import escape

# Configuration
BASE_URL = "https://jairouter.com"
PROJECT_ROOT = Path(__file__).resolve().parents[2]
DOCS_DIR = PROJECT_ROOT / "docs"
SITEMAP_FILE = PROJECT_ROOT / "website" / "sitemap.xml"

# Marketing pages: (url path after BASE_URL, source file for lastmod, priority,
#                   changefreq, Chinese alternate path, English alternate path)
PROMO_PAGES = (
    ("/", "website/index.html", 1.0, "weekly", "/", "/en/"),
    ("/en/", "website/en/index.html", 0.9, "weekly", "/", "/en/"),
    ("/privacy.html", "website/privacy.html", 0.3, "yearly", "/privacy.html", "/en/privacy.html"),
    ("/en/privacy.html", "website/en/privacy.html", 0.3, "yearly", "/privacy.html", "/en/privacy.html"),
)

# Priority / change frequency by top-level documentation section
SECTION_META = {
    "": (0.9, "weekly"),
    "index.md": (1.0, "weekly"),
    "getting-started": (0.9, "monthly"),
    "configuration": (0.8, "monthly"),
    "api-reference": (0.8, "monthly"),
    "deployment": (0.8, "monthly"),
    "monitoring": (0.7, "weekly"),
    "security": (0.7, "weekly"),
    "tracing": (0.7, "weekly"),
    "troubleshooting": (0.6, "monthly"),
    "development": (0.6, "weekly"),
    "reference": (0.5, "monthly"),
}
DEFAULT_META = (0.5, "monthly")


def git_last_modified(path: Path) -> str:
    """Last commit date of a file, falling back to its mtime outside git."""
    rel = path.relative_to(PROJECT_ROOT).as_posix()
    try:
        result = subprocess.run(
            ["git", "log", "-1", "--format=%cs", "--", rel],
            cwd=str(PROJECT_ROOT),
            capture_output=True,
            text=True,
            timeout=15,
        )
        date = result.stdout.strip()
        if result.returncode == 0 and date:
            return date
    except (OSError, subprocess.SubprocessError):
        pass
    return datetime.fromtimestamp(path.stat().st_mtime).strftime("%Y-%m-%d")


def doc_rel_url(relative_md: str) -> str:
    """Turn a docs/<locale>/ relative markdown path into a URL sub path."""
    path = relative_md[:-3]  # strip .md
    if path == "index":
        return ""
    if path.endswith("/index"):
        return path[:-6] + "/"
    return path + "/"


def scan_locale(locale: str) -> dict:
    """Map language-neutral relative markdown path -> source file."""
    root = DOCS_DIR / locale
    pages = {}
    if not root.is_dir():
        return pages
    for md_file in sorted(root.rglob("*.md")):
        pages[md_file.relative_to(root).as_posix()] = md_file
    return pages


def section_meta(relative_md: str):
    if relative_md == "index.md":
        return SECTION_META["index.md"]
    first = relative_md.split("/", 1)[0]
    return SECTION_META.get(first, DEFAULT_META)


def render_entry(loc: str, lastmod: str, changefreq: str, priority: float, alternates) -> str:
    lines = [
        "  <url>",
        f"    <loc>{escape(loc)}</loc>",
        f"    <lastmod>{lastmod}</lastmod>",
        f"    <changefreq>{changefreq}</changefreq>",
        f"    <priority>{priority:.1f}</priority>",
    ]
    for hreflang, href in alternates:
        lines.append(
            f'    <xhtml:link rel="alternate" hreflang="{hreflang}" href="{escape(href)}"/>'
        )
    lines.append("  </url>")
    return "\n".join(lines)


def generate_sitemap():
    entries = []  # (priority, loc, xml)

    # Marketing site
    for url_path, source, priority, changefreq, zh_path, en_path in PROMO_PAGES:
        loc = BASE_URL + url_path
        alternates = [
            ("zh-CN", BASE_URL + zh_path),
            ("en", BASE_URL + en_path),
            ("x-default", BASE_URL + zh_path),
        ]
        lastmod = git_last_modified(PROJECT_ROOT / source)
        entries.append((priority, loc, render_entry(loc, lastmod, changefreq, priority, alternates)))

    # Documentation: pair docs/zh and docs/en by relative path so every URL
    # carries the complete set of language alternates.
    zh_pages = scan_locale("zh")
    en_pages = scan_locale("en")
    all_relative = sorted(set(zh_pages) | set(en_pages))

    docs_count = 0
    for relative_md in all_relative:
        zh_source = zh_pages.get(relative_md)
        en_source = en_pages.get(relative_md)
        priority, changefreq = section_meta(relative_md)
        sub_path = doc_rel_url(relative_md)

        dates = [git_last_modified(p) for p in (zh_source, en_source) if p is not None]
        lastmod = max(dates) if dates else datetime.now().strftime("%Y-%m-%d")

        zh_loc = BASE_URL + "/docs/" + sub_path
        en_loc = BASE_URL + "/docs/en/" + sub_path
        alternates = [
            ("zh-CN", zh_loc),
            ("en", en_loc),
            ("x-default", zh_loc),
        ]

        # zh and en pages share priority/changefreq/lastmod; keep both URLs.
        for loc in (zh_loc, en_loc):
            entries.append(
                (priority, loc, render_entry(loc, lastmod, changefreq, priority, alternates))
            )
            docs_count += 1

    entries.sort(key=lambda item: (-item[0], item[1]))

    parts = [
        '<?xml version="1.0" encoding="UTF-8"?>',
        '<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9"',
        '        xmlns:xhtml="http://www.w3.org/1999/xhtml">',
    ]
    parts.extend(xml for _, _, xml in entries)
    parts.append("</urlset>")
    parts.append("")

    SITEMAP_FILE.parent.mkdir(parents=True, exist_ok=True)
    SITEMAP_FILE.write_text("\n".join(parts), encoding="utf-8", newline="\n")

    print(f"Sitemap generated successfully: {SITEMAP_FILE.relative_to(PROJECT_ROOT).as_posix()}")
    print(f"Total URLs included: {len(entries)} (marketing: {len(PROMO_PAGES)}, docs: {docs_count})")


if __name__ == "__main__":
    try:
        generate_sitemap()
    except OSError as exc:
        print(f"Failed to generate sitemap: {exc}", file=sys.stderr)
        sys.exit(1)
