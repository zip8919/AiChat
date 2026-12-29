package xyz.zip8919.app.aichat;

import android.content.Context;
import android.graphics.Typeface;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 能力测试的详情列表：一个模型一块，块内是一张「项目 / 结果 / 用量」的小表。
 *
 * <p><b>为什么抽成公共类</b>：提供商页一键测试和模型列表的批量测试（全部 / 只测未测试 /
 * 多选测试）都要实时展示四项详情；各写一份就会出现一边能看 AI 回复、另一边只有徽标。
 *
 * <p><b>为什么要手动着色</b>：行是运行时 inflate 出来、在 Activity 的整树主题遍历之后
 * 才 addView 的，ThemeApplier 刷不到；不按生效主题设色，深色模式下就是资源默认的浅色字。
 *
 * <p><b>为什么默认折叠「等待测试」与「全部通过」</b>：批量测试一次列出很多模型，
 * 等待中的每块占四行表格，没轮到的模型把整页撑满；全部通过的也已经没有操作要做。
 * 折叠后标题下仍显示状态，全部通过还带本次用量，点标题行随时展开看四项表格与回复。
 * 测试进行中会自动展开当前模型，判定出现未通过时保持展开（行尾可单项重试）。
 *
 * <p>行尾的动作按钮随状态变化：正在测试或 429 自动重试等待时显示「停止」；
 * 未通过、未判定、已停止或未配置 Key 显示「重试」；因基础未通过被跳过的项显示「测试」（可单项补测）。
 * 点击后由 {@link RetryListener} 决定做什么，本类不发请求。
 */
final class ProbeDetailView {

    /** 点击某一项的行尾按钮时回调：key 是模型的唯一键，index 是四项下标。 */
    interface RetryListener {
        /** 「重试」/「测试」：单项重测或补测。 */
        void onRetry(String key, int index);

        /** 「停止」：正在测试或 429 重试等待中，用户要求停下。 */
        default void onStop(String key, int index) { }
    }

    /** 一个模型的详情块：折叠标题、状态行、四项表格控件与最近一次结论。 */
    static final class Block {
        final String key;
        LinearLayout body;
        TextView summary;
        TextView toggle;
        boolean expanded;
        /** 本轮测试已结束（正常跑完或中途停止）：未补完的块不再显示「测试中」。 */
        boolean halted;
        /** 未配置 Key：不进测试流程，四项都显示「未配置 Key」，只提示去补 Key 可单项重试。 */
        boolean noKey;
        final TextView[] status = new TextView[CapabilityProbe.ITEM_COUNT];
        final TextView[] reply = new TextView[CapabilityProbe.ITEM_COUNT];
        final TextView[] note = new TextView[CapabilityProbe.ITEM_COUNT];
        final TextView[] retry = new TextView[CapabilityProbe.ITEM_COUNT];
        /** 每项当前行尾按钮的动作（ACTION_*）；界面按它决定文案与点击行为。 */
        final int[] action = new int[CapabilityProbe.ITEM_COUNT];
        final TextView[] usage = new TextView[CapabilityProbe.ITEM_COUNT];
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

    /** 按该项结论刷新行尾按钮（测试/重试/隐藏）。 */
    void showRetryForFailed(Block b) {
        if (b == null) return;
        for (int i = 0; i < CapabilityProbe.ITEM_COUNT; i++) {
            if (b.items[i] == null && b.halted) {
                // 中途停止后从未得出结果的项：保留「已停止」状态，按钮补成「重试」
                if (b.action[i] == CapabilityProbe.ACTION_NONE) {
                    b.action[i] = CapabilityProbe.ACTION_RETRY;
                    applyAction(b, i);
                }
                continue;
            }
            b.action[i] = CapabilityProbe.actionOf(b.items[i]);
            applyAction(b, i);
        }
    }

    /** 把某行的按钮文案与显隐按 b.action[i] 落到控件上。 */
    private void applyAction(Block b, int i) {
        if (b == null || i < 0 || i >= CapabilityProbe.ITEM_COUNT) return;
        int action = b.action[i];
        String text = CapabilityProbe.actionText(action);
        boolean show = action != CapabilityProbe.ACTION_NONE && text.length() > 0
                && retryListener != null;
        b.retry[i].setText(text);
        b.retry[i].setVisibility(show ? View.VISIBLE : View.GONE);
    }

