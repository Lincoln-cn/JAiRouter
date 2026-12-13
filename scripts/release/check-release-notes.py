#!/usr/bin/env python3
"""校验 GitHub Release 正文里的 PR 集合与计数，和 git 合并历史是否一致。

背景：v3.10.1 的正文写「19 个 PR」，实际列 20 个、tag 内含 21 个（漏 #1796）。
这一类错误手工核对很难发现，所以把判据固化成脚本：

  1. `git log --merges <from>..<to>` 里出现的每个 `#N` 都必须出现在正文里
     （确属无关的提交用 `--allow-missing` 显式豁免，并写进发版记录）；
  2. 正文里出现的 `#N` 都必须是该区间真实存在的 PR（防写串号）；
  3. 正文若声明「N 个 PR」/「N PRs」，N 必须等于区间 PR 集合大小。

用法（发布后、改正文前各跑一次）：

    gh release view v3.10.1 --json body -q .body > /tmp/notes.md
    python scripts/release/check-release-notes.py --from v3.10.0 --to v3.10.1 --notes /tmp/notes.md

    # 自检脚本本身
    python scripts/release/check-release-notes.py --self-check
"""

from __future__ import annotations

import argparse
import re
import subprocess
import sys
from pathlib import Path

PR_RE = re.compile(r"#(\d+)")
COUNT_ZH_RE = re.compile(r"(\d+)\s*个\s*PR")
COUNT_EN_RE = re.compile(r"(\d+)\s*PRs?\b")


def merge_pr_numbers(from_ref: str, to_ref: str) -> set[int]:
    """从区间内每个提交的标题里提取 PR 号。

    本仓用 squash 合并，提交不是 merge commit，所以不能用 `--merges`；
    取全部提交标题里的 `#N`，bot 提交没有 PR 号自然被忽略。
    """
    out = subprocess.run(
        ["git", "log", "--format=%s", f"{from_ref}..{to_ref}"],
        capture_output=True,
        text=True,
        check=True,
    ).stdout
    # squash 提交标题末尾是「(#PR)」；正文里引用的 issue 号（如「（#1739） (#1800)」）
    # 取每行最后一个 # 号，避免把 issue 号当成 PR 号。
    numbers: set[int] = set()
    for line in out.splitlines():
        found = PR_RE.findall(line)
        if found:
            numbers.add(int(found[-1]))
    return numbers


def parse_notes(text: str) -> tuple[set[int], list[int]]:
    listed = {int(m) for m in PR_RE.findall(text)}
    counts = [int(n) for n in COUNT_ZH_RE.findall(text)]
    counts += [int(n) for n in COUNT_EN_RE.findall(text)]
    return listed, counts


def check(actual: set[int], text: str, allow_missing: set[int]) -> list[str]:
    listed, counts = parse_notes(text)
    problems: list[str] = []
    missing = sorted(actual - listed - allow_missing)
    extra = sorted(listed - actual)
    if missing:
        problems.append(f"正文缺少区间内的 PR：{missing}")
    if extra:
        problems.append(f"正文多出区间内不存在的 PR：{extra}")
    for n in counts:
        if n != len(listed):
            problems.append(
                f"正文写「{n} 个 PR」，但正文列出的不重复 PR 是 {len(listed)} 个"
            )
        expected = len(actual - allow_missing)
        if n != expected:
            problems.append(
                f"正文写「{n} 个 PR」，扣除豁免后区间实际 {expected} 个"
            )
    return problems


def self_check() -> int:
    actual = {1784, 1785, 1786, 1796, 1800}
    broken = "### 修复内容（4 个 PR）\n\n- a (#1784)\n- b (#1785)\n- c (#1786)\n- d (#1800)\n"
    problems = check(actual, broken, set())
    expects = ["正文缺少区间内的 PR：[1796]", "扣除豁免后区间实际 5 个"]
    if not all(any(e in p for p in problems) for e in expects):
        print(f"[self-check] 期望检出 {expects}，实际 {problems}")
        return 1
    fixed = broken.replace("4 个 PR", "5 个 PR").replace("- d (#1800)", "- d (#1800)\n- e (#1796)")
    remaining = check(actual, fixed, set())
    if remaining:
        print(f"[self-check] 修正后的样例仍报错：{remaining}")
        return 1
    print("[self-check] OK")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--from", dest="from_ref", help="起始 tag/提交（不含）")
    parser.add_argument("--to", dest="to_ref", default="HEAD", help="结束 tag/提交（含），默认 HEAD")
    parser.add_argument("--notes", help="发布说明 markdown 文件；不给则从 stdin 读")
    parser.add_argument("--allow-missing", default="", help="允许正文不列出的 PR 号，逗号分隔")
    parser.add_argument("--self-check", action="store_true", help="只跑内置样例自检")
    args = parser.parse_args()

    if args.self_check:
        return self_check()
    if not args.from_ref or not args.notes:
        parser.error("需要 --from 与 --notes（或 --self-check）")

    text = Path(args.notes).read_text(encoding="utf-8")
    actual = merge_pr_numbers(args.from_ref, args.to_ref)
    allow = {int(x) for x in args.allow_missing.split(",") if x.strip()}
    problems = check(actual, text, allow)
    if problems:
        for problem in problems:
            print(f"[release-notes] {problem}")
        return 1
    print(f"[release-notes] OK：区间 {len(actual)} 个 PR（豁免 {len(allow)} 个）全部列出，计数一致")
    return 0


if __name__ == "__main__":
    sys.exit(main())
