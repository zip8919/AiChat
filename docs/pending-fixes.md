# 待修复问题清单

本清单记录 2026-12-21 两轮只读审计（架构评审、掩耳盗铃与面向结果编程审计）与历史反馈排查留下的待修项。每条给出位置、现象、影响与最小改法，修完请把状态改为「已修」并写上版本号/提交，不要删除条目。

严重度：P0 会让用户看到错误结果或丢数据；P1 是明显隐患；P2 是维护成本与一致性问题。

## 一、掩耳盗铃：失败被静默吞掉

| 编号 | 严重度 | 位置 | 问题 | 最小改法 | 状态 |
|---|---|---|---|---|---|
| F-01 | P0 | `PresetStore.java:56-58` | `load()` 的 `catch (Exception)` 直接 `return new ArrayList<Preset>()`，解析失败后用户所有提示词预设消失，界面没有任何提示 | catch 里保留失败标记，界面用空状态文案说明「读取失败，原数据仍保留」，并给出反馈入口；不写回文件 | 已修 1.30.0 |
| F-02 | P0 | `ConfigManager.java:55-79` | 文件存在但读不出或 JSON 解析失败时只 `LogUtil.w` 并 `createDefault()`，用户看到默认提供商与模型，不知道原配置失效 | 同 F-01：保留原文件（现已不覆盖），加一次性可见提示或错误卡，说明当前显示的是默认配置、原配置没丢 | 已修 1.30.0 |
| F-03 | P1 | `ThemeRecolor.java:853-902` | `applySystemTint` 的 `catch (Throwable)` 只记日志，着色失败后界面静默不变色 | 失败时退回不透明背景色（保证可读）并记一次诊断；不要只打日志 | 已修 1.30.0 |
| F-04 | P1 | `Limits.java:90-96` | 旧版本把整数键存成 String 时 `ClassCastException` 被 catch 回默认值，阈值静默失效 | 解析失败时把原值记录到诊断日志，并回写正确类型 | 已修 1.30.0 |
| F-05 | P1 | `TitleGenerator` | 找不到模型时静默 `return`，没有标题也不提示 | 返回明确失败原因给调用方，走已有的重试/提示路径 | 已修 1.30.0 |
| F-06 | P2 | `SseRound` 坏 JSON 行 | `JSONObject(data)` 失败 `continue` 只 `LogUtil.w`，可接受，但坏行比例高时会表现为「空回复」 | 统计坏行数写入 `StreamTrace`，收尾判定为空时带上这个数 | 已修 1.30.0 |
| F-07 | P1 | `MainActivity.java:3556-3561` | `onUsageUnsupported()` 把「不支持 stream_options」永久写进 prefs，此后该 provider 的 token/缓存命中统计永久丢失且不自愈 | 改成带时间戳与版本的临时降级（或设置页提供重新开启入口），不要永久写死 | 已修 1.30.0 |

## 二、面向结果编程：用结果倒推代替查根因

