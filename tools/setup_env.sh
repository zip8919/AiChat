#!/bin/bash
# AiChat 构建环境自检与自动修复
#
# 用途：新沙箱 / 新机器上把「JDK 17 + Android SDK + Gradle 主目录 + 镜像 init 脚本」
#       一次配好；已经配好的部分跳过，不重复下载、不覆盖已有文件。
#
# 用法（在仓库根执行）：
#   ./tools/setup_env.sh            只检查，缺什么列什么，不改动任何东西
#   ./tools/setup_env.sh --apply    缺什么补什么
#   ./tools/setup_env.sh --apply --probe-nodes
#                                   顺带探测 maven / dl.google.com 节点并写 /etc/hosts
#                                   （依赖下载 TLS 握手失败时用，见 AGENTS.md §11.8）
#
# 退出码：0 环境就绪；1 仍有缺项（检查模式）或修复失败（--apply）
#
# 关键约束（改之前先读 AGENTS.md §11.8，那里写了每条为什么这么定）：
#   1. JDK 必须是 17：AGP 8.2 不接受 20，沙箱默认 JDK 20 会让 Gradle 直接报版本不支持。
#   2. 只装 platform-tools / platforms;android-34 / build-tools;34.0.0，
#      不装模拟器与系统镜像；装包带 SDK_TEST_BASE_URL 走镜像，许可随包写入。
#      不单独跑 sdkmanager --licenses：它走 Google 源，失败也打印「All ... accepted」。
#   3. GRADLE_USER_HOME 用独立目录。沙箱自带的 ~/.gradle/init.gradle 已损坏
#      （mavelCentral() 拼写错误），是共享文件，不能改、也不能继续用。
#   4. 启动 Gradle 必须带 -I 本脚本生成的 init 脚本，否则插件解析失败。
#   5. 节点 IP 只在本次运行时探测并写 hosts，不写进任何文件。
set -u

SCRIPT_DIR=$(cd "$(dirname "$0")" && pwd)
REPO_ROOT=${REPO_ROOT:-$(cd "$SCRIPT_DIR/.." && pwd)}

# ---------- 可调参数（AI_CHAT_ 前缀覆盖） ----------
# 特意不用 GRADLE_HOME / JAVA_HOME 这类通用名：环境里已存在 GRADLE_HOME（sdkman 会设），
# 直接复用会被它覆盖，脚本就指去别的 Gradle 主目录了。
TOOLS_DIR=${AI_CHAT_TOOLS_DIR:-/opt/tools}
JDK_DIR=${AI_CHAT_JDK_DIR:-$TOOLS_DIR/jdk-17.0.21.1+2}
SDK_DIR=${AI_CHAT_SDK_DIR:-$TOOLS_DIR/sdk}
GRADLE_USER_DIR=${AI_CHAT_GRADLE_HOME:-$TOOLS_DIR/gradle-home}
INIT_SCRIPT=${AI_CHAT_INIT_SCRIPT:-$TOOLS_DIR/init-mirror.gradle}

JDK_URL=${AI_CHAT_JDK_URL:-https://mirrors.tuna.tsinghua.edu.cn/Adoptium/17/jdk/x64/linux/OpenJDK17U-jdk_x64_linux_hotspot_17.0.21.1_2.tar.gz}
CMDLINE_URL=${AI_CHAT_CMDLINE_URL:-https://mirrors.cloud.tencent.com/AndroidSDK/commandlinetools-linux-9477386_latest.zip}
SDK_MIRROR=${AI_CHAT_SDK_MIRROR:-https://mirrors.cloud.tencent.com/AndroidSDK/}
SDK_PACKAGES="platform-tools platforms;android-34 build-tools;34.0.0"

# ---------- 参数 ----------
APPLY=0
PROBE=0
for arg in "$@"; do
  case "$arg" in
    --apply) APPLY=1 ;;
    --probe-nodes) PROBE=1 ;;
    -h|--help) sed -n '2,25p' "$0" | sed 's/^# \{0,1\}//'; exit 0 ;;
    *) echo "未知参数：$arg（用 --help 看用法）"; exit 1 ;;
  esac
done

say()  { printf '%s\n' "$*"; }
ok()   { printf '  [OK]   %s\n' "$*"; }
miss() { printf '  [缺失] %s\n' "$*"; MISSING=$((MISSING + 1)); }
warn() { printf '  [注意] %s\n' "$*"; }
act()  { printf '  [执行] %s\n' "$*"; }
fixed(){ [ "$MISSING" -gt 0 ] && MISSING=$((MISSING - 1)); return 0; }
die()  { printf '[失败] %s\n' "$*" >&2; exit 1; }

