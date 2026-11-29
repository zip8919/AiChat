package xyz.zip8919.app.aichat;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/**
 * 只读的会话内容区：把一段对话按聊天页的样子画出来，供非聊天界面查看历史。
 *
 * <p><b>为什么不做成能点开的链接再跳主界面</b>：主界面是栈底页面，跳过去之后返回键
 * 直接退出应用，调用页（反馈页、工具页）和已填内容全丢。这里就在调用页内部显示，
 * 返回键只是收回这块区域，不会牵动页面栈。
 *
 * <p><b>和聊天页共用一条渲染管线</b>：页面是 {@link MessageHtmlRenderer} 出的一整套
 * HTML 与脚本，WebView 的设置也按聊天页那一份来配（脚本开着、{@code Android} 桥
 * 挂着）。上一版图省事关掉了脚本、又不挂桥，页面里现成的初始化代码取桥时抛错，
 * 设备上表现就是「点开就退」。脚本要跑，但桥换成只读实现：按钮点下去不响应，
 * 不改任何数据。
 *
 * <p>只读：卡片上的菜单、重试、编辑、外链一律不响应；滚动与选中复制照常可用。
 */
final class ConversationReader {

    private static final String TAG = "ConversationReader";

    /** 一次最多画多少条：几千条的老会话整页渲染在 4.4 上会卡十几秒。 */
    private static final int MAX_MESSAGES = 300;

    /** 页面脚本调桥用的名字，与主界面一致。 */
    static final String BRIDGE_NAME = "Android";

    private final Activity activity;
    private final LinearLayout container;
    private final TextView titleView;
    private final TextView metaView;
    private final TextView emptyView;
    private final WebView webView;
    private final Handler ui = new Handler(Looper.getMainLooper());

    /** 每次加载自增，后台渲染回来对不上就丢弃。 */
    private int seq;

    private ConversationReader(Activity activity, LinearLayout container, TextView titleView,
                               TextView metaView, TextView emptyView, WebView webView) {
        this.activity = activity;
        this.container = container;
        this.titleView = titleView;
        this.metaView = metaView;
        this.emptyView = emptyView;
        this.webView = webView;
    }

