#!/bin/bash
# AiChat 本地发版：改版本 → 构建 debug → 提交 → 打 tag → 等 CI → 校验 Release
#
# 用法：
#   RELEASE_TOKEN=xxx ./tools/release.sh -m "docs(help): 重写使用说明" --notes-file notes.md
#   RELEASE_TOKEN=xxx ./tools/release.sh -m "fix: xxx" -n "## v1.27.1\n\n### 修复\n- ..."
#
# 必填：
#   RELEASE_TOKEN    带 repo 权限的 GitHub token（只从环境变量读，不进命令行、不进日志）
#   -m               提交说明
#
# 选填：
#   -n / --notes     发布说明；给了就不再改 RELEASE_NOTES.md
#   --notes-file     从文件读发布说明，同上
#   -f / --files     额外要提交的文件，可多次；默认只提交改过版本号的那两个文件
#   --no-bump        版本号已在 build.gradle 里改好，不再自增
#   --no-build       只提交代码，不构建、不改版本号、不打 tag（日常改动用这个）
#   --skip-ci        只提交和打 tag，不等 CI（一般不用）
#
# 做的事（顺序固定，每一步失败就停，不会带着半成品发版）：
#   1. 读远端 master 的最新提交
#   2. versionCode +1；versionName 取当前次版本、修订号 +1（可用 -v 指定）
#   3. 改 .github/RELEASE_NOTES.md（除非给了 -n）
#   4. 本地构建 debug，读包内 versionCode / versionName 确认与仓库一致
#   5. 读每个待提交文件的远端 blob sha，逐个 PUT 到 master（更新已有文件必须带 sha）
#   6. 回读每个文件，确认改动确实写进去了；不一致就停
#   7. 在最后一个提交上建 tag vX.Y.Z；同名 tag 已存在就先删再建
#   8. 每 15 秒查一次运行状态，等 completed 再取结论
#   9. 校验 Release 的 5 个 APK 与 speedtest.txt，以及正文是不是本版
#
# 为什么不用 contents 接口一次提交多个文件：它的额外字段会被静默忽略，
# 返回 200 但只有主文件写入，改动会悄悄丢掉。所以这里逐个文件提交、逐个回读。
set -euo pipefail

REPO="zip8919/AiChat"
API="https://api.github.com/repos/$REPO"
BRANCH="master"
SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$SCRIPT_DIR/.." && pwd)
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

MSG=""
NOTES=""
MESSAGE_TEXT=""
EXTRA_FILES=()
BUMP=1
WAIT_CI=1
DO_BUILD=1
EXPLICIT_VERSION=""

while [ $# -gt 0 ]; do
  case "$1" in
    -m) MSG="$2"; shift 2 ;;
    -n|--notes) NOTES="$2"; shift 2 ;;
    --notes-file) NOTES=$(cat "$2"); shift 2 ;;
    -f|--files) EXTRA_FILES+=("$2"); shift 2 ;;
    -v) EXPLICIT_VERSION="$2"; shift 2 ;;
    --no-bump) BUMP=0; shift ;;
    --no-build) DO_BUILD=0; WAIT_CI=0; shift ;;
    --skip-ci) WAIT_CI=0; shift ;;
    -h|--help) sed -n '2,30p' "$0"; exit 0 ;;
    *) echo "未知参数：$1"; exit 2 ;;
  esac
done

[ -n "${RELEASE_TOKEN:-}" ] || { echo "缺少 RELEASE_TOKEN 环境变量"; exit 2; }
[ -n "$MSG" ] || { echo "缺少提交说明 -m"; exit 2; }

