#!/bin/sh
# agent-autoloop 的「只触发」入口：规则里不再写流程，只让合拍开始今晚的夜间批。
#
# 用法（rules.json 的 command）：
#   /home/openclaw/huji-agent/night-batch-trigger.sh {prompt}
#
# 约定：向 stdout 打印最后一条结论；失败打印原因并以非 0 退出（中台只看最后一条回复）。
# 环境：复用同目录 env.sh 里的 HUJI_BASE_URL / HUJI_TOKEN / HUJI_AGENT_USER_ID / HUJI_PROJECT_ID。
set -eu

HERE=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
if [ -f "$HERE/env.sh" ]; then
  . "$HERE/env.sh"
fi

HUJI_BASE_URL="${HUJI_BASE_URL:?缺少 HUJI_BASE_URL}"
HUJI_AGENT_USER_ID="${HUJI_AGENT_USER_ID:?缺少 HUJI_AGENT_USER_ID（夜间任务必须按成员身份运行）}"
HUJI_PROJECT_ID="${HUJI_PROJECT_ID:?缺少 HUJI_PROJECT_ID}"
HUJI_TOKEN="${HUJI_TOKEN:-}"
# 不在这里用宿主 date 兜底：22:00 与跨午夜由合拍按上海时钟和业务日规则判断。
# 只有显式补跑才传 HUJI_BIZ_DATE；其余请求省略 bizDate，让服务端决定「本次计划的夜晚」。
BIZ_DATE="${HUJI_BIZ_DATE:-}"

fail() {
  echo "失败：$1" >&2
  echo "失败：$1"
  exit 1
}

if [ -n "$BIZ_DATE" ]; then
  case "$BIZ_DATE" in
    [0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]) ;;
    *) fail "HUJI_BIZ_DATE 格式应为 YYYY-MM-DD" ;;
  esac
  json=$(cat <<EOF
{"userId":$HUJI_AGENT_USER_ID,"projectId":$HUJI_PROJECT_ID,"bizDate":"$BIZ_DATE"}
EOF
)
else
  json=$(cat <<EOF
{"userId":$HUJI_AGENT_USER_ID,"projectId":$HUJI_PROJECT_ID}
EOF
)
fi

response=$(curl -sS -m 1800 -X POST "${HUJI_BASE_URL%/}/internal/project-context/night-batch" \
  -H "Content-Type: application/json" \
  ${HUJI_TOKEN:+-H "X-Sidecar-Token: $HUJI_TOKEN"} \
  -d "$json") || fail "请求合拍失败（网络或超时）"

# 合拍返回 Result 包装：成功时 data 里是 run；正常无工作时 data.skipped=true；失败时 message 是原因
command -v jq >/dev/null 2>&1 || command -v node >/dev/null 2>&1 || fail "缺少 jq 或 node，无法解析合拍返回的 JSON"

json_get() {
  if command -v jq >/dev/null 2>&1; then
    printf '%s' "$1" | jq -r "$2" 2>/dev/null || true
  else
    printf '%s' "$1" | node -e '
      const fs = require("node:fs");
      try {
        const obj = JSON.parse(fs.readFileSync(0, "utf8"));
        const data = obj && typeof obj.data === "object" && obj.data !== null ? obj.data : {};
        const map = {
          id: data.id,
          status: data.status,
          runNo: data.runNo,
          message: data.message != null && data.message !== "" ? data.message : obj?.message,
          skipped: data.skipped === true ? "true" : "",
        };
        const val = map[process.argv[1]];
        if (val !== undefined && val !== null) process.stdout.write(String(val));
      } catch {}
    ' "$3"
  fi
}

run_id=$(json_get "$response" '.data.id // empty' id)
run_status=$(json_get "$response" '.data.status // empty' status)
run_no=$(json_get "$response" '.data.runNo // empty' runNo)
message=$(json_get "$response" '((.data.message | select(type == "string" and length > 0)) // .message // empty)' message)
skipped=$(json_get "$response" 'if .data.skipped == true then "true" else empty end' skipped)

if [ "$skipped" = "true" ]; then
  echo "未发起夜间批：${message:-当前不是有效夜间工作日}"
  exit 0
fi

if [ -z "$run_id" ]; then
  fail "${message:-返回里没有 run（${response}）}"
fi

echo "夜间批已由合拍编排：${run_no}（runId=${run_id}，状态=${run_status}）"