MISSING=0
# 网络请求统一带超时；响应先落文件再判断
fetch() { # url out timeout
  curl -fsSL -m "${3:-300}" -o "$2" "$1" 2>/dev/null
}
http_code() { curl -sS -m 12 -o /dev/null -w '%{http_code}' "$1" 2>/dev/null; }

need_apply() {
  if [ "$APPLY" -ne 1 ]; then
    say "    加 --apply 自动补上。"
    return 1
  fi
  return 0
}

# ---------------------------------------------------------------- JDK
check_jdk() {
  local java="$JDK_DIR/bin/java"
  if [ -x "$java" ] && "$java" -version 2>&1 | grep -q '"17\.'; then
    ok "JDK 17：$JDK_DIR"
    return 0
  fi
  miss "JDK 17：$JDK_DIR"
  need_apply || return 0
  act "下载 JDK 17（清华 Adoptium 镜像）"
  mkdir -p "$TOOLS_DIR" || die "无法创建 $TOOLS_DIR"
  local tmp="$TOOLS_DIR/.jdk17.tar.gz"
  fetch "$JDK_URL" "$tmp" 600 || die "JDK 17 下载失败：$JDK_URL"
  tar xzf "$tmp" -C "$TOOLS_DIR" || die "JDK 17 解压失败"
  rm -f "$tmp"
  # 压缩包里的目录名随版本变，统一收成 JDK_DIR
  local got
  got=$(ls -d "$TOOLS_DIR"/jdk-17* 2>/dev/null | head -1)
  [ -n "$got" ] || die "解压后找不到 jdk-17* 目录"
  if [ "$got" != "$JDK_DIR" ]; then
    rm -rf "$JDK_DIR"
    mv "$got" "$JDK_DIR"
  fi
  "$JDK_DIR/bin/java" -version 2>&1 | grep -q '"17\.' || die "JDK 装好了但不是 17"
  fixed
  ok "JDK 17 已装：$JDK_DIR"
}

# ---------------------------------------------------------------- SDK
# 兼容两种目录结构：官方 zip 解压后是 cmdline-tools/bin/，按文档改名后是
# cmdline-tools/latest/bin/。只认后者会把已经能用的环境判成缺失，进而白下一遍包。
sdkmanager_bin() {
  find "$SDK_DIR/cmdline-tools" -maxdepth 3 -type f -name sdkmanager 2>/dev/null | head -1
}

sdk_ready() {
  [ -n "$(sdkmanager_bin)" ] || return 1
  [ -d "$SDK_DIR/platform-tools" ] || return 1
  [ -f "$SDK_DIR/platforms/android-34/android.jar" ] || return 1
  [ -x "$SDK_DIR/build-tools/34.0.0/aapt2" ] || return 1
  return 0
}

check_sdk() {
  if sdk_ready; then
    ok "Android SDK：$SDK_DIR（platform-tools / android-34 / build-tools 34.0.0 齐全）"
    return 0
  fi
  miss "Android SDK：$SDK_DIR"
  need_apply || return 0

  if [ -z "$(sdkmanager_bin)" ]; then
    act "下载 commandline-tools"
    mkdir -p "$SDK_DIR" || die "无法创建 $SDK_DIR"
    local zip="$TOOLS_DIR/.cmdline-tools.zip"
    fetch "$CMDLINE_URL" "$zip" 600 || die "commandline-tools 下载失败：$CMDLINE_URL"
    rm -rf "$SDK_DIR/.cmdline-tmp"
    unzip -q "$zip" -d "$SDK_DIR/.cmdline-tmp" || die "commandline-tools 解压失败"
    rm -f "$zip"
    mkdir -p "$SDK_DIR/cmdline-tools"
    rm -rf "$SDK_DIR/cmdline-tools/latest"
    mv "$SDK_DIR/.cmdline-tmp/cmdline-tools" "$SDK_DIR/cmdline-tools/latest" || die "安装 commandline-tools 失败"
    rm -rf "$SDK_DIR/.cmdline-tmp"
    [ -n "$(sdkmanager_bin)" ] || die "commandline-tools 装完仍找不到 sdkmanager"
    ok "commandline-tools 已装"
  fi

  # 许可与包走同一个源：许可随装包写入 licenses/
  act "安装 $SDK_PACKAGES（镜像 $SDK_MIRROR）"
  yes | JAVA_HOME="$JDK_DIR" SDK_TEST_BASE_URL="$SDK_MIRROR" \
    "$(sdkmanager_bin)" --sdk_root="$SDK_DIR" \
    $SDK_PACKAGES >"$TOOLS_DIR/.sdkmanager.log" 2>&1
  local rc=$?
  [ "$rc" -eq 0 ] || { tail -20 "$TOOLS_DIR/.sdkmanager.log"; die "sdkmanager 安装失败（日志 $TOOLS_DIR/.sdkmanager.log）"; }
  rm -f "$TOOLS_DIR/.sdkmanager.log"
  sdk_ready || die "SDK 组件装完但校验不通过，检查 $SDK_DIR"
  fixed
  ok "Android SDK 已就绪"
}

