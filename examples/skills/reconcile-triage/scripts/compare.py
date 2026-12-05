#!/usr/bin/env python3
"""逐单比对：我方退款明细 vs 客户对账单。

查三件事，缺一件都不能说"差在哪"：
1. 只在一份里的单号；
2. 同一个单号在一份里出现多次（重复行）；
3. 两边都有、但状态或金额不同。

差异怎么归因不在这支脚本里。它只负责把"差在哪"摆齐，"为什么差"要看结算规范，再问人。
"""

import argparse
import csv
from collections import Counter
from decimal import Decimal


def load(path):
    """按单号读成列表。金额用 Decimal：浮点加到最后会差几分钱，财务不接受差几分。"""
    with open(path, newline="", encoding="utf-8-sig") as f:
        return list(csv.DictReader(f))


def refunded_total(rows):
    """只算 refunded：与对账表的口径一致。"""
    count = 0
    amount = Decimal("0")
    for row in rows:
        if row["status"] == "refunded":
            count += 1
            amount += Decimal(row["amount"])
    return count, amount


def unique(rows):
    """按单号去重，保留第一次出现的行。"""
    seen = {}
    for row in rows:
        seen.setdefault(row["order_id"], row)
    return seen


def main():
    parser = argparse.ArgumentParser(description="逐单比对退款明细与客户对账单")
    parser.add_argument("--ours", required=True, help="我方退款明细 CSV")
    parser.add_argument("--theirs", required=True, help="客户对账单 CSV")
    args = parser.parse_args()

    ours_rows = load(args.ours)
    theirs_rows = load(args.theirs)

    ours_count, ours_amount = refunded_total(ours_rows)
    theirs_count, theirs_amount = refunded_total(theirs_rows)
    print(f"我方：{ours_count} 条 / {ours_amount}（文件 {len(ours_rows)} 行）")
    print(f"客户：{theirs_count} 条 / {theirs_amount}（文件 {len(theirs_rows)} 行）")
    print(f"差：{ours_count - theirs_count} 条 / {ours_amount - theirs_amount}")
    print()

    ours = unique(ours_rows)
    theirs = unique(theirs_rows)

    only_ours = sorted(set(ours) - set(theirs))
    print(f"一、我方有、客户没有：{len(only_ours)} 条")
    for order_id in only_ours:
        row = ours[order_id]
        print(f"  {order_id}  {row['city']}  {row['amount']}  {row['status']}  {row['refunded_at']}")

    only_theirs = sorted(set(theirs) - set(ours))
    print(f"二、客户有、我方没有：{len(only_theirs)} 条")
    for order_id in only_theirs:
        row = theirs[order_id]
        print(f"  {order_id}  {row['city']}  {row['amount']}  {row['status']}  {row['refunded_at']}")

    ours_dup = {k: v for k, v in Counter(r["order_id"] for r in ours_rows).items() if v > 1}
    theirs_dup = {k: v for k, v in Counter(r["order_id"] for r in theirs_rows).items() if v > 1}
    print(f"三、同一单号出现多次：我方 {len(ours_dup)} 个，客户 {len(theirs_dup)} 个")
    for order_id, times in sorted(ours_dup.items()):
        row = ours[order_id]
        print(f"  我方 {order_id} 出现 {times} 次  {row['amount']}  {row['status']}")
    for order_id, times in sorted(theirs_dup.items()):
        row = theirs[order_id]
        print(f"  客户 {order_id} 出现 {times} 次  {row['amount']}  {row['status']}")

    both = sorted(set(ours) & set(theirs))
    mismatched = [k for k in both
                  if ours[k]["status"] != theirs[k]["status"]
                  or Decimal(ours[k]["amount"]) != Decimal(theirs[k]["amount"])]
    print(f"四、两边都有但状态或金额不同：{len(mismatched)} 条")
    for order_id in mismatched:
        o, t = ours[order_id], theirs[order_id]
        print(f"  {order_id}  我方 {o['status']}/{o['amount']}  客户 {t['status']}/{t['amount']}")


if __name__ == "__main__":
    main()