    /** 全部块都按最近结果刷新一遍重试按钮（批量测试结束后调用）。 */
    void refreshRetryButtons() {
        for (int i = 0; i < blocks.size(); i++) showRetryForFailed(blocks.get(i));
    }

    /** 一条「待重试」：哪个模型的哪一项。批量重试按界面顺序逐条排队。 */
    static final class Pending {
        final String key;
        final int index;

        Pending(String key, int index) {
            this.key = key;
            this.index = index;
        }
    }

    /**
     * 收集「可以重试」的项（未通过 / 未判定 / 已停止 / 未配置 Key 的项），
     * 批量重试时一次性把这些项按原来的顺序重新跑一遍。
     *
     * <p>没有结论对象（{@code items[i] == null}）但本轮已停止的块也要收进来：
     * 它在界面上显示的是「已停止 · 重试」，本来就能单条点，批量重试同样要覆盖。
     *
     * @return 模型 key 与项下标的配对，按界面顺序；空表示没有可重试的项
     */
    List<Pending> retryableItems() {
        List<Pending> out = new ArrayList<Pending>();
        for (int i = 0; i < blocks.size(); i++) {
            Block b = blocks.get(i);
            if (b.noKey) {
                // 未配置 Key 的块：四项都标着「未配置 Key」，补好 Key 后批量重试也只重测
                // 「基础连通」——基础过了后面三项才有意义，逐项全塞进去等于白跑请求
                out.add(new Pending(b.key, CapabilityProbe.ITEM_BASIC));
                continue;
            }
            for (int j = 0; j < CapabilityProbe.ITEM_COUNT; j++) {
                if (b.action[j] == CapabilityProbe.ACTION_RETRY) {
                    out.add(new Pending(b.key, j));
                }
            }
        }
        return out;
    }

    /**
     * 未配置 Key：四个子项直接标成「未配置 Key」（不再停在「等待测试」），行尾给「重试」——
     * 用户去补好 Key 后，不必重新批量测试也能在这一行单独重测；不发请求，消耗为 0。
     */
    void markNoKey(Block b) {
        if (b == null) return;
        int secondary = ThemeTokens.get(ctx, ThemeTokens.AC_TEXT_SECONDARY);
        b.noKey = true;
        b.halted = true;
        String noKey = Strings.get(R.string.capabilityprobe_081);
        String tip = Strings.get(R.string.capabilityprobe_084);
        for (int i = 0; i < CapabilityProbe.ITEM_COUNT; i++) {
            b.status[i].setText(noKey);
            b.status[i].setTextColor(secondary);
            b.usage[i].setText("");
            b.reply[i].setText("");
            b.reply[i].setVisibility(View.GONE);
            b.note[i].setText(tip);
            b.note[i].setVisibility(View.VISIBLE);
            b.totalTokens[i] = 0;
            b.action[i] = CapabilityProbe.ACTION_RETRY;
            applyAction(b, i);
        }
        updateSummary(b);
    }

    /**
     * 本轮测试结束（跑完或停止）时调用：没跑完的块把状态行从「测试中 d/4」改成
     * 「已停止」，避免停下后标题还像在跑；其中从未得出结果的项也标成「已停止」
     * 并给「重试」按钮，用户可以单项补测，不会一直挂在「等待测试」上。
     */
    void finishRun() {
        int secondary = ThemeTokens.get(ctx, ThemeTokens.AC_TEXT_SECONDARY);
        for (int i = 0; i < blocks.size(); i++) {
            Block b = blocks.get(i);
            b.halted = true;
            for (int j = 0; j < CapabilityProbe.ITEM_COUNT; j++) {
                if (b.items[j] != null) continue;
                b.status[j].setText("— " + Strings.get(R.string.capabilityprobe_037));
                b.status[j].setTextColor(secondary);
                if (b.note[j].getText().length() == 0) {
                    b.note[j].setText(Strings.get(R.string.capabilityprobe_047));
                    b.note[j].setVisibility(View.VISIBLE);
                }
                b.action[j] = CapabilityProbe.ACTION_RETRY;
                applyAction(b, j);
            }
            updateSummary(b);
        }
    }

