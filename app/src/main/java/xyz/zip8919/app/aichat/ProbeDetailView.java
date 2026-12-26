package xyz.zip8919.app.aichat;

import android.content.Context;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 能力测试的详情列表：一个模型一块，四项各一行（标题 + 状态 + AI 回复 + 原因/耗时/Token）。
 *
 * <p><b>为什么抽成公共类</b>：提供商页一键测试和模型列表的批量测试（全部 / 只测未测试 /
 * 多选测试）都要实时展示四项详情；各写一份就会出现一边能看 AI 回复、另一边只有徽标。
 *
 * <p><b>为什么要手动着色</b>：行是运行时 inflate 出来、在 Activity 的整树主题遍历之后
 * 才 addView 的，ThemeApplier 刷不到；不按生效主题设色，深色模式下就是资源默认的浅色字。
 *
 * <p>行尾的「重试」只在该项「未通过」时出现（可只重测这一项）；点击后由
 * {@link RetryListener} 决定重测哪一项，本类不发请求。批量测试进行中可传 null
 * 隐藏重试（由结果弹窗统一重试）。
 */
final class ProbeDetailView {

    /** 点击某一项「重试」时回调：key 是模型的唯一键，index 是四项下标。 */
    interface RetryListener {
        void onRetry(String key, int index);
    }

    /** 一个模型的详情块：四个下标各自保存界面控件与最近一次结论的 Token。 */
    static final class Block {
        final String key;
        final TextView[] status = new TextView[CapabilityProbe.ITEM_COUNT];
        final TextView[] reply = new TextView[CapabilityProbe.ITEM_COUNT];
        final TextView[] note = new TextView[CapabilityProbe.ITEM_COUNT];
        final TextView[] retry = new TextView[CapabilityProbe.ITEM_COUNT];
        final int[] promptTokens = new int[CapabilityProbe.ITEM_COUNT];
        final int[] completionTokens = new int[CapabilityProbe.ITEM_COUNT];
        final int[] totalTokens = new int[CapabilityProbe.ITEM_COUNT];
        final CapabilityProbe.Item[] items = new CapabilityProbe.Item[CapabilityProbe.ITEM_COUNT];

        Block(String key) {
            this.key = key;
        }
    }

    private final Context ctx;
    private final LinearLayout box;
    private RetryListener retryListener;
    private final List<Block> blocks = new ArrayList<Block>();

    ProbeDetailView(Context ctx, LinearLayout box, RetryListener retryListener) {
        this.ctx = ctx;
        this.box = box;
        this.retryListener = retryListener;
    }

    /**
     * 批量测试结束后把重试监听装上：已经判为未通过的行显示「重试」，可以只重测这一项。
     * 测试进行中传 null（等全部跑完再开），避免与批量线程并发改同一条记录。
     */
    void setRetryListener(RetryListener listener) {
        retryListener = listener;
    }

    /** 把块内已经判为未通过的项重新显示「重试」（测试结束后调用一次）。 */
    void showRetryForFailed(Block b) {
        if (b == null) return;
        for (int i = 0; i < CapabilityProbe.ITEM_COUNT; i++) {
            boolean show = retryListener != null && CapabilityProbe.retryable(b.items[i]);
            b.retry[i].setVisibility(show ? View.VISIBLE : View.GONE);
        }
    }

    /** 全部块都按最近结果刷新一遍重试按钮（批量测试结束后调用）。 */
    void refreshRetryButtons() {
        for (int i = 0; i < blocks.size(); i++) showRetryForFailed(blocks.get(i));
    }

    void clear() {
        box.removeAllViews();
        blocks.clear();
    }

