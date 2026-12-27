package xyz.zip8919.app.aichat;

import android.content.Context;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 消息卡片渲染：把一条 {@link Message} 变成聊天页里的一段 HTML。
 *
 * <p>职责边界：本类只管「消息结构」——思考块、工具卡片、来源列表、错误卡片，
 * 以及整页骨架的组装。Markdown 解析在 {@link MarkdownPipeline}，公式在
 * {@link MathRenderer}，CSS/JS 在 {@link RendererAssets}。
 *
 * <p>渲染缓存（{@link #renderCache}）按消息正文做 key：切设置、从别的页面返回都会
 * 重刷整页，正文没变的直接命中缓存，不必重跑一遍 markdown 流水线。
 */
public class MessageHtmlRenderer {
    private static final String TAG = "HtmlRenderer";

    /**
     * 消息菜单按钮里的三个点。用 CSS 画而不是写 U+22EF「⋯」：4.3/4.4 的系统字体没有
     * 该字形，实测会落到缺字方框，用户认不出这是按钮。样式见 RendererAssets 的 .mdot。
     * 修改时两边必须同步（appendAiDiv 里是字符串拼接，没法直接引用本常量）。
     */
    static final String MENU_DOTS =
            "<span class=\"mdot\"></span><span class=\"mdot\"></span><span class=\"mdot\"></span>";

    // Per-message HTML render cache: bounded LRU, evicted by entry count and bytes.
    // Streaming throttling produces a new key every tick with near-full text, so
    // oversized renders (e.g. base64 math images) are not cached — otherwise up
    // to 24 near-identical full-message copies stay in memory for good.
    private static final int RENDER_CACHE_MAX_HTML = 256 * 1024;
    /**
     * 条目上限必须大于「一屏条数」（{@code MainActivity.INITIAL_VISIBLE_MESSAGES} = 40）。
     *
     * <p>原来 24 < 40：任何一次整页重建（切会话、切主题、从设置页返回）都必然
     * 前 16 条 miss，命中率被硬压到 60% 且长期稳定在这个值。那 16 条一字未改，
     * 却要重新跑 markdown + 代码高亮 + 公式，200ms~1.5s 的白屏时间就出在这里。
     * 真正的内存闸门是下面 2MB 的字节上限，条目数放宽到 48（40 + 8 缓冲）不影响它。
     */
    private static final int RENDER_CACHE_MAX_ENTRIES = 48;
    private static final int RENDER_CACHE_MAX_BYTES = 2 * 1024 * 1024;
    // accessOrder=true → entrySet() 按 LRU 顺序迭代（最久未用在前）；
    // contentToHtml 在 put 之前从前端手动淘汰。
    private static final Map<String, String> renderCache =
            Collections.synchronizedMap(new LinkedHashMap<String, String>(32, 0.75f, true));

    /**
     * 缓存生成时的颜色签名。
     *
     * <p>原来靠外部（MainActivity 的 ChangeListener）在切色时显式调用
     * {@link #clearRenderCache()}，而那是个<b>匿名监听器</b>，只被 AppearanceManager
     * 的弱引用列表持有 —— 一旦 GC 回收，切色就不再触发清理，缓存里的旧 HTML
     * （含旧颜色的公式 base64）会一直命中，表现为「公式要重启 App 才变色」。
     *
     * <p>现在把签名放进缓存自身：每次取用前比对，不一致就整体作废。这样无论
     * 谁触发的、有没有触发清理，都不可能读到上一个主题的渲染结果。
     */
    private static volatile String renderCacheSig = "";

    /**
     * 若颜色签名已变，清空 HTML 缓存与公式位图缓存。
     *
     * <p>所有读取缓存的入口都必须先调它。开销是 5 次 getEffectiveColor，
     * 相对整页渲染可以忽略。
     */
    private static void ensureCacheSig(Context ctx) {
        String sig;
        try {
            // 必须带 Context：无参 getInstance() 在 StorageManager 未初始化时会用错 basePath
            // 建出单例，之后整进程的外观读的都是那个错路径。
            sig = AppearanceManager.getInstance(ctx).colorSignature();
        } catch (Throwable t) {
            // 外观未初始化（极早期调用）：不清缓存，按原样继续
            return;
        }
        if (sig.equals(renderCacheSig)) return;
        synchronized (renderCache) {
            // 进锁再判一次：两个渲染线程可能同时发现签名变化
            if (sig.equals(renderCacheSig)) return;
            renderCache.clear();
            renderCacheSig = sig;
        }
        MathRenderer.clearCache();
        LogUtil.d(TAG, "render cache invalidated by color signature: %s", sig);
    }

    /**
     * 清空 HTML 缓存。
     *
     * <p>缓存 key 只有消息正文，不含外观。公式是预渲染 PNG（字色在出图时就画死了），
     * 切深浅色后如果命中旧缓存，页面上仍是旧颜色的公式图 —— 表现就是
     * 「公式颜色不立即变化，要切换会话重进才会变」。切色时先清缓存再重灌整页。
     */
    public static void clearRenderCache() {
        synchronized (renderCache) {
            renderCache.clear();
        }
        // 公式位图缓存一并清：它虽然按字色分 key，但旧图在 2 MB 上限里白占地方，
        // 而且一旦有人改了 key 的维度却忘了这里，就会复现「公式不换色」。
        MathRenderer.clearCache();
    }

    public static String buildConversationHtml(List<Message> messages, int from, Context ctx) {
        return buildConversationHtml(messages, from, ctx, 0);
    }

    public static String buildConversationHtml(List<Message> messages, int from, Context ctx,
            int pageVersion) {
        return buildConversationHtml(messages, from, ctx, pageVersion, 0);
    }

    /**
     * @param msgListId 这一版页面画的是哪个消息列表，与 pageVersion 一起写进页面：
     *                  前者让宿主的追加脚本认得「自己人」，后者用来确认这一版已上屏。
     */
    public static String buildConversationHtml(List<Message> messages, int from, Context ctx,
            int pageVersion, int msgListId) {
        return buildConversationHtml(messages, from, ctx, pageVersion, msgListId, false);
    }

    /**
     * @param readOnly 只读视图（别的页面里看某条历史）：页面脚本换成不带交互的那一套，
     *                 见 {@link MarkdownPipeline#buildPage(String, int, int, int, boolean)}
     */
    public static String buildConversationHtml(List<Message> messages, int from, Context ctx,
            int pageVersion, int msgListId, boolean readOnly) {
        long startTs = System.currentTimeMillis();
        ensureCacheSig(ctx);
        int total = messages == null ? 0 : messages.size();
        int start = Math.max(0, Math.min(from, total));
        LogUtil.d(TAG, "buildConversationHtml: %d messages, render from %d (cache=%d)",
                total, start, MathRenderer.cacheSize());

        StringBuilder body = new StringBuilder();
        // 只渲染 [start, total)，且按下标跳过而不是先 subList 复制：
        // 复制发生在渲染线程，「复制完 → 开始渲染」之间用户在 UI 线程新加的消息
        // 就落不进这一版页面（发完消息气泡不出现的一个来源）。索引口径也不能错——
        // 若把整个列表传进去、却按 start 标 data-idx，长会话（>40 条）里所有消息
        // 索引会整体偏移，长按菜单、复制、修改、删除、重试全部命中错的那一条。
        body.append(renderMessagesHtml(messages, start, start, ctx));
        // 空对话：屏幕中央放一条随机欢迎语。
        // 同时满足「一条消息都没有」和「没有更早的历史」两个条件——
        // 上滑加载的分页页面上 total 也可能为 0，那种情况不该再画一次欢迎语。
        if (total == 0 && start == 0) {
            body.append(WelcomePhrases.buildHtml());
        }
        String page = MarkdownPipeline.buildPage(body.toString(), start, pageVersion, msgListId,
                readOnly);
        LogUtil.d(TAG, "buildConversationHtml done: rendered=%d, body=%d chars, page=%d chars in %d ms",
                total - start, body.length(), page.length(), System.currentTimeMillis() - startTs);
        return page;
    }

    /**
     * 渲染一批消息为 HTML 片段（不带 html/head 外壳），data-idx 使用绝对索引，
     * 保证与 messages 下标一致——消息菜单、删除、重定位都依赖这个索引。
     *
     * @param startIndex 第一条消息在整个会话里的绝对下标
     */
    public static String renderMessagesHtml(List<Message> messages, int startIndex, Context ctx) {
        return renderMessagesHtml(messages, 0, startIndex, ctx);
    }

    /**
     * 从 {@code messages} 的第 {@code from} 条开始渲染（性能路径）。
     *
     * <p>整页重建只需要最近一屏，早期实现为此先用 {@code subList} 复制一段再渲染，
     * 而复制会与「渲染期间用户又发了一条」竞态：复制到的是旧片段，渲染出来的
     * 页面就少了最后一条。改成按下标跳过，渲染期间列表怎么变都不影响已渲染的内容，
     * 是否过期由调用方按代数判断。
     *
     * @param from       从 {@code messages} 的第几条开始（含）
     * @param startIndex 这批消息在整个会话里的绝对下标
     */
    public static String renderMessagesHtml(List<Message> messages, int from, int startIndex,
            Context ctx) {
        if (messages == null) return "";
        int begin = Math.max(0, Math.min(from, messages.size()));
        StringBuilder sb = new StringBuilder();
        for (int i = begin; i < messages.size(); i++) {
            sb.append(renderMessageDiv(messages.get(i), startIndex + i - begin, ctx));
        }
        return sb.toString();
    }

    public static String renderMessageDiv(Message msg, int index, Context ctx) {
        String idx = String.valueOf(index);
        if (msg == null) {
            LogUtil.w(TAG, "renderMessageDiv: null message at index=%d", index);
            return "";
        }
        LogUtil.v(TAG, "renderMessageDiv: idx=%d role=%s len=%d", index,
                msg.role, msg.content == null ? 0 : msg.content.length());
        // 渲染缓存只按正文做 key，而一张卡片的内容不止正文：同一句「你好」先正常回复、
        // 再点停止（interrupted 标记）、或先失败再成功，正文一字不差，缓存就会把
        // 「已停止 / 已失败」的旧卡片原样吐回来。逐帧流式时更明显——最后一帧与已入库的
        // 定稿正文相同，于是整页重建后气泡停在半截上（见 cacheValid）。
        touchCache(msg, index);
        // 下面 contentToHtml 写缓存时要记位置，而它的签名里没有下标
        cacheIdxLocal.set(Integer.valueOf(index));
        try {
            return renderMessageDivBody(msg, index, idx, ctx);
        } finally {
            cacheIdxLocal.remove();
        }
    }

    private static String renderMessageDivBody(Message msg, int index, String idx, Context ctx) {
        if (msg.isUser()) {
            StringBuilder sb = new StringBuilder();
            sb.append("<div class=\"msg user").append(msg.sendFailed ? " failed" : "")
              .append("\" data-idx=\"").append(idx).append("\">");
            // 只发附件、不写字时没有气泡：空气泡会在附件卡片上方留一块蓝色空块
            String text = msg.content == null ? "" : msg.content;
            if (text.length() > 0) {
                sb.append("<div class=\"bubble\">").append(esc(text)).append("</div>");
            }
            sb.append(renderAttachmentCards(msg.attachments));
            // 失败卡片：摘要 + 查看详情 + 重试，紧跟在气泡下方
            if (msg.sendFailed) sb.append(renderErrorCard(msg));
            sb.append(renderMeta(msg));
            // 菜单按钮不带下标：删除一条消息后 reindexFrom 只改 data-idx，烤在
            // onclick 里的旧下标会让按钮指向别的消息、或者越界后什么都不弹。
            sb.append("<div class=\"user-menu-wrap\"><button class=\"msg-menu-btn\" onclick=\"if(window.__msgMenu)window.__msgMenu(this);event.stopPropagation();return false;\">")
              .append(MENU_DOTS)
              .append("</button></div></div>\n");
            return sb.toString();
        }
        String html = contentToHtml(msg.content, ctx);
        return "<div class=\"msg ai\" data-idx=\"" + idx + "\">" +
               "<div class=\"content\">" + html + "</div>" +
               // 来源区在 .content 之外，独立折叠；不参与正文，也不进入请求体
               "<div class=\"sources\">" + renderSourcesInner(msg.sources) + "</div>" +
               // 工具轮次中途失败：保留已展示的思考/工具卡片，卡片提供「从出错处重试」
               (msg.sendFailed ? renderAssistantErrorCard(msg) : "") +
               renderMeta(msg) +
               "<div class=\"ai-menu-wrap\"><button class=\"msg-menu-btn\" onclick=\"if(window.__msgMenu)window.__msgMenu(this);event.stopPropagation();return false;\">" + MENU_DOTS + "</button></div></div>\n";
    }

    /**
     * 用户气泡下方的附件卡片。
     *
     * <p>独立于气泡存在，编辑正文不会碰到它——这正是「改一下消息附件就没了」的修法。
     * 文件名与「大小 · tokens」分两行：塞一行时 10 MB 的日志会把文件名挤成省略号，
     * 而大小恰恰是判断「这份文件发不发得出去」的唯一线索。
     *
     * <p>整张卡片可点，点开走 {@code Android.openAttachment(msgIndex, attIndex)}：
     * 传下标而不是内容——10 MB 的正文过一次 JsBridge 要复制两遍字符串，
     * 而且 WebView 里根本没有存它的必要。消息下标由页面在点击当下从 {@code .msg}
     * 的 data-idx 现取（{@code __openAttach}），不在这里拼进 HTML：删除一条消息后
     * 下标会整体前移，烤进去的旧值会打开隔壁那条消息的附件。
     */
    static String renderAttachmentCards(List<AttachmentText.File> files) {
        if (files == null || files.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("<div class=\"attach-list\">");
        for (int i = 0; i < files.size(); i++) {
            AttachmentText.File f = files.get(i);
            if (f == null) continue;
            // 打开前先把卡片换成转圈（附件要先解码 / 读全文），失败由宿主调用
            // __acOpenBail 恢复；不换的话解码那几百毫秒里卡片毫无变化
            sb.append("<div class=\"attach-item\" onclick=\"if(window.__acOpenBusy)window.__acOpenBusy(this);")
              .append("if(window.__openAttach)window.__openAttach(this,").append(i).append(");event.stopPropagation();return false;\">");
            if (f.isImage()) {
                // 缩略图当背景图用：Chromium 30 上 object-fit 不可靠，background-size:cover 稳
                sb.append("<span class=\"attach-thumb\"");
                if (f.thumb.length() > 0) {
                    sb.append(" style=\"background-image:url(").append(f.thumb).append(")\"");
                }
                sb.append("></span>");
            } else {
                sb.append("<span class=\"attach-ico\"></span>");
            }
            sb.append("<span class=\"attach-body\">")
              .append("<span class=\"attach-name\">").append(esc(f.name)).append("</span>")
              .append("<span class=\"attach-sub\">")
              .append(esc(AttachmentText.sizeAndTokens(f))).append("</span>")
              .append(cutNote(f))
              .append("</span>")
              .append(Strings.get(R.string.messagehtmlrenderer_001))
              .append("</div>");
        }
        sb.append("</div>");
        return sb.toString();
    }

    /**
     * 附件卡片第三行：那一次实际发了多少。
     *
     * <p>数据来自 {@link AttachmentText.File#sentChars}——发送前由
     * {@link AttachmentText#recordSent} 写入并落盘。这里<b>绝不能</b>拿当前预算重算：
     * 那样用户一改设置，历史消息的提示就会跟着变，把「当时只发了 20 万字」
     * 悄悄改写成「全文发送」，反过来也会给当时全文发送的老消息凭空加上「已截断」。
     *
     * <p>{@code NOT_SENT}（没发过）和 {@code SENT_ALL}（全文发过）都返回空串：
     * 没截断就不该多一行噪音，没记录过更不该编一个数字出来。
     */
    private static String cutNote(AttachmentText.File f) {
        int cut = f.sentChars;
        if (cut < 0) return "";
        int total = f.chars();
        if (cut == 0) {
            return Strings.get(R.string.messagehtmlrenderer_002, formatTokens(total));
        }
        return Strings.get(R.string.messagehtmlrenderer_004, formatTokens(cut), formatTokens(total));
    }

    /**
     * 消息底部的辅助信息：时间 · token · 生成速度。
     *
     * <p>三者都拿不到时返回空串——老会话读出来 timestamp 可能是 0、token 也全是 0，
     * 不能凭空多出一行「00:00 · 0 tokens」。
     *
     * <p>用户消息没有真实用量（服务端只在 assistant 轮返回），按字符数估算并用
     * {@code ~} 标注，避免把估算值伪装成精确值。
     */
    public static String renderMeta(Message msg) {
        if (msg == null) return "";
        StringBuilder sb = new StringBuilder();
        if (msg.timestamp > 0) {
            sb.append(formatClock(msg.timestamp));
        }

        int prompt = msg.promptTokens;
        int completion = msg.completionTokens;
        boolean estimated = msg.tokensEstimated;
        boolean interrupted = msg.isAssistant() && msg.interrupted;

        // 兜底估算：端点不报 usage、老会话、以及用户消息（服务端从来没给它统计过）。
        // 早先这里只估一个「总数」，用户看不出其中多少是上下文、多少是这次生成的，
        // 对账时无从下手。现在两侧分开：用户消息只有输入侧，AI 消息按能拿到的估。
        if (prompt <= 0 && completion <= 0 && msg.timestamp > 0) {
            if (msg.isUser()) {
                // 用户消息的「真实开销」含附件正文，只算气泡里那几个字会低估上千倍。
                // 分块累加而不是先拼成一个大字符串：10 MB 的附件再复制一份就是 20 MB。
                int est = AttachmentText.tokensOf(msg);
                if (est > 0) {
                    prompt = est;
                    estimated = true;
                }
            } else {
                String src = msg.apiText != null && msg.apiText.length() > 0
                        ? msg.apiText : msg.content;
                int est = estimateTokens(src);
                if (est > 0) {
                    completion = est;
                    estimated = true;
                }
            }
        }

        // 工具轮次：一条回复可能发了好几次请求（每次工具调用一轮）。
        // 逐轮拆分（1) 8.0k→120 · 2) …）会拉成一长串，这里只留次数当背景；
        // 明细仍存在 Message.rounds 里，统计页与调试侧照旧可用。
        if (msg.requestCount > 1) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(msg.requestCount).append(Strings.get(R.string.messagehtmlrenderer_007));
        }

        // 合计 = 这次回复各轮输入累加 + 各轮输出累加。
        // 多轮时输入里同一份上下文被反复计费，输入和输出两个数分开看，
        // 用户没法回答「AI 这一整条回复到底花了多少」——所以合计必须单列。
        boolean hasTotal = msg.isAssistant() && prompt > 0 && completion > 0;

        // 输入侧 = 这条回复所有请求真正发给模型的上下文累加，不是本次回答的字数。
        // 缓存附在输入侧：它的分母就是 promptTokens，换个位置就不成立。
        // 有了合计的外层括号，缓存就不再自己套括号，否则两个右括号糊在一起：
        // 「共 32.4k（输入 30.1k（缓存 21.0k · 70%） · 输出 2.3k）」
        StringBuilder io = new StringBuilder();
        if (prompt > 0) {
            io.append(Strings.get(R.string.messagehtmlrenderer_008));
            if (estimated) io.append('~');
            io.append(formatTokens(prompt));
            if (msg.cachedTokens > 0) {
                int pct = Math.round(msg.cachedTokens * 100f / prompt);
                if (hasTotal) {
                    io.append(Strings.get(R.string.messagehtmlrenderer_009)).append(formatTokens(msg.cachedTokens))
                      .append('/').append(pct).append('%');
                } else {
                    io.append(Strings.get(R.string.messagehtmlrenderer_010)).append(formatTokens(msg.cachedTokens))
                      .append(" · ").append(pct).append("%）");
                }
            }
        }
        if (completion > 0) {
            if (io.length() > 0) io.append(" · ");
            io.append(Strings.get(R.string.messagehtmlrenderer_011));
            if (estimated) io.append('~');
            io.append(formatTokens(completion));
        }

        // 合计摆最前，括号里再拆输入/输出。单轮也摆：用户要的就是「一次问答总共多少」，
        // 只在多轮才给总数，会让人以为单轮的输入输出就是全部开销（其实是相加）。
        if (io.length() > 0) {
            if (sb.length() > 0) sb.append(" · ");
            if (hasTotal) {
                sb.append(Strings.get(R.string.messagehtmlrenderer_012));
                if (estimated) sb.append('~');
                sb.append(formatTokens(prompt + completion));
                sb.append("（").append(io).append("）");
            } else {
                sb.append(io);
            }
        }

        // 速度只看生成侧，并且用端到端耗时（含工具轮）。打断/失败没有参考价值。
        if (msg.isAssistant() && !interrupted
                && completion > 0 && msg.finishedAt > msg.timestamp) {
            long elapsed = msg.finishedAt - msg.timestamp;
            if (elapsed >= 1000) {
                double speed = completion * 1000.0 / elapsed;
                if (sb.length() > 0) sb.append(" · ");
                if (estimated) sb.append('~');
                sb.append(String.format(Locale.US, "%.1f tok/s", speed));
            }
        }

        // 中断标记放最后：前面那串数字是「已经产生的用量」，这五个字说明
        // 「它为什么只有这么点」。没有标记的话，用户会拿它跟正常回复对比，
        // 以为模型变慢了或者统计漏记了。
        if (interrupted) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(Strings.get(R.string.messagehtmlrenderer_013));
        }

        // 逐轮明细（1) 8.0k→120 · 2) …）已经去掉：一条回复里工具调用了五六次，
        // 那行会拉成一长串，用户真正要的只是「这次一共花了多少」。
        // 轮次数保留在主行的「N 轮」里，明细数据仍在 Message.rounds 中，
        // 需要时可由别处消费（统计页聚合走的是事件流，不依赖这里渲染）。

        StringBuilder out = new StringBuilder();
        if (sb.length() > 0) {
            out.append("<div class=\"msg-meta\">").append(esc(sb.toString())).append("</div>");
        }
        return out.toString();
    }

    /** 当天只显示时分，跨天补上日期，避免昨天的消息看起来像刚刚发的。 */
    private static String formatClock(long ts) {
        Calendar now = Calendar.getInstance();
        Calendar then = Calendar.getInstance();
        then.setTimeInMillis(ts);
        boolean sameDay = now.get(Calendar.YEAR) == then.get(Calendar.YEAR)
                && now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR);
        SimpleDateFormat fmt = new SimpleDateFormat(
                sameDay ? "HH:mm" : "MM-dd HH:mm", Locale.getDefault());
        return fmt.format(new Date(ts));
    }

    /** 供附件摘要复用；三处数字必须同源。 */
    static String formatTokens(int n) {
        if (n < 1000) return String.valueOf(n);
        if (n < 1000000) return String.format(Locale.US, "%.1fk", n / 1000.0);
        return String.format(Locale.US, "%.1fM", n / 1000000.0);
    }

    /**
     * 本地 token 估算。端点返回 usage 时一律以返回值为准，这里只在拿不到用量时兜底。
     *
     * <p>系数按真实分词器实测校准（o200k / cl100k 各测一遍，再对照厂商文档）：
     * <ul>
     *   <li>中日韩表意文字：0.70 token/字（实测 0.56~1.05）</li>
     *   <li>全角标点（，。：；！？、等）：1.00 token/个——每个都是独立 token</li>
     *   <li>ASCII 字母、数字：0.25 token/字符（英文约 4~5 字符一个 token）</li>
     *   <li>空格、制表：0.15；换行：0.50</li>
     *   <li>其余 ASCII 符号（代码、标点、Markdown 记号）：0.50</li>
     * </ul>
     *
     * <p>旧版是「中文 0.6 / 其它 0.3」两档，中文一律低估：63 字的中文散文实测
     * 47~66 token（0.75~1.05 字均），0.6 只能给出 38，0.7 给 45。低估是最糟的方向——
     * 用户拿这个数字跟消息底部的真实用量对账，看到的永远是「估算比实际少」；
     * 上下文是否超限也会因为低估而算错。宁可略高，不能偏低。
     *
     * <p>不同模型分词不同，这始终是估算：调用方必须打 {@code ~}，不能当账目。
     */
    static int estimateTokens(CharSequence text) {
        if (text == null || text.length() == 0) return 0;
        long hundredths = 0;
        int n = text.length();
        for (int i = 0; i < n; i++) {
            char c = text.charAt(i);
            // 代理对（emoji、扩展区生僻字）在 UTF-16 里占两个 char，按一个表意字算，
            // 否则一条 emoji 密集的消息会被算成两倍的 token
            if (Character.isHighSurrogate(c) && i + 1 < n
                    && Character.isLowSurrogate(text.charAt(i + 1))) {
                i++;
                hundredths += 70;
            } else {
                hundredths += charHundredths(c);
            }
        }
        // 以 0.01 token 为单位做整数运算，最后向上取整
        return (int) Math.max(1, (hundredths + 99) / 100);
    }

    /** 单个字符折算成「百分之一 token」。页面前端 {@code __thTok} 必须用同一套规则。 */
    private static int charHundredths(char c) {
        if (isFullwidthPunct(c)) return 100;
        if (isWideChar(c)) return 70;
        if ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'z')
                || (c >= 'A' && c <= 'Z') || (c >= 0x00C0 && c <= 0x024F)) return 25;
        if (c == ' ' || c == '\t' || c == 0x00A0) return 15;
        // 换行、制表之外的符号（含 \n）：Markdown 记号、代码标点基本都是半个 token 起
        return 50;
    }

    /**
     * 全角标点：，。：；！？、「」『』（）【】——…· 这些在 BPE 里几乎都是独立 token，
     * 和中日韩表意文字（常两字并成一个 token）不是一个价。
     */
    private static boolean isFullwidthPunct(char c) {
        return (c >= 0x3000 && c <= 0x303F)   // 空格、。、「」、〈〉
                || (c >= 0xFF01 && c <= 0xFF0F)  // ！＂＃＄％＆＇（）＊＋，－．／
                || (c >= 0xFF1A && c <= 0xFF20)  // ：；＜＝＞？＠
                || (c >= 0xFF3B && c <= 0xFF40)  // ［＼］＾＿｀
                || (c >= 0xFF5B && c <= 0xFF65)  // ｛｜｝～｟｠
                || (c >= 0xFFE0 && c <= 0xFFE6)  // ￠￡￢￣￤￥￦
                || (c >= 0x2010 && c <= 0x2027); // –—‘’“”…‧
    }

    /**
     * 思考块的 token 估算：与 {@link #estimateTokens} 完全同一口径，**不剥 Markdown**。
     *
     * <p>v1.21.44 之前这里会把 {@code **}、{@code `}、代码围栏、链接地址整段剔掉，
     * 理由是「页面上看不到这些符号」。这个理由不成立：思考内容是模型一个字一个字
     * 生成出来的，{@code **}、换行、缩进、列表记号同样是它吐出的 token，服务端
     * 计费时一个都不会少。剔掉只会让估算进一步低于实际值，方向刚好反了。
     */
    static int estimateThinkingTokens(CharSequence text) {
        return estimateTokens(text);
    }

    /** 中日韩表意文字、假名、谚文：这些按 0.70 token/字，其余字符按类别细分。 */
    private static boolean isWideChar(char c) {
        return (c >= 0x1100 && c <= 0x115F)      // 谚文字母
                || (c >= 0x2E80 && c <= 0x303E)  // 中日韩部首、标点
                || (c >= 0x3041 && c <= 0x33FF)  // 假名、注音、兼容字符
                || (c >= 0x3400 && c <= 0x4DBF)  // 扩展 A
                || (c >= 0x4E00 && c <= 0x9FFF)  // 基本区
                || (c >= 0xA000 && c <= 0xA4CF)  // 彝文
                || (c >= 0xAC00 && c <= 0xD7A3)  // 谚文音节
                || (c >= 0xF900 && c <= 0xFAFF)  // 兼容表意
                || (c >= 0xFE30 && c <= 0xFE4F)  // 兼容标点
                || (c >= 0xFF00 && c <= 0xFF60)  // 全角字符
                || (c >= 0xFFE0 && c <= 0xFFE6);
    }

    /**
     * 渲染来源区内部 HTML（默认折叠，点标题栏展开）。
     * 供整页渲染与流式结束后的 {@code updateLastSources} 共用。
     */
    public static String renderSourcesInner(List<Message.Source> sources) {
        if (sources == null || sources.isEmpty()) return "";
        int n = Math.min(sources.size(), ConversationManager.MAX_SOURCES);
        StringBuilder sb = new StringBuilder();
        sb.append("<div class=\"sources-block\">");
        sb.append("<div class=\"sources-head\" onclick=\"toggleSources(this);event.stopPropagation();return false;\">")
          .append(Strings.get(R.string.messagehtmlrenderer_014)).append(n).append("）<span class=\"src-arrow\">▶</span></div>");
        sb.append("<div class=\"sources-body\" style=\"display:none\">");
        int shown = 0;
        for (int i = 0; i < sources.size() && shown < n; i++) {
            Message.Source s = sources.get(i);
            if (s == null || s.url == null || s.url.length() == 0) continue;
            String title = s.title == null || s.title.length() == 0 ? s.url : s.title;
            sb.append("<div class=\"src-item\"><a href=\"").append(escAttr(s.url)).append("\">")
              .append(esc(title)).append("</a></div>");
            shown++;
        }
        sb.append("</div></div>");
        return shown == 0 ? "" : sb.toString();
    }

    /**
     * 失败用户消息下方的错误卡片：摘要 + 「查看详情」+「重试」。
     *
     * <p>按钮不带下标：删除一条消息后 {@code reindexFrom} 只改 {@code .msg} 的
     * data-idx，烤进 onclick 的旧下标会让按钮指向隔壁那条，越界时桥方法静默 return、
     * 点了没反应。这里只写动作名，下标由页面在点击当下现取（见 RendererAssets
     * 的 {@code __errAction}），与菜单按钮、附件卡片同一口径。
     */
    public static String renderErrorCard(Message msg) {
        if (msg == null || !msg.sendFailed) return "";
        // 资源片段以 ";" 开头，接在前缀的 __errAction(this,'detail') 后面
        return "<div class=\"error-card\">" +
               Strings.get(R.string.messagehtmlrenderer_015) +
               "<div class=\"err-summary\">" + esc(errorSummary(msg.errorDetail)) + "</div>" +
               "<div class=\"err-actions\">" +
               "<button class=\"err-btn\" onclick=\"if(window.__errAction)window.__errAction(this,'detail')" +
               Strings.get(R.string.messagehtmlrenderer_016) +
               "<button class=\"err-btn retry\" onclick=\"if(window.__errAction)window.__errAction(this,'retryUser')" +
               Strings.get(R.string.messagehtmlrenderer_017) +
               "</div></div>";
    }

    /** 工具轮次中途失败 / 手动中断时，挂在 AI 气泡下方的错误卡片。 */
    public static String renderAssistantErrorCard(Message msg) {
        if (msg == null || !msg.sendFailed) return "";
        boolean canResume = msg.toolHistory != null && msg.toolHistory.length() > 2;
        // 中断消息一律给「继续生成」：DeepSeek 官方走 /beta 前缀续写，
        // 其他服务商把已生成内容当上下文重新请求。原来的两个重试入口保留，
        // 续写效果不理想或端点不支持时，用户还能从头重来。
        String continueBtn = "<button class=\"err-btn retry\" onclick=\"if(window.__errAction)window.__errAction(this,'continue')"
                + Strings.get(R.string.messagehtmlrenderer_018);
        return "<div class=\"error-card inline\">" +
               Strings.get(R.string.messagehtmlrenderer_019) +
               "<div class=\"err-summary\">" + esc(errorSummary(msg.errorDetail)) + "</div>" +
               "<div class=\"err-actions\">" +
               "<button class=\"err-btn\" onclick=\"if(window.__errAction)window.__errAction(this,'detail')" +
               Strings.get(R.string.messagehtmlrenderer_020) +
               continueBtn +
               (canResume
                   ? "<button class=\"err-btn retry\" onclick=\"if(window.__errAction)window.__errAction(this,'retryAssistant')"
                     + Strings.get(R.string.messagehtmlrenderer_021)
                   // 没有工具历史（手动中断、首轮就断）：给一个重新回复入口，
                   // 否则这条消息只能看不能动
                   : "<button class=\"err-btn retry\" onclick=\"if(window.__errAction)window.__errAction(this,'retryInterrupted')"
                     + Strings.get(R.string.messagehtmlrenderer_022)) +
               "</div></div>";
    }

    /** 从失败详情里挑一行做卡片摘要：优先 HTTP 状态 + 提供商错误，其次异常消息。 */
    private static String errorSummary(String detail) {
        if (detail == null || detail.trim().length() == 0) return Strings.get(R.string.messagehtmlrenderer_023);
        // 标签与 ErrorReport 拼详情用的是同一组资源：改文案时判断会跟着变，
        // 这里不再写死中文标签，也不再依赖固定的分隔符
        String httpLabel = Strings.get(R.string.errorreport_007);
        String provLabel = Strings.get(R.string.errorreport_009);
        String excLabel = Strings.get(R.string.errorreport_011);
        String http = "", prov = "", exc = "";
        String[] lines = detail.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String l = lines[i].trim();
            if (l.startsWith(httpLabel)) http = l.substring(httpLabel.length()).trim();
            else if (l.startsWith(provLabel)) prov = l.substring(provLabel.length()).trim();
            else if (l.startsWith(excLabel)) exc = l.substring(excLabel.length()).trim();
        }
        StringBuilder sb = new StringBuilder();
        if (http.length() > 0) sb.append("HTTP ").append(http);
        String extra = prov.length() > 0 ? prov : exc;
        if (extra.length() > 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(extra);
        }
        String s = sb.toString();
        if (s.length() == 0) {
            // 详情也可能只有一句人话，没有任何标签（手动中断、回复没上屏这类）。
            // 以前一律换成「请求未完成」，用户点开也看不到到底发生了什么。
            for (int i = 0; i < lines.length; i++) {
                String l = lines[i].trim();
                if (l.length() > 0) {
                    s = l;
                    break;
                }
            }
        }
        if (s.length() > 120) s = s.substring(0, 120) + "…";
        return s.length() == 0 ? Strings.get(R.string.messagehtmlrenderer_024) : s;
    }

    public static String contentToHtml(String text, Context ctx) {
        return contentToHtml(text, ctx, true);
    }

    /** 这份正文是否已经在 HTML 缓存里（供预热路径避免重复渲染，注意会加锁）。 */
    static boolean isCached(String text) {
        if (text == null || text.length() == 0) return false;
        synchronized (renderCache) {
            return renderCache.containsKey(text);
        }
    }

    /**
     * 正文 → 上次渲染它时所在的消息下标。
     *
     * <p>用来发现「同一段正文换了位置」（删除中间一条后整体前移、插入历史消息等）：
     * 卡片 HTML 里带着 {@code data-idx}，位置变了就必须重算，缓存不能复用。
     */
    private static final Map<String, Integer> cacheIndex =
            Collections.synchronizedMap(new LinkedHashMap<String, Integer>(32, 0.75f, true));

    /**
     * 正在渲染的消息下标，仅供上面那张表记账。
     *
     * <p>{@link #contentToHtml} 的签名里只有正文、拿不到下标，而缓存命中与写入都在
     * 它内部。渲染都在后台线程，用 ThreadLocal 传参不会互相踩；不在消息卡片里
     * （纯文本预览等）时为 null，此时不做位置校验。
     */
    private static final ThreadLocal<Integer> cacheIdxLocal = new ThreadLocal<Integer>();

    /**
     * 渲染缓存条目「是否还能代表这条消息」。
     *
     * <p>缓存 key 只有正文，但一张 AI 卡片的最终 HTML 还取决于这些字段：
     * 停止标记、失败标记与错误详情、正文之外的思考/工具 trace、来源列表、附件。
     * 任何一项变了而正文没变（停止正好停在最后一帧、失败后重试成功、来源晚到、
     * 附件卡片补齐），旧 HTML 就会被原样吐回来。
     *
     * <p>还有一个更隐蔽的来源：{@link #contentToHtml} 在<b>流式中间帧</b>也会往
     * 同一个 key 写缓存。中间帧与定稿正文一模一样时（模型最后一次只发了空 delta，
     * 或收尾时最后一帧就是全文），整页重建就会命中那份「按半个气泡渲染」的中间结果。
     *
     * <p>所以在<b>渲染整条消息之前</b>就作废这类条目：只有「状态完全没变、位置没变」
     * 的卡片才允许命中缓存。
     */
    private static void touchCache(Message msg, int index) {
        String text = msg.content;
        if (text == null || text.isEmpty()) return;
        if (!renderCache.containsKey(text)) return;
        if (!cacheValid(msg, index)) {
            renderCache.remove(text);
            LogUtil.d(TAG, "render cache dropped: state changed for idx=%d len=%d",
                    index, text.length());
            return;
        }
        // LRU 需要一次读才算「刚用过」；containsKey 不会更新访问顺序
        renderCache.get(text);
    }

    /** 这条消息的 HTML 是否只由正文决定（见 {@link #touchCache}）。 */
    private static boolean cacheValid(Message msg, int index) {
        if (msg.interrupted || msg.sendFailed) return false;
        if (msg.errorDetail != null && msg.errorDetail.length() > 0) return false;
        if (msg.sources != null && !msg.sources.isEmpty()) return false;
        if (msg.attachments != null && !msg.attachments.isEmpty()) return false;
        // 思考块与工具卡片本身就是拼在正文里的标记，正文一致即一致；
        // 但 trace 单独存在而正文没带上它时，渲染结果会不同
        if (msg.toolHistory != null && msg.toolHistory.length() > 0) return false;
        Integer at = cacheIndex.get(msg.content);
        return at == null || at.intValue() == index;
    }

    private static String textOf(Message msg) {
        return msg.content == null ? "" : msg.content;
    }

    /**
     * 流式渲染的前缀缓存：同一段正文的前半部分只渲染一次。
     *
     * <p>流式每帧的正文都是「上一帧 + 末尾一小段」，但旧实现每帧把<b>全部</b>
     * 正文重新走一遍 markdown 流水线，成本随正文长度线性增长；分片源源进来时
     * 渲染就永远追不上，表现为「越写越卡，最后不动」（实时渲染开着时最明显）。
     *
     * <p>这里把「已定稿的前缀 → 已渲染的 HTML」记下来，下一帧只渲染新增的尾段。
     * 切点由 {@link MarkdownChunker} 保证落在顶层块边界上，所以前缀单独渲染
     * 与「前缀 + 尾段」一起渲染的前半部分逐字节相同。
     *
     * <p>只保留一份：流式是按时间单向推进的，跨请求、跨消息的前缀复用既没有
     * 命中率，又会把几份长正文的 HTML 长期占在内存里（每份可能是几百 KB）。
     *
     * <p>并发安全：{@code StreamRenderer} 有 2 线程渲染池，{@code flushAndWait}
     * 上一帧还没回来时会再投一帧，与 {@code onProgress} 理论上能让两帧同时进入
     * {@link #contentToHtmlIncremental}。原来用四个裸 static 字段（src/html/cut/sig）
     * 会被两帧交叉改写，出现「src 是这一帧的、html/sig 是另一帧的」撕裂组合，
     * 前缀误命中或直接吞掉正文。现在把四个字段打包成不可变的 {@link IncSnapshot}，
     * 只通过一个 volatile 引用整体发布：入口读一次到局部变量，全程基于这份快照
     * 计算，结束时一次性替换引用。读者要么看到完整旧快照、要么看到完整新快照，
     * 不存在半更新状态，也不需要加锁。
     */
    private static final class IncSnapshot {
        final String src;
        final String html;
        /** 上一帧的切点：切点必须稳定，否则前缀每帧都变、增量永远命中不了。 */
        final int cut;
        /** 记录时的颜色签名：换肤后前缀里的公式位图是旧色，必须作废。 */
        final String sig;

        IncSnapshot(String src, String html, int cut, String sig) {
            this.src = src;
            this.html = html;
            this.cut = cut;
            this.sig = sig;
        }
    }

    /** 空快照：没有可复用的前缀（流式开始与整段回退后的状态）。 */
    private static final IncSnapshot EMPTY_INC_SNAPSHOT =
            new IncSnapshot("", "", -1, "");

    /** 最近一次完成渲染的前缀缓存快照，整体替换、不可变（并发说明见上）。 */
    private static volatile IncSnapshot incSnapshot = EMPTY_INC_SNAPSHOT;

    /**
     * 流式帧的渲染入口：能增量就增量，不能就整段。
     *
     * <p>不能增量情况一律退回整段渲染，正确性优先：
     * <ul>
     *   <li>{@link MarkdownChunker#splitPoint} 找不到安全切点（正文还短、长代码块、
     *       超长段落、一整段还在增长的思考块里）；</li>
     *   <li>尾段比上一帧还长一截且前缀没命中（换了一段回答、用户编辑了正文）。</li>
     * </ul>
     *
     * <p><b>结构化块（{@code [thinking]} / {@code [tool]}）不再整段重建。</b>
     * 切点由 {@link MarkdownChunker} 选，它明确拒绝落在这些块的内部；因此前缀里
     * 的结构化块一定是<b>已闭合</b>的（未闭合的块只能整体落在尾段里）。已闭合块与
     * 普通段落一样是顶层块，按同一条分派（{@link #contentWithBlocks} 还是
     * {@link MarkdownPipeline#render}）渲染前缀，与整段渲染的前半部分逐字节相同。
     *
     * <p>这条曾经是「开着实时渲染 + 思考模型 = 越写越慢」的唯一原因：只要正文里
     * 出现一个 {@code [thinking]}，每一帧就把整条回答（含此前的全部轮次）重新解析一遍，
     * 单帧成本随正文线性增长。
     */
    static String contentToHtmlIncremental(String text, Context ctx) {
        if (text == null || text.isEmpty()) return "";
        // 入口读一次 volatile 引用：本帧全程用这份不可变快照，并发替换不影响计算
        IncSnapshot prev = incSnapshot;
        int cut = MarkdownChunker.splitPoint(text, prev.cut);
        if (cut < 0) {
            // 没有安全切点（正文还短、或在长代码块/长段落里）：整段渲染。
            // 这里不记前缀：整段都算「尾段」，下一帧的切点可能落在它内部。
            // 整体替换为空快照，避免只清一半留下错配状态。
            incSnapshot = EMPTY_INC_SNAPSHOT;
            return contentToHtml(text, ctx, false);
        }
        // 必须先走一次签名校验，快照里的 sig 与它比较才有意义
        ensureCacheSig(ctx);
        String sig = renderCacheSig;
        String prefix = text.substring(0, cut);
        if (prefix.equals(prev.src) && prev.html.length() > 0 && sig.equals(prev.sig)) {
            // 前缀命中：只渲染尾段，前缀直接用上一帧的结果。
            // 这是流式的常态路径——切点稳定，一次渲染的前缀会被后面几十帧复用。
            String html = prev.html + renderFragment(text.substring(cut), ctx);
            incSnapshot = new IncSnapshot(prev.src, prev.html, cut, prev.sig);
            return html;
        }
        // 前缀是新的（第一帧、切点前移、换了一段回答）：渲染前缀并记下来。
        //
        // 前缀单独渲染的结果与「前缀 + 尾段」一起渲染时的前半段逐字节相同，
        // 由 MarkdownChunker 的切点条件保证（顶层块边界 + 空行之后、不与上一个块
        // 同类可合并、不在围栏代码 / 未闭合的结构化块里）——已用整篇一致性用例验证。
        // 注意不要「整段渲染一遍再切前缀」：那等于白渲染一次，增量就没意义了。
        String prefixHtml = renderFragment(prefix, ctx);
        String html = prefixHtml + renderFragment(text.substring(cut), ctx);
        incSnapshot = new IncSnapshot(prefix, prefixHtml, cut, sig);
        return html;
    }

    /**
     * 一段正文 → HTML，分派方式与整段渲染（{@link #contentToHtml}）完全一致。
     *
     * <p>不能一律走 {@link MarkdownPipeline#render}：带 {@code [thinking]} /
     * {@code [tool]} 的片段必须由 {@link #contentWithBlocks} 解析，否则折叠块与卡片
     * 会被当成普通文字。前缀与尾段都按这一段自己的内容分派——切点不会落在结构化块
     * 内部，所以前缀里的块都是已闭合的，尾段里的块（若有）也是从块首开始的完整结构。
     */
    private static String renderFragment(String part, Context ctx) {
        if (part == null || part.isEmpty()) return "";
        boolean structured = part.indexOf("[thinking]") >= 0
                || part.indexOf(WebSearchTool.TRACE_START) >= 0;
        return structured ? contentWithBlocks(part, ctx) : MarkdownPipeline.render(part, ctx);
    }

    /**
     * 最近一次增量渲染里「定稿前缀」的长度；0 表示这一帧是整段渲染的。
     *
     * <p>宿主用它决定能不能只发增量：前缀没变时，两帧的 HTML 从这一位往后才可能
     * 不同，发「上一帧尾段 + 这一帧尾段」就够了，不必整份重发。
     */
    static int incrementalPrefixLength() {
        return incSnapshot.html.length();
    }

    public static String contentToHtml(String text, Context ctx, boolean cacheable) {
        if (text == null || text.isEmpty()) return "";
        AppearanceManager am = null;
        try { am = AppearanceManager.getInstance(ctx); } catch (Throwable t) {}
        final long revAtStart = am != null ? am.getRevision() : -1L;
        ensureCacheSig(ctx);
        final String sigAtStart = renderCacheSig;
        String cached = renderCache.get(text);
        if (cached != null) {
            // 命中路径的二次校验必须零成本：开头 ensureCacheSig 已经算过一次全 token
            // 颜色签名，这里再算一遍 colorSignature() 会拖慢流式每 200ms 的高频命中。
            // 改用 volatile revision —— 任何外观改动都走 bump() 自增，一次 volatile 读
            // 就能发现「ensureCacheSig 到 get 之间恰好换肤」这个并发窗口。
            long revNow = am != null ? am.getRevision() : -1L;
            if (revAtStart == revNow && sigAtStart.equals(renderCacheSig)) return cached;
            ensureCacheSig(ctx);       // 清缓存并把签名推进到新值（put 分支据此不写旧色）
        }
        // 流式中间帧只渲染、不写公式位图缓存：增长中的裸命令每帧 key 都不同，
        // 写进去会把 2MB 上限挤满、淘汰稳定公式（整页重灌时全 miss）。
        final boolean transientFrame = !cacheable;
        boolean prevTransient = false;
        if (transientFrame) prevTransient = MathRenderer.beginTransient();
        try {
            long startTs = System.currentTimeMillis();
            boolean hasThinking = text.contains("[thinking]");
            boolean hasTool = text.contains(WebSearchTool.TRACE_START);
            String html = (hasThinking || hasTool)
                    ? contentWithBlocks(text, ctx)
                    : MarkdownPipeline.render(text, ctx);
            LogUtil.v(TAG, "contentToHtml: in=%d chars -> %d chars html in %d ms (thinking=%s, tool=%s)",
                    text.length(), html.length(), System.currentTimeMillis() - startTs,
                    hasThinking, hasTool);
            if (cacheable && html.length() <= RENDER_CACHE_MAX_HTML) {
                synchronized (renderCache) {
                    // 后台渲染期间若换了皮肤，这次用的是旧 fgColor；签名已变，
                    // 绝不能把旧色 HTML 写回缓存（否则整页重灌永久命中旧公式）。
                    if (!sigAtStart.equals(renderCacheSig)) return html;
                    boolean present = renderCache.containsKey(text);
                    int totalBytes = html.length();
                    for (String v : renderCache.values()) totalBytes += v.length();
                    Iterator<Map.Entry<String, String>> it = renderCache.entrySet().iterator();
                    while (it.hasNext() && ((!present && renderCache.size() >= RENDER_CACHE_MAX_ENTRIES)
                            || totalBytes > RENDER_CACHE_MAX_BYTES)) {
                        Map.Entry<String, String> e = it.next();
                        it.remove();
                        totalBytes -= e.getValue().length();
                    }
                    renderCache.put(text, html);
                    // 记下这条正文渲染时所在的位置，下一次换位置就作废（见 touchCache）
                    Integer at = cacheIdxLocal.get();
                    if (at != null) {
                        if (cacheIndex.size() >= RENDER_CACHE_MAX_ENTRIES) cacheIndex.clear();
                        cacheIndex.put(text, at);
                    }
                }
            }
            return html;
        } finally {
            if (transientFrame) MathRenderer.endTransient(prevTransient);
        }
    }

    private static String contentWithBlocks(String text, Context ctx) {
        StringBuilder html = new StringBuilder();
        int start = 0;
        int blocks = 0;
        while (start < text.length()) {
            int ts = indexOfMarker(text, "[thinking]", start);
            int gs = indexOfMarker(text, WebSearchTool.TRACE_START, start);
            boolean thinkingNext = ts != -1 && (gs == -1 || ts < gs);
            if (ts == -1 && gs == -1) {
                html.append(MarkdownPipeline.render(text.substring(start), ctx));
                break;
            }
            if (thinkingNext) {
                if (ts > start) html.append(MarkdownPipeline.render(text.substring(start, ts), ctx));
                int te = indexOfMarker(text, "[/thinking]", ts + 10);
                if (te == -1) {
                    // Streaming: thinking not yet closed
                    LogUtil.v(TAG, "thinking block UNCLOSED at %d, tail=%d chars", ts, text.length() - ts - 10);
                    // 工具轮次中途会留下一段尚未闭合的 [thinking]，旧代码直接输出
                    // 不带 toggle 的裸块，于是「多一份无法折叠的思考内容」。
                    // 这里复用闭合分支的同一套折叠结构，流式阶段也能展开/收起。
                    String thinking = text.substring(ts + 10);
                    // 未闭合的思考块不在服务端估算 token 数：这个数字每帧都变，会把
                    // 折叠条那一格变成「每帧都不同」，进而带走整块思考内容的 DOM。
                    // （数字改由页面补：applyThinkingStates 每帧按正文估算并写回
                    //   data-tok，折叠条显示「思考中…」还是「N tokens」由它决定，
                    //   这里只保证这格字节恒定。）
                    // 流式每个分片都会整段重建 HTML，思考块的展开状态必须靠一个
                    // 稳定 key 跨重建恢复。
                    //
                    // key 只能取「这块在全文里的序号」，绝不能掺内容：
                    // 早先用「开头 64 字」的 hash，思考短于 64 字时内容每长一个字
                    // hash 就变一次，用户点开的块下一帧按新 key 找不到记录，立刻被
                    // 自动规则折回去 —— 表现就是「手动展开后马上又折叠」。
                    // 序号在同一条消息里只随块的出现顺序变化，流式增长、未闭合 →
                    // 闭合都不会变；跨消息的串扰由 JS 侧拼上消息 data-idx 解决。
                    // data-think-live=1 表示这段思考还在输出（未收到 [/thinking]）。
                    // JS 侧只对「仍在 tail 里」的 live 块自动展开；等闭合标记到达、
                    // 或本轮被 commit 进 base 后，同一块自动折叠。历史消息整页重建
                    // 时块直接落在 .content 里、不在 tail 内，一律折叠，不会误展开。
                    html.append("<div class=\"thinking-wrap\" data-think-key=\"")
                        .append(thinkingKey(blocks)).append("\" data-think-live=\"1\">")
                        // 流式期间折叠条的文字必须是「逐帧完全不变」的常量。
                        //
                        // 这里原来写的是估算 token 数（思考内容每长几个字就变一次），
                        // 于是这两处每帧都不一样：折叠条的 data-tok 属性、以及紧随其后的
                        // 那串数字文字。逐字渐显是按「单位序列」做差分的，差分一落到
                        // 折叠条这一格，就要把从折叠条开始（含整个思考块）全部拆掉重画：
                        // 块节点每帧换一个新的、inline 的 display:none 重新生效、
                        // 用户手指按着的那个节点在下一帧已经不存在——表现就是
                        // 「思考内容闪一下/整段不显示」「点折叠按钮没反应」。
                        // 改成常量后，差分只会落在思考正文的末尾，块本身原地不动。
                        // 标签文字用完整的一条资源，不再把「展开思考（」与
                        // 「思考中…）──」两段拼起来：拼句时括号与结尾各在一处，
                        // 改其中一条就会出现半截括号。
                        // onclick 属性在这里显式写出；文字本身不含任何 DOM 片段。
                        .append("<div class=\"thinking-toggle\" data-tok=\"0\"")
                        .append(" onclick=\"toggleThinking(event,this)\">")
                        .append(Strings.get(R.string.renderer_021))
                        .append("</div>")
                        // live 块不要内联 display:none：展开与否由页面按状态决定，
                        // 内联隐藏会在每次重建后多出「先隐藏一帧、再被脚本翻开」的闪烁。
                        .append("<div class=\"thinking-block\">")
                        .append(MarkdownPipeline.render(thinking, ctx))
                        .append("</div></div>");
                    break;
                }
                String thinking = text.substring(ts + 10, te);
                blocks++;
                // 用 token 而不是字数：用户对「这次思考花了多少」的直觉来自
                // 消息底部的 token 用量，两处单位一致才能横向比较。
                // 数值按源码估算（中文 0.6 / 英文 0.3 每字符），并写进 data-tok，
                // 折叠时由 JS 直接读回，避免展开/收起后数字跳变。
                int thinkTok = estimateThinkingTokens(thinking);
                // 已闭合（思考结束）：live=0，JS 会自动折叠，除非用户手动展开过。
                html.append("<div class=\"thinking-wrap\" data-think-key=\"")
                    .append(thinkingKey(blocks - 1)).append("\" data-think-live=\"0\">")
                    .append("<div class=\"thinking-toggle\" data-tok=\"").append(thinkTok)
                    .append("\" onclick=\"toggleThinking(event,this)\">")
                    .append(Strings.get(R.string.renderer_009)
                            .replace("{n}", formatTokens(thinkTok)))
                    .append("</div>")
                    .append("<div class=\"thinking-block\" style=\"display:none\">")
                    .append(MarkdownPipeline.render(thinking, ctx))
                    .append("</div></div>");
                start = te + 11;
            } else {
                if (gs > start) html.append(MarkdownPipeline.render(text.substring(start, gs), ctx));
                int ge = findToolBlockEnd(text, gs + WebSearchTool.TRACE_START.length());
                if (ge == -1) {
                    // 未闭合的 [tool]：**不能丢正文**。
                    //
                    // 原来这里直接 break，`[tool]` 之后的整段回答永久消失（定稿走同一条
                    // 路径，重进会话也不恢复），而复制/编辑走的是 plainTextOf、尾部还在，
                    // 用户复制出来的内容和屏幕上看到的对不上。
                    // 走到这里的现实原因只剩「数据本身残缺」：正文里原样写出了 "[tool]"
                    // 却永远等不到 [/tool]；或落盘时被截断，payload 不是完整 JSON。
                    // （payload 里的反引号不再能把代码态机锁死，见 findToolBlockEnd。）
                    // 与上面 [thinking] 分支保持一致：把剩余内容当普通 markdown 渲染。
                    LogUtil.w(TAG, "tool trace block UNCLOSED at %d, render tail as text", gs);
                    String tail = text.substring(gs + WebSearchTool.TRACE_START.length());
                    if (tail.length() > 0) html.append(MarkdownPipeline.render(tail, ctx));
                    break;
                }
                String payload = text.substring(gs + WebSearchTool.TRACE_START.length(), ge);
                html.append(renderToolBlock(payload));
                blocks++;
                start = ge + WebSearchTool.TRACE_END.length();
            }
        }
        LogUtil.v(TAG, "contentWithBlocks: %d blocks rendered", blocks);
        return html.toString();
    }

    /**
     * 思考块的稳定标识：这块在本段文本里的出现序号。
     *
     * <p>为什么不能用内容指纹：早先取「前 64 个字符」的哈希，思考短于 64 字时
     * 内容每长一个字哈希就变一次；流式每 200ms 整段重建 HTML，用户点开的块
     * 在下一帧按新 key 找不到记录，立刻被自动规则折回去 —— 这就是「生成时
     * 手动展开马上又折叠」的直接原因。序号只随块的出现顺序变化，输出过程中
     * 恒定，未闭合 → 闭合也不变。
     *
     * <p>序号会在 base / tail 两段文本里各自从 0 开始，可能重名；JS 侧按
     * 「消息 data-idx + 序号」组合使用，跨消息、跨段落都不会串。commit 之后
     * 块本来就走默认折叠，不需要延续 tail 期间的序号。
     */
    private static String thinkingKey(int idx) {
        return "t" + idx;
    }

    /**
     * 从 {@code from} 开始查找 {@code needle}，跳过围栏代码块与行内代码。
     * 代码示例里出现的 {@code [tool]} / {@code [thinking]} 不能被当成展示标记，
     * 否则正文会在标记处被截断。
     */
    private static int indexOfOutsideCode(String text, String needle, int from) {
        int i = Math.max(0, from);
        int len = text.length();
        boolean inFence = false, inInline = false;
        char fenceChar = 0;
        int fenceLen = 0, inlineRun = 0;
        while (i < len) {
            if (i == 0 || text.charAt(i - 1) == '\n') {
                int j = i, indent = 0;
                while (j < len && text.charAt(j) == ' ' && indent < 3) { j++; indent++; }
                if (inFence) {
                    if (j < len && text.charAt(j) == fenceChar) {
                        int run = 0, k = j;
                        while (k < len && text.charAt(k) == fenceChar) { run++; k++; }
                        int m = k;
                        while (m < len && (text.charAt(m) == ' ' || text.charAt(m) == '\t')) m++;
                        if (run >= fenceLen && (m >= len || text.charAt(m) == '\n')) {
                            i = (m < len) ? m + 1 : m;
                            inFence = false;
                            continue;
                        }
                    }
                    i++;
                    continue;
                }
                if (j < len && (text.charAt(j) == '`' || text.charAt(j) == '~')) {
                    char cc = text.charAt(j);
                    int run = 0, k = j;
                    while (k < len && text.charAt(k) == cc) { run++; k++; }
                    if (run >= 3) {
                        inFence = true;
                        fenceChar = cc;
                        fenceLen = run;
                        int nl = text.indexOf('\n', k);
                        i = (nl < 0) ? len : nl + 1;
                        continue;
                    }
                }
            }
            if (inFence) {
                i++;
                continue;
            }
            char c = text.charAt(i);
            if (c == '`') {
                int run = 0, k = i;
                while (k < len && text.charAt(k) == '`') { run++; k++; }
                if (!inInline) { inInline = true; inlineRun = run; }
                else if (run == inlineRun) { inInline = false; }
                i = k;
                continue;
            }
            if (!inInline && text.startsWith(needle, i)) return i;
            i++;
        }
        return -1;
    }

    /**
     * 查展示标记：先用「跳过代码块与行内代码」的扫描，扫不到再退回纯文本查找。
     *
     * <p>为什么必须退回：{@code [tool]} 的 payload 是工具原始输出，可能是二进制 PDF、
     * 压缩包、HTML。这类数据里经常出现<b>奇数个</b>孤立反引号（PDF 的 Flate 流被
     * JSON 转义后就是一堆乱码字符）。{@link #indexOfOutsideCode} 会把第 1 个反引号
     * 当成行内代码开始、第 2 个当结束，奇偶不配时就永远停在「在行内代码里」，
     * 后面所有 {@code [/tool]} 全部看不见 —— 整块被判「未闭合」，几万字的工具内容
     * 被当成正文渲染（用户看到的就是「工具内容出现在正文」，而真正的回答消失）。
     *
     * <p>跳过代码块只是「别把代码示例里的标记当真」的启发式，代价不能是吞掉正文，
     * 所以扫不到时必须退回纯文本查找。代码块内的假标记最多多出一张卡片，
     * 比整段回答消失轻得多。
     */
    private static int indexOfMarker(String text, String needle, int from) {
        int p = indexOfOutsideCode(text, needle, from);
        if (p >= 0) return p;
        return text.indexOf(needle, Math.max(0, from));
    }

    /**
     * 从 {@code from} 开始找工具块的结束标记。工具结果的正文里可能带 {@code [/tool]}
     * 字样（旧版本数据），取到的是假的结束位置时 payload 不是合法 JSON，继续往后找。
     *
     * <p><b>这里不做代码态判断</b>：块内是要被原样消费的数据，不是 markdown。
     * payload 里出现反引号、围栏、{@code [/tool]} 都属正常（PDF/HTML/代码抓取），
     * 用 markdown 的代码态去扫只会把自己锁死。误判由「payload 必须是合法 JSON」
     * 兜住：假结束位置切出来的前缀一定解析失败，继续往后找即可。
     */
    private static int findToolBlockEnd(String text, int from) {
        int ge = text.indexOf(WebSearchTool.TRACE_END, from);
        while (ge != -1) {
            String payload = text.substring(from, ge).trim();
            if (payload.length() == 0) return ge;
            if (payload.charAt(0) == '{') {
                try {
                    new JSONObject(payload);
                    return ge;
                } catch (Exception ignored) {
                    // 不是完整 JSON：多半是正文里出现了 [/tool]，继续找下一个
                }
            }
            ge = text.indexOf(WebSearchTool.TRACE_END,
                    ge + WebSearchTool.TRACE_END.length());
        }
        return -1;
    }

    /**
     * 去掉 {@code [thinking]...[/thinking]} 与 {@code [tool]...[/tool]} 展示块，
     * 保留全部正文（不渲染）。用于复制、编辑、选择文本等「取纯文本」场景。
     * 与 {@code ApiClient.removeThinkingContent} 不同，这里跳过代码块里的标记，
     * 也不会因为某个块未闭合就把后面的正文整段丢掉。
     */
    public static String plainTextOf(String content) {
        if (content == null || content.length() == 0) return "";
        StringBuilder out = new StringBuilder(content.length());
        int start = 0;
        while (start < content.length()) {
            int ts = indexOfMarker(content, "[thinking]", start);
            int gs = indexOfMarker(content, WebSearchTool.TRACE_START, start);
            boolean thinkingNext = ts != -1 && (gs == -1 || ts < gs);
            if (ts == -1 && gs == -1) {
                out.append(content, start, content.length());
                break;
            }
            int at = thinkingNext ? ts : gs;
            if (at > start) out.append(content, start, at);
            if (thinkingNext) {
                int te = indexOfMarker(content, "[/thinking]", at + 10);
                if (te == -1) {
                    // 未闭合（手动打断、或模型没写结束标记）：只丢掉开标签，保留后面的
                    // 正文。原来这里直接 break，等于把「复制 / 选择文本 / 编辑」拿到的
                    // 内容砍掉一大截，和屏幕上看到的不一致。
                    out.append(content, at + 10, content.length());
                    break;
                }
                start = te + 11;
            } else {
                int ge = findToolBlockEnd(content, at + WebSearchTool.TRACE_START.length());
                if (ge == -1) {
                    // 同上：工具块没闭合时保留 payload，不要让整段回答凭空消失
                    out.append(content, at + WebSearchTool.TRACE_START.length(), content.length());
                    break;
                }
                start = ge + WebSearchTool.TRACE_END.length();
            }
        }
        return out.toString().trim();
    }

    /** Render one [tool]...[/tool] payload (a JSON object) as an escaped HTML card. */
    private static String renderToolBlock(String payload) {
        JSONObject json;
        try {
            json = new JSONObject(payload);
        } catch (Exception e) {
            // 不能返回空串：那等于这张卡片凭空消失，用户会以为「刚才明明有一张卡」。
            // 也不回显 payload——里面是工具结果原文，可能几百 KB，也可能带密钥。
            LogUtil.w(TAG, "renderToolBlock: bad JSON len=%d", payload == null ? 0 : payload.length());
            return Strings.get(R.string.messagehtmlrenderer_027)
                    + Strings.get(R.string.messagehtmlrenderer_028)
                    + (payload == null ? 0 : payload.length()) + Strings.get(R.string.messagehtmlrenderer_029);
        }
        String tool = json.optString("tool", "");
        String error = json.optString("error", "");
        boolean isFetch = WebSearchTool.TOOL_FETCH.equals(tool);
        boolean isTime = WebSearchTool.TOOL_TIME.equals(tool);
        boolean isImageSearch = WebSearchTool.TOOL_IMAGE.equals(tool);

        StringBuilder out = new StringBuilder();
        out.append("<div class=\"tool-card\" data-tool-key=\"")
           .append(Integer.toHexString(payload.hashCode())).append("\">");
        // trace 超长被裁剪时留下的说明，见 TraceKit.cap
        if (TraceKit.TRIM_TOOL.equals(tool)) {
            out.append("<div class=\"tool-card-head tool-trim\">")
               .append(esc(json.optString("note", "更早的工具记录已收起")))
               .append("</div></div>");
            return out.toString();
        }
        if (error.length() > 0) {
            boolean isLimit = "limit".equals(tool);
            out.append("<div class=\"tool-card-head\">")
               .append(isLimit ? Strings.get(R.string.messagehtmlrenderer_030)
                       : (isFetch ? Strings.get(R.string.messagehtmlrenderer_031)
                       : (isTime ? Strings.get(R.string.messagehtmlrenderer_032)
                       : (isImageSearch ? Strings.get(R.string.messagehtmlrenderer_033) : Strings.get(R.string.messagehtmlrenderer_034)))))
               .append("</div>")
               .append("<div class=\"tool-error\">").append(esc(error)).append("</div>")
               .append("</div>");
            return out.toString();
        }

        // 时间工具：一行卡片，不折叠
        if (isTime) {
            String dt = json.optString("datetime", "");
            String wd = json.optString("weekday", "");
            String tz = json.optString("timezone", "");
            StringBuilder line = new StringBuilder();
            if (dt.length() > 0) line.append(dt);
            if (wd.length() > 0) { if (line.length() > 0) line.append(' '); line.append(wd); }
            if (tz.length() > 0) { if (line.length() > 0) line.append("（"); line.append(tz).append("）"); }
            out.append(Strings.get(R.string.messagehtmlrenderer_035))
               .append(esc(line.toString())).append("</div></div>");
            return out.toString();
        }

        if (isFetch) {
            String title = json.optString("title", "");
            String url = json.optString("url", "");
            String head = title.length() > 0
                    ? Strings.get(R.string.messagehtmlrenderer_048, esc(title))
                    : (url.length() > 0 ? Strings.get(R.string.messagehtmlrenderer_048, esc(url))
                                        : Strings.get(R.string.messagehtmlrenderer_036));
            out.append(collapsibleHead(head));
            out.append("<div class=\"tool-body\">");
            appendUrlLine(out, url, "", "");
            String content = json.optString("content", "");
            out.append("<div class=\"tool-fetch-content\">").append(esc(content));
            if (json.optBoolean("truncated", false)) out.append(Strings.get(R.string.messagehtmlrenderer_037));
            out.append("</div>");
            out.append("</div>");
            out.append("</div>");
            return out.toString();
        }

        // 图片搜索：默认展开，图片本身就是内容——折叠起来等于什么都没给。
        // 这里也不用 .tool-body：那个 class 被 toggleTool/applyToolStates 接管，
        // 初始渲染时会被统一置成 display:none。
        if (isImageSearch) {
            String query = json.optString("query", "");
            JSONArray imgs = json.optJSONArray("images");
            int n = imgs == null ? 0 : imgs.length();
            out.append(Strings.get(R.string.messagehtmlrenderer_038))
               .append(query.length() > 0 ? "：" + esc(query) : "")
               .append("（").append(n).append(Strings.get(R.string.messagehtmlrenderer_039));
            if (n == 0) {
                String note = json.optString("note", "");
                out.append("<div class=\"tool-empty\">")
                   .append(esc(note.length() > 0 ? note : Strings.get(R.string.messagehtmlrenderer_040))).append("</div>");
            } else {
                out.append("<div class=\"tool-imgs\">");
                for (int i = 0; i < n; i++) {
                    JSONObject item = imgs.optJSONObject(i);
                    if (item == null) continue;
                    String url = item.optString("image_url", "");
                    if (url.length() == 0) continue;
                    String title = item.optString("title", "");
                    // 缩略图用 background-image + cover：Chromium 30 没有 object-fit，
                    // 直接放 <img> 会被拉伸变形。加载失败就露出底色，不出现破图标。
                    // 角标写编号，和模型回答里的 P 号对得上；编号由结果自带的 ref 决定
                    String ref = item.optString("ref", "");
                    out.append("<div class=\"tool-img-cell\"><span class=\"tool-img-ref\">")
                       .append(esc(ref.length() > 0 ? ref : String.valueOf(i + 1))).append("</span>")
                       .append("<div class=\"tool-img-thumb\" data-url=\"")
                       .append(escAttr(url)).append("\" data-title=\"")
                       .append(escAttr(title)).append("\" style=\"background-image:url('")
                       .append(escAttr(cssUrl(url))).append("')\"")
                       // 点击与长按都交给页面脚本：点击把整组图交给查看器翻页，长按弹操作菜单。
                       // 不再直接拼 Android.openRemoteImage('url','title')，否则只读页没有桥，
                       // 且长按菜单拿不到整组图片、无法翻页。
                       .append(" onclick=\"if(window.__openRemoteImg)window.__openRemoteImg(this);return false;\">")
                       .append("></div></div>");
                }
                out.append("</div>");
            }
            out.append("</div>");
            return out.toString();
        }

        String query = json.optString("query", "");
        int count = json.optInt("count", 0);
        JSONArray results = json.optJSONArray("results");
        int n = results == null ? 0 : results.length();
        // 非搜索类工具（HTML 执行、HTTP 请求等）没有 results，旧代码一律套「搜索（0 条）」，
        // 用户看到的就是一张莫名其妙的空搜索卡片。这里按工具类型分派。
        // tool 已在方法开头解析，此处直接复用
        boolean isSearch = tool.length() == 0 || WebSearchTool.TOOL_SEARCH.equals(tool);
        String content = json.optString("content", "");
        String head;
        if (isSearch) {
            int shown = count > 0 ? count : n;
            head = query.length() > 0
                    ? Strings.get(R.string.messagehtmlrenderer_049, esc(query), shown)
                    : Strings.get(R.string.messagehtmlrenderer_041, shown);
        } else {
            String name = esc(tool.length() > 0 ? tool : Strings.get(R.string.messagehtmlrenderer_044));
            head = query.length() > 0
                    ? Strings.get(R.string.messagehtmlrenderer_051, name, esc(query))
                    : Strings.get(R.string.messagehtmlrenderer_050, name);
        }
        out.append(collapsibleHead(head));
        out.append("<div class=\"tool-body\">");
        if (!isSearch && n == 0 && content.length() > 0) {
            // HTML / 代码执行类工具的结果正文直接展示，不再伪装成搜索结果
            out.append("<div class=\"tool-fetch-content\">").append(esc(content))
               .append("</div>");
        } else if (n == 0) {
            out.append("<div class=\"tool-empty\">")
               .append(isSearch ? Strings.get(R.string.messagehtmlrenderer_045) : Strings.get(R.string.messagehtmlrenderer_046)).append("</div>");
        } else {
            for (int i = 0; i < n; i++) {
                JSONObject item = results.optJSONObject(i);
                if (item == null) continue;
                out.append("<div class=\"tool-item\">");
                String url = item.optString("url", "");
                String title = item.optString("title", "");
                if (url.length() > 0) {
                    out.append("<a class=\"tool-title\" href=\"").append(escAttr(url)).append("\">")
                       .append(esc(title.length() > 0 ? title : url)).append("</a>");
                } else {
                    out.append("<span class=\"tool-title\">").append(esc(title)).append("</span>");
                }
                appendUrlLine(out, url, item.optString("site", ""), item.optString("date", ""));
                String summary = item.optString("summary", "");
                if (summary.length() > 0) {
                    out.append("<div class=\"tool-summary\">").append(esc(summary)).append("</div>");
                }
                out.append("</div>");
            }
        }
        out.append("</div>");
        out.append("</div>");
        return out.toString();
    }

    /** Clickable card header whose sibling .tool-body is hidden by default. */
    private static String collapsibleHead(String head) {
        return "<div class=\"tool-card-head tool-head-click\" onclick=\"toggleTool(this)\">"
                + "<span class=\"tool-arrow\">▶</span> " + head
                + Strings.get(R.string.messagehtmlrenderer_047);
    }

    private static void appendUrlLine(StringBuilder out, String url, String site, String date) {
        StringBuilder meta = new StringBuilder();
        if (site.length() > 0) meta.append(site);
        if (date.length() > 0) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append(date);
        }
        if (url.length() > 0) {
            if (meta.length() > 0) meta.append(" · ");
            meta.append(url);
        }
        if (meta.length() > 0) {
            out.append("<div class=\"tool-meta\">").append(esc(meta.toString())).append("</div>");
        }
    }
    public static String esc(String s) {
        return Html.esc(s);
    }

    public static String escAttr(String s) {
        return Html.escAttr(s);
    }

    /**
     * JS 单引号字符串字面量的转义。
     *
     * <p>图片地址与标题来自搜索结果，直接拼进 {@code onclick="Android.x('...')"}
     * 时，一个单引号就能截断语句、改掉整段 DOM 的事件绑定。HTML 属性用双引号包，
     * 所以双引号要转成实体，单引号要加反斜杠。
     */
    static String jsArg(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '\'': sb.append("\\'"); break;
                case '"': sb.append("&quot;"); break;
                case '&': sb.append("&amp;"); break;
                case '<': sb.append("&lt;"); break;
                case '>': sb.append("&gt;"); break;
                case '\n': case '\r': case '\t': sb.append(' '); break;
                // ES5 单引号字面量里 U+2028/2029 仍是行终止符，会截断 onclick
                case '\u2028': sb.append("\\u2028"); break;
                case '\u2029': sb.append("\\u2029"); break;
                default: sb.append(c);
            }
        }
        return sb.toString();
    }

    /**
     * 放进 {@code url('...')} 的地址。
     *
     * <p>单引号与括号会把 CSS 的字符串提前截断，进而让后面整条内联样式失效；
     * URL 里这几个字符本来就该是百分号编码。
     */
    static String cssUrl(String url) {
        if (url == null) return "";
        return url.replace("'", "%27")
                .replace("(", "%28")
                .replace(")", "%29")
                .replace(" ", "%20");
    }
}