api() {  # api METHOD PATH [BODY_FILE]  → 打印响应体，HTTP 状态码写到 $WORK/code
  local method=$1 path=$2 body=${3:-}
  local attempt=0 delay=2 code
  while :; do
    if [ -n "$body" ]; then
      code=$(curl -sS -m 90 -X "$method" \
        -H "Authorization: Bearer $RELEASE_TOKEN" \
        -H "Accept: application/vnd.github+json" \
        -H "Content-Type: application/json" \
        --data-binary "@$body" "$API$path" -o "$WORK/resp.json" -w '%{http_code}') || code=000
    else
      code=$(curl -sS -m 90 -X "$method" \
        -H "Authorization: Bearer $RELEASE_TOKEN" \
        -H "Accept: application/vnd.github+json" \
        "$API$path" -o "$WORK/resp.json" -w '%{http_code}') || code=000
    fi
    # 5xx 和网络错误按 2/4/8…秒退避重试，单次上限 30 秒；累计超过 2 分钟停下
    if [ "$code" = "000" ] || [ "${code:0:1}" = "5" ]; then
      attempt=$((attempt+1))
      if [ $attempt -ge 7 ]; then
        echo "接口连续失败：$method $path (HTTP $code)" >&2
        cat "$WORK/resp.json" >&2 || true
        return 1
      fi
      sleep "$delay"; delay=$((delay*2)); [ $delay -gt 30 ] && delay=30
      continue
    fi
    break
  done
  # 非 2xx 时把接口原文打到 stderr：否则调用方重定向到文件后只剩一段 traceback
  case "$code" in
    2*) ;;
    *)  echo "   接口 $method $path 返回 HTTP $code：$(head -c 300 "$WORK/resp.json")" >&2 ;;
  esac
  cat "$WORK/resp.json"
}

field() { python3 -c "import json,sys;d=json.load(open('$WORK/resp.json'));print(eval(sys.argv[1]))" "$1"; }

echo "== 1/9 读远端 master =="
api GET "/git/ref/heads/$BRANCH" > /dev/null
BASE_SHA=$(field "d['object']['sha']")
echo "   $BASE_SHA"

echo "== 2/9 计算版本号 =="
GRADLE="$ROOT/app/build.gradle"
[ -f "$GRADLE" ] || { echo "找不到 app/build.gradle"; exit 1; }
OLD_CODE=$(grep -oE 'versionCode[[:space:]]+[0-9]+' "$GRADLE" | head -1 | awk '{print $2}')
OLD_NAME=$(grep -oE 'versionName[[:space:]]+"[^"]+"' "$GRADLE" | head -1 | sed -E 's/.*"(.*)"/\1/')
if [ $DO_BUILD -eq 0 ]; then
  NEW_CODE=$OLD_CODE; NEW_NAME=$OLD_NAME
  echo "   只提交，不改版本号：$OLD_NAME($OLD_CODE)"
elif [ $BUMP -eq 1 ]; then
  NEW_CODE=$((OLD_CODE+1))
  if [ -n "$EXPLICIT_VERSION" ]; then
    NEW_NAME="$EXPLICIT_VERSION"
  else
    NEW_NAME=$(python3 - "$OLD_NAME" <<'PY'
import sys
a=sys.argv[1].split('.')
while len(a)<3: a.append('0')
a=[int(x) for x in a[:3]]
a[2]+=1
print('.'.join(map(str,a)))
PY
)
  fi
else
  NEW_CODE=$OLD_CODE; NEW_NAME=$OLD_NAME
fi
echo "   $OLD_NAME($OLD_CODE) -> $NEW_NAME($NEW_CODE)"
sed -i.bak -E "s/versionCode[[:space:]]+[0-9]+/versionCode $NEW_CODE/; s/versionName[[:space:]]+\"[^\"]+\"/versionName \"$NEW_NAME\"/" "$GRADLE"
rm -f "$GRADLE.bak"

echo "== 3/9 发布说明 =="
NOTES_FILE="$ROOT/.github/RELEASE_NOTES.md"
if [ -n "$NOTES" ]; then
  printf '%s\n' "$NOTES" > "$NOTES_FILE"
