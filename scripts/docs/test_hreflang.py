#!/usr/bin/env python3
"""Self-test for scripts/docs/hreflang_hook.py."""

import importlib.util
from pathlib import Path

HOOK_PATH = Path(__file__).with_name("hreflang_hook.py")
_spec = importlib.util.spec_from_file_location("hreflang_hook", HOOK_PATH)
hook = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(hook)


class _Page:
    canonical_url = "https://jairouter.com/docs/deployment/github-pages/"


def main() -> None:
    # 1) Relative hrefs (as emitted by Material + static-i18n)
    html = (
        "<head>"
        "<link rel=alternate href=./ hreflang=zh>"
        "<link rel=alternate href=../../en/deployment/github-pages/ hreflang=en>"
        "</head>"
    )
    out = hook.on_post_page(html, _Page(), config={})
    assert (
        'href="https://jairouter.com/docs/deployment/github-pages/" hreflang="zh-CN"'
        in out
    )
    assert (
        'href="https://jairouter.com/docs/en/deployment/github-pages/" hreflang="en"'
        in out
    )
    assert out.count('hreflang="x-default"') == 1
    assert (
        'href="https://jairouter.com/docs/deployment/github-pages/" hreflang="x-default"'
        in out
    )

    # 2) Idempotent: running again must not duplicate x-default or change URLs
    assert hook.on_post_page(out, _Page(), config={}) == out

    # 3) Quoted attributes (pre-minify form)
    html_q = '<link rel="alternate" href="../../en/foo/" hreflang="zh">'
    out_q = hook.on_post_page(html_q, _Page(), config={})
    assert (
        'href="https://jairouter.com/docs/en/foo/" hreflang="zh-CN"' in out_q
    )

    # 4) Pages without hreflang are left untouched
    html_no = "<head><title>x</title></head>"
    assert hook.on_post_page(html_no, _Page(), config={}) == html_no

    print("hreflang hook self-test: OK")


if __name__ == "__main__":
    main()
