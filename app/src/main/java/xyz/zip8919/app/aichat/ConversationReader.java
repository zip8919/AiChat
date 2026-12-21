package xyz.zip8919.app.aichat;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;


/**
 * 只读的会话内容区：把一段对话按聊天页那套排版渲染出来，供别的页面回看历史。
 *
 * <p><b>为什么不用纯 TextView 列气泡</b>：历史上的回答是 markdown，带表格、代码块、
 * 公式、工具卡片、来源折叠。纯文本控件只会把 {@code **加粗**}、{@code |---|}、
 * {@code $$…$$} 原样吐出来——「看历史」和「看天书」没区别。这里直接复用聊天页的
 * {@link MessageHtmlRenderer} + {@link MarkdownPipeline#buildPage}，markdown、代码高亮、
 * 公式位图、表格、来源都与聊天页一致，配色也走同一套主题 token。
 *
 * <p><b>为什么不会再闪退</b>：早期版本把聊天页的 WebView 连交互脚本一起搬过来，
 * 依赖整页脚本、{@code window.Android} 桥与灌页时序，任何一环没对齐就整页崩。
 * 现在页面按 {@code readOnly=true} 构建：脚本只剩
 * {@link RendererAssets#STATIC_JS}（把桥接函数全部换成空实现）加静态排版，
 * <b>不注册任何 JavascriptInterface</b>，链接点击由本类的 WebViewClient 收口，
 * 页面里没有任何一条路径能回到 Java 侧改数据。
 *
 * <p>显示规则：用户消息靠右、AI 消息靠左，与会话列表共用同一份明暗配色；
 * 内容区不接收焦点、不参与编辑，纯粹用来读。
 */
final class ConversationReader {

    private static final String TAG = "ConversationReader";

    /** 一次最多画多少条：几千条的老会话一次性铺开在 4.4 上要卡住好几秒。 */
    private static final int MAX_MESSAGES = 300;

    /**
     * 页面点「放大」时回宿主用的自定义地址前缀。与
     * {@link RendererAssets#READONLY_JS} 里的 {@code toView()} 一一对应，
     * 改一边必须改另一边。用自定义 scheme 而不是 JS 桥：桥一旦注册，
     * 页面就又能改数据，而只读视图的底线是页面碰不到 Java。
     */
    private static final String VIEW_SCHEME = "aichat-view:";

    /*
     * 2026-03 之后的改动：正文改由 WebView 渲染。
     *
     * 铁律（踩过两次，都是整页退回上一页）：
     *   1. 页面一律 readOnly 构建，绝不 registerJavascriptInterface；
     *   2. WebView 只能挂进本类自己的 FrameLayout，外部拿 root() 挂载整块容器，
     *      绝不能把 WebView 直接 addView 到第二个父容器（重复挂载必抛
     *      IllegalStateException，用户看到的就是「点开就闪退」）。
     */

    private final Activity activity;
    private final LinearLayout container;
    private final TextView titleView;
    private final TextView metaView;
    private final TextView hintView;
    private final FrameLayout bodyHolder;
    private final ProgressBar progress;
    /** 当前这一版正文；换会话时 destroy 掉，避免 4.4 上残留的 WebView 占内存。 */
    private WebView web;
    private final Handler ui = new Handler(Looper.getMainLooper());
    /** 正文用哪套明暗画：换色时必须重灌整页，公式位图的字色在出图时就定死了。 */
    private final boolean dark;

    /** 每次加载自增，后台读回来对不上就丢弃。 */
    private int seq;

    /**
     * 点公式 / 表格 / 图片时的全屏预览。与聊天页共用同一个实现，
     * 懒建：只回看不下钻的用户一辈子也用不到它。
     */
    private ViewerController viewer;

    /**
     * 当前这一版渲染的消息列表（绝对下标与页面 {@code data-idx} 一致）。
     *
     * <p>附件点击只回传「消息下标 + 附件下标」两个数字，正文仍从这里取：
     * 页面拿不到会话内容，也改不了会话数据。换会话时随 {@link #paint} 一起替换。
     */
    private List<Message> currentMessages;