fi
if [ -z "$NOTES" ] && ! grep -q "$NEW_NAME" "$NOTES_FILE"; then
  echo "RELEASE_NOTES.md 里没有 $NEW_NAME，先用 -n 写一版说明"; exit 1
fi
COMMIT_MSG="$MSG

版本 $NEW_NAME（versionCode $NEW_CODE）
基线 $BASE_SHA"
# 说明里自带基线时不再追加（grep 要从 stdin 读，直接把 -m 当文件名会报错）
if printf '%s' "$MSG" | grep -q "基线"; then COMMIT_MSG="$MSG"; fi

BUILD_FILES=("${EXTRA_FILES[@]}")
if [ $DO_BUILD -eq 1 ]; then
  echo "== 4/9 构建 debug 并校验包内版本 =="
  BUILD_FILES=("app/build.gradle" "${BUILD_FILES[@]}" ".github/RELEASE_NOTES.md")
  ( cd "$ROOT" && ./gradlew assembleDebug -q \
      -PkeystorePassword="${KEYSTORE_PASSWORD:-}" -PkeyAlias="${KEY_ALIAS:-mc}" ) \
    || { echo "构建失败"; exit 1; }
  APK=$(ls "$ROOT"/app/build/outputs/apk/debug/app-universal-debug.apk 2>/dev/null | head -1)
  [ -n "$APK" ] || { echo "没有产物"; exit 1; }
  AAPT=$(ls -d "${ANDROID_HOME:-$HOME/android-sdk}"/build-tools/*/ 2>/dev/null | sort -V | tail -1)aapt2
  # 先把 aapt2 的完整输出落文件再取首行：管道接 head 时 aapt2 会因 SIGPIPE 中断，
  # 在 pipefail 下整脚本无声退出，现场只剩「4/9」这一行日志
  "$AAPT" dump badging "$APK" > "$WORK/badging.txt" 2>/dev/null || true
  PKG=$(head -1 "$WORK/badging.txt")
  echo "   $PKG"
  # aapt2 badging 首行形如 ... versionCode='190' versionName='1.27.1' platformBuild...
  # 用单引号正则匹配，避免 === 形式被当成字面量比对
  AAPT_CODE=$(echo "$PKG" | grep -oE "versionCode='[0-9]+'" | head -1 | tr -dc '0-9')
  AAPT_NAME=$(echo "$PKG" | grep -oE "versionName='[^']+'" | head -1 | sed -E "s/versionName='([^']*)'/\1/")
  if [ "$AAPT_CODE" != "$NEW_CODE" ] || [ "$AAPT_NAME" != "$NEW_NAME" ]; then
    echo "   包内版本 $AAPT_NAME($AAPT_CODE) 与仓库 $NEW_NAME($NEW_CODE) 不一致，停下"; exit 1
  fi
  echo "   包内版本与仓库一致"
else
  echo "== 4/9 跳过构建 =="
  [ ${#BUILD_FILES[@]} -gt 0 ] || { echo "没有指定要提交的文件，用 -f 指定（可多次）"; exit 1; }
fi

echo "== 5/9 逐个文件提交 =="
LAST_COMMIT=""
# 每次提交都会让 master 前进，后一个文件的 blob sha 必须按「提交后的分支」重新读
REF="$BASE_SHA"
for f in "${BUILD_FILES[@]}"; do
  api GET "/contents/$f?ref=$REF" > /dev/null
  BLOB=$(field "d['sha']")
  python3 - "$ROOT/$f" "$COMMIT_MSG" "$BLOB" "$BRANCH" > "$WORK/body.json" <<'PY'
import base64,json,sys
path,msg,sha,branch=sys.argv[1:5]
raw=open(path,'rb').read()
print(json.dumps({"message":msg,"content":base64.b64encode(raw).decode(),"sha":sha,"branch":branch}))
PY
  api PUT "/contents/$f" "$WORK/body.json" > "$WORK/put.json"
  if ! python3 -c "import json,sys;sys.exit(0 if json.load(open('$WORK/put.json')).get('commit') else 1)"; then
    echo "   提交 $f 失败"; exit 1
  fi
  LAST_COMMIT=$(field "d['commit']['sha']")
  REF="$LAST_COMMIT"
  echo "   $f -> ${LAST_COMMIT:0:10}"

  echo "== 6/9 回读校验 =="
  api GET "/contents/$f?ref=$LAST_COMMIT" > /dev/null
  python3 - "$ROOT/$f" "$WORK/resp.json" <<'PY'
import base64,json,sys
local=open(sys.argv[1],'rb').read()
remote=base64.b64decode(json.load(open(sys.argv[2]))['content'])
if local!=remote:
    print("   远端内容与本地不一致，停下"); sys.exit(1)
print("   一致")
PY
done

if [ $DO_BUILD -eq 0 ]; then
  echo "== 已提交，未打 tag =="
  echo "   提交 ${LAST_COMMIT:0:10}；发版请去掉 --no-build 再跑一次"
  exit 0
fi

echo "== 7/9 打 tag v$NEW_NAME =="
CODE=$(curl -sS -m 60 -o /dev/null -w '%{http_code}' -H "Authorization: Bearer $RELEASE_TOKEN" "$API/git/ref/tags/v$NEW_NAME")
if [ "$CODE" = "200" ]; then
  api DELETE "/git/refs/tags/v$NEW_NAME" > /dev/null
  echo "   同名 tag 已存在，先删除"
fi
python3 - "$LAST_COMMIT" "$NEW_NAME" > "$WORK/tag.json" <<'PY'
import json,sys
print(json.dumps({"ref":"refs/tags/v"+sys.argv[2],"sha":sys.argv[1]}))
PY
api POST "/git/refs" "$WORK/tag.json" > /dev/null
echo "   v$NEW_NAME -> ${LAST_COMMIT:0:10}"

if [ $WAIT_CI -eq 0 ]; then
  echo "已跳过 CI 等待，tag 已推送"; exit 0
fi

echo "== 8/9 等 CI =="
RUN_ID=""
for i in $(seq 1 24); do
  api GET "/actions/runs?head_sha=$LAST_COMMIT" > /dev/null
  read -r RUN_ID STATUS CONCL <<<"$(python3 -c "
import json
d=json.load(open('$WORK/resp.json'))['workflow_runs']
print(d[0]['id'], d[0]['status'], d[0]['conclusion']) if d else print('', 'none', '')")"
  echo "   $(date +%H:%M:%S) ${RUN_ID:-等待创建} $STATUS"
  [ "$STATUS" = "completed" ] && break
  sleep 15
done
[ "${STATUS:-}" = "completed" ] || { echo "CI 没有在 6 分钟内结束，先停在这里，稍后查 $RUN_ID"; exit 1; }
[ "$CONCL" = "success" ] || { echo "CI 失败：$CONCL，看 https://github.com/$REPO/actions/runs/$RUN_ID"; exit 1; }
echo "   运行 $RUN_ID：$CONCL"

echo "== 9/9 校验 Release =="
api GET "/releases/tags/v$NEW_NAME" > /dev/null
WORK="$WORK" python3 - "$NEW_NAME" <<'PY'
import json,sys
name=sys.argv[1]
d=json.load(open(__import__('os').environ['WORK']+'/resp.json'))
assets=[a['name'] for a in d.get('assets',[])]
need=['app-arm64-v8a-release.apk','app-armeabi-v7a-release.apk','app-universal-release.apk','app-x86-release.apk','app-x86_64-release.apk','speedtest.txt']
missing=[n for n in need if n not in assets]
if missing:
    print("   缺发布物：", ', '.join(missing)); sys.exit(1)
if not (d.get('body') or '').startswith('## v'+name):
    print("   Release 正文不是本版，请检查 RELEASE_NOTES.md"); sys.exit(1)
print("   6 个发布物齐全，正文已更新")
PY
echo "DONE v$NEW_NAME"