| 编号 | 严重度 | 位置 | 问题 | 最小改法 | 状态 |
|---|---|---|---|---|---|
| F-08 | P1 | `tools/thinkingcheck/StreamTraceCheck.java:47`、`OffFieldCheck.java:33-63` | 断言用 `body.contains("round-shape") && body.contains("content=5")` 这类日志子串，日志格式一改就假绿 | 改为断言 `Result` 的字段（`shape`、`display` 长度、请求体解析后的字段），日志只做辅证 | 已修 1.30.0 |
| F-09 | P1 | `.github/workflows/release.yml:34-43` | CI 只跑 `assembleRelease`，无单测、无回归；打包失败能拦住，逻辑坏了拦不住 | 发版前跑 `python3 tools/regression_check.py .`；纯逻辑类在 `.test/` 桩工程跑断言 | 已修 1.30.0 |
| F-10 | P1 | `tools/regression_check.py` | 传错目录（如 `app/src/main`）时扫到 0 个文件仍输出「问题总数: 0」、退出码 0 | 扫描到目标文件数为 0 时报错并以非 0 退出，并打印期望的仓库根路径 | 已修 1.30.0 |
| F-11 | P1 | `ConfigManager.java:202-206`、`ReasoningProfiles.java:56-114`、`ThinkingOff.java:167-176`、`ChatTransport.java:247-248` | 模型能力靠名字/地址枚举：`deepseek+flash` 默认开视觉、模型家族表、`gpt-5.1~5.4` 才支持 `none`、只认两个精确 DeepSeek URL 走 `/beta`。新增模型或中转要逐处改，漏一处线上 400 | 能力判定收敛到单表；能探测的走 `CapabilityProbe`，能配置的放提供商配置，调用点不再写名字判断 | 部分修 1.30.0 |
| F-12 | P1 | `ChatStreamRunner.java:1224-1260` | `isUnrelatedToParams` 用错误文案子串白名单判断，上游改文案就会误判，导致本该直接失败却连发 3 次请求 | 优先按 HTTP 状态与错误 `code/type` 判断，子串只作最后兜底 | 已修 1.30.0（结构化优先，未知码仍走原文案白名单） |
| F-13 | P2 | `MainActivity.java:4391/4416/4513/5259/5319` | 5 处 `SDK_INT` 分支散落在业务逻辑里 | 收敛到兼容封装方法（如 `WebViewCompat` 一类），业务侧只调方法 | 已修 1.30.0 |
| F-14 | P2 | 提交历史 | 逐文件提交导致同一标题重复 9 次 / 23 次（`release.sh` 内部行为） | 改成一次提交全部改动文件，或提交信息带文件标识 | 未修（待评估） |

## 三、只做对一半

| 编号 | 严重度 | 位置 | 问题 | 最小改法 | 状态 |
|---|---|---|---|---|---|
| F-15 | P1 | `PromptMode.java:55-75` | `migrateIfNeeded` 仍用 `saved.trim().length() > 0`，纯空白提示词在迁移时按未设置处理，与 1.29.9「空白即空提示词」不一致 | 改为 `saved.length() > 0`，并确认没有其他迁移路径 | 已修 1.30.0 |
| F-16 | P0 | `SettingsActivity.java:850-890` | `doSaveSettings` 无条件 `putString` 三个提示词键并 `.trim()`：只敲空格的保存会变成空串；未改动的提示词也被全量覆写 | 只在值变化时写入；自定义系统提示词不做 `.trim()`（或只去首尾换行，与编辑页展示一致）；标题 / JS 提示词同规则 | 已修 1.30.0 |
| F-17 | P1 | `SettingsActivity.java:823-830` | 保存前只有自定义系统提示词会弹 `confirmPromptChange`，标题提示词、JS 环境提示词的覆盖没有任何确认 | 三个提示词统一走同一个「已修改」比较与确认 | 已修 1.30.0 |
| F-18 | P1 | `MessageHtmlRenderer.java:760-765, 835-848` | 增量渲染状态 `incSrc/incHtml/incCut/incSig` 是静态字段且无锁、无 volatile；`StreamRenderer` 有 2 线程渲染池，`flushAndWait` 与 `onProgress` 理论可并发进入 | 改为实例字段（渲染器按请求持有）或 `ThreadLocal`；若必须共享，加 `synchronized` 并统一入口 | 已修 1.30.0 |
| F-19 | P2 | `MarkdownChunker.java:221-224` | `fenceScanSrc/fenceScanAt/fenceChar/fenceLen` 同为静态缓存，随 F-18 一起处理 | 同上 | 已修 1.30.0 |

## 四、架构与维护成本