    void clear() {
        box.removeAllViews();
        blocks.clear();
    }

    /** 表格表头：项目 / 结果 / 用量，三列权重与单行一致，保证上下对齐。 */
    static View tableHead(Context ctx) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(ctx, 2), 0, dp(ctx, 2));
        int color = ThemeTokens.get(ctx, ThemeTokens.AC_TEXT_SECONDARY);
        row.addView(headCell(ctx, Strings.get(R.string.capabilityprobe_060), 4f, color, Gravity.LEFT));
        row.addView(headCell(ctx, Strings.get(R.string.capabilityprobe_061), 3f, color, Gravity.LEFT));
        row.addView(headCell(ctx, Strings.get(R.string.capabilityprobe_062), 3f, color, Gravity.RIGHT));
        return row;
    }

    private static TextView headCell(Context ctx, String text, float weight, int color, int gravity) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(11);
        tv.setTypeface(tv.getTypeface(), Typeface.BOLD);
        tv.setTextColor(color);
        tv.setGravity(gravity);
        tv.setSingleLine(true);
        tv.setPadding(0, dp(ctx, 1), 0, dp(ctx, 1));
        tv.setLayoutParams(new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight));
        return tv;
    }

    /** 新建一个模型块：可点击的标题 + 状态行（默认折叠），展开后是四项表格。 */
    Block addBlock(final String key, String label) {
        final Block b = new Block(key);
        int primary = ThemeTokens.get(ctx, ThemeTokens.AC_TEXT);
        int secondary = ThemeTokens.get(ctx, ThemeTokens.AC_TEXT_SECONDARY);
        LinearLayout blockBox = new LinearLayout(ctx);
        blockBox.setOrientation(LinearLayout.VERTICAL);

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.VERTICAL);
        head.setPadding(0, dp(ctx, 8), 0, dp(ctx, 2));
        LinearLayout titleRow = new LinearLayout(ctx);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView header = new TextView(ctx);
        header.setText(label);
        header.setTextSize(13);
        header.setTextColor(primary);
        header.setSingleLine(true);
        header.setEllipsize(android.text.TextUtils.TruncateAt.END);
        titleRow.addView(header, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        TextView toggle = new TextView(ctx);
        toggle.setTextSize(11);
        toggle.setTextColor(ThemeTokens.get(ctx, ThemeTokens.AC_PRIMARY));
        toggle.setPadding(dp(ctx, 8), dp(ctx, 2), 0, dp(ctx, 2));
        titleRow.addView(toggle, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        head.addView(titleRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        TextView summary = new TextView(ctx);
        summary.setTextSize(12);
        summary.setTextColor(secondary);
        summary.setSingleLine(true);
        summary.setEllipsize(android.text.TextUtils.TruncateAt.END);
        head.addView(summary, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        head.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                setExpanded(b, !b.expanded);
            }
        });
        blockBox.addView(head);

        LinearLayout body = new LinearLayout(ctx);
        body.setOrientation(LinearLayout.VERTICAL);
        body.addView(tableHead(ctx));
        int[] names = {
                R.string.capabilityprobe_027, R.string.capabilityprobe_028,
                R.string.capabilityprobe_029, R.string.capabilityprobe_030
        };
        LayoutInflater inf = LayoutInflater.from(ctx);
        for (int i = 0; i < CapabilityProbe.ITEM_COUNT; i++) {
            View row = inf.inflate(R.layout.item_model_test, body, false);
            TextView title = (TextView) row.findViewById(R.id.mt_title);
            title.setText(Strings.get(names[i]));
            title.setTextColor(primary);
            TextView st = (TextView) row.findViewById(R.id.mt_status);
            st.setText(Strings.get(R.string.capabilityprobe_031));
            st.setTextColor(secondary);
            TextView us = (TextView) row.findViewById(R.id.mt_usage);
            us.setText("");
            us.setTextColor(secondary);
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
                    if (retryListener == null) return;
                    if (b.action[idx] == CapabilityProbe.ACTION_STOP) {
                        retryListener.onStop(b.key, idx);
                    } else if (b.action[idx] != CapabilityProbe.ACTION_NONE) {
                        retryListener.onRetry(b.key, idx);
                    }
                }
            });
            b.status[i] = st;
            b.usage[i] = us;
            b.reply[i] = rp;
            b.note[i] = nt;
            b.retry[i] = rt;
            body.addView(row);
        }
        blockBox.addView(body);
        View sep = new View(ctx);
        sep.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1));
        sep.setBackgroundColor(ThemeTokens.get(ctx, ThemeTokens.AC_DIVIDER));
        blockBox.addView(sep);
        box.addView(blockBox);
        b.body = body;
        b.summary = summary;
        b.toggle = toggle;
        b.expanded = false;
        applyExpanded(b);
        updateSummary(b);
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

    int blockCount() {
        return blocks.size();
    }

    Block blockAt(int i) {
        return i >= 0 && i < blocks.size() ? blocks.get(i) : null;
    }

    private void applyExpanded(Block b) {
        if (b == null || b.body == null) return;
        b.body.setVisibility(b.expanded ? View.VISIBLE : View.GONE);
        b.toggle.setText(Strings.get(b.expanded
                ? R.string.capabilityprobe_074 : R.string.capabilityprobe_073));
    }

    private void setExpanded(Block b, boolean expand) {
        if (b == null) return;
        b.expanded = expand;
        applyExpanded(b);
    }

    /**
     * 刷新块标题下的状态行（折叠时也看得到）：等待测试 / 测试中 d/4 /
     * ✓ 全部通过 · 用量 N tokens / ✗ 未通过 N 项 / ? 未判定。
     */
    private void updateSummary(Block b) {
        if (b == null || b.summary == null) return;
        int done = 0;
        int pass = 0;
        int fail = 0;
        for (int i = 0; i < CapabilityProbe.ITEM_COUNT; i++) {
            CapabilityProbe.Item it = b.items[i];
            if (it == null) continue;
            done++;
            if (!it.skipped && it.pass != null) {
                if (it.pass.booleanValue()) pass++;
                else fail++;
            }
        }
        int secondary = ThemeTokens.get(ctx, ThemeTokens.AC_TEXT_SECONDARY);
        if (b.noKey) {
            b.summary.setText("! " + Strings.get(R.string.capabilityprobe_081));
            b.summary.setTextColor(secondary);
            return;
        }
        if (done == 0) {
            b.summary.setText(Strings.get(R.string.capabilityprobe_031));
            b.summary.setTextColor(secondary);
        } else if (done >= CapabilityProbe.ITEM_COUNT && pass == CapabilityProbe.ITEM_COUNT) {
            int tokens = blockTokens(b);
            String text = "✓ " + Strings.get(R.string.capabilityprobe_063);
            if (tokens > 0) text = text + " · " + Strings.get(R.string.capabilityprobe_066, tokens);
            b.summary.setText(text);
            b.summary.setTextColor(0xFF2E7D32);
        } else if (b.halted && done < CapabilityProbe.ITEM_COUNT) {
            b.summary.setText("— " + Strings.get(R.string.capabilityprobe_037));
            b.summary.setTextColor(secondary);
        } else if (done < CapabilityProbe.ITEM_COUNT) {
            b.summary.setText(Strings.get(R.string.capabilityprobe_065, done, CapabilityProbe.ITEM_COUNT));
            b.summary.setTextColor(secondary);
        } else if (fail > 0) {
            b.summary.setText("✗ " + Strings.get(R.string.capabilityprobe_064, fail));
            b.summary.setTextColor(0xFFC62828);
        } else {
            b.summary.setText("? " + Strings.get(R.string.capabilityprobe_035));
            b.summary.setTextColor(secondary);
        }
    }

    private static boolean allPassed(Block b) {
        if (b == null) return false;
        for (int i = 0; i < CapabilityProbe.ITEM_COUNT; i++) {
            CapabilityProbe.Item it = b.items[i];
            if (it == null || it.skipped || !Boolean.TRUE.equals(it.pass)) return false;
        }
        return true;
    }

    private static int blockTokens(Block b) {
        int n = 0;
        for (int i = 0; i < CapabilityProbe.ITEM_COUNT; i++) n += b.totalTokens[i];
        return n;
    }

    /** 该项开始测试：展开该块，状态改回「测试中…」，清掉上次回复、原因、用量；行尾按钮变为「停止」。 */
    void reset(Block b, int index) {
        if (b == null || index < 0 || index >= CapabilityProbe.ITEM_COUNT) return;
        b.noKey = false;
        b.items[index] = null;
        b.action[index] = CapabilityProbe.ACTION_STOP;
        b.halted = false;
        b.status[index].setText(Strings.get(R.string.capabilityprobe_032));
        b.status[index].setTextColor(ThemeTokens.get(ctx, ThemeTokens.AC_TEXT_SECONDARY));
        b.usage[index].setText("");
        b.reply[index].setText("");
        b.reply[index].setVisibility(View.GONE);
        b.note[index].setText("");
        b.note[index].setVisibility(View.GONE);
        applyAction(b, index);
        b.promptTokens[index] = 0;
        b.completionTokens[index] = 0;
        b.totalTokens[index] = 0;
        setExpanded(b, true);
        updateSummary(b);
    }

    /**
     * 自动重试等待中：状态行改成「自动重试中…」，原因行显示「遇到 HTTP 429，1 秒后自动重试…」，
     * 让用户看到进度而不是像卡住；行尾按钮保持「停止」，点一下立刻打断等待。
     */
    void waiting(Block b, int index, String text) {
        if (b == null || index < 0 || index >= CapabilityProbe.ITEM_COUNT) return;
        b.status[index].setText(Strings.get(R.string.capabilityprobe_057));
        b.status[index].setTextColor(0xFFB26A00);
        b.note[index].setText(text == null ? "" : text);
        b.note[index].setVisibility(text == null || text.length() == 0 ? View.GONE : View.VISIBLE);
        b.action[index] = CapabilityProbe.ACTION_STOP;
        applyAction(b, index);
        setExpanded(b, true);
        updateSummary(b);
    }

    /** 流式回复片段：直接显示在状态下方的回复行。 */
    void reply(Block b, int index, String reply) {
        if (b == null || index < 0 || index >= CapabilityProbe.ITEM_COUNT) return;
        b.reply[index].setText(reply == null || reply.length() == 0 ? ""
                : Strings.get(R.string.capabilityprobe_059, reply));
        b.reply[index].setVisibility(reply == null || reply.length() == 0
                ? View.GONE : View.VISIBLE);
    }

    /** 单项完成：表格的状态/用量 + AI 回复 + 原因/耗时 + 行尾动作按钮；四项全通过就折叠该块。 */
    void done(Block b, int index, CapabilityProbe.Item item) {
        if (b == null || item == null || index < 0 || index >= CapabilityProbe.ITEM_COUNT) return;
        int color = CapabilityProbe.passColor(item);
        if (color == 0) color = ThemeTokens.get(ctx, ThemeTokens.AC_TEXT_SECONDARY);
        b.status[index].setText(CapabilityProbe.stateIcon(item) + " "
                + CapabilityProbe.stateText(item));
        b.status[index].setTextColor(color);
        b.usage[index].setText(CapabilityProbe.usageText(item));
        if (item.reply != null && item.reply.length() > 0) {
            b.reply[index].setText(Strings.get(R.string.capabilityprobe_059, item.reply));
            b.reply[index].setVisibility(View.VISIBLE);
        } else {
            b.reply[index].setVisibility(View.GONE);
        }
        // 耗时已经进了用量列（usageText 带 ms/s），原因行不再重复显示它。
        String note = item.note == null ? "" : item.note;
        if (note.length() > 0) {
            b.note[index].setText(note);
            b.note[index].setVisibility(View.VISIBLE);
        } else {
            b.note[index].setVisibility(View.GONE);
        }
        b.promptTokens[index] = item.promptTokens;
        b.completionTokens[index] = item.completionTokens;
        b.totalTokens[index] = item.totalTokens;
        b.items[index] = item;
        b.action[index] = CapabilityProbe.actionOf(item);
        applyAction(b, index);
        updateSummary(b);
        if (allPassed(b)) setExpanded(b, false);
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
