# AGENTS.md

面向在本仓库改代码的人与 AI 代理。只想知道怎么安装使用，请看 [README.md](README.md)。

**动手前先读 [§12 兼容性红线](#12-兼容性红线)。** 这里大多数「现代写法」在 API 19 上会直接崩溃或白屏。

**提交与发版只用 `tools/release.sh`，构建只用 `./gradlew clean assembleDebug`。** 不用 `contents` 接口的多文件提交，不用沙箱默认的 Gradle 配置，不手工拼接口。绕开这一步，后面每一项都会在本机或仓库里留下一处对不上的东西，排查成本远高于照流程走（见 [§11.8](#118-环境准备与提交的-api-坑)）。

**任务做完就发版，不要停在「未提交未推送」等指示。** 改动通过本地验证（`assembleDebug` 成功 + `regression_check.py` 零问题）后，直接用 `tools/release.sh` 提交并发版，这是默认收尾动作，不是需要额外批准的事。真机复核不是发版前置条件（§11.5）；确实要真机确认的，把待复核点写进提交正文，发版后再验。只有两类情况才停下来问：改动会动 §12 兼容性红线或 §1 里的架构取舍；改动范围本身没定（比如要不要连带修另一个问题）。详细流程见 [§11.7](#117-发布)。

## 1. 项目概览

AiChat 是运行在 Android 词典笔上的 AI 对话客户端：传统原生 Android 应用（不用 Compose、不用 AndroidX），消息用 WebView + HTML/CSS 渲染，模型侧走任意 OpenAI 兼容端点。

| 项 | 值 |
|---|---|
| 包名 | `xyz.zip8919.app.aichat` |
| 目标设备 | Android 4.4.2（API 19）词典笔，竖屏窄宽（常见 258dp） |
| minSdk / targetSdk / compileSdk | 18 / 18 / 34 |
| 源码语言 | Java 8；无 Kotlin、无 AndroidX、无第三方 UI 库 |
| 构建 | AGP 8.2.2 + Gradle 8.2 + JDK 17 |
| 规模 | 176 个 Java 文件 / 约 7.4 万行；35 个 Activity；54 个布局 |

`targetSdk 18` 是刻意选择：保留安装时授权，不引入运行时权限流程。改这个值会同时牵动权限、APK 安装器、文件 URI 三条链路。

## 2. 目录结构

```
AiChat/
├── app/
│   ├── build.gradle                  # 版本号、签名、ABI 分包、依赖
│   ├── keystore/mc.jks               # 发布签名库（debug 包同样使用）
│   └── src/main/
│       ├── AndroidManifest.xml       # 35 个 Activity + 2 个 Provider
│       ├── java/xyz/zip8919/app/aichat/   # 176 个类，单包平铺
│       └── res/                      # 54 个布局 + 图标 + 资源
│           ├── layout/               # 34 activity_* / 15 item_* / 2 dialog_* / 2 spinner_* / 1 view_*
│           ├── values/               # colors / ids / strings / strings_ui / styles
│           └── xml/network_security_config.xml
├── .github/
│   ├── workflows/release.yml         # 推送 v* 标签触发构建与发布
│   └── RELEASE_NOTES.md              # CI 直接读它当 Release 正文
├── docs/
│   └── rendering-test-suite.md       # 渲染能力的手测语料
├── tools/
│   ├── setup_env.sh                  # 环境自检与补齐（JDK 17 / SDK / Gradle 主目录 / 镜像 init）
│   ├── build_debug.sh                # 无 Gradle 时的手工出包
│   ├── release.sh                    # 改版本 → 构建 → 提交 → 打 tag → 等 CI → 校验
│   ├── dexcheck.py                   # dex 里 R 常量与资源表比对
│   ├── regression_check.py           # 界面文案回归检查
│   ├── check_page_js.py              # 渲染页脚本的静态检查
│   ├── ghcommit.py                   # 走 API 的单文件提交小工具
│   └── thinkingcheck/                # 思考档位与配置迁移的离线校验
├── build.sh / build.bat / build.ps1  # 三平台构建封装
├── gradlew / gradlew.bat / gradle/
├── README.md / AGENTS.md / LICENSE
```

Java 源码**单包平铺**，不按功能拆 package。这是既有结构：角色靠类名后缀区分（见 §11.2），文件排序即按角色聚集。

## 3. 模块划分

| 模块 | 职责 | 关键类 |
|---|---|---|
| **请求链路** | 一次回复的编排：组请求体、读 SSE、跑工具轮次、失败分类、收尾 | `ChatStreamRunner` `StreamJob` `ChatTransport` `SseRound` `ToolExecutor` `ChatHistory` `ToolHistoryRecovery` `ToolCalls` `MessageSanitizer` `TraceKit` `StreamRenderer` `StreamTrace` `RetryPolicy` `ErrorReport` `ApiClient` `RequestDiag` |
| **联网工具** | 提供给模型的搜索、抓取、发请求能力 | `WebSearchTool` `TavilyTool` `HttpRequestTool` `NetSecurity` |
| **渲染** | 消息 → HTML → WebView；Markdown、公式、代码高亮 | `MessageHtmlRenderer` `MarkdownPipeline` `MathRenderer` `RendererAssets` `CodeHighlighter` `Html` `TextKit` `MarkdownPage` `SourcePage` |
| **界面与交互** | 主界面、查看器、输入、排队、附件、裁剪、扫描、小工具 | `MainActivity` `ViewerController` `ViewerBg` `ViewerExport` `FullscreenInputActivity` `MessageQueue` `AttachmentText` `AttachmentFiles` `ImageTokens` `CropActivity` `CropView` `FileKinds` `FileIcons` `FileIconBinder` `FileActions` `ScanActivity` `ToolsActivity` `JsRunnerActivity` |
| **外观与主题** | 显示大小、字号、字体、明暗、4 套内置主题与自定义主题 | `AppearanceManager` `AppearanceStore` `AppearanceState` `ThemeApplier` `ThemeRecolor` `ThemeTokens` `ThemeResolver` `ThemeCssBuilder` `ThemeRepository` `ThemeValidator` `BuiltinThemes` `ThemeText` `ScalePolicy` `FontRepository` `WebViewRefresher` `ThemedActivity` `AcDialog` `AcToast` + 7 个页面 |
| **配置与模型** | 提供商、模型、提示词预设、连通性测试 | `ConfigManager` `ProviderInfo` `ModelInfo` `Endpoint` `PresetStore` `ProviderTester` `CapabilityProbe` `VisionJudge` `ThinkingLevels` `ReasoningProfiles` `SettingsActivity` `ModelConfigActivity` `ProviderEditActivity` `ModelEditActivity` `PresetManagerActivity` `ModelSpinnerAdapter` `ConfigRowAdapter` |
| **数据与平台** | 会话落盘、存储治理、上限、日志、崩溃、TLS | `ConversationManager` `ConversationIndex` `Conversation` `Message` `StorageManager` `StorageRefs` `StorageScanner` `StorageReport` `StorageCleaner` `Limits` `SystemInfo` `LogUtil` `CrashCatcher` `CrashKit` `CrashStore` `CrashApi` `CrashActivity` `TlsCompat` `ConvTime` `TitleGenerator` `HelpText` `ExportHelper` |

三个子系统需要额外说明：

- **请求链路**是不可分割的一圈：`ChatStreamRunner` 只做编排，协议细节在 `ChatTransport` / `SseRound`，工具语义在 `ToolExecutor`，历史语义在 `ChatHistory`。改其中一环要连带检查另外几环的约定。
- **外观与主题**分两层：原生 View 走 `ThemeApplier` + `ThemeRecolor` 按 token 重着色，WebView 走 `ThemeCssBuilder` 生成 CSS 字符串再 `WebViewRefresher` 替换。两层共用一个 token 表 `ThemeTokens`。
- **存储治理**一律"先扫描、再报告、后清理"三段式：`StorageScanner` 产 `StorageReport`，`StorageCleaner` 只接受报告里的可清理项，不自己猜。

## 4. 关键依赖

依赖只有五个，都是必要项：

| 依赖 | 版本 | 用途 | 为什么不能随手换 |
|---|---|---|---|
| `org.conscrypt:conscrypt-android` | 2.5.2 | 老设备 TLS 兼容（提供 AES-GCM 等现代套件） | API 19 自带的 Bouncy Castle 缺套件，现代 CDN 会直接握手失败 |
| `ru.noties:jlatexmath-android` | 0.2.0 | LaTeX / `\ce` 公式渲染 | 纯 Java 实现，能在 4.4 上跑；KaTeX 需要新 WebView |
| `org.commonmark:commonmark` | 0.21.0 | Markdown 解析 | 只用它的 AST 与 GFM 扩展，渲染管线是自写的 |
| `commonmark-ext-gfm-strikethrough` | 0.21.0 | `~~删除线~~` | — |
| `commonmark-ext-gfm-tables` | 0.21.0 | GFM 表格 | — |

其余能力一律用 framework 自带：`HttpURLConnection` 管 HTTP、`org.json` 管 JSON、`BitmapFactory` 管图片。**不要引入 Retrofit / OkHttp / Glide / Gson / Kotlin 标准库**：APK 已经贴着 5.5 MB（universal 包实测），且新库普遍要求 API 21+。

## 5. 数据流

### 5.1 一次回复

```
用户点击发送
  └─ MainActivity.sendMessageText            拼用户消息、写标题、起请求
       └─ StreamJob                          不可变参数快照（开关、key、上限）
            └─ ChatStreamRunner.execute()    请求线程，唯一的状态机
                 ├─ ChatHistory.build          组 messages（含工具历史回放）
                 ├─ ChatTransport.open/write   HTTP 连接与请求体
                 ├─ SseRound.read              单轮 SSE / 非流式 JSON 解析
                 ├─ ToolExecutor.run           一批 tool_calls 的执行与配对
                 ├─ StreamRenderer.onProgress  流式节流渲染（base / tail 分离）
                 └─ Session.onSettled        → MainActivity.settleStream
                                                成功：提交正文 + 来源 + 落盘
                                                失败：挂错误卡片 / 回滚空占位
```

### 5.2 渲染

```
Message（一条消息）
  └─ MessageHtmlRenderer   思考块、工具卡、来源区、错误卡、附件卡的结构
       └─ MarkdownPipeline 代码/SVG 屏蔽 → 公式替换 → commonmark 解析 → 回填
            └─ MathRenderer  LaTeX / \ce / 裸命令 → 位图 → SVG data-URI
```

渲染分**流式**与**定稿**两条路径：流式时 `StreamRenderer` 按 200ms 节流刷新，`updateMsgAt` 之外的整段替换必须清空 `lastStreamTrace`（见 §8）；定稿后走完整渲染。

### 5.3 持久化

```
Android/data/xyz.zip8919.app.aichat/files/
├── config.json          提供商、模型、思考等级、密钥
├── appearance.json      外观覆盖（浅色 / 深色分开存）
├── fonts.json           字体索引
├── conversations/       每会话一个 JSON，图片附件同目录
│   └── conversations.idx    NDJSON 元数据索引（标题、条数、字节数、mtime）
├── exports/             代码块与查看器导出
├── themes/              *.actheme
├── fonts/               字体文件
├── request_logs/        最近 3 次请求诊断（§14.3，开关打开时才有）
└── crash.log            崩溃栈
```

拍照与裁剪的临时输出不在 `files/` 下，走 `cacheDir/camera`（即 `Android/data/<pkg>/cache/camera`），由 `CameraOutputProvider` 只写不读。

外部存储不可用时整体回退到内部私有目录，路径由 `StorageManager` 探测，**不要自己拼 `getExternalFilesDir`**。所有写盘走"先写 `.tmp`、再改名"的原子写。

### 5.4 工具历史与旧会话

`Message.toolHistory` 是 1.7 之后才有的字段。更早的会话只存了渲染用的卡片文本，续聊时模型看不到当时搜过什么，因此 `ToolHistoryRecovery` 从正文卡片反推工具记录，`ChatHistory` 回放时优先用 `toolHistory`、缺失则用反推结果。

`MessageSanitizer` 在发送前把 messages 修成协议合法顺序：带 `tool_calls` 的 assistant 消息后面必须紧跟对应的 tool 消息，否则端点直接 400。

## 6. 类职责边界

每个类都有明确的"不该做的事"。越界的改动通常会在别处以难复现的时序问题出现。

| 类 | 职责 | 不该做的事 |
|---|---|---|
| `MainActivity` | 生命周期、视图绑定、事件分发、会话列表状态 | 不做协议解析、不拼 HTML |
| `ChatStreamRunner` | 轮次循环、失败分类、收尾决策 | 不碰 View，不直接读写 SharedPreferences |
| `StreamJob` | 一次请求的全部输入，构造后不可变 | 不放运行期可变状态 |
| `SseRound` | 单轮响应的字节流 → display/content/toolCalls | 不认识 Message，不判断重试 |
| `ToolExecutor` | tool_calls → conversation/toolHistory/trace | 不决定"用哪个 key"，由 Host 提供 |
| `ChatTransport` | 请求体、连接、错误体 | 不判断 400 该不该回退 |
| `RequestDiag` | 最近 3 次请求的诊断记录：模型、档位、能力、请求体、响应体、事件时序 | 不判断请求成败，不碰 View；开关关闭时 `job.diag` 为 null |
| `ChatHistory` | 历史压缩、tool 配对校验、回放 | 不发请求 |
| `ToolHistoryRecovery` | 旧会话：从正文卡片反推工具历史 | 不碰网络，不改消息 |
| `MessageSanitizer` | 发送前修正 messages 的协议顺序 | 不改消息内容与语义 |
| `StreamRenderer` | 流式节流、base 与 tail 分开更新 | 不解析 markdown |
| `SmoothTail` | 逐字渐显：把已到达的 HTML 按「标签不拆、空白粘前」切成单位，按节奏放出来 | 不碰 View、不碰线程，不给正文加内容 |
| `TraceKit` | trace 长度上限，只在块边界裁剪 | 不做渲染，不判断内容语义 |
| `RetryPolicy` | 429 重试：退避、`Retry-After`、上限、可打断等待 | 不判断 HTTP 状态，不写 UI |
| `ErrorReport` | 错误详情归类 | 不进任何 API 请求体 |
| `ApiClient` | 非流式调用：标题生成、余额查询（普通平台走 HTTP 接口） | 不参与对话主链路 |
| `TencentCloudApi` | 腾讯云余额与 Token Plan 余量：TC3-HMAC-SHA256 签名调云 API | 只调只读接口，不加改动账户的调用 |
| `HttpRequestTool` | `http_request`：内网拦截、禁跟跳转、响应截断 | 不决定是否启用（由设置 + `StreamJob` 传入） |
| `NetSecurity` | 内网访问 / 证书校验的进程内开关（默认严格） | 纯容器，不读配置 |
| `WebSearchTool` | 联网工具：搜索、抓取、工具定义、结果整理 | 不直接发 HTTP（交给 `TavilyTool` / DeepSeek 后端） |
| `TavilyTool` | Tavily 搜索 / 抓取后端 | 不组装工具卡片 |
| `MessageHtmlRenderer` | 一条消息 → 一段 HTML（卡片结构） | 不解析 markdown 语法 |
| `MarkdownPipeline` | markdown → html 的流水线 | 不处理公式位图生成 |
| `MathRenderer` | `\ce` / LaTeX / 裸命令 → 位图 | 不碰消息结构 |
| `RendererAssets` | CSS 与 JS 字符串 | 无逻辑 |
| `CodeHighlighter` | 语言 token 规则与高亮 | 不做语法分析，只做词法匹配 |
| `TextKit` / `Html` | 流式纯文本、标题截断、HTML 转义 | 无状态纯函数 |
| `MarkdownPage` / `SourcePage` | `.md` 预览页 / 源码页的 HTML 壳 | 不做源码高亮（那是 `CodeHighlighter`） |
| `ViewerController` | 图片 / 表格 / HTML·SVG 全屏预览；附件查看；四类查看器共用的「打开中」提示条（点击那一刻出现，页面出画后淡出，`LOADING_WATCHDOG_MS` 到点兜底收起） | 不持有会话状态；页面已经换成转圈的不再重复提示（`pageBusy`），出画后负责通知页面收起（`__acOpenDone`） |
| `PressFeedback` | 点击入口的即时反馈：按下态、隔一帧再跳转 | 不持有 Activity；只记最近一个被点控件 |
| `ConversationReader` | 只查看模式下把一条会话按聊天页那套排版渲染出来（`MessageHtmlRenderer` + `buildPage(..., readOnly=true)`，markdown / 代码高亮 / 公式 / 表格 / 来源齐全）；可点的东西与聊天页同一套：公式 / 表格 / 图片点开放大、链接交系统浏览器、代码块可复制可保存、思考块与工具卡片与来源可折叠 | 不改会话；点击首选白名单 JS 桥 `AcReadonly.view(动作, 载荷)`（`ConversationReader.ReadonlyBridge`，只认 `url:` / `table:` / `image:` / `save:` 四类），`aichat-view:` 自定义地址经 `shouldOverrideUrlLoading` 只作兜底——那台词典笔的 WebView 不触发 `shouldOverrideUrlLoading`，纯靠地址时只读页点了没反应；两条通道最后都进 `ConversationReader.dispatch`，`READONLY_JS` 的 `toView()` 负责先解码再交桥，改一边必须改另一边；<b>公式不要单独弹源码框</b>——与聊天页一致走图片查看器，源码入口由 `ViewerController` 按图片项上的 `math` 标记给，只读页只负责把 `math` 标对（`img.math-inline` 或父层 `.math-block`）；`STATIC_JS` 只清空「会改数据」的桥函数，`showTableViewer` / `showImageViewer` 必须保留（静态排版要用），`toggleThinking` / `toggleTool` / `toggleSources` 也不能清（折叠要用）；聊天页脚本建好的 `.copy-btn` / `.save-btn` 在只读页里是死的（onclick 调 `window.Android`），由 `READONLY_JS.addCopy` 接管 onclick，不能因为按钮已存在就跳过；WebView 只能挂进自己的 `bodyHolder`（重复挂载会抛 `IllegalStateException`，表现为点开就闪退）；公式引擎不可用时退化成源码文本；点击处理里读 `t.tagName` 必须写 `tagName || nodeName`，点到 SVG 子节点（公式矢量图的 `<path>`）时 `tagName` 是 `undefined`，一处抛错整段点击处理作废；`STATIC_JS` 会清掉 `__acOpenBusy` 那一套，只读页的「打开中」由 `READONLY_JS` 的 `busy()` 标记、`HOST_FEEDBACK_JS` 的 `__acOpenDone` 复原（`ViewerController.releasePageBusy` 调它），三段里少一段就是「点开查看器后整页没有反馈」 |
| `ViewerBg` / `ViewerExport` | 查看器背景设置 / 导出 PNG·JPEG | 不做解码决策 |
| `FullscreenInputActivity` | 全屏输入编辑，完成后回填主输入框 | 不做草稿持久化（主输入框是唯一数据源） |
| `MessageQueue` | 排队发送（每条带原话与附件快照） | 不知道消息内容怎么发 |
| `AttachmentText` | 附件正文、卡片摘要、老会话迁移、token 估算 | 不读文件，不碰 UI |
| `AttachmentFiles` | 图片：拷进私有目录、导入、缩略图、data URI | 不做文本解码 |
| `ImageTokens` | 图片 token 估算 + 发图像素预算 | 纯函数，不读文件 |
| `CropActivity` / `CropView` | 图片裁剪：框选、旋转、输出 | 不发网络请求，不进会话 |
| `FileKinds` | 扩展名 → 高亮语言 / 能否预览 / 能否运行 / 是否脚本文件（`isScriptFile` 认 `.js` `.mjs` `.cjs` `.jsx`，高亮表里没有后三种） | 纯函数，可单测 |
| `FileIcons` / `FileIconBinder` / `FileActions` | 图标自绘、列表绑定、打开/分享/预览；预览的分派：脚本（`isScriptFile`）进 `JsRunnerActivity`，其余文本进 `ViewerController.showDocument` 的源码页（html / svg / md 可切渲染），不要一律丢进运行器 | 不做文件读写策略 |
| `ConfigManager` | 提供商 / 模型 / 思考等级的读写与校验 | 不碰 UI；改名必须同步模型引用 |
| `Endpoint` | 地址拼装纯函数：`join` / `chatUrl` / `tidyChatPath` / `deriveName` | 不发请求，不读配置 |
| `PresetStore` | 提示词预设存取（上限 20，重名自动编号） | 不碰 UI，不认识 SettingsActivity |
| `ProviderTester` | 连通性探测 + 远端模型列表解析 + 错误归类 | 不写 UI，不改配置 |
| `CapabilityProbe` | 能力探测：先按 `ReasoningProfiles` 的模型家族取候选档位，再逐档看端点是否接受、回复里有没有推理痕迹；换两张不同数字的图各问一次测图片输入 | 不改配置，不落库（结论由调用方写回 `ModelInfo`） |
| `VisionJudge` | 图片输入判定：解析回复正文，两轮各读对应图内数字，两张都读对才算支持 | 只给结论与原因码，不产出界面文字；不碰网络、资源与 Android |
| `ThinkingLevels` | 六档定义与排序、`resolve` 落档、`reasoning_effort` / `thinking_budget` 映射 | 纯函数，不读配置 |
| `AppearanceManager` | 外观系统唯一门面，working / committed 双态 | 不直接落盘，不做 View 变换 |
| `ThemeApplier` | 窗口、字号、字体注入 | 不做颜色反查（那是 `ThemeRecolor`） |
| `ThemeRecolor` | 按 View 原始色值反查 token 并重着色 | 不碰 WebView、透明背景、语义色 |
| `ThemeRepository` | 内置 4 套 + 用户主题扫描、增删导出 | 不建索引文件，不做校验（那是 `ThemeValidator`） |
| `ThemeValidator` / `ThemeText` | `.actheme` 三级校验 + CSS 沙箱过滤 / AI 输出清洗 | 不落盘，不碰 UI |
| `ThemeCssBuilder` | WebView 主题 CSS 字符串 | 不注入，不替换（那是 `WebViewRefresher`） |
| `ScalePolicy` | 显示大小与字号档位口径 | 纯计算，不改配置 |
| `FontRepository` | 字体目录、元数据、Typeface LRU | 不渲染 |
| `ConversationManager` | 会话读写、异步落盘队列 | 不碰 UI |
| `ConversationIndex` | 历史元数据索引：NDJSON、指纹校准、原子写回 | 只影响快慢，不影响正确性 |
| `StorageManager` | 存储路径探测与读写 | 不做清理决策 |
| `StorageScanner` / `StorageReport` / `StorageCleaner` | 扫描、结果、清理执行 | 清理必须接受报告，不自己猜 |
| `Limits` | 运行期上限与配额（volatile 静态字段） | 不持久化，不碰 UI |
| `SystemInfo` | 系统 / WebView 信息与占位符填充 | 不做 IO，不持有 Context |
| `CrashCatcher` | 未捕获异常落盘 | 不吞异常，不弹窗 |
| `CrashKit` | 解析 `crash.log`，抽出异常类型、消息与崩溃位置；也算内容指纹 | 纯逻辑，不碰 Android API；位置取最深根因里第一个属于本应用的帧 |
| `CrashStore` | 「上次崩过没」的标记、闪退日志读取、已上传指纹的存取 | 标记同步 `commit` 写，进程要死了；日志读取在后台线程 |
| `CrashApi` | 崩溃记录上报到反馈中心 `/api/crash` | 不在 APK 里放 API key，走公开的按 IP 限流接口 |
| `CrashActivity` | 闪退记录页：列表、上传、导出 | 只展示与上传，不删本地日志 |
| `FeedbackFileSource` | 反馈附件的应用内来源：会话 / 文件 / 图片 / 日志 / 主题 / 配置的分类枚举，配置打码副本 | 不碰 UI，不改原文件，不打乱原目录 |
| `PickPager` | 反馈附件选择页的左右翻页容器：`HorizontalScrollView` 子类，一页一个分类，关闭 fling 后按拖动方向 + 滚动位置取整吸附 | 只管滚动与页码回调，不认识分类内容；`swipeEnabled=false` 时完全不碰触摸事件 |
| `AttachmentViewer` | 反馈附件预览：图片 → data URI、文本 → `ViewerController#showDocument`（HTML / SVG 可切渲染预览，`.js` 直接进运行器）、`.actheme` → 解析后进主题预览 | 不落盘（主题临时文件看完即删），不猜服务端能解什么 |
| `TlsCompat` | 老设备 TLS 兼容 | 不改变证书校验策略（风险见 §13） |
| `CompatKit` | 老设备兼容封装：`WebView.evaluateJavascript` 可用性判断与脚本下发（API 18 走 `javascript:` URL） | 不判断业务状态；调用方负责线程与就绪判断 |

## 7. 配置约定

| 约定 | 说明 |
|---|---|
| 模型唯一键 | `ModelInfo.key()` = **提供商 + U+001F + 模型 ID**。默认模型（`default_model`）、标题模型（`title_model`）、主界面选中态（`selected_model` + `selected_model_provider`）一律存这个键，**不要用裸模型 ID**：同一个 ID 挂在两个提供商下是常态，裸 ID 无法区分，会出现"两条都标默认""重启后换了端点" |
| 老配置兼容 | v1.15.0 及之前的配置存的是裸模型 ID。`ConfigManager.findModel()` 先按唯一键匹配、再退回按 ID 匹配；`isDefaultModel()` 对老格式沿用同一口径（同名多条只认第一条），升级不需要迁移动作 |
| 模型重名校验 | `isModelNameTaken(provider, name, self)`——只要求**同一提供商下**不重复。不要改回全局唯一 |
| 提供商唯一标识 | `ProviderInfo.name` 是模型引用它的外键，改名必须同步 `ModelInfo.provider`（`ProviderEditActivity.save` 已处理） |
| 显示名 | `ProviderInfo.displayName` / `ModelInfo.displayName` 只影响界面；`name` 永远是唯一标识 |

## 8. 并发约定

九个标记各管一件事，**不要用其中任何一个去替代另一个**：

| 字段 | 含义 | 谁写 | 谁读 |
|---|---|---|---|
| `requestGeneration` | 请求代数。新请求 / 打断都自增 | UI 线程 | 请求线程、渲染回调 |
| `isRequestInProgress` | 是否有一条请求在跑 | UI 线程 | 队列、发送键、Abort |
| `renderSeq` | 渲染序号。每次发起渲染自增，回来时对不上就丢弃 | 任意线程 | 渲染回调 |
| `lastStreamTrace` | base 层当前已推送的 trace 文本 | UI 线程 | 请求线程（判断要不要写 base） |
| `baseShown` | base 层「页面确认真的画上去了」的 trace 文本（增量基准） | 页面回执 `onRenderLanded` | `renderTraceAsync` |
| `smoothGeneration` | 渐显服务的是哪一次请求；旧气泡上的「直接显示」据此失效 | UI 线程 | UI 线程 |
| `queue.paused` | 重试期间暂停队列放行 | UI 线程 | drain |
| `__holdRender`（JS） | 手指按在表格/代码块上时暂停重绘，保护横向滚动 | touchstart | touchend 后 180ms |
| `pageVersion` / `loadedPageVersion` | 页面内容版本 / 已确认上屏的版本。两者相等才允许增量写 DOM，否则脚本排队 | UI 线程 | `MainActivity.pageReady()` |

页面就绪只能靠页面自报。WebView 一直是 `loadDataWithBaseURL(null, …)`，`onPageFinished` 拿到的 URL 恒为 `about:blank`，无法分辨回调属于哪一次加载；切会话时旧页的迟到回调会把页面判成可用，随后 `appendMsg` / `appendAiDiv` 写进即将被冲掉的旧 DOM，表现为「发完消息界面没有任何变化，重进历史才看得到」。所以版本号写进 `<body data-ac-page>`，`onPageFinished` 只当触发信号，真正判断靠 `evaluateJavascript` 读回版本号比对；另有 2.5 秒 watchdog 无条件放行，避免探测失效时页面被永久锁死。新增任何"往 DOM 里写东西"的路径都必须经过 `webViewEvalJs` / `evalAppendJs`，不要直接调 `evaluateJavascript`。

`lastStreamTrace` 是**两条渲染路径共享**的状态：流式 tick 的 `streamBase`（整段替换）和工具卡片的 `streamAppendBase`（只追加增量）。任何一方写完都要更新它，否则另一方会按旧前缀重渲染，卡片重复或消失。任何"整段替换 `.content`"的操作（刷新整页、`updateMsgAt` 之外的 DOM 重建）都必须把它清空。

`streamAppendBase` 是**只追加**的操作，重发同一段就会在屏幕上多一份，因此它必须做到幂等，三层一起保证：

1. 落点按 `data-tool-key` 去重（同 key 的思考块用新节点整体替换，卡片直接跳过）；
2. 闸门（`__holdRender`）挡下的帧进 `__pendingAppend`，抬手补挂时按「谁包含谁」合并，**并补一次 `__landNote` 回执**——不回执的话宿主屏幕真值不推进，下一帧还会把同一段原样重发；
3. 补挂、直挂、早退三条路径都只在真正挂进 DOM 后回执，宿主才推进 `baseShown`。

`streamBase` 是整段替换（幂等），但**不要**在里面把 tail 的正文搬进 base：分层之后 base 重建不影响 tail，轮次收尾由 `streamCommitTail` 整棵搬移，两处都搬就是两份。

- 判断「这条回复还是不是当前这条」→ 用代数（`session.isCurrent(gen)`）。
- 判断「用户有没有打断」→ 用 `isAlive`（代数匹配且仍在进行中）。
- 请求线程写 DOM 前必须先过代数守卫，否则旧请求会覆盖新请求的界面。

### 8.1 回复上屏的三层判定

「请求成功、气泡却一直空白」是这个项目反复出现的问题，断点可能在任何一层，而且每层都静默失败。下面三条是判定与补救的统一口径，改动其中任何一条都要连带检查另外两条：

| 层 | 真值 | 谁写 |
|---|---|---|
| 到达 | 本轮 `SseRound.Result.display` 的长度（>0 才算有内容） | 请求线程，写进 `StreamTrace` |
| 交给页面 | `StreamRenderer.landedFrames()`（每 `renderTailHtml` / `renderTailText` 一次加一） | 请求线程 |
| 画到屏幕上 | 页面回执 `onRenderLanded`（`renderLandCount`）与渐显到达标记（`smoothFrameMark`） | UI 线程 |

- 收尾一律先看 `MainActivity.replyShown`：三层任一层有内容就算显示过。
- 「有到达、`landedFrames==0`」即 `Settled.neverLanded`：不再按成功收尾，改为挂说明卡并带续写入口（`markUndisplayed`），随后重灌一次页面（`offerRenderFix`）。
- 首轮失败但已经画过东西（思考块、半截正文）时保留 AI 消息挂重试卡，不能随空占位一起回滚——否则就是「写了半截突然消失」。
- 页面整页重建期间（`onPageStarted` 到版本号确认）一律 `pageLoading=true`，脚本只排队不下发；`evaluateJavascript` 不报错不等于执行了。
- 新回复一开始就挂一行状态（「API 服务器连接成功，等待回复」）：首字节可能等几十秒，空气泡与「没有响应」在界面上无从区分。这句是项目方指定的口径，用来区分「没连上」与「连上了但模型还没出字」，改动前先确认。
- 排查依据是 `StreamTrace`：`ChatStreamRunner` 收尾时写进日志（`settle: ... trace=`）与诊断记录的 `renderTrace` 字段，只含数字与时间。

**跨帧复用的中间状态不要放 `static` 字段。** `StreamRenderer` 有 2 线程渲染池，`flushAndWait` 能在上一帧未回来时再投一帧，两个线程会同时读写同一份静态缓存；增量渲染的前缀缓存、Markdown 分块扫描位置一类状态，一律放实例字段或 `ThreadLocal`，必须共享时加锁并收口到一个入口。只有不可变常量与确实全局唯一的单例才用 `static`（见 `renderCache` 的 volatile + `synchronized` 写法）。

## 9. 动态视图着色

`ThemeApplier` 只在 `setContentView` 与 `onResume` 遍历一次当前视图树。以下三类永远刷不到，**必须自己按 token 设色**：

| 场景 | 做法 |
|---|---|
| `new TextView(ctx)` 等纯代码创建的 View，且在 `onResume` 之后 `addView` | 渲染时 `setTextColor(ThemeTokens.get(...))` + `setBackgroundDrawable(ThemeRecolor.cardBg(ctx))` |
| `LayoutInflater.from(ctx)` 出来的 ListView / GridView 行（不在 Activity 的 inflater 上） | 在 `getView` 末尾按上面同样方式设一次 |
| Spinner 下拉项、AlertDialog 内容（独立 Window） | 由 `AcDialog` / `AcToast` 统一处理，不要另起 |

`ThemeRecolor.cardBg()` 在默认外观下返回原 `@drawable/bg_card` 资源，所以默认态不会出现任何色差。

## 10. 改哪里

| 想改的东西 | 打开 |
|---|---|
| 查看器 / 主题预览「点了之后多久才有反应」 | `ViewerController.showOpening` / `pageBusy` + `RendererAssets` 的 `__acOpen*`（页面侧转圈）+ `ThemeChatPreviewActivity` 首帧结构 + `PressFeedback` |
| 请求体字段 / 参数 | `ChatTransport.buildRequestBody` |
| 支持新的流式事件格式 | `SseRound` |
| 工具执行策略、上限、失败占位 | `ToolExecutor` |
| 失败后能不能「从出错处重试」 | `ChatStreamRunner` 的 finally + `MainActivity.settleStream` |
| 历史怎么压缩、什么时候回放工具记录 | `ChatHistory` |
| 旧会话「模型看不到之前搜过什么」 | `ToolHistoryRecovery` |
| 协议顺序 400 | `MessageSanitizer` |
| trace 太长、卡片渲染越来越慢 | `TraceKit` + `MainActivity.renderTraceAsync` |
| 消息卡片长什么样 | `MessageHtmlRenderer` |
| markdown 扩展语法 | `MarkdownPipeline` |
| 公式渲染 | `MathRenderer` |
| 流式刷新的频率与内容 | `StreamRenderer` |
| 「回复成功但气泡空白」的判定与补救 | `MainActivity.replyShown` / `markUndisplayed` / `offerRenderFix` + `StreamRenderer.landedFrames` + `StreamTrace`（§8.1） |
| 逐字渐显的节奏、「直接显示」气泡 | `SmoothTail`（切分与进度）+ `MainActivity.smoothTick`（节奏）+ `RendererAssets` 的 `__smooth*` |
| 发送键 / 排队 / 长按行为 | `MainActivity.bindSendButton`、`MessageQueue` |
| 发送键图标与启用状态（发送 / 停止） | `MainActivity.refreshSendButton`、`isStopState` |
| 429 重试次数、间隔、退避 | `RetryPolicy.from(Context)`（配置键常量在 `SettingsActivity`） |
| `http_request` 工具的能力与安全边界 | `HttpRequestTool`（默认关闭，设置页开关） |
| 代码执行器提示词、占位符 | `SettingsActivity.getJsEnvPrompt` + `SystemInfo.fillPlaceholders` |
| 系统 / 标题提示词、占位符 | `SettingsActivity.getSystemPrompt` / `getTitlePrompt`（都在主线程调用，`{ua}` 首次取值要初始化 WebView） |
| 系统提示词的来源（内置默认 / 自定义） | `PromptMode`：内置默认不落盘、每次现取资源，升级即最新；自定义才写 `system_prompt`。老版本存下的内容在 `AcApp` 启动时由 `PromptMode.migrateIfNeeded` 收进预设并切回默认。**四处提示词（系统 / 标题 / JS 环境 / 主题模板）空着保存就存空，不回退默认**：键不存在才算未设置、用内置默认（`ThemePromptStore.isCustomized` 看键是否存在；系统提示词自定义态下空串落盘、请求里不带 system 消息） |
| 提示词输入框的快捷插入胶囊 | `PlaceholderChips`（四组 token 常量 + `attach`） |
| 提示词预设的增删改与应用 | `PresetManagerActivity` + `PresetStore`；设置页只负责「保存当前为预设」与跳转 |
| 请求地址怎么拼、Base URL / Chat Path 斜杠怎么归一 | `Endpoint`（`chatUrl` / `join` / `tidyChatPath`），页面里不要自己拼 |
| 提供商 / 模型的显示名（别名） | `ProviderInfo.displayName` / `ModelInfo.displayName` + `ConfigManager.providerLabel` / `modelLabel` |
| 连通性测试与失败原因 | `ProviderTester.testProvider` / `testChat`，失败文案由 `describe` / `networkError` 给出 |
| 首启引导文案与顺序 | `HelpText` + `MainActivity.showFirstLaunchDialog` + `KEY_FIRST_LAUNCH_DONE` |
| 附件怎么进提示词 | `AttachmentText.toApi`（由 `apiTextOf` 调用）→ `ChatHistory.apiContentOf` |
| 多模态请求体（图片进 content 数组） | `ChatStreamRunner.buildConversation`（`visionEnabled` 时装配 `image_url` 块）+ `ModelInfo.supportsVision` |
| 图片 token 公式 | `ImageTokens.estimate`（AttachmentText 缓存调用） |
| image_search 工具与图片卡片 | `WebSearchTool` + `TavilyTool` + `RendererAssets`（`.tool-imgs` 网格） |
| 搜索图注入模型视觉 | `ToolExecutor.injectImages`（vision 开启时把结果图转 data URI 进下一轮） |
| 图片 URL / 拍照 / 裁剪导入 | `MainActivity` 三个回调 → `CropActivity` → `importImageFile` → `AttachmentFiles` |
| .md 预览 | `MarkdownPage` + `ViewerController.showDocument` |
| 附件 UI（标签、上限） | `MainActivity.refreshAttachmentBar` / `addAttachment` |
| 各类上限与配额 | `Limits`（设置页写入，`reload` 刷新静态字段） |
| 显示大小 / 字号换算 | `ScalePolicy` |
| 主题色 token 与默认值 | `ThemeTokens` + `res/values/colors.xml` |
| 原生界面重着色的命中规则 | `ThemeRecolor`（按原始色值反查） |
| WebView 侧主题 CSS | `ThemeCssBuilder` |
| `.actheme` 校验与 CSS 沙箱 | `ThemeValidator` |
| 内置主题内容 | `BuiltinThemes`（JSON 常量，不落盘） |
| 主题生成提示词 | `ThemePromptStore` + `ThemePromptTemplateActivity` |
| 字体导入与启用 | `FontRepository`（8 MB 上限） |
| 存储占用分类与清理 | `StorageScanner` / `StorageReport` / `StorageCleaner` |
| 会话列表加载慢 | `ConversationIndex` |
| 版本更新与镜像测速 | `UpdateManager` + `UpdateActivity` |
| 反馈建议的三个入口 | `AboutActivity.showFeedback`（邮件 / Issue / 应用内反馈中心） |
| 应用内反馈的列表、新建、详情 | `FeedbackActivity` / `FeedbackComposeActivity` / `FeedbackDetailActivity`，网络在 `FeedbackApi`，状态色在 `FeedbackUi`；应用内附件在 `FeedbackFilePickerActivity`，分类与配置打码在 `FeedbackFileSource`；提交后补充在 `FeedbackSupplementActivity`，设备标识由 `DeviceId` 生成（重装不变，用于认领自己的反馈） |
| 闪退记录页的入口 | 两条路：启动时 `MainActivity` 查 `CrashStore.hasPending` 自动跳 `CrashActivity`；用户在「关于 → 闪退记录」手动进。崩溃发生时进程已死，弹不出界面，只能靠下次启动的标记提示用户 |
| 反馈附件选择页的分类切换 | 六个分类**各有一套** `ListView` / `items` / `adapter` / 加载状态（`Page` 内部类），切分类是 `PickPager` 滑到另一页，**不要改回共用一个列表 + `items.clear()`**：4.4 的 `AbsListView` 在数据清空后、重新布局前仍会按旧行号回调 `getView`，`items.get(position)` 直接抛 `IndexOutOfBoundsException`（表现为点顶部类型就闪退，首次进页面列表是空的所以不崩）。`PickAdapter.getView` 另有一层越界兜底（越界返回占位行）与单行 `bind()` 的 `try/catch` 降级，不要删。翻页与页签高亮统一走 `applyPage(index)`；`ensureLoaded` 按页惰性扫描，`scheduleLoad` 有 140ms 防抖，快速滑过中间页不会连带扫好几个目录 |
| 在非聊天界面查看某条对话 | `ConversationManagerActivity` 带 `EXTRA_VIEW_ONLY` 进入只查看模式，内容由 `ConversationReader` 画在原页（`buildConversationHtml(..., readOnly=true)` 生成的只读页面，明暗切换时整块重建，改字号只走 textZoom）；不要改回「切到主界面」，主界面是栈底页面，返回键会直接退出应用。`ConversationReader.create()` 只搭控件、不挂父容器，挂载与 `LayoutParams` 由调用页负责——两边各 `addView` 一次会让同一个 View 有两个父容器，`onCreate` 直接抛 `IllegalStateException`，表现为「点开就闪退」 |
| 反馈详情里的 `.actheme` | 标题与简介取「附件原文 → 本机同名主题 → 反馈正文里的主题全文 → 正文文字里的名字/作者/说明」，四步都取不到才只显示文件名；预览页接收 `EXTRA_TITLE` / `EXTRA_DESCRIPTION`，进来先看到是哪一套 |
| 从只查看页回主界面 | 标题栏「在主页面打开」→ `MainActivity` 带 `CLEAR_TOP \| SINGLE_TOP` + `EXTRA_CLOSE_UPPER`，`closeUpperScreens()` 收尾。不要用 `REORDER_TO_FRONT`：中间页会全留在栈里，返回又一层层弹回来 |
| 反馈详情里的 `.actheme` 附件 | 不按文本预览（直链是二进制、`/api/preview` 对 `.actheme` 返回空 text）；`AttachmentViewer.openTheme` 下载后按 `ThemeValidator` 解析，临时落盘到主题目录再用 `ThemeChatPreviewActivity` 只读预览，退出即删 |

## 11. 开发规范

### 11.1 代码风格

- **4 空格缩进**，不用 Tab。行宽不强制，但避免长到需要横向滚动。
- **匿名内部类**，不用 lambda 与 stream。现有 470 余处 `new XxxListener() {}` 是统一风格：老设备上可预测、无 desugar 变量。
- **类级 Javadoc 必写**，内容不是"这个类是什么"，而是**为什么这么写、边界在哪**。涉及老设备取舍的地方要写清踩过的坑，避免后人"优化"回去。
- `TAG` 常量 + `LogUtil`：`private static final String TAG = "类名";`，日志统一走 `LogUtil`，前缀由它加 `AiChat/`。**不要用 `System.out` 或裸 `Log.d`**；`LogUtil` 的开关在设置页，绕过它等于绕过了日志开关。
- 空 `catch` 必须写注释说明为什么吞掉。吞异常而不写理由，是本项目最容易被后人改坏的地方。
- 常量集中在类顶部；可配置上限一律走 `Limits`，不要新加散落的 `static final` 阈值。
- 集合显式写泛型（`new ArrayList<String>()`），不用 `var`、不用 `@SuppressWarnings("unchecked")` 糊过去。
- 字符串拼接避免在循环里 `+=`；`StringBuilder` 显式指定初值长度更佳。
- 不要新增 `public` 类，除非它真的跨包可见（整个项目只有一个包，`public` 只给 framework 用：Activity、Provider、Application）。工具类一律包级 + `final` + 私有构造。

### 11.2 命名

| 角色 | 后缀 | 例 |
|---|---|---|
| 页面 | `Activity` | `StorageActivity` |
| 带状态的单例门面 | `Manager` | `AppearanceManager`、`ConversationManager` |
| 纯数据存取 | `Store` / `Repository` | `AppearanceStore`、`ThemeRepository` |
| 无状态策略 / 纯计算 | `Policy` / `Kit` | `RetryPolicy`、`ScalePolicy`、`TraceKit`、`TextKit` |
| 工具能力（给模型用） | `Tool` | `WebSearchTool`、`HttpRequestTool` |
| 编排者 | `Runner` | `ChatStreamRunner` |
| 列表适配器 | `Adapter` | `ManagerRowAdapter` |
| 对话框 / 提示 | `Dialog` / `Toast` | `AcDialog`、`AcToast` |
| 数据模型 | 名词本身 | `Message`、`Conversation`、`Theme` |

资源命名：布局 `activity_*` / `item_*` / `dialog_*`；图标 `ic_*`；背景 `bg_*`；颜色 token 统一 `ac_` 前缀（`ac_primary`、`ac_bg`…），与 `ThemeTokens` 表一一对应。新增颜色 token 必须同时改三处：`colors.xml`、`ThemeTokens`、`ThemeCssBuilder`。

### 11.3 提交

格式：`<type>: <一句话说明>`，必要时带版本号。

```
release: v1.15.2 合并 1.14.24 的占位符胶囊条
fix(1.15.1): 深色列表白底、连通性测试误报证书错误
ci: Release body 直接读 RELEASE_NOTES.md
```

- `type` 取值：`feat` / `fix` / `release` / `ci` / `chore` / `docs` / `refactor`。
- 首行说清**改了什么**，不要写"update""修改若干"。
- 多个独立改动分多次提交；版本号变更单独一次或在 `release:` 提交里。
- 涉及上限、协议、兼容性取舍的改动，在提交正文写**为什么**和**验证方式**。
- 提交目标分支见 §11.4：仓库只有 `master` 一条分支，改动一律推到这里。
- **提交即发版**：改完不要只提交不打 tag。默认收尾是 `./tools/release.sh` 一路跑到 CI 通过、Release 校验完成（§11.7）。停在「已提交未发版」等于任务没做完。

### 11.4 分支

仓库只有 `master` 一条分支，它同时是 GitHub 默认分支。日常改动（功能、修复、文案、文档）一律提交并推送到 `master`；不要新增第二条长期分支，也不要再引入 `main`。

发布在 `master` 当前提交上打 `v*` 标签，CI 在标签上构建（见 §11.7）。**提交完就打 tag 发版**，不要只推提交不打标签——停在「已提交未发版」等于任务没做完。

### 11.5 测试

仓库内**没有自动化测试**（`app/src/test` 不存在）。验证靠三条：

1. `./gradlew clean assembleDebug` 必须成功，无新增 warning 级别的资源/清单错误。
2. 改动涉及的功能在真机上手动过一遍，结论写进提交信息。真机确认不是发版的前置条件：修复、功能、版本更新在本地验证通过后直接发正式版；确实需要真机复核的（涉及硬件、系统版本差异、无法在本地复现的场景）在提交里写明待复核点，发版后进行。
3. 纯逻辑类优先在本地 JVM 桩工程里断言（`.test/`，不入库）：`SseRound`、`ToolExecutor`、`StreamRenderer`、`ChatHistory`、`MarkdownPipeline`、`FileKinds`、`ThemeText`、`TextKit`、`Endpoint`、`MessageSanitizer`、`VisionJudge`、`CrashKit` 都不依赖 Android 运行时，三个桩（`android.util.Log`、`Context`、`Bitmap`）就能跑。`ChatStreamRunner` 依赖 HTTP，不做单测，靠真机回归。

新增纯逻辑类时，尽量让它不碰 `Bitmap` / `Context`，这样才留得住可测性。

### 11.6 构建

```bash
export KEYSTORE_PASSWORD=<口令>
export KEY_ALIAS=mc
./gradlew clean assembleDebug
```

- **`clean` 不能省**：当前 AGP 的增量打包会在 APK 里留下数百 KB 空洞字节（内容一致，包体虚大）。三个 `build.*` 脚本已内置 `clean`。
- 签名口令只从环境变量或 `-PkeystorePassword` / `-PkeyAlias` 读，**不要写进 `build.gradle`**。
- debug 包与 release 包用同一签名（`app/keystore/mc.jks`），否则无法覆盖安装。
- `-PsensenovaKey=...` 把商汤 Key 编进 `BuildConfig`；不传则为空，由设备上手动填写。
- 产物按 ABI 分包：`app-arm64-v8a` / `app-armeabi-v7a` / `app-x86` / `app-x86_64` + `app-universal`。每个包只含对应 ABI 的一份 `libconscrypt_jni.so`。
- 日常本地验证只构建 debug（`./gradlew clean assembleDebug`）；`build.sh` / `build.ps1` 封装的是 `assembleRelease`（出正式包），`build.bat` 是 debug。发版正式包一律由 CI 在标签上构建。

#### 无 Gradle 时的本地构建

Gradle 不可用时用 `tools/build_debug.sh` 手工出包，参数由环境变量给定：

```bash
REPO_ROOT=<仓库根> ANDROID_HOME=<SDK> LIBS_DIR=<依赖目录> \
KEYSTORE_PASSWORD=<口令> KEY_ALIAS=mc ./tools/build_debug.sh
```

脚本固化了三条必须遵守的约束，改脚本时不要破坏：

- **`R.java` 必须由 `aapt2 link --java` 生成**。自己按递增计数器编号会让 ID 类型段错位（`color`=01、`id`=03、`layout`=04、`string`=06），包能编译、能安装，一启动就 `Resources$NotFoundException` 闪退，构建日志里看不出异常。校验用 `tools/dexcheck.py`，它读 dex 里的 R 常量与资源表逐条比对。
- **`versionCode` / `versionName` / `minSdk` / `targetSdk` 显式传给 `aapt2`**。Gradle 会自动注入，手工 link 不会；缺 `versionCode` 的包系统直接拒装。
- **`resources.arsc` 以 Stored 存入并 4 字节对齐**，其余条目正常 deflate。`targetSdk>=30` 时系统强制要求前者；全量不压缩会让包大一倍多。

`tools/regression_check.py <仓库根>` 做界面文案回归：资源可解析、重名、引用缺失、占位符与实参匹配、转义、字面百分号、菜单是否按文案判断、`Strings` 初始化顺序。参数必须是**仓库根**（脚本内部拼 `app/src/main/res`）；传错目录（如 `app/src/main`）时脚本会报路径错误并以非 0 退出，不再输出「问题总数: 0」。CI 在打 tag 构建前也会跑这一步（`.github/workflows/release.yml`）。

### 11.7 发布

**发版是任务收尾的默认动作**，不是需要额外批准的事。本地验证通过（`assembleDebug` 成功、`regression_check.py` 零问题）后直接发正式版，不要停在「改动已在本地，未提交未推送」等用户开口。

用 `tools/release.sh` 完成发版，不要手工拼接口调用：

```
RELEASE_TOKEN=xxx ./tools/release.sh -m "fix: 修复重连" -n "## v1.27.1\n\n### 修复\n- ..."
```

**待提交文件不用手写 `-f`。** 脚本默认收集 `git status` 里全部改动（含新增文件），并在提交前打印清单。`--only <路径>` 可把范围收窄到指定文件（可多次），`--no-auto-files` 退回「只提交版本号文件」的旧行为。

脚本按固定顺序做六件事，任一步失败即停，不会带着半成品发版：

1. 读远端 `master` 最新提交，作为提交基线。
2. `versionCode` +1、`versionName` 修订号 +1（`-v` 可指定，`--no-bump` 表示已手改）。
3. 写入 `.github/RELEASE_NOTES.md`，CI 用 `body_path` 把它当 Release 正文（写什么见下方「发布注记」）。整篇只保留本版说明，旧版条目留在各自的 Release 页面。
4. 本地构建 debug，读包内 `versionCode` / `versionName`，与仓库不一致就停。
5. 逐个文件提交到 `master`：远端已有的带 blob `sha` 走更新，远端没有的（新增文件）不带 `sha` 走新建；每个文件提交后立即回读比对。随后在最后一个提交上建 `vX.Y.Z` 标签。
6. 每 15 秒查一次 Actions 运行状态，`completed` 后取结论；再校验 Release 里 5 个 APK 与 `speedtest.txt` 齐全、正文是本版。

发完必须**另起 `git clone --depth=1 --branch vX.Y.Z` 回读核对关键文件**。脚本自身的成功输出不能证明代码真的进了远端——v1.28.2 就是 CI 绿灯、Release 校验通过、但代码改动一个都没发出去的空壳版，靠回读才发现。

标签的两条硬约束：

- 同名标签已存在时先 `DELETE /git/refs/tags/<tag>` 再 `POST /git/refs`；直接 `PATCH` 改指向不触发 CI。
- 刚推标签后的第一次查询可能返回空列表。等「有运行且 `status=completed`」才算结束，超过 6 分钟没结果就停下报状态，只看 `conclusion` 判断成败。

手工提交时的约束（脚本已内置，改脚本时不要破坏）：

- **多个文件必须逐个提交，每个都带该文件的 blob `sha` 和 Base64 内容。** `contents` 接口不认额外的多文件字段，会返回 200 但只写入主文件，改动静默丢失。
- **一次提交多个文件时用 Git Data API**：`blobs` → `tree`（`base_tree` 取远端最新树的 sha）→ `commit` → 更新 ref。跳过读远端这一步，会把别人刚推上去的提交覆盖掉。
- **`409 does not match` 是拿了提交 sha 而不是文件 blob sha**；`422 sha wasn't supplied` 是漏了 `sha`。

版本号规则：新功能递增次版本（1.15.x → 1.16.0），修复递增修订号（1.15.1 → 1.15.2）。`versionCode` 与版本号无关，只保证单调递增。

#### 发布注记

`.github/RELEASE_NOTES.md` 是 Release 正文，也是**唯一**给用户看的版本说明。

- **写用户视角。** 写用户能看到的改变与感受：哪个操作更顺、哪类问题不再出现、能用什么新能力。判据是「用户更新后能观察到这件事」。
- **不写实现手段。** 不出现类名、文件路径、参数名、依赖版本、内部开关、构建过程、测试口径、重构与清理说明。改成「打开更快」「同类问题不再出现」这类用户能验证的描述。
- **条目式，一句话一条。** 加粗短语开头点明主题，冒号后补一句说明；按「新功能 / 修复 / 体验」分组，没有内容的分组不写。
- **不夸大。** 不用「全新」「彻底」「完美」这类词；修了什么就写什么范围，没验证的部分不写。
- **没有用户可见改动就不编内容。** 只在「说明」里写一句本次更新内容，不拆同一条凑篇幅。

```markdown
## vX.Y.Z

### 新功能
- **主题预览**：点开即可看整页效果，切换浅色与深色不再等待。

### 修复
- **查看长文档时空白**：打开大文件先显示「正在准备内容」，内容出来后自动消失。

### 说明
- 升级覆盖安装不丢会话与设置。
```

### 11.8 环境准备与提交的 API 坑

在沙箱或新机器上干活时，下面几条都是踩过的坑。**照着做，不要自己另找绕法**；网络选路与 Git 优先见 §11.11，发版流程与标签见 §11.7。

**构建环境**

- 新的沙箱先跑 `./tools/setup_env.sh`（只检查）→ `--apply`（缺什么补什么）。已就绪的部分跳过，不会重复下载。下面的手工步骤是脚本失效时的兜底与原理说明，不是首选路径。
- `--apply --probe-nodes` 顺带把 `github.com`、`dl.google.com`、`repo.maven.apache.org` 探一遍并写 `/etc/hosts`：`github.com` 按 Git 的 `git-upload-pack` 端点判定（根路径返回 200 不代表能克隆），另两个按根路径判定。节点只在这一步探测，不写进任何文件。
- 沙箱默认没有 Android SDK。用 Google 官方 commandlinetools，装 `platform-tools`、`platforms;android-34`、`build-tools;34.0.0`，只装这三个，不要装模拟器和系统镜像。
- `--licenses` 与 `sdkmanager <包名>` **不读同一个地址**：前者走 Google 源，下载失败时也会打出「All SDK package licenses accepted」，其实一个许可文件都没写，随后 Gradle 报许可证未接受。
- 装包时用 `SDK_TEST_BASE_URL=https://mirrors.cloud.tencent.com/AndroidSDK/` 走镜像，许可在装包时一并写进 `licenses/`。
- JDK 要 17（AGP 8.2 不接受 20）。沙箱默认的 JDK 20 起 Gradle 直接报版本不支持，改用清华 Adoptium 镜像取 17。
- 沙箱自带的 `~/.gradle/init.gradle` **已损坏**（`mavelCentral()` 拼写错误，Gradle 一启动就报 `Unexpected input: '{'`）。那是共享文件，不要去改它；用独立的 `GRADLE_USER_HOME` 建一个干净的 Gradle 主目录。
- 脱离那份 init 后，插件仓库会解析失败（`Plugin com.android.application ... not found`）。用 `-I <自己的 init 脚本>` 在 `settingsEvaluated` 里 `clear()` 后重设 `pluginManagement` 与依赖仓库，再跑 Gradle。
- `--init-script /dev/null` 不可用（Gradle 认为它不是文件），而且全局 init 仍会加载，换空文件解决不了问题。
- 第一次构建要下载 Gradle 发行包和依赖，几分钟内没出 `BUILD SUCCESSFUL` 就去 `--info` 看是在下载还是卡住，不要反复重启构建。

**提交（走 API 时）**

- **更新已有文件必须同时带该文件的 blob `sha` 和 Base64 编码后的 `content`。** 拿提交 sha 会得到 `409 does not match`；漏了 `sha` 会得到 `422 sha wasn't supplied`；传明文会得到 `content is not valid Base64`。
- **`contents` 接口的 `files` 字段不存在。** 一次提交多个文件时，多出来的文件会被静默忽略，接口照常返回 `200`。要么逐个文件提交，要么用 Git Data API（`blobs` → `tree` + `base_tree` → `commit` → `PATCH refs/heads/master`）。
- 降到 API 后：读文件用 `GET /contents/<path>?ref=<分支>`，要全量文件列表用一次 `git/trees?recursive=1`，不要逐个猜路径。
- 提交脚本只能读**刚改过的那个工作副本**。同时存在多份拷贝时，先确认路径，再用「文件里是否包含本次要写入的关键字」做断言；否则会把上一版内容再推一遍，看起来成功，实际什么都没变。
- 每次提交后回读远端内容与本地比对。这一步花几秒，省掉的是「CI 跑完发现发的还是旧包」。
- 接口返回 `200` 不代表内容进去了。判断依据是回读结果，不是状态码。
- **新增文件不能按「更新已有文件」的方式提交。** `GET /contents/<path>` 对远端不存在的文件返回 `404`，拿不到 blob `sha`，带着空 `sha` 去 `PUT` 会得到 `422 sha wasn't supplied`。新增文件要**不带 `sha`** 直接 `PUT`（`content` + `message` + `branch`），接口返回 `201 Created`。`tools/release.sh` 已按「先探测 404 再决定带不带 `sha`」处理。
- **`404` 之外的非 2xx 不能当成「文件不存在」。** `401` / `403` 是凭据或权限问题，`5xx` 是服务端故障；把它们误判成「远端没有这个文件」再走不带 `sha` 的新建，会撞出更难懂的错。脚本只在 `404` 时走新建，其余状态码一律停下。

**发版脚本的三个历史缺口（已修，改脚本时不要改回去）**

| 缺口 | 后果 | 现在的做法 |
| --- | --- | --- |
| 默认只提交版本号文件，代码要靠手写 `-f` | 漏传 `-f` 就发出只有版本号与发布说明的空壳版（v1.28.2），CI 全绿、Release 校验通过、代码一个没进远端 | 默认自动收集 `git status` 全部改动，提交前打印清单；`--only` 可收窄范围，`--no-auto-files` 退回旧行为 |
| 一律按 `GET /contents` 取 blob `sha` | 新增文件必然 `404` 中断（v1.28.3 补发时踩到） | 探测到 `404` 走不带 `sha` 的新建；本地已删、远端仍在的走 `DELETE` |
| 调用 `./gradlew` 时不带 init 镜像脚本 | 绕开镜像，依赖解析直连 `dl.google.com` 失败，发版在构建这一步就断 | 自动探测 `/opt/tools/init-mirror.gradle`，或用 `GRADLE_INIT_SCRIPT` 指定；`GRADLE_USER_HOME/init.d` 下已有镜像脚本时不重复带 |

`GRADLE_OPTS` **不能**用来传 `-I`——那是 JVM 参数，Gradle 会报 `Unrecognized option: -I`。要么命令行带 `-I`，要么放进 `$GRADLE_USER_HOME/init.d/`（Gradle 会自动加载）。

**这些做法已经收进脚本**

| 环节 | 命令 | 覆盖的坑 |
| --- | --- | --- |
| 环境准备 | `./tools/setup_env.sh` 检查、`--apply` 补齐、`--apply --probe-nodes` 顺带探测依赖节点 | JDK 17、SDK 三个包、独立 Gradle 主目录、镜像 init 脚本；已有部分跳过 |
| 只提交代码 | `RELEASE_TOKEN=xxx ./tools/release.sh --no-build -m "..."` | 自动收集改动、读远端最新提交、带 blob sha 提交、新增文件走新建、逐个回读比对 |
| 构建 | `./gradlew -I /opt/tools/init-mirror.gradle clean assembleDebug` 或 `tools/build_debug.sh` | `clean` 不能省、debug 与 release 同签名、必须带脚本生成的 init |
| 发版 | `RELEASE_TOKEN=xxx ./tools/release.sh -m "..." -n "..."` | 版本号自增、Release 正文、tag 重建、等 CI、校验发布物 |

脚本覆盖不到的只剩网络重试，按 §11.11 照做。

### 11.9 文档维护

| 文档 | 面向谁 | 写什么 | 不写什么 |
|---|---|---|---|
| `README.md` | 使用者 | 能做什么、怎么装、怎么用、常见问题 | 实现细节、参数阈值、版本过程、开发备注 |
| `AGENTS.md` | 改代码的人 / 代理 | 架构、边界、约定、红线 | 面向用户的营销文案 |
| `.github/RELEASE_NOTES.md` | 升级用户 | 本版用户可见的变更（规则见 §11.7「发布注记」） | 内部实现细节、历史版本内容 |

规则：

- 行为变了就同步改文档，**同一个提交里改完**。文档滞后比没有文档更糟。
- 主文档只写**当前有效状态**，不写"以前是 X 现在是 Y"的演进过程。
- 新增或修改阈值时，同步 `Limits` 的注释与本文 §12 的对应条目。
- 类职责变化时更新 §6；新增"想改 X"的入口时更新 §10。
- 新增界面文案时的存放位置、命名与写法见 §11.10。

### 11.10 界面文案

**用户能看到、能听到的文字，一律写在资源文件里，代码与布局里不留中文字面量。** 包括 Toast、对话框标题与按钮、列表项、错误提示、空状态、占位符提示、无障碍描述。

存放位置：

| 文案来源 | 写到哪 | 引用方式 |
|---|---|---|
| 布局属性（`android:text` / `hint` / `contentDescription` / `title` / `summary` / `textOn` / `textOff`） | `values/strings_ui.xml` | `@string/xxx` |
| 布局 `android:tag` 里的长说明（点 ⓘ 弹出的解释） | `values/strings_ui.xml` | `@string/xxx` |
| Activity / 有 `Context` 的类 | `values/strings_ui.xml` | `getString(R.string.xxx)` |
| 工具类、管理器、适配器等没有 `Context` 的位置 | `values/strings_ui.xml` | `Strings.get(R.string.xxx)` |

命名：`<类名全小写>_<三位序号>`，例如 `settingsactivity_012`。布局迁移出来的条目沿用布局名前缀（`activity_settings_012`、`activity_settings_tag_001`）。编号不回收、不复用；新增条目顺延当前序列的末尾，**不要占用已存在的编号**（`modelconfigactivity_014` 是「 副本」，覆盖会让复制提供商显示成「默认」）。

写法要求：

- **格式化一律用位置参数** `%1$s` / `%1$d`，后续翻译才能调整语序。
- **一句话就是一条资源**。不要在代码里用 `"前缀" + 变量 + "后缀"` 拼句，也不要拆成多条资源相加——那会让翻译断句。用 `%1$s` 把变量嵌进去。
- 资源里的字面百分号写 `%%`（如 `%1$d%%` 显示成「50%」），参数照常替换；`aapt2` 只对未转义的裸 `%` 报错。`formatted="false"` 用于整条资源不做格式化（连 `%1$s` 也不再替换），**不要用它来绕 `%`**。
- 引号与反斜杠：资源里的 `"` 写 `\"`，换行写 `\n`。**多写一层反斜杠（`\\"`）会让引号在运行时丢失**，JSON 类字符串会坏掉；改完这类资源要在 `aapt2 dump resources` 里核对实际值。
- 同一句话在不同页面出现时，共用一个资源键（如「取消」），不要每个类各建一条。

#### 允许在代码里拼接的例外

判断标准只有一条：拼出来的是**一句话**还是**一个名称、标记、单位**。是话就进资源，是名称就不进。

下面这些**故意不写进资源文件**，允许在代码里用 `+` 拼接，不要"修正"成资源：

| 类别 | 说明 | 典型位置 |
|---|---|---|
| 发给模型的文本 | 工具的 `description` / 参数说明、工具返回给模型的字符串、系统提示词正文、能力探测话术、写入历史的截断标记 | `WebSearchTool`、`HttpRequestTool`、`TavilyTool`、`ToolCalls`、`CapabilityProbe`、`ThemePromptStore`、`ChatHistory`、`VisionJudge` |
| 名称与数据字段 | 显示名、标题后缀、文件名、路径、ABI、模型标签、版本号、时间戳、计数比例 | `StorageManager`、`MessageQueue`、`TitleGenerator` 的标题拼装、列表行的「名称 + 后缀」 |
| 协议与格式片段 | JSON 键与结构、HTTP 方法与状态、HTML 标签、CSS、URL、MIME、正则 | `TraceKit`、`MessageHtmlRenderer` 输出的 HTML 片段 |
| 单位与符号 | `%`、`ms`、`KB`、`°`、`×`、`sp`、`/`、`·` | 各处进度与尺寸显示 |
| 内部日志 | 开发者可见的日志、异常栈、崩溃上报 | `LogUtil`、`CrashCatcher` |

约束：

- 例外里的**中文句子本身**仍然要用户视角、不出现开发口吻；只是不迁进资源文件。
- 例外不允许反过来当借口：**能读成一句话的，就不能拼**。`"已删除 " + n + " 个提供商"` 这种必须合成 `已删除 %1$d 个提供商`。
- 新增一处拼接时，在同一次提交里写清它属于上表哪一类；判断不了就说明原因并告知维护者，不擅自归类。
- 用户可见的**句子**一旦从例外里漏出来（例如错误提示实际会显示在界面上），按界面文案处理，进资源文件。
- **单位、HTML 片段不能当借口延续拼句**。`"已用 " + size`、`标题 + " · 深色"`、`"搜索" + query + "（" + n + " 条）"` 都是在拼一句话，必须合成 `已用 %1$s`、`%1$s · 深色`、`搜索：%1$s（%2$d 条）`。例外指的是「这段内容本身不是话」，不是「这句话里有单位」。
- 当前实测保留 456 处运行时中文字面量。`tools/regression_check.py` 第 6 项只打印这个总数、不逐条列出，超出现有数字就说明新增了拼接，自行定位后归类或改成资源。

不能资源化的四类，**保持字面量并在注释里写明原因**：

| 类型 | 例 |
|---|---|
| 解析历史数据的格式标记 | `AttachmentText.TAG_OPEN`、`ConversationManager.LEGACY_SOURCES_HEADER` |
| 判断分支用的固定值 | `"system".equals(id)`、`case "actheme"` |
| 提示词正文、工具描述与工具返回给模型的文本 | `ThemePromptStore`、`WebSearchTool`、`TavilyTool`、`HttpRequestTool`、`CapabilityProbe.VISION_ASK` |
| 判定与匹配用的字面量 | `VisionJudge.ANSWER_A_CN`「九十三」、`VisionJudge.NO_IMAGE_WORDS`「看不到 / 无法识别图片」、各种 `equals` 与 `indexOf` 的比对值 |

**改文案时不要动判断逻辑。** 菜单分支、`switch` 判断、`equals` 比较如果依赖显示文字，改文案就会让功能静默失效（附件长按「用其他应用打开」曾因此点不动）。列表回调改用位置下标判断，判断用的固定值放进常量并与显示文案分离。

判定与解析用的字面量比显示文案更危险：改的是「文案」，坏的是功能，而且不报错。已经踩过两次 —— `AttachmentText.TAG_NAME_END` 是历史附件格式的解析标记，被当成界面文案迁进资源后值变成别的字符串，1.8.2 及以前的老会话附件全部迁移失败；`VisionJudge` 的答案字面量同样不适合放资源，将来加多语言时翻译一次判定就废。这类值一律留在代码里并写明原因。

消息区渲染脚本（`RendererAssets.JS`）里的按钮文字用 `@@L_XXX@@` 占位，由 `RendererAssets.localize()` 在生成页面时替换成 `renderer_0xx` 资源；新增脚本文案时照此加占位符 + 资源 + 映射，不要直接写中文。

### 11.11 协作与网络规则

**取代码、推提交优先走 Git，Git 不通才降级 API。** 沙箱里怎么取节点、怎么写 `/etc/hosts`、`github.com` 与 `api.github.com` 为何要分开解析，这些细节由项目规则下发，本节只定仓库侧的口径。

**三条原则：**

- 取代码与提交一律先走 Git；Git 同一操作重试 2 次仍失败才降级 API，不因一次超时就换路。
- 降级顺序固定为 `blobs` → `trees`（带 `base_tree`）→ `commits` → `PATCH refs/heads/master`；字段与状态码坑见 §11.8。
- 不把节点 IP 写进文档、脚本、提交信息；节点会变，写死的值过期后照抄只会更慢。

**取代码规则：**

- 克隆用 `git clone --depth=1 --branch master https://github.com/zip8919/AiChat.git`。
- 查标签用 `git ls-remote --tags https://github.com/zip8919/AiChat.git`。
- 要全量文件清单用 `git ls-tree -r --name-only HEAD`，不逐个试探路径。
- 远端已前进时先 `git fetch` 再决定合并或变基，不带旧基线提交。

**提交规则：**

- 提交用 `git add` 加 `git commit -F <说明文件>`，说明写清改动、验证结论、版本号。
- 推送用 `git push https://x-access-token:<PAT>@github.com/zip8919/AiChat.git HEAD:refs/heads/master`，PAT 按 §13 取，不写进仓库与提交信息。
- 非快进时先 `git fetch` 再 `git rebase`，禁止对 `master` 用 `--force`。
- 本地历史带 merge 节点时先 `git reset --mixed <远端提交>` 收成单一提交，再推送。
- 提交后回读核对：`git ls-remote` 比提交 sha，或另起 `clone --depth=1` 比关键文件内容。

**降级与异常：**

- 批量建 blob 时写本地缓存，重跑按内容哈希复用，不重复创建已成功的对象。
- `fetch` / `push` 报 `502` 先加 `-c http.version=HTTP/1.1` 重试一次：多数是这个节点的 HTTP/2 POST 被中间设备掐断，`curl` 和 `git ls-remote` 都正常，只有推送失败；仍失败再换节点。
- 返回 `401` 或 `403` 立即停下报凭据问题，不重试。
- 返回 `5xx` 或超时按 2、4、8、16、30 秒退避，累计 2 分钟无进展就停。
- 链路不稳时单请求超时降到 12 秒并并发多路，不用 90 秒长等。
- 一条命令连续失败 3 次即停，换路径或换工具，不原样重复。
- 多步骤操作写成脚本文件执行，不在命令行拼接长参数。

### 11.12 失败可见与根因修复

**失败不能静默当成成功。** 吞异常、返回空集合/默认值、跳过分支，这三类处理如果用户能感知到结果变化（预设消失、配置回到默认、主题没生效、标题没生成），只写 `LogUtil` 不算处理完：

- 必须同时给用户可见的说明（Toast、错误卡、空状态文案，按 §11.10 进资源）或写进诊断记录与崩溃上报。
- 已知且用户无感知、确实可以静默降级的场景，在 `catch` 上方注释写明「为什么可以吞、用户看到的是什么」，否则按未处理算。
- 读配置类文件（`ConfigManager`、`PresetStore` 一类）读取或解析失败时**只能内存回退，不得写回覆盖原文件**；恢复默认只能由用户主动点按钮触发。

**修一个规则要改齐所有路径。** 「空白算不算已设置」「没存过取默认还是空」这类规则一旦改动，先 grep 所有同类判断（`trim().length()`、`getString(key, default)`、`contains(key)`、`TextUtils.isEmpty`），把写入、读取、展示、迁移四条链路一次改齐，并在提交说明里列出覆盖位置。只改提示语不改逻辑、只改运行期不改迁移分支，都算未修复。

**不按名字、地址、版本号枚举硬编码能力。** 模型能力（图片输入、思考字段、关闭方式）只能来自用户配置或 `CapabilityProbe` 探测；确需按模型家族归类的，只在 `ReasoningProfiles` / `ThinkingOff` / `ConfigManager.isVisionDefaultName` 这样的单一表里改，调用方不得再写一份 `if (name.contains("..."))`。中转地址是否支持某能力，判断收在 `Endpoint` / `ChatTransport` 内部，不在每个请求点重写。`Build.VERSION.SDK_INT` 分支只允许出现在兼容封装里，业务代码不再新增（WebView 相关已收进 `CompatKit`，其余按 §12 收敛）。

**校验要断言行为，不许断言日志。** 离线校验与回归脚本不能用「日志/输出字符串 `contains` 某段文字」当唯一断言，要断言对象字段、返回值或结构化结果；日志只作辅证。脚本扫到 0 个目标文件（0 个类、0 个资源、0 个 Java 文件）必须以非 0 退出并打印用法，不能输出「问题总数: 0」。任何脚本打印「0 问题」前先确认确实扫到了文件。

**构建绿灯不等于验证通过。** `assembleRelease` 只证明能编译。改动纯逻辑类（§11.5 第 3 条列出的那些）时，在 `.test/` 桩工程里跑断言，提交正文写清跑了什么、结果如何；没有断言就写「未验证」，不得用「已通过构建」代替。

**文档里的数字要实查。** 类数、Activity 数、布局数、日志处数这类统计随代码变动同步更新，写进本文前用命令实查，不沿用旧值。

## 12. 兼容性红线

**目标运行时是 API 19，不是 API 34。** `compileSdk 34` 只决定能调哪些编译期 API，运行期一切以 4.4.2 为准。

| 红线 | 说明 |
|---|---|
| framework API | 只能用 API 18 及以下存在的 API。更高版本 API 必须 `Build.VERSION.SDK_INT` 判断（现有 22 处，WebView 相关见 `CompatKit`），不要用 `@RequiresApi` |
| 第三方库 | 不引入 AndroidX、Kotlin、Compose、Retrofit/OkHttp、Glide、Gson；新库普遍要求 API 21+ |
| 布局 | 不用 `ConstraintLayout`、`RecyclerView`、`SwipeRefreshLayout`、`ViewPager`（都在 support/AndroidX 里）；用 `LinearLayout` / `RelativeLayout` / `FrameLayout` + `ListView` 复用。需要翻页见 `PickPager`（`HorizontalScrollView` 自己吸附） |
| 矢量图 | 不用 `VectorDrawable`（minSdk 18 无支持库）。图标用多密度 PNG，或代码自绘（`FileIcons`） |
| WebView | API 19 上是 Chromium 30：**没有 CSS 变量、没有 ES6、没有 fetch/Promise、没有 flex gap**。页面脚本按 ES5 写，颜色靠字符串拼进 CSS（`ThemeCssBuilder` 就是为此存在） |
| 权限 | 无运行时权限，全部安装时授予；不要调用 `requestPermissions` |
| APK 安装 | API 19 的 `PackageInstallerActivity` 只声明 `file` scheme，必须用 `file://`；API 24+ 才走 `FilePathProvider` 的 `content://` + 临时授权。更新页的「安装」用安装包类型，「打开」用普通文件类型（`application/octet-stream`，`FilePathProvider.plainUriFor`）+ 打开方式列表，两者共用同一套 URI 兼容与 4.4 拷贝准备 |
| 图片解码 | 必须采样：先读 bounds，再按 `inSampleSize` + `RGB_565` 解码。整图 decode 一张 4000×3000 就会 OOM |
| 内存 | 附件单文件 10 MB、合计 20M 字符（约 40 MB 堆）；代码高亮超 120K 字符关闭、超 400K 只显示前段；`.md` 预览 64K 截断。这些不是产品限制，是防 OOM 与 ANR 的线 |
| 列表 | 一律 `ListView` + ViewHolder 复用；长列表分批渲染（首屏 40 条，上滑每次追加 30 条）。列表数据换掉时，适配器必须自己兜住越界行号：4.4 会在清空数据后仍按旧行号要视图 |
| 主线程 | 扫描、解码、JSON 解析、渲染一律后台线程；`onResume` 不无条件遍历 View 树（用 `AppearanceManager.revision` 门控） |
| HTTP | `HttpURLConnection`；连接超时 30s、读超时 120s。读超时**不能设 0**：设 0 后「服务端卡死」与「正在思考」无法区分，NAT 静默断连会让界面永久停在处理中，只能手动打断；120s 内任何字节（含 keep-alive）都会重置计时，正常思考不会误伤 |
| 时间 / 格式化 | 不用 `java.time`（API 26+）；用 `SimpleDateFormat` / `Calendar`，并注意线程安全 |
| JSON 解析 | 安卓自带的 org.json 里 `optString(name, "")` 遇到显式 `null` 返回字面量 `"null"`，不是空串。可空字段一律先 `isNull` 判断（或走 `SseRound.textOf`）；DeepSeek 每个流式分片都带 `"reasoning_content": null`，漏判会把 `null` 拼进思考块、抓包和下一轮回传 |

## 13. 安全与凭据

**凭据值一律不在仓库里。** 需要 GitHub PAT、签名口令、Resend Key 时按这个顺序取：

1. 上下文里的项目规则（在的话）。
2. 沙箱内的 `/opt/tools/creds.env`（`chmod 600`，只存本次临时值，不属于任何仓库）。
3. 都没有 → **停下来向用户索取**，不要带空 token、不要猜、不要换着接口反复试。

上下文被压缩后项目规则可能不再出现在提示里，这时读 `creds.env` 就能继续；不要因为「不知道 PAT」而反复试提交或试推标签，那是整条链路里最慢、最容易留下半成品的方式。

| 项 | 现状 | 约束 |
|---|---|---|
| 商汤 Key | `-PsensenovaKey` 编进 `BuildConfig.SENSENOVA_KEY` | 一旦打包就能被反编译提取；**只通过构建参数 / CI Secrets 注入，不写进仓库源码** |
| Tavily Key | 只存设备本机设置，不进包 | 代码里不得出现默认 Key |
| 签名库 | `app/keystore/mc.jks` 在仓库内，口令走环境变量 | 已知风险：拿到仓库即可签发同签名包。**不要新增任何形式的明文口令** |
| TLS | `TlsCompat` 信任所有证书且主机名校验恒 `true` | 已知风险（中间人）。改动网络层时不要把这个行为扩散到别的 `SSLSocketFactory` |
| 内网访问 | `NetSecurity` 默认严格：拒绝环回 / 私有网段 / 链路本地 / 唯一本地 | 只有用户显式开启并二次确认才放开 |
| `http_request` | 默认关闭；三道边界：禁内网、禁跟 3xx、响应截断 32 KB（取 `Limits.toolMaxBytes`，默认 32 KB） | 不要把默认值改成开启 |
| 日志 | `LogUtil` 无脱敏 | 新增日志**不得**包含 Key、`Authorization` 头、完整请求体 |
| 反馈附件 | 配置文件上传前由 `FeedbackFileSource` 生成打码副本（首 5 后 3），原文件不改 | 新增附件分类时先判断是否含密钥；不要把原文件直接交给反馈上传 |

`targetSdk 18` 下 `file://` 外发不触发 `FileUriExposedException`，但这不构成把私有目录暴露出去的理由：对外分享一律走 `FilePathProvider`。

## 14. 调试

### 14.1 日志

```bash
adb logcat -s "AiChat/*"
```

`LogUtil` 会给每条日志加 `AiChat/<调用类>` 前缀。设置页的「调试日志」开关控制 `v` / `d` 级别是否输出，`w` / `e` 始终输出。

### 14.2 崩溃

未捕获异常由 `CrashCatcher` 追加到 `Android/data/xyz.zip8919.app.aichat/files/crash.log`（含 `Caused by` 链、机型、系统版本、ABI）。用户不连 adb 也能用文件管理器取出。

闪退记录页（`CrashActivity`）把这件事做完整：

- **什么时候出现**：崩溃时进程已经死了，弹不出任何界面。`CrashCatcher` 只能写一个「崩过」的标记（`CrashStore.markCrash`，同步 `commit`），下次启动时 `MainActivity` 看到这个标记就把用户引到闪退记录页。用户在「关于 → 闪退记录」也能随时手动进。
- **界面要显示什么**：崩溃位置（`类名.方法(文件:行号)`）是主角，异常类型与时间、机型次之，完整堆栈按需才看。位置由 `CrashKit` 解析：从最深的根因往回找，第一个属于 `xyz.zip8919.app.aichat.` 的帧；整条链都没有应用帧才退回最深层的首帧。
- **一键上传**：`CrashApi` 打到反馈中心的公开接口 `/api/crash`，不在 APK 里放 API key，靠服务端按 IP 限流。崩溃是机器自动重试的，服务端给它单独的额度桶，不与人写的反馈混算。
- **同一份日志不重复上传**：两端各有一道。APP 端用 `CrashKit.fingerprint`（崩溃时刻 + 版本 + 机型 + 系统 + 线程 + 异常 + 位置 + 堆栈）算出指纹，`CrashStore` 把已上传的指纹记在偏好设置里，再进来时那些行标成「已上传」、不再重发；服务端也按同一套算法算指纹存进 `crash_logs.fingerprint` 并加唯一索引，清过应用数据、重装后重传同样挡得住。**两端的字段裁剪规则与拼接顺序必须一致**（`CrashKit` 的 `MAX_*` 与 `crashlogs.js` 的 `FIELD_MAX`），改一边就要同步改另一边，`test/crashlogs.test.mjs` 里有断言钉住具体指纹值。老版本客户端不带崩溃时刻，这类记录不参与去重——那种情况下同一处崩溃在不同时刻堆栈完全一样，去了重会把真实的崩溃合并掉。
- **导出成文件**：`StorageManager.saveExport` 写到导出目录，再走系统分享，用户自己拿去发。日志文件本身不删，用户回访时还在。

### 14.3 请求诊断记录

偶发问题（发出去没反应、没报错、也没超时）事后靠日志文件很难还原：日志里看不到请求体，
也不知道服务端到底回了什么。`RequestDiag` 把每次请求单独落一份到 `files/request_logs/`，
只保留最近 3 次（`index.json` 记索引，`<id>.log` 是正文）。

- 开关：设置 → 调试与性能 → 「记录最近 3 次请求」，键 `diagnostic_log_enabled`，改完立即生效。
- 记录粒度：一次请求（含工具轮次）一份。`Recorder` 由 `MainActivity` 在构造 `StreamJob` 时传入，
  中途改开关不影响正在跑的这次。
- 内容：提供商 / 端点 / 模型、思考档位（请求值与落档后实际值）、模型能力（视觉 / 工具 / 流式）、
  完整请求体、SSE 事件与响应体片段、连接与首字节耗时、每次降级（去 tools / 去思考参数 /
  去 stream_options）与重试的原因、429 等待、停滞判定、最终 `outcomeCode` 与 HTTP 状态码。
- 上限：请求体 256 KB、响应体 16 KB、单行 2 KB、事件 400 条。超出截断并标注。
- 鉴权头经 `maskAuth` 遮蔽，只留前 6 后 4 位。
- 导出：设置页「导出请求记录」把 3 次合并成一个文本文件，走 `StorageManager.saveExport` 写入导出目录。

排查顺序：先看 `outcomeCode`（`success` / `connect-failed` / `stall` / `empty-with-tools` / `aborted` …），
再看 `connect` 与 `first-byte` 两处耗时，最后看 `degrade` / `retry` 事件和响应体片段。

「服务端回了、屏幕空白」这类看 `renderTrace` 一行：`round-shape` 说明每轮收到了多少正文，
`never-land` 表示正文到达却一帧都没交给页面（断在渲染或页面层，见 §8.1）。

### 14.4 一次请求的形状

```
>>> request START: gen=3 ... webSearch=true backend=tavily
HTTP 200 in 812 ms (round=0)
HTTP 200 in 1204 ms (round=1)      ← 工具轮次
rounds done: sources=5 apiText=842 toolHistory=4
<<< request end: elapsed=2431 ms, chunks=67, failed=false
```

失败时最后一行是 `failed=true`，往前找 `request failed: HTTP xxx` 或 `streaming request exception`。错误卡片里的细节与 `ErrorReport` 一致。

### 14.5 调试模式（悬浮球 + 抓包记录）

「调试模式」把 HTTP 请求做成一份可翻的列表，供查看与导出。

- **开关**：设置 → 调试与性能 → 「调试模式」，键 `debug_mode_enabled`（`aichat_settings`）。打开时挂悬浮球；
  没给悬浮窗权限（API 23+ 的「显示在其他应用上层」）就提示并跳系统设置，开关拨回。
- **悬浮球**：`DebugFloat` 用 `WindowManager` 挂 `TYPE_PHONE`（API 26+ 用 `TYPE_APPLICATION_OVERLAY`）窗口。
  按下超过系统 slop 算拖动，否则算点击 → 打开 `DebugCaptureActivity`。冷启时 `AcApp` 按开关恢复。
- **抓包记录**：`DebugCapture` 落盘到 `files/debug_capture/`（`index.json` + `<id>.json`），最多 `KEEP=60` 条，
  新在前。每条含时间、方法、URL、状态码、耗时、请求头/体、响应头/体、错误。
  `Authorization` / `api-key` / `cookie` 等头与 URL 里的 `key`/`token` 参数脱敏（只留长度）。
- **在途记录**：请求一发出就用 `DebugCapture.activeAdd` 登记到内存（不落盘，最多 `MAX_ACTIVE=30` 条），
  列表里排最上面显示「进行中」，耗时每拍实时算；`Recorder` 每次改字段都换一份快照
  （`copy()`）再 `updateActive`，列表线程读到的永远是自洽版本。请求结束 `finish()` 落盘并
  `activeRemove`，列表自动切成带状态码的那条。进程被杀时内存清空，不留假「进行中」。
  注意：在途条目只有 `DebugNet.start` 建的才有（由 `Recorder` 维护）；`DebugNet.record` 这类
  一次性写入的老入口已删除，别再新增。
- **埋点**：`DebugNet` 统一入口。调用点用 `DebugNet.track(method, url)` 建句柄，发请求前
  `startTrack(cap, reqHdrs)` 建在途记录并 `request(headers, body)`，拿到状态码后 `status(code, headers)`，
  读完 `response(body)` 再 `finish()`；`finally` 里 `endTrack(cap, ...)` 兜底（没完成就记「请求已中断」并落盘），
  保证在途列表不残留。对话请求在 `ChatStreamRunner`（每轮一条，重试各记一条，含流式正文拼装与
  `progress(chars)` 实时字数），其余调用点在 `HttpRequestTool` / `TavilyTool` / `WebSearchTool` /
  `ApiClient` / `ProviderTester` / `FeedbackApi` / `CrashApi`。开关关着时 `start()` 返回 null。
- **界面**：列表项一行是「方法 + 状态徽章 + 时间」，下面两行是 URL 与耗时/大小；点一条看详情（可复制）。
  列表每秒轮询 `DebugCapture.changeSeq()`，变了或有在途条目就后台重读，当前页在 `onPause` 停轮询；
  在途条目的详情弹窗随列表刷新同步更新文字。底部「导出文件」「清空记录」。导出只导已完成的记录
  （只有在途时提示稍后再导），走 `StorageManager.saveExport` + `FileActions.share`，文件名 `capture-MMdd-HHmmss.txt`。
- **不变量**：记录绝不抛异常、不阻塞；正文各自有长度上限（请求 64 KB、响应 128 KB 字符），超出标注原始长度。
