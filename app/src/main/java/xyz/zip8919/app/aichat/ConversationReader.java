package xyz.zip8919.app.aichat;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/**
 * 只读的会话内容区：把一段对话原样列出来，供非聊天界面查看历史。
 *
 * <p><b>为什么不再复用聊天页的 WebView</b>：那条链路依赖整页脚本、{@code window.Android}
 * 桥、外观单例与灌页时序。搬到另一个页面里用，等于把同一个东西再搭一遍，任何一环
 * 没对齐，4.4 的 WebView 就会整段崩掉——用户看到的「点开就退回上一页」就是这么来的。
 * 查看历史只需要「这段对话说了什么」，用系统自带控件就够：稳、快、没有内核依赖。
 *
 * <p>显示规则：用户消息靠右、AI 消息靠左，各自带时间；正文按原文保留换行。
 * 不解析 markdown、不执行任何脚本——只读，也就没有「点了会改数据」的入口。
 */
final class ConversationReader {

    private static final String TAG = "ConversationReader";

    /** 一次最多画多少条：几千条的老会话一次性铺开在 4.4 上要卡住好几秒。 */
    private static final int MAX_MESSAGES = 300;

    private final Activity activity;
    private final LinearLayout container;
    private final TextView titleView;
    private final TextView metaView;
    private final TextView hintView;
    private final LinearLayout body;
    private final Handler ui = new Handler(Looper.getMainLooper());
    /** 气泡底色跟着当前外观走：浅色 / 深色各一套，深色下不能再用浅色气泡压浅色字。 */
    private final boolean dark;

    /** 每次加载自增，后台读回来对不上就丢弃。 */
    private int seq;

