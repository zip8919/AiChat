package xyz.zip8919.app.aichat;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.WebSettings;
import android.webkit.WebView;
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
 * <p><b>为什么不复用 {@code MainActivity} 的 WebView</b>：主界面那份带着流式渲染、
 * 增量追加、代数守卫一整套状态，脱离它单独用要重新接一半的脚本；而查看历史只需要
 * 一次整页渲染。这里用独立的 WebView，内容和聊天页同一条渲染管线
 * （{@link MessageHtmlRenderer}），样式与消息卡片一致。
 *
 * <p>只读：消息卡片里的菜单、重试、编辑入口一律不响应，避免在查看状态下改到别人的对话。
 */
final class ConversationReader {

    private static final String TAG = "ConversationReader";

    /** 一次最多画多少条：几千条的老会话整页渲染在 4.4 上会卡十几秒。 */
    private static final int MAX_MESSAGES = 300;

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
        webView.setBackgroundColor(ThemeTokens.get(activity, ThemeTokens.AC_BG));
    }

    /**
     * 建一块内容区并挂到 {@code parent} 末尾；显隐由调用页控制。
     */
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
        // 只读展示：不执行脚本、不接受输入，页面里的按钮也就点不动
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setBuiltInZoomControls(false);
        s.setDefaultTextEncodingName("UTF-8");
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

        new Thread(new Runnable() {
            public void run() {
                final Conversation full = ConversationManager.getInstance()
                        .readConversation(conv.id);
                final int count = full == null ? 0
                        : Math.min(full.messages == null ? 0 : full.messages.size(), MAX_MESSAGES);
                final String html;
                if (full == null) {
                    html = null;
                } else {
                    html = hydrate(full);
                }
                ui.post(new Runnable() {
                    public void run() {
                        if (mine != seq || activity.isFinishing() || activity.isDestroyed()) return;
                        if (html == null) {
                            emptyView.setVisibility(View.VISIBLE);
                            emptyView.setText(R.string.conversationmanageractivity_049);
                            return;
                        }
                        metaView.setText(Strings.get(
                                R.string.conversationmanageractivity_051, count));
                        webView.setVisibility(View.VISIBLE);
                        webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
                    }
                });
            }
        }, "aichat-reader-load").start();
    }

    /**
     * 生成整页 HTML。必须在后台线程调用：渲染会跑 markdown、公式、代码高亮。
     *
     * <p>表单类控件（重试按钮、输入框）画出来也没法用，直接按文字渲染；
     * 外部图片在反馈页这种场景里多半加载不到，仍保留占位而不是空白。
     */
    private static String hydrate(Conversation conv) {
        List<Message> messages = conv.messages;
        if (messages != null && messages.size() > MAX_MESSAGES) {
            messages = messages.subList(messages.size() - MAX_MESSAGES, messages.size());
        }
        try {
            // 上下文用应用级 Context：页面渲染只读资源，不持有页面
            return MessageHtmlRenderer.buildConversationHtml(messages, 0, Strings.context());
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

    private static int dp(Context ctx, int v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }
}
