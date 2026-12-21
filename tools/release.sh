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
#   --notes-checked  已核对发行说明（只保留本版更新内容、未残留上个版本说明）后才允许发版
#
# 选填：
#   -n / --notes     发布说明；给了就不再改 RELEASE_NOTES.md
#   --notes-file     从文件读发布说明，同上
#   --only <路径>    只提交指定文件（可多次）；不给则自动收集 git status 里的全部改动
#   -f / --files     与 --only 等价，保留兼容旧调用
#   --no-auto-files  不自动收集，只提交版本号文件（退回旧行为）
#   -v <版本号>      指定 versionName，不自增修订号
#   --no-bump        版本号已在 build.gradle 里改好，不再自增
#   --no-build       只提交代码，不构建、不改版本号、不打 tag（日常改动用这个）
#   --skip-ci        只提交和打 tag，不等 CI（一般不用）
#
# 做的事（顺序固定，每一步失败就停，不会带着半成品发版）：
#   1. 读远端 master 的最新提交
#   2. versionCode +1；versionName 取当前次版本、修订号 +1（可用 -v 指定）
#   3. 改 .github/RELEASE_NOTES.md（除非给了 -n）
#   4. 收集待提交文件：默认取 git status 的全部改动，提交前打印清单
#   5. 本地构建 debug，读包内 versionCode / versionName 确认与仓库一致
#   6. 逐个文件提交到 master：远端已有的带 blob sha 更新，远端没有的不带 sha 新建
#   7. 回读每个文件，确认改动确实写进去了；不一致就停
#   8. 在最后一个提交上建 tag vX.Y.Z；同名 tag 已存在就先删再建
#   9. 每 15 秒查一次运行状态，等 completed 再取结论
#  10. 校验 Release 的 5 个 APK 与 speedtest.txt，以及正文是不是本版
#
# 为什么不用 contents 接口一次提交多个文件：它的额外字段会被静默忽略，
# 返回 200 但只有主文件写入，改动会悄悄丢掉。所以这里逐个文件提交、逐个回读。
#
# 为什么默认自动收集改动：早先默认只提交版本号文件，漏传 -f 就会发出一个
# 只有版本号和发布说明的空壳版（v1.28.2），CI 全绿但代码没进远端。
# 新增文件早先会 404 中断（脚本按 GET contents 取 blob sha，新文件远端不存在），
# 现在探测到 404 就走不带 sha 的新建。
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
NOTES_CHECKED=0
AUTO_FILES=1
BUMP=1
WAIT_CI=1
DO_BUILD=1
EXPLICIT_VERSION=""

while [ $# -gt 0 ]; do
  case "$1" in
    -m) MSG="$2"; shift 2 ;;
    -n|--notes) NOTES="$2"; shift 2 ;;
    --notes-file) NOTES=$(cat "$2"); shift 2 ;;
    -f|--files|--only) EXTRA_FILES+=("$2"); shift 2 ;;
    --notes-checked|--checked) NOTES_CHECKED=1; shift ;;
    --no-auto-files) AUTO_FILES=0; shift ;;
    -v) EXPLICIT_VERSION="$2"; shift 2 ;;
    --no-bump) BUMP=0; shift ;;
    --no-build) DO_BUILD=0; WAIT_CI=0; shift ;;
    --skip-ci) WAIT_CI=0; shift ;;
    -h|--help) sed -n '2,40p' "$0"; exit 0 ;;
    *) echo "未知参数：$1"; exit 2 ;;
  esac
done

[ -n "${RELEASE_TOKEN:-}" ] || { echo "缺少 RELEASE_TOKEN 环境变量"; exit 2; }
[ -n "$MSG" ] || { echo "缺少提交说明 -m"; exit 2; }
# 发行说明最容易把上个版本的条目一起留着发出去（本版更新里混着旧版内容）。
# 没带核对参数就在任何改动之前拦住，让人先看过再执行。
if [ $DO_BUILD -eq 1 ] && [ $NOTES_CHECKED -eq 0 ]; then
  echo "请检查发行说明是否含有上个版本更新内容，只保留更新内容的部分，检查后带参数执行（--notes-checked）" >&2
  exit 2
