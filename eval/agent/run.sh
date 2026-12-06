#!/usr/bin/env bash
#
# agent 评测：Java 只导出，Python 侧用 ragas 的 agent 指标算分。
#
# 与 eval/rag/run.sh 同一个形状、同一套约定（缺 key 退 2、门槛不过退 1、报告落在 reports/），
# 区别只在指标：那边是检索与生成的 Ragas 指标，这边是 ToolCall*/AgentGoalAccuracy/InstanceRubrics。
#
# 用法：
#   ./eval/agent/run.sh                       # 8 题，1 轮
#   ./eval/agent/run.sh --only single         # 只跑某一档（改一个动作时用这个）
#   ./eval/agent/run.sh --only recon-full     # 只跑某一题（调一条轨迹时用这个）
#   ./eval/agent/run.sh --runs 3              # 跑三轮，各出一份分
#   ./eval/agent/run.sh --update-baseline     # 确认改好了，把这次钉成基线
#   ./eval/agent/run.sh --from-score eval/agent/reports/score.json   # 不调模型，只按门槛重算
#
# 退出码：0 = 门槛全过；1 = 有不达标/回归；2 = 缺 key 或环境没起。

set -uo pipefail

cd "$(dirname "$0")/../.." || exit 1

if [ -f .env ]; then
    set -a
    # shellcheck disable=SC1091
    . ./.env
    set +a
fi

# 缺 key 是失败，不是跳过。这里三处要模型：导出跑真 agent、judge 判目标、judge 判 rubric。
if [ -z "${DEEPSEEK_API_KEY:-}" ] && [ -z "${EVAL_JUDGE_API_KEY:-}" ]; then
    echo "缺 DEEPSEEK_API_KEY（或 EVAL_JUDGE_API_KEY）：agent 评测要真模型跑真任务。"
    exit 2
fi

runs=1
pass_args=()
args=("$@")
index=0
while [ "$index" -lt "${#args[@]}" ]; do
    arg="${args[$index]}"
    case "$arg" in
        --runs)
            index=$((index + 1))
            runs="${args[$index]:-1}"
            ;;
        --runs=*)
            runs="${arg#--runs=}"
            ;;
        *)
            pass_args+=("$arg")
            ;;
    esac
    index=$((index + 1))
done

# --only 也要往导出传一份：只影响算分的话，导出照样把 8 题全跑一遍，成本白花。
only=""
skip_export=0
cursor=0
while [ "$cursor" -lt "${#pass_args[@]}" ]; do
    arg="${pass_args[$cursor]}"
    case "$arg" in
        --only)
            cursor=$((cursor + 1))
            only="${pass_args[$cursor]:-}"
            ;;
        --only=*) only="${arg#--only=}" ;;
        --from-score|--from-score=*) skip_export=1 ;;
    esac
    cursor=$((cursor + 1))
done

venv="eval/agent/.venv"
if [ ! -x "$venv/bin/python" ]; then
    echo "== agent 评测：建 venv（首次）=="
    python3 -m venv "$venv" || exit 2
fi
"$venv/bin/pip" install -q --disable-pip-version-check -r eval/agent/requirements.txt || exit 2

worst=0
attempt=1
while [ "$attempt" -le "$runs" ]; do
    out="eval/agent/reports/run.jsonl"
    score_args=()
    if [ "${#pass_args[@]}" -gt 0 ]; then
        score_args=("${pass_args[@]}")
    fi
    if [ "$runs" -gt 1 ]; then
        out="eval/agent/reports/run-${attempt}.jsonl"
        echo "== 第 ${attempt}/${runs} 轮 =="
    fi

    if [ "$skip_export" -eq 0 ]; then
        echo "== 1/2 导出（Java test，@Tag eval，不进回归）=="
        ./mvnw -o -pl claw4j-eval -am -Peval test \
            -Dtest=AgentEvalExportTest \
            -Dsurefire.failIfNoSpecifiedTests=false \
            -Dclaw4j.eval.output="$out" \
            -Dclaw4j.eval.only="$only" || exit $?
    else
        echo "== 1/2 跳过导出（--from-score 只重算旧分数）=="
    fi

    echo "== 2/2 算分（ragas 的 agent 指标）=="
    # 空数组不能展开成 ""：argparse 会把它当成一个没名字的位置参数，报 unrecognized arguments。
    if [ "${#score_args[@]}" -gt 0 ]; then
        "$venv/bin/python" eval/agent/run_agent_eval.py --run "$out" "${score_args[@]}"
    else
        "$venv/bin/python" eval/agent/run_agent_eval.py --run "$out"
    fi
    code=$?
    [ "$code" -gt "$worst" ] && worst=$code
    [ "$code" -eq 2 ] && exit 2
    attempt=$((attempt + 1))
done

if [ "$runs" -gt 1 ]; then
    echo
    echo "跑了 ${runs} 轮。要钉基线只认单轮全量（--runs 的均值会让基线跟着次数漂）："
    echo "  ./eval/agent/run.sh --update-baseline"
fi

exit "$worst"