| 编号 | 严重度 | 位置 | 问题 | 最小改法 | 状态 |
|---|---|---|---|---|---|
| F-20 | P1 | `MainActivity.java`（6781 行、24 个 `@JavascriptInterface`） | 页面、输入、队列、渲染桥、会话、更新检查全在一个类，改一处要读整文件 | 按职责拆 helper（输入区、渲染桥、状态栏/悬浮球），保持 `@JavascriptInterface` 方法签名不变，分批搬 | 未修（待排期） |
| F-21 | P1 | `RendererAssets.java`（3248 行，近 30 天改 9 次） | 渲染页 JS/CSS 整段拼在 Java 字符串里，无格式化、无静态检查，改一次容易漏转义 | JS/CSS 拆成 `res/raw` 资源或独立文件，由 `RendererAssets.localize()` 统一替换占位 | 未修（待排期） |
| F-22 | P1 | 多处 `getSharedPreferences` | 4 个存储名（`aichat_settings` / `aichat_prefs` / `aichat_ui_state` / `aichat_update`）分散在 15 个类里，注释要靠「改一处必须改两处」提醒 | 新建 `PrefsKeys` 集中常量与存储名，旧名保留兼容 | 未修（待排期） |
| F-23 | P1 | 仓库无 `app/src/test` | 纯逻辑类无任何自动化断言，只能真机回归 | 落地 `.test/` 桩工程（§11.5 第 3 条），先覆盖 `SseRound`、`StreamRenderer`、`ChatHistory`、`Endpoint`、`MessageSanitizer` | 部分修 1.30.0 |
| F-24 | P2 | `AGENTS.md` §1 / §2 | 规模数字过期：写 160 个 Java 文件 / 32 个 Activity / 49 个布局，实际 175 / 35 个 `<activity>` 声明（34 个 `activity_*` 布局）/ 54 个布局 | 已按实际值更新，后续随改动核对（见 AGENTS.md §11.12） | 已修 |
| F-25 | P2 | `ViewerController.java`(1739)、`ChatStreamRunner.java`(1522)、`SettingsActivity.java`(1766)、`ModelConfigActivity.java`(1258)、`ThemeRecolor.java`(1255) | 单类偏大，职责边界靠注释维持 | 新代码先抽新类，不往这些类里继续堆 | 未修（待排期） |

## 五、反馈中心遗留

| 编号 | 严重度 | 位置 | 问题 | 状态 |
|---|---|---|---|---|
| F-26 | P1 | 反馈 `r80hvg2njxn2`（公式放大） | 成因未证实却被标已解决，已改回 `pending` 待复现 | 待复现 |
| F-27 | P1 | 反馈 `1bb6tcy7rcq7`（新建反馈选文件闪退） | 只加了兜底，未拿到堆栈，根因未知 | 待复现 |
| F-28 | P1 | 反馈 `b0mx54k9ssaf`（消息无响应） | 根因未定位 | 待排查 |

已确认关闭的不列入：`2mhdtz8fas8c`（1.29.9 真修）、`3nzfq13kz758`（删除消息菜单，代码复核通过）。

## 六、已排除（无需修改）

- `ConfigManager.load` 解析失败不覆盖原文件（仅内存默认）。
- `renderToolBlock` 坏 JSON 返回占位卡，不崩。
- `SseRound.textOf` 已处理 JSON null。
- `contentToHtml` 缓存有 `renderCacheSig` volatile + `synchronized`。
- `StreamRenderer` 有 `inFlight` / `commitEpoch` / `mySeq` 守卫。
- `Limits.reload` clamp 朝安全方向。

## 修复记录与后续

1.30.0 已修：F-01 ~ F-10、F-12、F-13、F-15 ~ F-19、F-24；部分修：F-11（能力判定收进 `ReasoningProfiles` 家族表，`ThinkingOff` 只读字段）、F-23（`thinkingcheck` 改结构化断言、CI 加文案回归、`regression_check.py` 扫 0 文件报错退出）。

尚未处理，按顺序排期：

1. F-20 ~ F-22、F-25：拆 `MainActivity`、脚本外置、`PrefsKeys` 收口，单独开版本做，先动一块再验一块。
2. F-23：`.test/` 桩工程落地，先覆盖 `SseRound`、`StreamRenderer`、`ChatHistory`、`Endpoint`。
3. F-14：`release.sh` 逐文件提交是为绕开 contents 接口多文件提交被静默忽略的问题，改成 git push 单提交需单独验证，暂缓。
4. F-26 ~ F-28：等用户复现或提供日志。