    /** 新建一个模型块：标题 + 四行「等待测试」。 */
    Block addBlock(final String key, String label) {
        final Block b = new Block(key);
        int primary = ThemeTokens.get(ctx, ThemeTokens.AC_TEXT);
        int secondary = ThemeTokens.get(ctx, ThemeTokens.AC_TEXT_SECONDARY);
        TextView header = new TextView(ctx);
        header.setText(label);
        header.setTextSize(13);
        header.setTextColor(primary);
        header.setSingleLine(true);
        header.setEllipsize(android.text.TextUtils.TruncateAt.END);
        header.setPadding(0, dp(ctx, 10), 0, 0);
        box.addView(header);
        int[] names = {
                R.string.capabilityprobe_027, R.string.capabilityprobe_028,
                R.string.capabilityprobe_029, R.string.capabilityprobe_030
        };
        LayoutInflater inf = LayoutInflater.from(ctx);
        for (int i = 0; i < CapabilityProbe.ITEM_COUNT; i++) {
            View row = inf.inflate(R.layout.item_model_test, box, false);
            TextView title = (TextView) row.findViewById(R.id.mt_title);
            title.setText(Strings.get(names[i]));
            title.setTextColor(primary);
            TextView st = (TextView) row.findViewById(R.id.mt_status);
            st.setText(Strings.get(R.string.capabilityprobe_031));
            st.setTextColor(secondary);
            TextView rp = (TextView) row.findViewById(R.id.mt_reply);
            rp.setTextColor(secondary);
            TextView nt = (TextView) row.findViewById(R.id.mt_note);
            nt.setTextColor(secondary);
            TextView rt = (TextView) row.findViewById(R.id.mt_retry);
            rt.setText(Strings.get(R.string.capabilityprobe_050));
            rt.setTextColor(ThemeTokens.get(ctx, ThemeTokens.AC_PRIMARY));
            rt.setVisibility(View.GONE);
            final int idx = i;
            rt.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (retryListener != null) retryListener.onRetry(b.key, idx);
                }
            });
            b.status[i] = st;
            b.reply[i] = rp;
            b.note[i] = nt;
            b.retry[i] = rt;
            box.addView(row);
        }
        blocks.add(b);
        return b;
    }

    Block find(String key) {
        if (key == null) return null;
        for (int i = 0; i < blocks.size(); i++) {
            if (key.equals(blocks.get(i).key)) return blocks.get(i);
        }
        return null;
    }

    /** 该项开始测试：状态改回「测试中…」，清掉上次回复、原因、用量与重试按钮。 */
    void reset(Block b, int index) {
        if (b == null || index < 0 || index >= CapabilityProbe.ITEM_COUNT) return;
        b.status[index].setText(Strings.get(R.string.capabilityprobe_032));
        b.status[index].setTextColor(ThemeTokens.get(ctx, ThemeTokens.AC_TEXT_SECONDARY));
        b.reply[index].setText("");
        b.reply[index].setVisibility(View.GONE);
        b.note[index].setText("");
        b.note[index].setVisibility(View.GONE);
        b.retry[index].setVisibility(View.GONE);
        b.promptTokens[index] = 0;
        b.completionTokens[index] = 0;
        b.totalTokens[index] = 0;
    }

    /**
     * 自动重试等待中：状态行改成「自动重试中…」，原因行显示「遇到 HTTP 429，1 秒后自动重试…」，
     * 让用户看到进度而不是像卡住；等待期间照样可以点弹窗/页面上的停止。
     */
    void waiting(Block b, int index, String text) {
        if (b == null || index < 0 || index >= CapabilityProbe.ITEM_COUNT) return;
        b.status[index].setText(Strings.get(R.string.capabilityprobe_057));
        b.status[index].setTextColor(0xFFB26A00);
        b.note[index].setText(text == null ? "" : text);
        b.note[index].setVisibility(text == null || text.length() == 0 ? View.GONE : View.VISIBLE);
        b.retry[index].setVisibility(View.GONE);
    }

    /** 流式回复片段：直接显示在状态下方的回复行。 */
    void reply(Block b, int index, String reply) {
        if (b == null || index < 0 || index >= CapabilityProbe.ITEM_COUNT) return;
        b.reply[index].setText(reply == null || reply.length() == 0 ? ""
                : Strings.get(R.string.capabilityprobe_059, reply));
        b.reply[index].setVisibility(reply == null || reply.length() == 0
                ? View.GONE : View.VISIBLE);
    }

    /** 单项完成：状态 + 颜色 + AI 回复 + 原因/耗时/Token + 是否显示重试。 */
    void done(Block b, int index, CapabilityProbe.Item item) {
        if (b == null || item == null || index < 0 || index >= CapabilityProbe.ITEM_COUNT) return;
        int color;
        if (item.skipped || item.pass == null) {
            color = ThemeTokens.get(ctx, ThemeTokens.AC_TEXT_SECONDARY);
        } else {
            color = item.pass.booleanValue() ? 0xFF2E7D32 : 0xFFC62828;
        }
        b.status[index].setText(CapabilityProbe.stateIcon(item) + " "
                + CapabilityProbe.stateText(item));
        b.status[index].setTextColor(color);
        if (item.reply != null && item.reply.length() > 0) {
            b.reply[index].setText(Strings.get(R.string.capabilityprobe_059, item.reply));
            b.reply[index].setVisibility(View.VISIBLE);
        } else {
            b.reply[index].setVisibility(View.GONE);
        }
        StringBuilder note = new StringBuilder();
        if (item.note != null && item.note.length() > 0) note.append(item.note);
        if (item.ms > 0) {
            if (note.length() > 0) note.append(" · ");
            note.append(item.ms).append(" ms");
        }
        String tokens = CapabilityProbe.tokenText(item);
        if (tokens.length() > 0) {
            if (note.length() > 0) note.append(" · ");
            note.append(tokens);
        }
        if (note.length() > 0) {
            b.note[index].setText(note.toString());
            b.note[index].setVisibility(View.VISIBLE);
        } else {
            b.note[index].setVisibility(View.GONE);
        }
        b.promptTokens[index] = item.promptTokens;
        b.completionTokens[index] = item.completionTokens;
        b.totalTokens[index] = item.totalTokens;
        b.items[index] = item;
        boolean showRetry = retryListener != null && CapabilityProbe.retryable(item);
        b.retry[index].setVisibility(showRetry ? View.VISIBLE : View.GONE);
    }

    int totalTokens() {
        int n = 0;
        for (int i = 0; i < blocks.size(); i++) {
            for (int j = 0; j < CapabilityProbe.ITEM_COUNT; j++) n += blocks.get(i).totalTokens[j];
        }
        return n;
    }

    int promptTokens() {
        int n = 0;
        for (int i = 0; i < blocks.size(); i++) {
            for (int j = 0; j < CapabilityProbe.ITEM_COUNT; j++) n += blocks.get(i).promptTokens[j];
        }
        return n;
    }

    int completionTokens() {
        int n = 0;
        for (int i = 0; i < blocks.size(); i++) {
            for (int j = 0; j < CapabilityProbe.ITEM_COUNT; j++) n += blocks.get(i).completionTokens[j];
        }
        return n;
    }

    private static int dp(Context c, int v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }
}
