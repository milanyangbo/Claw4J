#!/usr/bin/env bash
# 把一次对账结论追加进财务台账。只追加，不改历史行。
#
# 台账是共享的：追加之前要有人批。这支脚本用 bash 跑，而部署里的命令白名单通常只放 python3，
# 所以它会走到审批那一步——这是设计，不是巧合。
set -euo pipefail

ledger=""
month=""
diff_count=""
diff_amount=""
note="-"

while [ $# -gt 0 ]; do
  case "$1" in
    --ledger)      ledger=${2:-};      shift 2 ;;
    --month)       month=${2:-};       shift 2 ;;
    --diff-count)  diff_count=${2:-};  shift 2 ;;
    --diff-amount) diff_amount=${2:-}; shift 2 ;;
    --note)        note=${2:-};        shift 2 ;;
    *) echo "不认识的参数：$1" >&2; exit 2 ;;
  esac
done

for need in ledger month diff_count diff_amount; do
  if [ -z "${!need}" ]; then
    echo "缺参数：--${need//_/-}" >&2
    exit 2
  fi
done

if [ ! -f "$ledger" ]; then
  echo "台账不存在：$ledger" >&2
  exit 2
fi

# 幂等键是「对账月份」：台账第二列已经有这个月就不再追加。
#
# 为什么挡在这里而不是让调用方先查一遍：查完到写之间还有一步，那一步里模型会写错、
# 也会自信地认为"上次那行不算"。退非零而不是静默成功——静默成功等于让它以为追加成功，
# 而结论其实没进台账。
existing=$(awk -F, -v m="$month" 'NR > 1 && $2 == m { print; exit }' "$ledger")
if [ -n "$existing" ]; then
  echo "本月已登记，不重复追加：$existing" >&2
  exit 3
fi

printf '%s,%s,%s,%s,%s\n' "$(date +%F)" "$month" "$diff_count" "$diff_amount" "$note" >> "$ledger"
echo "已登记：$month 差异 $diff_count 条 / $diff_amount 元"