fi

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
  # 状态码落文件：调用方要靠它区分「文件不存在（404）」与「凭据/权限问题（401/403）」。
  # 早先只打 stderr 且一律返回 0，探测新文件时会把 401 也当成「远端没有这个文件」。
  printf '%s' "$code" > "$WORK/code"
  # 非 2xx 时把接口原文打到 stderr：否则调用方重定向到文件后只剩一段 traceback
  case "$code" in
    2*) ;;
    *)  echo "   接口 $method $path 返回 HTTP $code：$(head -c 300 "$WORK/resp.json")" >&2
        return 1 ;;
  esac
  cat "$WORK/resp.json"
}

# 上一次 api 调用的 HTTP 状态码
last_code() { cat "$WORK/code" 2>/dev/null || echo 000; }

field() { python3 -c "import json,sys;d=json.load(open('$WORK/resp.json'));print(eval(sys.argv[1]))" "$1"; }

echo "== 1/10 读远端 master =="
api GET "/git/ref/heads/$BRANCH" > /dev/null
BASE_SHA=$(field "d['object']['sha']")
echo "   $BASE_SHA"

# 沙箱里 Gradle 必须走 init 镜像脚本（§11.8），否则依赖解析直连 dl.google.com 失败。
# 脚本第 5 步调用 ./gradlew 时早先没带 -I，绕开镜像导致发版在构建这一步就断。
# 这里自动探测，不要求调用方记得传；GRADLE_USER_HOME/init.d 下有镜像脚本时无需重复带。
GRADLE_INIT_SCRIPT="${GRADLE_INIT_SCRIPT:-}"
if [ -z "$GRADLE_INIT_SCRIPT" ] && [ -f /opt/tools/init-mirror.gradle ] \
   && [ ! -f "${GRADLE_USER_HOME:-$HOME/.gradle}/init.d/mirror.gradle" ]; then
  GRADLE_INIT_SCRIPT=/opt/tools/init-mirror.gradle
fi
if [ -n "$GRADLE_INIT_SCRIPT" ]; then
  echo "   Gradle init 镜像脚本：$GRADLE_INIT_SCRIPT"
fi

echo "== 2/10 计算版本号 =="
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

echo "== 3/10 发布说明 =="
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