    /** 建一块内容区并挂到 {@code parent} 末尾；显隐由调用页控制。 */
    static ConversationReader create(Activity activity, LinearLayout parent) {
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView title = new TextView(activity);
        title.setTextSize(15);
        title.getPaint().setFakeBoldText(true);
        title.setTextColor(ThemeTokens.get(activity, ThemeTokens.AC_TEXT));
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), 0);
        root.addView(title);

        TextView meta = new TextView(activity);
        meta.setTextSize(11);
        meta.setTextColor(ThemeTokens.get(activity, ThemeTokens.AC_TEXT_SECONDARY));
        meta.setPadding(dp(activity, 12), dp(activity, 2), dp(activity, 12), dp(activity, 6));
        root.addView(meta);

        TextView empty = new TextView(activity);
        empty.setTextSize(13);
        empty.setTextColor(ThemeTokens.get(activity, ThemeTokens.AC_TEXT_SECONDARY));
        empty.setGravity(android.view.Gravity.CENTER);
        empty.setPadding(dp(activity, 12), dp(activity, 32), dp(activity, 12), 0);
        root.addView(empty);

        WebView wv = new WebView(activity);
        wv.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        // 与聊天页同一份设置：页面脚本按这些前提写的，少一项就可能整段不执行
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDefaultTextEncodingName("UTF-8");
        s.setBuiltInZoomControls(false);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setAllowFileAccess(true);
        s.setAllowFileAccessFromFileURLs(true);
        // 只读桥：页面里的按钮点了不响应，数据一条都改不了
        wv.addJavascriptInterface(new QuietBridge(), BRIDGE_NAME);
        wv.setBackgroundColor(ThemeTokens.get(activity, ThemeTokens.AC_BG));
        // 链接一律不跳转：查看历史时不该把用户带到浏览器
        wv.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return true;
            }

            @Override
            public void onReceivedError(WebView view, int errorCode, String description,
                                        String failingUrl) {
                LogUtil.w(TAG, "webview error: %d %s", errorCode, description);
            }
        });
        root.addView(wv);

        parent.addView(root);
        return new ConversationReader(activity, root, title, meta, empty, wv);
    }

    View root() {
        return container;
    }

    /** 显示一条会话；列表项可能没带正文，这里补读后渲染。 */
    void show(final Conversation conv) {
        if (conv == null) return;
        final int mine = ++seq;
        container.setVisibility(View.VISIBLE);
        titleView.setText(ConversationManager.normalizeTitle(conv.title));
        metaView.setText("");
        emptyView.setVisibility(View.GONE);
        webView.setVisibility(View.INVISIBLE);
        LogUtil.i(TAG, "show: id=%s title=%s", conv.id, conv.title);

        new Thread(new Runnable() {
            public void run() {
                final Conversation full = readQuietly(conv.id);
                final int count = full == null ? 0
                        : Math.min(full.messages == null ? 0 : full.messages.size(), MAX_MESSAGES);
                String page = null;
                if (full != null) page = hydrate(full);
                final String html = page;
                ui.post(new Runnable() {
                    public void run() {
                        if (mine != seq || isGone()) return;
                        if (html == null) {
                            emptyView.setVisibility(View.VISIBLE);
                            emptyView.setText(R.string.conversationmanageractivity_049);
                            return;
                        }
                        metaView.setText(Strings.get(
                                R.string.conversationmanageractivity_051, count));
                        webView.setVisibility(View.VISIBLE);
                        webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
                        LogUtil.i(TAG, "loaded: %d chars, %d messages", html.length(), count);
                    }
                });
            }
        }, "aichat-reader-load").start();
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

    /** 生成整页 HTML。必须在后台线程调用：渲染会跑 markdown、公式、代码高亮。 */
    private static String hydrate(Conversation conv) {
        List<Message> messages = conv.messages;
        if (messages == null) return null;
        if (messages.size() > MAX_MESSAGES) {
            messages = messages.subList(messages.size() - MAX_MESSAGES, messages.size());
        }
        try {
            // 上下文用应用级 Context：页面渲染只读资源，不持有页面
            return MessageHtmlRenderer.buildConversationHtml(
                    messages, 0, Strings.context(), 0, 0, true);
        } catch (Throwable t) {
            LogUtil.w(TAG, "hydrate failed: %s", t.getMessage());
            return null;
        }
    }

    void hide() {
        seq++;
        container.setVisibility(View.GONE);
        webView.loadUrl("about:blank");
    }

    /** 标题被改名时只换标题，正文不必重新渲染。 */
    void updateTitle(String title) {
        titleView.setText(ConversationManager.normalizeTitle(title));
    }

    void destroy() {
        seq++;
        try {
            webView.stopLoading();
            webView.loadUrl("about:blank");
            webView.removeAllViews();
            webView.destroy();
        } catch (Throwable ignored) {
            // 内核已崩或重复销毁：退出时清理失败不影响页面关闭
        }
    }

    private boolean isGone() {
        if (activity.isFinishing()) return true;
        if (android.os.Build.VERSION.SDK_INT >= 17 && activity.isDestroyed()) return true;
        return false;
    }

    private static int dp(Context ctx, int v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }

    /**
     * 只读期间顶替主界面 {@code Android} 桥。
     *
     * <p>页面脚本里几乎所有交互都写成 {@code if(window.Android)Android.xxx(...)}，
     * 这里给一个什么都不做的实现：按钮点下去不报错、也不改任何数据。
     * 必须是具体类：4.4 的 {@code addJavascriptInterface} 只暴露声明了
     * {@code @JavascriptInterface} 的公有方法，空对象反而会被拦下。
     */
    static final class QuietBridge {
        @JavascriptInterface public void copyCode(String s) { }
        @JavascriptInterface public void saveCode(String lang, String s) { }
        @JavascriptInterface public void importTheme(String s) { }
        @JavascriptInterface public void runJs(String s) { }
        @JavascriptInterface public void previewCode(String lang, String s) { }
        @JavascriptInterface public void messageLongPress(int i) { }
        @JavascriptInterface public void messageMenu(String i) { }
        @JavascriptInterface public void openUrl(String s) { }
        @JavascriptInterface public void retryFailedUserMessage(int i) { }
        @JavascriptInterface public void retryNow() { }
        @JavascriptInterface public void showTableViewer(String s) { }
        @JavascriptInterface public void showImageViewer(String s, String a) { }
        @JavascriptInterface public void loadOlderMessages() { }
        @JavascriptInterface public void setScrollBubble(boolean b) { }
        @JavascriptInterface public void thinkTrace(String s) { }
        @JavascriptInterface public void onRenderLanded(int list, int gen, int seq, int idx) { }
    }
}