    private ConversationReader(Activity activity, LinearLayout container, TextView titleView,
                               TextView metaView, TextView hintView, FrameLayout bodyHolder,
                               ProgressBar progress, boolean dark) {
        this.activity = activity;
        this.dark = dark;
        this.container = container;
        this.titleView = titleView;
        this.metaView = metaView;
        this.hintView = hintView;
        this.bodyHolder = bodyHolder;
        this.progress = progress;
    }

    /**
     * 建一块内容区。这里只负责把控件搭好，不挂到任何父容器上：
     * 调用方要把它插到列表下方并给一份权重布局参数，挂载由调用方完成。
     * 若在这里先 {@code addView} 一次、调用方再 {@code addView} 一次，
     * 同一个 View 就有了两个父容器，框架直接抛
     * {@code IllegalStateException: The specified child already has a parent}。
     */
    static ConversationReader create(Activity activity) {
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView title = new TextView(activity);
        title.setTextSize(15);
        title.getPaint().setFakeBoldText(true);
        title.setTextColor(ThemeTokens.get(activity, ThemeTokens.AC_TEXT));
        title.setTag(R.id.ac_token_tag, ThemeTokens.AC_TEXT);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), 0);
        root.addView(title);

        TextView meta = new TextView(activity);
        meta.setTextSize(11);
        meta.setTextColor(ThemeTokens.get(activity, ThemeTokens.AC_TEXT_SECONDARY));
        meta.setTag(R.id.ac_token_tag, ThemeTokens.AC_TEXT_SECONDARY);
        meta.setPadding(dp(activity, 12), dp(activity, 2), dp(activity, 12), dp(activity, 6));
        root.addView(meta);

        // 正文槽位：WebView 与「空会话」提示、加载圈都在这一层里叠放，
        // 换会话时只替换 WebView，外面的布局参数不动。
        FrameLayout holder = new FrameLayout(activity);
        holder.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        root.addView(holder);

        // 空会话提示：没有正文可渲染时给一句话，不留一块白屏
        ScrollView scroll = new ScrollView(activity);
        scroll.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        scroll.setFillViewport(true);
        LinearLayout scrollBody = new LinearLayout(activity);
        scrollBody.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(scrollBody, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        holder.addView(scroll);
        TextView hint = new TextView(activity);
        hint.setTextSize(13);
        hint.setTextColor(ThemeTokens.get(activity, ThemeTokens.AC_TEXT_SECONDARY));
        hint.setTag(R.id.ac_token_tag, ThemeTokens.AC_TEXT_SECONDARY);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(dp(activity, 12), dp(activity, 32), dp(activity, 12), 0);
        // 这里曾经直接 setText(R.string.activity_conversation_manager_010)，
        // 而那条是选择栏上「删除选中」按钮的文案，于是空会话提示里也冒出「删除选中」。
        hint.setText(R.string.conversationmanageractivity_061);
        scrollBody.addView(hint);

        ProgressBar bar = new ProgressBar(activity);
        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        barLp.gravity = Gravity.CENTER;
        holder.addView(bar, barLp);

        // 加载圈与提示叠在 WebView 之上但默认隐藏；WebView 后加进来，盖住它们。
        // 提示先写一句「正在排版…」：WebView 没出画之前它就是空会话的样子，
        // 空着会让人以为这段对话是空的。
        hint.setVisibility(View.GONE);
        bar.setVisibility(View.GONE);

        return new ConversationReader(activity, root, title, meta, hint, holder, bar,
                isDark(activity));
    }

    View root() {
        return container;
    }

    /** 显示一条会话；列表项可能没带正文，这里补读后再画。 */
    void show(final Conversation conv) {
        if (conv == null) return;
        final int mine = ++seq;
        container.setVisibility(View.VISIBLE);
        titleView.setText(ConversationManager.normalizeTitle(conv.title));
        metaView.setText("");
        hintView.setVisibility(View.GONE);
        // 先清掉上一条的正文：宽屏上「点开第二条时第一条还留在下面」就是这么来的
        dropWeb();
        setBusy(true);
        LogUtil.i(TAG, "show: id=%s title=%s", conv.id, conv.title);

        new Thread(new Runnable() {
            public void run() {
                final Conversation full = readQuietly(conv.id);
                ui.post(new Runnable() {
                    public void run() {
                        // 换会话 / 关页之后迟到的结果一律丢弃，不然后画的会盖掉当前这条
                        if (mine != seq || isGone()) return;
                        paint(full);
                    }
                });
            }
        }, "aichat-reader-load").start();
    }

    /**
     * 把一条会话渲染进内容区。
     *
     * <p>拼页在后台线程完成：{@link MessageHtmlRenderer#buildConversationHtml} 要把
     * markdown 逐条解析、公式逐条出图，几百条的老会话在主线程上就是几百毫秒的卡顿。
     * 拼好的字符串回到主线程只做一次 {@code loadDataWithBaseURL}。
     */
    private void paint(final Conversation conv) {
        if (conv == null || conv.messages == null || conv.messages.isEmpty()) {
            setBusy(false);
            hintView.setText(R.string.conversationmanageractivity_049);
            hintView.setVisibility(View.VISIBLE);
            return;
        }
        final List<Message> all = conv.messages;
        currentMessages = all;
        final int total = all.size();
        final int from = Math.max(0, total - MAX_MESSAGES);
        metaView.setText(from > 0
                ? Strings.get(R.string.conversationmanageractivity_056, total, MAX_MESSAGES)
                : Strings.get(R.string.conversationmanageractivity_051, total));

        final int mine = seq;
        new Thread(new Runnable() {
            public void run() {
                final String page;
                try {
                    // readOnly=true：页面脚本换成不带交互的那一套，卡片按钮、上滑加载、
                    // 长按菜单全部变成空实现，也就不会去找 window.Android。
                    page = buildPage(all, from);
                } catch (Throwable t) {
                    LogUtil.w(TAG, "buildConversationHtml failed: %s", t.getMessage());
                    ui.post(new Runnable() {
                        public void run() {
                            if (mine != seq || isGone()) return;
                            setBusy(false);
                            hintView.setText(R.string.conversationmanageractivity_059);
                            hintView.setVisibility(View.VISIBLE);
                        }
                    });
                    return;
                }
                ui.post(new Runnable() {
                    public void run() {
                        if (mine != seq || isGone()) return;
                        bindWeb(page);
                    }
                });
            }
        }, "aichat-reader-paint").start();
    }

    /**
     * 拼这一版只读页面。
     *
     * <p>公式（jlatexmath）与 markdown 解析都可能在少数消息上抛错——公式渲染失败本身
     * 有降级，但类初始化失败这类问题会直接打断整页。这里分两段兜：先按带公式的完整
     * 方式拼；抛错就退回「把公式替换成源码文本」的简化副本再拼一次。宁可公式显示成
     * 源码，也不能让整段对话变成一句「读不出来」。
     */
    private String buildPage(List<Message> all, int from) {
        try {
            return MessageHtmlRenderer.buildConversationHtml(all, from, activity, 1, 0, true);
        } catch (Throwable first) {
            LogUtil.w(TAG, "full page failed (%s), retry without math", first.getMessage());
            return MessageHtmlRenderer.buildConversationHtml(
                    stripMath(all, from), 0, activity, 1, 0, true);
        }
    }

    /**
     * 把公式定界符换成行内代码，让 LaTeX 源码排得整齐一点。
     *
     * <p>只在兜底路径上用：公式渲染整体不可用时，{@code $$…$$} 会原样留着美元符号，
     * 看着像坏掉的文本；换成反引号包里的一点，读起来是「公式没画出来，内容还在」。
     * 只复制这一段用到的字段，不改动会话对象本身。
     */
    private static List<Message> stripMath(List<Message> all, int from) {
        List<Message> copy = new ArrayList<Message>();
        for (int j = from; j < all.size(); j++) {
            Message src = all.get(j);
            if (src == null) continue;
            Message m = new Message(src.role, src.content);
            m.timestamp = src.timestamp;
            m.sources = src.sources;
            m.sendFailed = src.sendFailed;
            m.errorDetail = src.errorDetail;
            if (m.content != null) {
                // 整串扫一遍，不用 String.replace 串六次：每句对话都过一遍，
                // 长回答上那点分配量在 4.4 上是能感觉到的。
                m.content = neutralizeMath(m.content);
            }
            copy.add(m);
        }
        return copy;
    }

    /**
     * 去掉公式定界符 {@code $$} / {@code \[ \]} / {@code \( \)}，换成一对反引号。
     *
     * <p>单个 {@code $} 也一并换掉（含未配对的美元符号）：{@code MathRenderer} 对裸 {@code $} 也认作
     * 行内公式起点，留着等于让兜底路径再撞同一块石头。
     */
    private static String neutralizeMath(String text) {
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (c == '$' && i + 1 < n && text.charAt(i + 1) == '$') {
                out.append('`');
                i += 2;
                continue;
            }
            if (c == '$') {
                out.append('`');
                i++;
                continue;
            }
            if (c == '\\' && i + 1 < n) {
                char d = text.charAt(i + 1);
                if (d == '[' || d == ']' || d == '(' || d == ')') {
                    out.append('`');
                    i += 2;
                    continue;
                }
            }
            out.append(c);
            i++;
        }
        return out.toString();
    }

    /** 建一个只读 WebView 并灌入这一版页面。全程主线程。 */
    private void bindWeb(String page) {
        dropWeb();
        WebView v = new WebView(activity);
        // 只挂进自己的容器：重复挂载是上一版「点开就闪退」的根因
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        v.setLayoutParams(lp);
        v.setBackgroundColor(ThemeTokens.getSafe(activity, ThemeTokens.AC_BG));

        WebSettings s = v.getSettings();
        s.setJavaScriptEnabled(true);        // 静态排版脚本要用；桥不注册，脚本碰不到 Java
        s.setDefaultTextEncodingName("UTF-8");
        s.setBuiltInZoomControls(false);
        s.setSupportZoom(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        // 页面里的公式是 data: URI 位图，不需要任何文件系统权限，一律关掉
        s.setAllowFileAccess(false);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        v.setVerticalScrollBarEnabled(true);
        v.setHorizontalScrollBarEnabled(false);
        // 只读区不抢焦点：手指抬手落在 WebView 上不该弹软键盘或吃掉返回键
        v.setFocusable(false);
        v.setFocusableInTouchMode(false);

        // 白名单桥：只认 view(动作, 载荷)，页面拿不到其它入口（见 ReadonlyBridge）。
        // 名称被 {@link RendererAssets#READONLY_JS} 的 toView() 引用，改名要同步。
        try {
            v.addJavascriptInterface(new ReadonlyBridge(), "AcReadonly");
        } catch (Throwable t) {
            LogUtil.w(TAG, "addJavascriptInterface failed: %s", t.getMessage());
        }
        v.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                // 历史消息里的链接交给系统浏览器/查看器，不在只读页里换页
                openExternally(url);
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                // 只认当前这一版：换会话时旧页的迟到回调不能替新页收圈
                if (web != view) return;
                ViewParent parent = view.getParent();
                if (parent == bodyHolder) setBusy(false);
            }
        });
        // 外观字号：与聊天页同一套缩放，用户调过字号这里也跟着变
        try {
            AppearanceManager am = AppearanceManager.getInstance(activity);
            WebViewRefresher.applyInitialZoom(v, am.getDisplayPercent());
        } catch (Throwable t) {
            LogUtil.w(TAG, "applyInitialZoom failed: %s", t.getMessage());
        }

        bodyHolder.addView(v);
        web = v;
        // 排版期间先隐身：WebView 是异步出画的，先把上一版内容亮出来再换掉，
        // 用户看到的是「闪一下旧会话」，不如一直空着直到这一版画好。
        v.setVisibility(View.INVISIBLE);
        // onPageFinished 在 4.4 上偶尔不来（页面全内联、没有外部资源），
        // 兜个底把加载圈收掉、正文放出来，免得一直转（转着的时候正文是隐身的）。
        // 两个回调都只认「当前这一个 WebView」：只读区共用一个进度圈，用户连点两条会话时，
        // 前一条的迟到回调若照旧收圈，会把后一条还在排版的正文一起亮出来；
        // 反过来若只收圈不亮正文，后一条就停在空白上（「点开没内容」）。
        ui.postDelayed(new Runnable() {
            public void run() {
                if (web != v) return;
                setBusy(false);
            }
        }, 800);
        v.loadDataWithBaseURL(null, page, "text/html", "UTF-8", null);
        LogUtil.d(TAG, "bindWeb: %d chars", page.length());
    }

    /**
     * 页面里点出来的地址统一在这里收口：{@code aichat-view:} 留在本页放大，
     * 其余（http / mailto / file …）交给系统。
     */
    private void openExternally(String url) {
        if (url == null || url.length() == 0 || "about:blank".equals(url)) return;
        if (url.regionMatches(true, 0, VIEW_SCHEME, 0, VIEW_SCHEME.length())) {
            handleViewerUrl(url);
            return;
        }
        try {
            if (url.regionMatches(true, 0, "data:", 0, 5)
                    || url.regionMatches(true, 0, "javascript:", 0, 11)) return;
            Intent it = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            activity.startActivity(it);
        } catch (ActivityNotFoundException e) {
            AcToast.show(activity, Strings.get(R.string.conversationmanageractivity_060));
        } catch (Throwable t) {
            LogUtil.w(TAG, "open url failed: %s", t.getMessage());
        }
    }

    /**
     * 拆 {@code aichat-view:} 地址，按载荷分派到 {@link ViewerController}。
     *
     * <p>协议由 {@link RendererAssets#READONLY_JS} 生成，三段以第一个 {@code :} 分开，
     * 后面整体是 {@code encodeURIComponent} 过的原文（表格 HTML 里有换行和引号，
     * 位置太靠后，只有解码在前、切分在后才不会把 {@code #} 当锚点截掉）：
     * <ul>
     *   <li>{@code url:<地址>} —— 正文链接，交给系统浏览器，不在只读页里换页</li>
     *   <li>{@code table:<表格 HTML>} —— 原样交给表格查看器</li>
     *   <li>{@code image:<序号>|<图片数组 JSON>} —— 交给图片查看器（公式位图也走这里，
     *       查看器按 {@code math} 标记决定是否给「源码」入口）</li>
     *   <li>{@code save:<语言>|<代码正文>} —— 走与聊天页同一个「另存为」流程</li>
     *   <li>{@code att:<消息下标>|<附件下标>} —— 附件卡片，从本页会话数据取正文</li>
     *   <li>{@code remote:<标题>|<地址>} —— 图片搜索卡片的原图，下载后进图片查看器</li>
     *   <li>{@code code:<语言>|<代码正文>} —— 代码块「预览」，进代码预览器</li>
     *   <li>{@code run:js|<代码正文>} —— 代码块「运行」，进脚本运行器</li>
     * </ul>
     *
     * <p>只读页不注册 JS 桥，这条自定义地址是页面回到原生侧的唯一通道，
     * 所以这里必须把畸形输入挡干净：解不开就当没发生，绝不抛到 WebView 的
     * 回调里（4.4 上回调抛异常会直接整页白掉）。
     */
    private void handleViewerUrl(String url) {
        String body = url.substring(VIEW_SCHEME.length());
        String payload;
        try {
            payload = Uri.decode(body);
        } catch (Throwable t) {
            payload = body;
        }
        int cut = payload.indexOf(':');
        if (cut <= 0) return;
        dispatch(payload.substring(0, cut), payload.substring(cut + 1));
    }

    /**
     * 按 {@code 动作:载荷} 分派。地址通道与 JS 桥通道最后都落到这里，
     * 两条路的行为必须一致，改一处即改两处。
     */
    private void dispatch(String kind, String data) {
        try {
            if ("url".equals(kind)) {
                // 正文里的链接：与聊天页同一个出口，交给系统浏览器。
                openExternally(data);
            } else if ("table".equals(kind)) {
                // 只读页在点击当下已把表格换成转圈，这里把页面与点击时间一并交出去
                viewer().showTable(data, tapAt(), web);
            } else if ("image".equals(kind)) {
                int bar = data.indexOf('|');
                if (bar <= 0) return;
                String json = data.substring(bar + 1);
                int idx;
                try {
                    idx = Integer.parseInt(data.substring(0, bar).trim());
                } catch (NumberFormatException e) {
                    return;
                }
                // 公式位图与普通图片走同一条路：交给图片查看器放大，
                // 查看器自己按 math 标记决定要不要显示「源码」入口。
                // 这里不再单独弹源码框——那是两套界面，用户点两处会得到两种结果。
                viewer().showImage(idx, json, tapAt(), web);
            } else if ("remote".equals(kind)) {
                // 图片搜索卡片的原图：载荷是「标题|地址」，标题只在第一个 | 之前。
                // 与聊天页 openRemoteImage 同一个出口（下载→转 data URI→图片查看器），
                // 页面在点击当下已把缩略图换成转圈，查到图后由查看器出画回调收圈。
                int bar = data.indexOf('|');
                if (bar < 0) return;
                openRemoteImage(data.substring(0, bar), data.substring(bar + 1));
            } else if ("code".equals(kind)) {
                // 代码块「预览」：代码预览窗口（与聊天页 previewCode 同一个查看器）
                int bar = data.indexOf('|');
                if (bar < 0) return;
                String lang = data.substring(0, bar).trim();
                String code = data.substring(bar + 1);
                if (code.trim().length() == 0) return;
                viewer().showCode(lang, code, tapAt(), web);
            } else if ("run".equals(kind)) {
                // 代码块「运行」：只接 JS，交给脚本运行器（与聊天页 runJs 同一个出口）
                int bar = data.indexOf('|');
                if (bar < 0) return;
                String code = data.substring(bar + 1);
                if (code.trim().length() == 0) return;
                try {
                    activity.startActivity(MainActivity.newJsRunnerIntent(activity, code, "js"));
                } catch (Throwable t) {
                    LogUtil.w(TAG, "run js failed: %s", t.getMessage());
                }
            } else if ("att".equals(kind)) {
                // 附件：载荷只有「消息下标|附件下标」，正文从本页持有的列表取
                int bar = data.indexOf('|');
                if (bar <= 0) return;
                int mi;
                int ai;
                try {
                    mi = Integer.parseInt(data.substring(0, bar).trim());
                    ai = Integer.parseInt(data.substring(bar + 1).trim());
                } catch (NumberFormatException e) {
                    return;
                }
                openAttachment(mi, ai);
            } else if ("save".equals(kind)) {
                // 代码块「保存」：语言在第一个 | 之前，正文是之后全部。
                // 正文里可能出现 |（位运算、管道、markdown 表格），所以只切第一刀。
                int bar = data.indexOf('|');
                if (bar < 0) return;
                String lang = data.substring(0, bar);
                String code = data.substring(bar + 1);
                if (code.trim().length() == 0) return;
                ExportHelper.saveCode(activity, lang, code);
            }
        } catch (Throwable t) {
            LogUtil.w(TAG, "viewer url failed (%s): %s", kind, t.getMessage());
        }
    }

    /**
     * 图片搜索卡片的缩略图：下载原图 → 转 data URI → 图片查看器。
     *
     * <p>与聊天页 {@code MainActivity.JsBridge.openRemoteImage} 同一个出口。
     * 页面侧在点击当下把缩略图换成转圈；取图失败要把转圈收掉，否则那张卡片停住。
     */
    private void openRemoteImage(final String title, final String url) {
        if (url == null || url.length() == 0) {
            releaseOpenBusy();
            return;
        }
        if (url.startsWith("data:image/")) {
            // 少数结果本身就是 data URI，不必再下载
            showSingleImage(url, title == null ? "" : title);
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                String src = null;
                String err = null;
                try {
                    src = AttachmentFiles.remoteToDataUri(url, 1600);
                } catch (Exception e) {
                    err = e.getMessage();
                } catch (OutOfMemoryError e) {
                    err = Strings.get(R.string.mainactivity_090);
                }
                final String data = src;
                final String error = err;
                ui.post(new Runnable() {
                    public void run() {
                        if (isGone()) return;
                        if (data == null) {
                            AcToast.showLong(activity, Strings.get(R.string.mainactivity_091,
                                    error == null ? Strings.get(R.string.mainactivity_014) : error));
                            releaseOpenBusy();
                            return;
                        }
                        showSingleImage(data, title == null ? "" : title);
                    }
                });
            }
        }, "aichat-reader-remote").start();
    }

    /** 单张远程图交给图片查看器；页面上的转圈由查看器出画回调（releasePageBusy）收掉。 */
    private void showSingleImage(String src, String alt) {
        try {
            JSONArray arr = new JSONArray();
            JSONObject o = new JSONObject();
            o.put("src", src);
            o.put("alt", alt);
            o.put("type", "raster");
            arr.put(o);
            viewer().showImage(0, arr.toString(), tapAt(), web);
        } catch (Throwable t) {
            LogUtil.w(TAG, "showSingleImage failed: %s", t.getMessage());
            releaseOpenBusy();
        }
    }

    /**
     * 只读页点开附件：图片进图片查看器，文本 / HTML / SVG 进文件查看器。
     *
     * <p>与聊天页 {@code MainActivity#openAttachmentAt} 同一个出口，区别只在数据来源：
     * 这里用本页自己渲染的那份列表，下标与页面 {@code data-idx} 一致。
     * 任何一步取不到都只收掉转圈，不弹错、不把只读页带崩。
     */
    private void openAttachment(int mi, int ai) {
        List<Message> list = currentMessages;
        if (list == null || mi < 0 || mi >= list.size()) {
            releaseOpenBusy();
            return;
        }
        Message m = list.get(mi);
        if (m == null || m.attachments == null || ai < 0 || ai >= m.attachments.size()) {
            releaseOpenBusy();
            return;
        }
        final AttachmentText.File f = m.attachments.get(ai);
        if (f == null) {
            releaseOpenBusy();
            return;
        }
        if (f.isImage()) {
            if (f.path == null || f.path.length() == 0) {
                AcToast.show(activity, Strings.get(R.string.mainactivity_114));
                releaseOpenBusy();
                return;
            }
            new Thread(new Runnable() {
                public void run() {
                    final String src = AttachmentFiles.viewDataUri(f.path);
                    ui.post(new Runnable() {
                        public void run() {
                            if (isGone()) return;
                            if (src == null) {
                                AcToast.showLong(activity, Strings.get(R.string.mainactivity_115));
                                releaseOpenBusy();
                                return;
                            }
                            try {
                                JSONArray arr = new JSONArray();
                                JSONObject o = new JSONObject();
                                o.put("src", src);
                                o.put("alt", f.name);
                                o.put("type", "raster");
                                arr.put(o);
                                // 图片出画后由查看器调 __acOpenDone 收圈（见 ViewerController）
                                viewer().showImage(0, arr.toString(), tapAt(), web);
                            } catch (Throwable t) {
                                LogUtil.w(TAG, "open attachment image failed: %s", t.getMessage());
                                releaseOpenBusy();
                            }
                        }
                    });
                }
            }, "aichat-reader-att").start();
            return;
        }
        // 文本 / HTML / SVG：源码与渲染效果可切换，与聊天页看到的一致
        try {
            viewer().showDocument(f.name, FileKinds.languageOf(f.name), f.content);
        } catch (Throwable t) {
            LogUtil.w(TAG, "open attachment doc failed: %s", t.getMessage());
        }
        // 文件查看器不带页面参数，出画后不会自己收圈：下一帧由这里收掉卡片上的转圈
        ui.postDelayed(new Runnable() {
            public void run() {
                releaseOpenBusy();
            }
        }, 300);
    }

    /** 收起页面上被点元素的「打开中」转圈（与查看器同一个入口与同一份实现）。 */
    private void releaseOpenBusy() {
        WebView v = web;
        if (v == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 19) {
                v.evaluateJavascript("window.__acOpenDone&&window.__acOpenDone()", null);
            } else {
                v.loadUrl("javascript:" + TextKit.forJsUrl(
                        "window.__acOpenDone&&window.__acOpenDone()"));
            }
        } catch (Throwable t) {
            LogUtil.w(TAG, "releaseOpenBusy failed: %s", t.getMessage());
        }
    }

    /**
     * 点击时间。
     *
     * <p>点击时间直接用「现在」：桥与 {@code aichat-view:} 地址都是页面在点击处理函数里
     * 同步交出来的，与真正按下的时刻只差几毫秒。查看器按「刚点过」处理，与聊天页一致。
     */
    private long tapAt() {
        return System.currentTimeMillis();
    }

    /** 懒建：只回看不下钻的用户不占这份开销。 */
    private ViewerController viewer() {
        if (viewer == null) viewer = new ViewerController(activity);
        return viewer;
    }

    /**
     * 只读页回到原生侧的唯一通道。
     *
     * <p>早先走的是 {@code window.location.href='aichat-view:…'} 交给
     * {@code shouldOverrideUrlLoading}，在那台词典笔的 WebView 上根本不触发：
     * 图片、表格、代码点击全靠这条地址，结果是「只读页点了没反应」。只读页原本
     * 不挂 JS 桥是为了让页面碰不到 Java，现在改成白名单桥——只在
     * {@link #handleViewerUrl} 的动作白名单里挑，页面拿不到别的入口。
     *
     * <p>动作都与聊天页同一个实现（{@link ViewerController} / {@link ExportHelper}），
     * 只是调用方不同，语义上仍然改不动会话数据。
     */
    private final class ReadonlyBridge {
        @android.webkit.JavascriptInterface
        public void view(final String viewKind, final String data) {
            if (viewKind == null || data == null) return;
            ui.post(new Runnable() {
                public void run() {
                    dispatch(viewKind, data);
                }
            });
        }
    }

    /** 拆掉当前正文 WebView：先停止加载再摘父、destroy，一步都不能省。 */
    private void dropWeb() {
        WebView v = web;
        web = null;
        if (v == null) return;
        ViewParent p = v.getParent();
        if (p instanceof ViewGroup) ((ViewGroup) p).removeView(v);
        try {
            v.stopLoading();
            v.loadUrl("about:blank");
            v.destroy();
        } catch (Throwable t) {
            LogUtil.w(TAG, "destroy web failed: %s", t.getMessage());
        }
    }

    private void setBusy(boolean busy) {
        if (progress == null) return;
        progress.setVisibility(busy ? View.VISIBLE : View.GONE);
        // 排版期间 WebView 还是上一版的内容（或干脆没有），把它压住，
        // 免得用户先看到旧会话再被换成新的
        WebView v = web;
        if (v != null) v.setVisibility(busy ? View.INVISIBLE : View.VISIBLE);
    }

    private static boolean isDark(Activity a) {
        try {
            return AppearanceManager.getInstance(a).isDark();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 读会话。只读不该因为一条损坏的文件把整个查看页带崩。 */
    private static Conversation readQuietly(String id) {
        try {
            return ConversationManager.getInstance().readConversation(id);
        } catch (Throwable t) {
            LogUtil.w(TAG, "readConversation failed: %s", t.getMessage());
            return null;
        }
    }

    void hide() {
        seq++;
        container.setVisibility(View.GONE);
        dropWeb();
        setBusy(false);
    }

    /**
     * 建区时的明暗与当前不一致。
     *
     * <p>正文里公式是预渲染位图，字色在出图时就画死了；主题 CSS 换了也刷不到图里。
     * 明暗变了只能整页重灌，所以这里报「过期」，由调用页重建。
     */
    boolean isStale() {
        return isDark(activity) != dark;
    }

    /** 标题被改名时只换标题，正文不必重新画。 */
    void updateTitle(String title) {
        titleView.setText(ConversationManager.normalizeTitle(title));
    }

    void destroy() {
        seq++;
        ui.removeCallbacksAndMessages(null);
        dropWeb();
        // 预览对话框独立于正文，Activity 结束时必须一起收，
        // 否则它攥着已销毁的 Activity 和三个 WebView。
        if (viewer != null) {
            viewer.destroy();
            viewer = null;
        }
        hintView.setVisibility(View.GONE);
    }

    private boolean isGone() {
        if (activity.isFinishing()) return true;
        if (Build.VERSION.SDK_INT >= 17 && activity.isDestroyed()) return true;
        return false;
    }

    private static int dp(Context ctx, int v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }
}