# 自动收集：早先默认只提交版本号文件，漏传 -f 就发出空壳版（v1.28.2），
# CI 全绿但代码没进远端。现在默认把 git status 里的改动全带上，提交前打印清单。
if [ $AUTO_FILES -eq 1 ]; then
  echo "== 4/10 收集待提交文件 =="
  # -z + python 解析：路径含空格/中文时 porcelain 会加引号转义，直接 awk 切列会拿到错路径
  AUTO=()
  while IFS= read -r line; do
    [ -n "$line" ] && AUTO+=("$line")
  done < <(cd "$ROOT" && git status --porcelain -z | python3 -c '
import os, subprocess, sys
raw = sys.stdin.buffer.read().split(b"\0")
i = 0
while i < len(raw):
    ent = raw[i]
    if not ent:
        i += 1; continue
    st = ent[:2].decode()
    path = ent[3:].decode("utf-8", "surrogateescape")
    # 重命名/复制占两个条目：第二个是原路径，只提交新路径
    if "R" in st or "C" in st:
        i += 1
    # 脚本自己会改这两个文件，后面统一追加，避免重复
    if path in ("app/build.gradle", ".github/RELEASE_NOTES.md"):
        i += 1; continue
    # 构建产物与本地临时目录不该进仓库。必须在展开未跟踪目录之前判断：
    # 否则 app/build/ 整条目录会被 os.walk 摊开，里面的产物又逐个通过检查
    if path.startswith(("app/build/", "build/", ".gradle/")):
        i += 1; continue
    # 未跟踪的目录 porcelain 只给目录名（结尾带 /），必须展开成里面的文件，
    # 否则会把目录当路径传给 contents 接口，直接 404
    if st == "??" and path.endswith("/"):
        for root, _dirs, files in os.walk(path):
            for fn in files:
                print(os.path.join(root, fn))
        i += 1; continue
    print(path)
    i += 1
')
  if [ ${#AUTO[@]} -gt 0 ]; then
    for f in "${AUTO[@]}"; do
      # --only / -f 已指定的文件不重复加
      dup=0
      for g in "${BUILD_FILES[@]}"; do [ "$g" = "$f" ] && dup=1 && break; done
      [ $dup -eq 0 ] && BUILD_FILES+=("$f")
    done
  fi
fi

if [ $DO_BUILD -eq 1 ]; then
  echo "== 5/10 构建 debug 并校验包内版本 =="
  BUILD_FILES=("app/build.gradle" "${BUILD_FILES[@]}" ".github/RELEASE_NOTES.md")
  ( cd "$ROOT" && ./gradlew assembleDebug -q \
      ${GRADLE_INIT_SCRIPT:+-I "$GRADLE_INIT_SCRIPT"} \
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
  echo "== 5/10 跳过构建 =="
  [ ${#BUILD_FILES[@]} -gt 0 ] || { echo "没有待提交的文件（工作区干净？用 --only 指定，或去掉 --no-build 发版）"; exit 1; }
fi

# 提交前打印清单：发版最怕「以为发全了」，这里让人一眼看出范围
echo "== 待提交文件（${#BUILD_FILES[@]} 个）=="
for f in "${BUILD_FILES[@]}"; do
  if [ -f "$ROOT/$f" ]; then
    echo "   M $f"
  else
    echo "   D $f  （本地已删除，将删除远端文件）"
  fi
done

echo "== 6/10 逐个文件提交 =="
LAST_COMMIT=""
# 每次提交都会让 master 前进，后一个文件的 blob sha 必须按「提交后的分支」重新读
REF="$BASE_SHA"
for f in "${BUILD_FILES[@]}"; do
  # 远端没有这个文件就是新增：不带 sha 走新建。早先一律按 GET contents 取 blob sha，
  # 新文件必然 404 中断（v1.28.3 补发时踩到）。
  # 只有 404 才算「远端没有」；401/403/5xx 是凭据或网络问题，必须停下，
  # 否则会把「没权限读」误判成「文件不存在」，然后用不带 sha 的 PUT 撞出更难懂的错。
  # 例外是 403：GitHub 对超过 1 MB 的文件不给 contents 接口的 base64 正文，
  # 直接回 403「too_large」。这种文件本地内容就是要提交的内容，按更新处理即可，
  # 不去读 sha（同样是 403）。不认这一条，包里带一段 HTML 脚本就永远发不出去。
  BLOB=""
  if api GET "/contents/$f?ref=$REF" > /dev/null 2>&1; then
    BLOB=$(field "d['sha']")
  elif [ "$(last_code)" = "403" ] && grep -q "too_large" "$WORK/resp.json" 2>/dev/null; then
    echo "   $f 超过 1 MB，按更新文件提交"
  elif [ "$(last_code)" = "404" ]; then
    echo "   $f 远端不存在，按新增文件提交"
  else
    echo "   读 $f 的远端状态失败（HTTP $(last_code)），停下"; exit 1
  fi

  if [ -f "$ROOT/$f" ]; then
    python3 - "$ROOT/$f" "$COMMIT_MSG" "$BLOB" "$BRANCH" > "$WORK/body.json" <<'PY'
import base64,json,sys
path,msg,sha,branch=sys.argv[1:5]
raw=open(path,'rb').read()
body={"message":msg,"content":base64.b64encode(raw).decode(),"branch":branch}
if sha:
    body["sha"]=sha
print(json.dumps(body))
PY
    # api 非 2xx 会 return 1，在 set -e 下直接中断；这里接住返回值，
    # 让下面的 commit 校验统一报「提交 X 失败」并带上接口原文
    api PUT "/contents/$f" "$WORK/body.json" > "$WORK/put.json" || true
  elif [ -n "$BLOB" ]; then
    # 本地已删、远端还在：走删除接口
    python3 - "$COMMIT_MSG" "$BLOB" "$BRANCH" > "$WORK/body.json" <<'PY'
import json,sys
msg,sha,branch=sys.argv[1:4]
print(json.dumps({"message":msg,"sha":sha,"branch":branch}))
PY
    api DELETE "/contents/$f" "$WORK/body.json" > "$WORK/put.json" || true
  else
    echo "   $f 本地与远端都不存在，跳过"; continue
  fi

  if ! python3 -c "import json,sys;sys.exit(0 if json.load(open('$WORK/put.json')).get('commit') else 1)" 2>/dev/null; then
    echo "   提交 $f 失败（HTTP $(last_code)）：$(head -c 300 "$WORK/put.json")"; exit 1
  fi
  LAST_COMMIT=$(field "d['commit']['sha']")
  REF="$LAST_COMMIT"
  echo "   $f -> ${LAST_COMMIT:0:10}"

  echo "== 7/10 回读校验 =="
  if [ -f "$ROOT/$f" ]; then
    api GET "/contents/$f?ref=$LAST_COMMIT" > /dev/null
    if [ "$(last_code)" = "403" ] && grep -q "too_large" "$WORK/resp.json" 2>/dev/null; then
      # 大文件回读同样不给正文：改按提交的 tree 取该文件 blob sha，
      # 与「本地内容刚写成的 blob sha」比对，一致就说明远端存的就是这一份
      WANT=$(git hash-object "$ROOT/$f")
      api GET "/git/trees/$LAST_COMMIT?recursive=1" > /dev/null
      GOT=$(python3 -c "
import json
for t in json.load(open('$WORK/resp.json')).get('tree',[]):
    if t.get('path')=='$f':
        print(t.get('sha','')); break
")
      echo "   大文件回读：本地 blob ${WANT:0:10}，远端 blob ${GOT:0:10}"
      [ -n "$GOT" ] || { echo "   远端树里没有 $f，停下"; exit 1; }
      [ "$WANT" = "$GOT" ] || { echo "   远端内容与本地不一致，停下"; exit 1; }
    else
      python3 - "$ROOT/$f" "$WORK/resp.json" <<'PY'
import base64,json,sys
local=open(sys.argv[1],'rb').read()
remote=base64.b64decode(json.load(open(sys.argv[2]))['content'])
if local!=remote:
    print("   远端内容与本地不一致，停下"); sys.exit(1)
print("   一致")
PY
    fi
  else
    # 删除操作回读：远端应该 404
    if api GET "/contents/$f?ref=$LAST_COMMIT" > /dev/null 2>&1; then
      echo "   远端文件仍在，删除没生效，停下"; exit 1
    elif [ "$(last_code)" != "404" ]; then
      echo "   回读 $f 失败（HTTP $(last_code)），无法确认删除是否生效，停下"; exit 1
    fi
    echo "   已删除"
  fi
done

if [ $DO_BUILD -eq 0 ]; then
  echo "== 已提交，未打 tag =="
  echo "   提交 ${LAST_COMMIT:0:10}；发版请去掉 --no-build 再跑一次"
  exit 0
fi

echo "== 8/10 打 tag v$NEW_NAME =="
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

echo "== 9/10 等 CI =="
RUN_ID=""
for i in $(seq 1 24); do
  # 单次查询失败（网络抖动）不该终止整个等待，跳过本轮继续下一轮
  if ! api GET "/actions/runs?head_sha=$LAST_COMMIT" > /dev/null 2>&1; then
    echo "   $(date +%H:%M:%S) 查询失败（HTTP $(last_code)），继续等待"
    sleep 15; continue
  fi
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

echo "== 10/10 校验 Release =="
# CI 刚 completed 时 Release 可能还在创建，404 先等几秒再判定
for i in 1 2 3 4; do
  if api GET "/releases/tags/v$NEW_NAME" > /dev/null 2>&1; then break; fi
  [ "$(last_code)" = "404" ] || { echo "   读 Release 失败（HTTP $(last_code)），停下"; exit 1; }
  echo "   Release 还没建好（404），等 5 秒重试（$i/4）"
  sleep 5
done
[ "$(last_code)" = "200" ] || { echo "   Release v$NEW_NAME 始终不存在，停下"; exit 1; }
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
# 脚本自己的成功输出不能证明代码真的进了远端：v1.28.2 就是 CI 全绿、Release 校验通过，
# 但代码改动一个都没发出去的空壳版。所以每次发完都要另起 clone 回读核对关键文件。
echo "请回读核对（不要跳过）："
echo "  git clone --depth=1 --branch v$NEW_NAME https://github.com/$REPO.git /tmp/verify-$NEW_NAME"
echo "  然后确认本次改动的关键文件确实在远端、版本号是 $NEW_NAME"