# ---------------------------------------------------------------- Gradle 主目录 + init 脚本
write_init() {
  mkdir -p "$(dirname "$INIT_SCRIPT")" || return 1
  cat > "$INIT_SCRIPT" <<'GRADLE_EOF'
// 由 tools/setup_env.sh 生成
//
// 1) settingsEvaluated 里重设仓库：沙箱自带的全局 init 已损坏，脱离它之后插件解析失败，
//    这里先 clear() 再按镜像 → 官方源补回。
// 2) metadataSources 去掉 gradleMetadata()：.module 元数据里写死了 dl.google.com 的下载地址，
//    会让 Gradle 绕开镜像直接请求原域名。
// 3) dl.google.com / repo.maven.apache.org 的节点探测由 setup_env.sh --probe-nodes 写 hosts。
settingsEvaluated { settings ->
    def mirrors = {
        maven {
            url 'https://maven.aliyun.com/repository/google'
            metadataSources { mavenPom(); artifact() }
        }
        maven {
            url 'https://maven.aliyun.com/repository/public'
            metadataSources { mavenPom(); artifact() }
        }
        maven {
            url 'https://mirrors.cloud.tencent.com/nexus/repository/maven-public/'
            metadataSources { mavenPom(); artifact() }
        }
    }
    def fallback = {
        maven {
            url 'https://dl.google.com/dl/android/maven2'
            metadataSources { mavenPom(); artifact() }
        }
        maven {
            url 'https://repo.maven.apache.org/maven2'
            metadataSources { mavenPom(); artifact() }
        }
    }
    settings.pluginManagement.repositories.clear()
    settings.pluginManagement.repositories.configure(mirrors)
    settings.pluginManagement.repositories.configure(fallback)
    settings.dependencyResolutionManagement.repositories.clear()
    settings.dependencyResolutionManagement.repositories.configure(mirrors)
    settings.dependencyResolutionManagement.repositories.configure(fallback)
}
GRADLE_EOF
}

check_gradle() {
  local bad=0
  if [ -d "$GRADLE_USER_DIR" ]; then
    ok "GRADLE_USER_HOME：$GRADLE_USER_DIR"
  else
    miss "GRADLE_USER_HOME：$GRADLE_USER_DIR"
    bad=1
  fi
  if [ -s "$INIT_SCRIPT" ] && grep -q 'setup_env.sh' "$INIT_SCRIPT"; then
    ok "init 脚本：$INIT_SCRIPT"
  else
    miss "init 脚本：$INIT_SCRIPT"
    bad=1
  fi
  # 全局 init 损坏只是提示：本脚本从不加载它，但用户手工跑 gradlew 时会被读到
  if [ -f "$HOME/.gradle/init.gradle" ] && grep -q 'mavelCentral' "$HOME/.gradle/init.gradle" 2>/dev/null; then
    warn "沙箱全局 init（$HOME/.gradle/init.gradle）仍含拼写错误，属共享文件不改；跑 Gradle 请带 -I $INIT_SCRIPT"
  fi
  [ "$bad" -eq 0 ] && return 0
  need_apply || return 0
  act "创建 Gradle 主目录与 init 脚本"
  mkdir -p "$GRADLE_USER_DIR" || die "无法创建 $GRADLE_USER_DIR"
  write_init || die "无法写 init 脚本：$INIT_SCRIPT"
  fixed
  ok "Gradle 主目录与 init 脚本已就绪"
}

# ---------------------------------------------------------------- 节点探测
probe_one() { # 域名 候选IP列表
  local host=$1 ips=$2 ip code
  for ip in $ips; do
    timeout 8 bash -c "cat < /dev/null > /dev/tcp/$ip/443" 2>/dev/null || continue
    code=$(curl -sS -m 10 --resolve "$host:443:$ip" -o /dev/null -w '%{http_code}' "https://$host/" 2>/dev/null)
    case "$code" in
      200|301|302|403|404) echo "$ip"; return 0 ;;
    esac
  done
  return 1
}

