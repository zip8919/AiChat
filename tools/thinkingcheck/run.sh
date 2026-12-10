#!/bin/bash
# 思考相关逻辑的离线校验（纯 JDK，不需要设备与网络）。
#
# 两套桩不能混在一起编译：配置迁移的校验要用真实的 ProviderInfo/ConfigManager，
# 而关闭写法与档位下发的校验只要精简桩。所以分四次编译、四次运行。
#
# 注意 javac 的 -sourcepath 只看目录结构（包名 vs 路径），tools/thinkingcheck
# 目录里没有 xyz/zip8919/app/aichat 这层，所以桩必须显式列在编译参数里。
#
# 用法：tools/thinkingcheck/run.sh
set -u
cd "$(dirname "$0")/../.." || exit 1

ROOT=$(pwd)
JSON_JAR="${JSON_JAR:-/tmp/json.jar}"
APP="$ROOT/app/src/main/java/xyz/zip8919/app/aichat"
T="$ROOT/tools/thinkingcheck"
OUT=$(mktemp -d)
FAIL=0

# 编译并运行一个校验；只有运行返回非零才判失败（javac 的 Note 不算）
build_and_run() {
    local name="$1"
    shift
    local dir="$OUT/$name"
    mkdir -p "$dir"
    javac -encoding UTF-8 -cp "$JSON_JAR" -d "$dir" -sourcepath "$APP" "$@" 2>&1 | grep -v '^Note'
    if ! java -cp "$dir:$JSON_JAR" "xyz.zip8919.app.aichat.$name"; then
        FAIL=1
    fi
}

echo "== 关闭思考字段（只发实测生效的那一个）"
build_and_run OffFieldCheck \
    "$T/OffFieldCheck.java" "$T/Stubs.java" \
    "$APP/ThinkingOff.java" "$APP/ReasoningProfiles.java" "$APP/ThinkingLevels.java"

echo
echo "== 档位原样下发 / 旧结论作废"
build_and_run LevelPassThroughCheck \
    "$T/LevelPassThroughCheck.java" "$T/Stubs.java" \
    "$APP/ThinkingLevels.java" "$APP/ModelInfo.java"

echo
echo "== 思考草稿剥离（标记驱动）"
build_and_run ThinkingFixCheck \
    "$T/ThinkingFixCheck.java" "$T/Stubs.java" \
    "$APP/UsageView.java" "$APP/ToolCalls.java" "$APP/SseRound.java"

echo
echo "== 流式接收结果的报告（区分「服务端没回」与「没画出来」）"
build_and_run StreamTraceCheck \
    "$T/StreamTraceCheck.java" "$T/Stubs.java" \
    "$APP/UsageView.java" "$APP/ToolCalls.java" "$APP/SseRound.java" \
    "$APP/StreamTrace.java" "$APP/Html.java"

echo
echo "== 旧配置迁移（档位结论清空）"
# 共享桩里有一份精简 ProviderInfo，与真实实现同名：拼一份去掉它的临时桩
python3 - "$OUT/StubsNoProv.java" "$T/Stubs.java" <<'PY'
import sys
s = open(sys.argv[2], encoding='utf-8').read()
i = s.index('/**\n * 精简版 ProviderInfo')
open(sys.argv[1], 'w', encoding='utf-8').write(s[:i])
PY
build_and_run ConfigMigrateCheck \
    "$T/ConfigMigrateCheck.java" "$T/StorageStub.java" "$T/ConfigStubs.java" \
    "$OUT/StubsNoProv.java" \
    "$APP/ConfigManager.java" "$APP/ModelInfo.java" "$APP/ProviderInfo.java" \
    "$APP/ThinkingLevels.java" "$APP/BalancePresets.java"

rm -rf "$OUT"
echo
if [ "$FAIL" -ne 0 ]; then
    echo "存在失败项"
    exit 1
fi
echo "全部通过"