    private ConversationReader(Activity activity, LinearLayout container, TextView titleView,
                               TextView metaView, TextView hintView, LinearLayout body,
                               boolean dark) {
        this.activity = activity;
        this.dark = dark;
        this.container = container;
        this.titleView = titleView;
        this.metaView = metaView;
        this.hintView = hintView;
        this.body = body;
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
        title.setEllipsize(TextUtils.TruncateAt.END);
        title.setPadding(dp(activity, 12), dp(activity, 8), dp(activity, 12), 0);
        root.addView(title);

        TextView meta = new TextView(activity);
        meta.setTextSize(11);
        meta.setTextColor(ThemeTokens.get(activity, ThemeTokens.AC_TEXT_SECONDARY));
        meta.setTag(R.id.ac_token_tag, ThemeTokens.AC_TEXT_SECONDARY);
        meta.setPadding(dp(activity, 12), dp(activity, 2), dp(activity, 12), dp(activity, 6));
        root.addView(meta);

        LinearLayout scrollBody = new LinearLayout(activity);
        scrollBody.setOrientation(LinearLayout.VERTICAL);
        scrollBody.setPadding(dp(activity, 10), 0, dp(activity, 10), dp(activity, 10));
        ScrollView scroll = new ScrollView(activity);
        scroll.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        scroll.setFillViewport(false);
        scroll.addView(scrollBody, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll);

        TextView hint = new TextView(activity);
        hint.setTextSize(13);
        hint.setTextColor(ThemeTokens.get(activity, ThemeTokens.AC_TEXT_SECONDARY));
        hint.setTag(R.id.ac_token_tag, ThemeTokens.AC_TEXT_SECONDARY);
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(dp(activity, 12), dp(activity, 32), dp(activity, 12), 0);
        hint.setVisibility(View.GONE);
        root.addView(hint);

        return new ConversationReader(activity, root, title, meta, hint, scrollBody,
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
        body.removeAllViews();
        LogUtil.i(TAG, "show: id=%s title=%s", conv.id, conv.title);

        new Thread(new Runnable() {
            public void run() {
                final Conversation full = readQuietly(conv.id);
                ui.post(new Runnable() {
                    public void run() {
                        if (mine != seq || isGone()) return;
                        paint(full);
                    }
                });
            }
        }, "aichat-reader-load").start();
    }

    /** 把一条会话铺进内容区。全程主线程，只拼装控件，不做解析。 */
    private void paint(Conversation conv) {
        if (conv == null || conv.messages == null || conv.messages.isEmpty()) {
            hintView.setText(R.string.conversationmanageractivity_049);
            hintView.setVisibility(View.VISIBLE);
            return;
        }
        int total = conv.messages.size();
        int from = Math.max(0, total - MAX_MESSAGES);
        metaView.setText(from > 0
                ? Strings.get(R.string.conversationmanageractivity_056, total, MAX_MESSAGES)
                : Strings.get(R.string.conversationmanageractivity_051, total));

        for (int i = from; i < total; i++) {
            addMessage(conv.messages.get(i));
        }
    }

    /**
     * 一条消息：气泡 + 时间。
     *
     * <p>正文按原文显示（保留换行），不做富文本排版：这里是回看，也就不会因为
     * 某条消息里的特殊内容把整页带崩。
     */
    private void addMessage(Message m) {
        if (m == null) return;
        boolean user = m.isUser();
        String text = m.content == null ? "" : m.content;
        if (text.trim().length() == 0) {
            // 只发了附件：给一行说明，不留一个空气泡
            text = Strings.get(R.string.conversationmanageractivity_057);
        }

        TextView bubble = new TextView(activity);
        bubble.setTextSize(13);
        bubble.setTextColor(ThemeTokens.get(activity, ThemeTokens.AC_TEXT));
        // 打上 token：外观一变，ThemeApplier 会按标记把颜色刷成新值，
        // 不再依赖「颜色反查映射表」去猜这个气泡该是什么色。
        bubble.setTag(R.id.ac_token_tag, ThemeTokens.AC_TEXT);
        // 小屏上 13sp 一行贴着行，回看长对话容易串行；行距放宽一点
        bubble.setLineSpacing(dp(activity, 3), 1f);
        bubble.setText(text);
        bubble.setPadding(dp(activity, 10), dp(activity, 8), dp(activity, 10), dp(activity, 8));
        bubble.setBackgroundDrawable(bubbleBackground(user));
        bubble.setMaxWidth(Math.max(dp(activity, 120),
                (activity.getResources().getDisplayMetrics().widthPixels * 88) / 100));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = user ? dp(activity, 32) : 0;
        lp.rightMargin = user ? 0 : dp(activity, 32);

        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setGravity(user ? Gravity.END : Gravity.START);
        row.setPadding(0, dp(activity, 5), 0, dp(activity, 5));
        row.addView(bubble, lp);

        if (m.timestamp > 0) {
            TextView time = new TextView(activity);
            time.setTextSize(10);
            time.setTextColor(ThemeTokens.get(activity, ThemeTokens.AC_TEXT_SECONDARY));
            time.setText(clock(m.timestamp));
            time.setPadding(0, dp(activity, 2), 0, 0);
            row.addView(time);
        }
        body.addView(row);
    }

    /**
     * 气泡底色：纯色圆角，不引额外图片资源，4.4 上开销小。
     *
     * <p>跟随当前明暗：深色模式原来用的还是浅色气泡，字换成了浅色，气泡也还是浅蓝，
     * 等于浅底浅字，整段看不清。深色下气泡用主题的 AI 气泡色，用户气泡按主色加深一层，
     * 描边取边框色，不写死。
     */
    private android.graphics.drawable.Drawable bubbleBackground(boolean user) {
        int fill;
        int stroke;
        if (dark) {
            int ai = ThemeTokens.getSafe(activity, ThemeTokens.AC_BUBBLE_AI);
            int primary = ThemeTokens.getSafe(activity, ThemeTokens.AC_PRIMARY);
            int border = ThemeTokens.getSafe(activity, ThemeTokens.AC_BORDER);
            fill = user ? blend(ai, primary, 0.35f) : ai;
            stroke = blend(fill, border, 0.6f);
        } else {
            fill = user ? 0xFFE3F2FD : 0xFFF1F3F5;
            stroke = user ? 0xFFBBDEFB : 0xFFE4E7EA;
        }
        android.graphics.drawable.GradientDrawable g =
                new android.graphics.drawable.GradientDrawable();
        g.setCornerRadius(10);
        g.setColor(fill);
        g.setStroke(1, stroke);
        return g;
    }

    /** 按比例把 {@code to} 混进 {@code from}：0 = 全是 from，1 = 全是 to。 */
    private static int blend(int from, int to, float ratio) {
        int a = (int) (((to >>> 24) & 0xFF) * ratio + ((from >>> 24) & 0xFF) * (1 - ratio));
        int r = (int) (((to >> 16) & 0xFF) * ratio + ((from >> 16) & 0xFF) * (1 - ratio));
        int g = (int) (((to >> 8) & 0xFF) * ratio + ((from >> 8) & 0xFF) * (1 - ratio));
        int b = (int) ((to & 0xFF) * ratio + (from & 0xFF) * (1 - ratio));
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static boolean isDark(Activity a) {
        try {
            return AppearanceManager.getInstance(a).isDark();
        } catch (Throwable t) {
            return false;
        }
    }

    private static String clock(long ts) {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.setTimeInMillis(ts);
        int h = c.get(java.util.Calendar.HOUR_OF_DAY);
        int mi = c.get(java.util.Calendar.MINUTE);
        return (h < 10 ? "0" + h : String.valueOf(h)) + ":"
                + (mi < 10 ? "0" + mi : String.valueOf(mi));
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
        body.removeAllViews();
    }

    /**
     * 建区时的明暗与当前不一致。
     *
     * <p>气泡底色是按明暗现算的，不像字色那样能靠 token 刷；明暗变了只能重建，
     * 否则深色下还留着浅色气泡。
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
        body.removeAllViews();
    }

    private boolean isGone() {
        if (activity.isFinishing()) return true;
        if (android.os.Build.VERSION.SDK_INT >= 17 && activity.isDestroyed()) return true;
        return false;
    }

    private static int dp(Context ctx, int v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }
}