doh_ips() { # 域名 → 用 DoH 取 IP 列表，不看本地解析
  local host=$1
  curl -sS -m 10 "https://dns.alidns.com/resolve?name=$host&type=A" 2>/dev/null \
    | grep -o '"data":"[0-9.]*"' | cut -d'"' -f4 | tr '\n' ' '
}

write_host() { # 域名 IP：同域已有映射就替换，不追加重复行
  # /etc/hosts 在容器里是 bind mount，sed -i 会报 "Device or resource busy"，
  # 只能用 cat 原地覆盖（保留 inode），否则旧行删不掉、新行再追加一份。
  local host=$1 ip=$2 esc tmp
  esc=$(printf '%s' "$host" | sed 's/\./\\./g')
  tmp=$(mktemp)
  grep -vE "[[:space:]]${esc}\$" /etc/hosts > "$tmp" 2>/dev/null
  printf '%s %s\n' "$ip" "$host" >> "$tmp"
  cat "$tmp" > /etc/hosts
  rm -f "$tmp"
}

git_ep_ok() { # url [IP]：状态码 200 还不够，代理网关也会回 200，要看首行是不是 git 协议
  local ep=$1 ip=${2:-} body code
  body=$(mktemp)
  if [ -n "$ip" ]; then
    code=$(curl -sS -m 10 --resolve "github.com:443:$ip" -o "$body" -w '%{http_code}' "$ep" 2>/dev/null)
  else
    code=$(curl -sS -m 10 -o "$body" -w '%{http_code}' "$ep" 2>/dev/null)
  fi
  local good=1
  [ "$code" = "200" ] && grep -q "service=git-upload-pack" "$body" && good=0
  rm -f "$body"
  return $good
}

# github.com 只能按 Git 智能 HTTP 端点判定：根路径返回 200 不代表能克隆或推送
probe_git() {
  local host=github.com ip
  local ep="https://$host/zip8919/AiChat.git/info/refs?service=git-upload-pack"
  if git_ep_ok "$ep"; then
    ok "$host Git 端点可用"
    return 0
  fi
  for ip in $(doh_ips "$host"); do
    timeout 8 bash -c "cat < /dev/null > /dev/tcp/$ip/443" 2>/dev/null || continue
    if git_ep_ok "$ep" "$ip"; then
      write_host "$host" "$ip"
      ok "$host → 已写 hosts（本次会话生效）"
      return 0
    fi
  done
  warn "$host 无可用节点：拉代码与推送会失败，按 AGENTS.md §11.11 处理"
  return 1
}

probe_nodes() {
  local host ip
  probe_git
  for host in dl.google.com repo.maven.apache.org; do
    # 已能直连就不动 hosts
    if [ "$(http_code "https://$host/")" != "000" ]; then
      ok "$host 直连可用"
      continue
    fi
    ip=$(probe_one "$host" "$(doh_ips "$host")")
    if [ -z "$ip" ]; then
      warn "$host 未找到可用节点，依赖下载可能失败"
      continue
    fi
    write_host "$host" "$ip"
    ok "$host → 已写 hosts（本次会话生效）"
  done
}

# ---------------------------------------------------------------- 汇总
say "AiChat 构建环境检查（仓库：$REPO_ROOT）"
check_jdk
check_sdk
check_gradle

if [ "$PROBE" -eq 1 ]; then
  say ""
  if [ "$APPLY" -eq 1 ]; then
    act "探测依赖节点"
    probe_nodes
  else
    warn "--probe-nodes 需要与 --apply 一起用"
  fi
fi

say ""
if [ "$MISSING" -eq 0 ] || { [ "$APPLY" -eq 1 ] && [ "$MISSING" -gt 0 ]; }; then
  say "下一步："
  say "  export JAVA_HOME=$JDK_DIR ANDROID_HOME=$SDK_DIR GRADLE_USER_HOME=$GRADLE_USER_DIR"
  say "  KEYSTORE_PASSWORD=<口令> KEY_ALIAS=mc ./gradlew -I $INIT_SCRIPT clean assembleDebug"
  say "  python3 tools/regression_check.py ."
fi
[ "$MISSING" -eq 0 ] && exit 0
[ "$APPLY" -eq 1 ] && exit 0
say "共 $MISSING 项缺失，加 --apply 补齐。"
exit 1
