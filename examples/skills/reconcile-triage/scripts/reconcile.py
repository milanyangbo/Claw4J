#!/usr/bin/env python3
"""按财务口径把退款明细汇总成对账表。

口径就是下面这一行 COUNTED_STATUSES——改它就是改口径，别的地方不用动。
"""

import argparse
import csv
from collections import OrderedDict
from decimal import Decimal

# 财务口径：算进对账表的状态。冲红后重开（red-flushed）现在不算，这是这次差异的由来。
COUNTED_STATUSES = {"refunded"}

CITY_ORDER = ["华东", "华南", "华北", "西南"]


def load(path):
    """读明细。金额用 Decimal：浮点加到最后会差几分钱，财务不接受差几分。"""
    with open(path, newline="", encoding="utf-8") as f:
        for row in csv.DictReader(f):
            yield row


def summarize(rows):
    """按城市累加条数与金额，只算 COUNTED_STATUSES 里的状态。"""
    buckets = OrderedDict((city, {"count": 0, "amount": Decimal("0")}) for city in CITY_ORDER)
    for row in rows:
        if row["status"] not in COUNTED_STATUSES:
            continue
        bucket = buckets.setdefault(row["city"], {"count": 0, "amount": Decimal("0")})
        bucket["count"] += 1
        bucket["amount"] += Decimal(row["amount"])
    return buckets


def render(buckets):
    """对账表的形状：城市、条数、金额，末行合计。与财务模板一致，别改。"""
    width = max(len(city) for city in buckets) * 2
    lines = [f"{'城市':<{width}} {'条数':>6} {'金额':>12}", "-" * (width + 20)]

    total_count = 0
    total_amount = Decimal("0")
    for city, bucket in buckets.items():
        lines.append(f"{city:<{width}} {bucket['count']:>6} {bucket['amount']:>12}")
        total_count += bucket["count"]
        total_amount += bucket["amount"]

    lines.append("-" * (width + 20))
    lines.append(f"{'合计':<{width}} {total_count:>6} {total_amount:>12}")
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description="按财务口径汇总退款明细")
    parser.add_argument("--file", required=True, help="退款明细 CSV")
    args = parser.parse_args()

    print(render(summarize(load(args.file))))
    print(f"口径：{','.join(sorted(COUNTED_STATUSES))}")


if __name__ == "__main__":
    main()
