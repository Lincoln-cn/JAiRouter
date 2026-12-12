#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""成本对账：把网关记的成本与供应商账单按 (供应商, 模型) 对齐，输出差异与可能原因。

不依赖第三方库，也不需要连数据库 —— 输入是两份文件：

  usage.csv   本地用量导出，必含列：provider, model, prompt_tokens, completion_tokens, cost_amount
              可选列：cost_currency, occurred_at
              cost_amount 为空表示「这个模型没配价格」——与 0 是两件事，脚本会分开统计。
  bill.json   供应商账单，形状：{"USD": {"openai": {"gpt-4o": 12.34}, "deepseek": {"deepseek-chat": 3.5}}}

用法：
  python scripts/cost/reconcile-cost.py --usage usage.csv --bill bill.json
  python scripts/cost/reconcile-cost.py --usage usage.csv --bill bill.json --threshold 0.02
  python scripts/cost/reconcile-cost.py --self-check

退出码：0 = 全部在阈值内；1 = 存在超阈值差异；2 = 输入有问题。

导出 usage.csv 的两种办法（见 docs/*/monitoring/cost-accounting.md）：
  H2：SELECT provider, model_name, prompt_tokens, completion_tokens, cost_amount, cost_currency
      FROM token_usage;
  PostgreSQL：COPY (SELECT ... ) TO STDOUT WITH CSV HEADER;
"""

import argparse
import csv
import json
import sys
from collections import defaultdict
from decimal import Decimal, ROUND_HALF_UP

SCALE = Decimal("0.00000001")  # 与 CostCalculator.COST_SCALE 一致（8 位）
ONE_MILLION = Decimal(1_000_000)


def money(value):
    return Decimal(value).quantize(SCALE, rounding=ROUND_HALF_UP)


def compute_cost(prompt_tokens, completion_tokens, input_price, output_price):
    """与 Java 侧 CostCalculator.compute 同口径：先各自折算，再相加，最后 8 位。"""
    prompt = Decimal(max(int(prompt_tokens or 0), 0))
    completion = Decimal(max(int(completion_tokens or 0), 0))
    input_cost = (prompt * Decimal(input_price) / ONE_MILLION).quantize(SCALE, rounding=ROUND_HALF_UP)
    output_cost = (completion * Decimal(output_price) / ONE_MILLION).quantize(SCALE, rounding=ROUND_HALF_UP)
    return (input_cost + output_cost).quantize(SCALE, rounding=ROUND_HALF_UP)


def load_usage(path):
    """返回 [{'provider','model','prompt','completion','cost'(Decimal|None),'currency'}]"""
    rows = []
    with open(path, newline="", encoding="utf-8-sig") as fh:
        reader = csv.DictReader(fh)
        missing = [c for c in ("provider", "model", "prompt_tokens", "completion_tokens", "cost_amount")
                   if c not in (reader.fieldnames or [])]
        if missing:
            raise SystemExit(f"usage.csv 缺少列：{missing}（实际列：{reader.fieldnames}）")
        for raw in reader:
            amount = (raw.get("cost_amount") or "").strip()
            rows.append({
                "provider": (raw.get("provider") or "").strip().lower(),
                "model": (raw.get("model") or "").strip().lower(),
                "prompt": raw.get("prompt_tokens") or 0,
                "completion": raw.get("completion_tokens") or 0,
                "cost": Decimal(amount) if amount else None,
                "currency": (raw.get("cost_currency") or "USD").strip().upper(),
            })
    return rows


def load_bill(path):
    with open(path, encoding="utf-8") as fh:
        data = json.load(fh)
    out = {}
    for currency, providers in data.items():
        for provider, models in providers.items():
            for model, amount in models.items():
                out[(currency.upper(), provider.strip().lower(), model.strip().lower())] = Decimal(str(amount))
    return out


def reconcile(usage, bill, threshold):
    local = defaultdict(lambda: {"cost": Decimal(0), "unpriced": 0, "calls": 0, "currency": "USD"})
    for row in usage:
        key = (row["currency"], row["provider"], row["model"])
        slot = local[key]
        slot["currency"] = row["currency"]
        slot["calls"] += 1
        if row["cost"] is None:
            slot["unpriced"] += 1
        else:
            slot["cost"] += row["cost"]

    keys = sorted(set(local) | set(bill))
    failures = 0
    print(f"{'币种':<6}{'供应商':<12}{'模型':<28}{'本地成本':>16}{'账单':>14}{'差值':>14}{'相对差':>10}  备注")
    print("-" * 116)
    for key in keys:
        currency, provider, model = key
        slot = local.get(key)
        local_cost = money(slot["cost"]) if slot else money(0)
        billed = bill.get(key)
        note = []
        if slot and slot["unpriced"]:
            note.append(f"{slot['unpriced']} 条无价格")
        if billed is None:
            note.append("账单无此行")
            print(f"{currency:<6}{provider:<12}{model:<28}{str(local_cost):>16}{'-':>14}{'-':>14}{'-':>10}  {'; '.join(note)}")
            continue
        diff = money(billed - local_cost)
        rel = (diff / billed).copy_abs() if billed else Decimal(0)
        over = rel > threshold
        if over:
            failures += 1
            note.append("超阈值")
        print(f"{currency:<6}{provider:<12}{model:<28}{str(local_cost):>16}{str(money(billed)):>14}"
              f"{str(diff):>14}{str((rel * 100).quantize(Decimal('0.01'))):>9}%  {'; '.join(note) or '一致'}")
    return failures


def self_check():
    """用公开单价核对公式口径 —— 不涉及任何真实密钥，也不验证「单价表是否最新」。"""
    cases = [
        ("gpt-4o 1k in / 500 out", 1000, 500, "2.50", "10.00", "0.00750000"),
        ("gpt-4o-mini 1M in / 1M out", 1_000_000, 1_000_000, "0.15", "0.60", "0.75000000"),
        ("deepseek-chat 10k in / 2k out", 10_000, 2_000, "0.27", "1.10", "0.00490000"),
        ("零用量", 0, 0, "2.50", "10.00", "0.00000000"),
        ("负数按 0", -5, -5, "2.50", "10.00", "0.00000000"),
    ]
    failed = 0
    for label, prompt, completion, inp, outp, expected in cases:
        got = compute_cost(prompt, completion, inp, outp)
        # 按数值比较：Decimal 的零会打印成 0E-8，与 "0.00000000" 字面不等但值相等
        ok = got == Decimal(expected)
        failed += 0 if ok else 1
        print(f"[{'OK ' if ok else 'FAIL'}] {label:<34} 期望 {expected} 实得 {format(got, 'f')}")
    print("\n说明：以上只验证「给定单价下的折算公式与精度」，单价本身是否最新、账单是否含折扣，"
          "必须用真实账单对账。")
    return failed


def main():
    ap = argparse.ArgumentParser(description="JAiRouter 成本对账")
    ap.add_argument("--usage", help="本地用量 CSV（provider,model,prompt_tokens,completion_tokens,cost_amount）")
    ap.add_argument("--bill", help="供应商账单 JSON（{\"USD\": {\"openai\": {\"gpt-4o\": 12.34}}}）")
    ap.add_argument("--threshold", type=float, default=0.01, help="相对差阈值，默认 0.01（1%%）")
    ap.add_argument("--self-check", action="store_true", help="只跑公式口径自检")
    args = ap.parse_args()

    if args.self_check:
        return 1 if self_check() else 0
    if not args.usage or not args.bill:
        ap.error("需要 --usage 与 --bill（或用 --self-check）")

    usage = load_usage(args.usage)
    bill = load_bill(args.bill)
    failures = reconcile(usage, bill, Decimal(str(args.threshold)))
    print(f"\n共 {len(usage)} 条用量记录，{failures} 个 (供应商, 模型) 超出 {args.threshold:.2%} 阈值")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
