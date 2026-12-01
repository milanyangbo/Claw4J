#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
审批验收专用的 MCP server：一个写、一个批量、一个只读。

存在的理由：仓库里没有"有副作用的业务工具"——`querySales` 是只读的（SQL 校验 + 只读事务），
`TodoWrite` 是控制流。没有写工具，"这次到底执行没有"就只能看模型怎么转述，而那正是审批要防的东西。
所以这里造三个，判据全部落在磁盘上：

  approval_refund   写：往 refunds.jsonl 追加一行，回一个退款编号
  approval_export   批量：往 export-<时刻>.csv 写 N 行，回行数与路径
  approval_peek     只读：读 refunds.jsonl 里有几行，用来做"同一台 server 上不拦的那个"对照

`approval_peek` 故意**不**写进 `claw4j.approval.required-tools`：一台 server 上既有要批的也有不要批的，
才说明那道闸是按工具名开的，不是按 server 一刀切。

数据落在 `examples/demo/claw4j-approval/`（仓库内、不进 git；可用 CLAW4J_APPROVAL_DEMO_DIR 改）。
放仓库里而不是系统临时目录：验收时要在已知位置比行数，临时目录每次都得先 find 一遍，
而 find 出来的路径没人记得住是哪一批的。这些文件是验收证据，跑完不要删——用户要自己复跑。
"""

import csv
import json
import os
import sys
import time
import uuid

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from mcp_stdio import Tool, serve  # noqa: E402

SERVER_NAME = "claw4j-approval"

# 仓库根：本文件在 examples/mcp/ 下，往上三层。
_REPO_ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

DATA_DIR = os.environ.get(
    "CLAW4J_APPROVAL_DEMO_DIR",
    os.path.join(_REPO_ROOT, "examples", "demo", "claw4j-approval"),
)

REFUNDS = os.path.join(DATA_DIR, "refunds.jsonl")


def ensure_dir():
    os.makedirs(DATA_DIR, exist_ok=True)
    return DATA_DIR


def positive(value, name, upper):
    try:
        number = int(value)
    except (TypeError, ValueError):
        raise ValueError("%s 要是整数，给的是 %r" % (name, value))
    if number <= 0 or number > upper:
        raise ValueError("%s 要在 1..%d 之间，给的是 %d" % (name, upper, number))
    return number


def refund(arguments):
    """真的写一行。它有没有跑，`refunds.jsonl` 说了算，不看回话。"""
    order = (arguments.get("orderId") or "").strip()
    if not order:
        raise ValueError("orderId 不能为空")
    amount = arguments.get("amount")
    if amount is None:
        raise ValueError("amount 不能为空")
    try:
        money = round(float(amount), 2)
    except (TypeError, ValueError):
        raise ValueError("amount 要是数字，给的是 %r" % (amount,))
    if money <= 0 or money > 100000:
        raise ValueError("amount 要在 0.01..100000 之间，给的是 %s" % money)

    ensure_dir()
    record = {
        "refundId": "RF-" + uuid.uuid4().hex[:10],
        "orderId": order,
        "amount": money,
        "reason": arguments.get("reason") or "未填",
        "at": time.strftime("%Y-%m-%dT%H:%M:%S%z"),
        "pid": os.getpid(),
    }
    with open(REFUNDS, "a", encoding="utf-8") as sink:
        sink.write(json.dumps(record, ensure_ascii=False) + "\n")
    return "已退款 %s：订单 %s，金额 %.2f，编号 %s（记录在 %s）" % (
        record["refundId"], order, money, record["refundId"], REFUNDS)


def export(arguments):
    """批量：一行一个订单，行数由调用方给。用来验"批 N 行是一张卡"。"""
    rows = positive(arguments.get("rows") or 1000, "rows", 100000)
    ensure_dir()
    stamp = time.strftime("%Y%m%d-%H%M%S")
    path = os.path.join(DATA_DIR, "export-%s.csv" % stamp)
    with open(path, "w", encoding="utf-8", newline="") as sink:
        writer = csv.writer(sink)
        writer.writerow(["orderId", "amount", "region"])
        for index in range(rows):
            writer.writerow(["A-%05d" % (1000 + index), "%.2f" % (100 + index * 0.5), "华东"])
    return "已导出 %d 行到 %s（这一个动作就是一次调用、一张审批卡）" % (rows, path)


def peek(arguments):
    """只读：数一数已经落了几条退款。不产生审批，用来做对照。"""
    if not os.path.exists(REFUNDS):
        return "还没有任何退款记录（%s 不存在）" % REFUNDS
    count = 0
    tail = ""
    with open(REFUNDS, "r", encoding="utf-8") as source:
        for line in source:
            line = line.strip()
            if line:
                count += 1
                tail = line
    order = (arguments.get("orderId") or "").strip()
    if order:
        matched = []
        with open(REFUNDS, "r", encoding="utf-8") as source:
            for line in source:
                line = line.strip()
                if line and json.loads(line).get("orderId") == order:
                    matched.append(line)
        return "订单 %s 有 %d 条退款记录：%s" % (order, len(matched), "; ".join(matched) or "无")
    return "一共 %d 条退款记录，最后一条：%s" % (count, tail)


if __name__ == "__main__":
    serve(SERVER_NAME, [
        Tool("approval_refund",
             "给一个订单退款（**有副作用**：会真的写一条退款记录，不可撤销）。金额单位是元。",
             {"orderId": {"type": "string", "description": "订单号，例如 A-1001"},
              "amount": {"type": "number", "description": "退款金额（元），0.01..100000"},
              "reason": {"type": "string", "description": "退款原因，可空"}},
             refund, ["orderId", "amount"]),
        Tool("approval_export",
             "把订单明细导出成 CSV（**批量**：一次可以导很多行，结果落在磁盘上）。",
             {"rows": {"type": "integer", "description": "导出多少行，1..100000，默认 1000"},
              "format": {"type": "string", "description": "目前只支持 csv"}},
             export),
        Tool("approval_peek",
             "只读查询退款记录：给订单号就查那一个，不给就报总数。不会产生任何副作用。",
             {"orderId": {"type": "string", "description": "订单号，可空"}},
             peek),
    ])
