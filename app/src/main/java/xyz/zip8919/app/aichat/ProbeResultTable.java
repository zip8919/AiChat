package xyz.zip8919.app.aichat;

import android.content.Context;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/**
 * 能力测试结果表格：一个模型一行，列出四项能力结论与本次用量。
 *
 * <p><b>为什么改表格</b>：旧结果页每行是「模型：基础连通 ✓ 工具调用 ✗ …」的一长串文字，
 * 多个模型堆在一起对不齐列，也看不出各自花了多少额度；窄屏折行后更难扫读。表格把
 * 模型、四项结论与用量按列对齐，图标一列只占一个字宽，谁通过哪项、用了多少一眼对应。
 *
 * <p><b>为什么自己拼 LinearLayout 而不用 TableLayout</b>：与 {@link StatsTableView} 相同，
 * 4.4 上 TableLayout 的列宽会被内容撑开或压扁；这里每列定宽，外层套横向滚动，
 * 窄屏上左右滑即可，不会把模型名压成省略号。行多时整体纵向滚动并限制高度。
 *
 * <p><b>颜色全部按当前生效主题现取</b>：弹窗内容在 Activity 主题遍历之后才挂上，
 * 不能只靠资源里的默认浅色字。
 */
final class ProbeResultTable {

    /** 一行：模型名 + 本次报告（null 表示没测起来，例如提供商不存在）。 */
    static final class Row {
        final String label;
        final CapabilityProbe.Report rep;

        Row(String label, CapabilityProbe.Report rep) {
            this.label = label;
            this.rep = rep;
        }

        static Row of(String label, CapabilityProbe.Report rep) {
            return new Row(label, rep);
        }

        static Row failed(String label) {
            return new Row(label, null);
        }
    }

    private static final int COL_MODEL_DP = 108;
    private static final int COL_ITEM_DP = 30;
    private static final int COL_USAGE_DP = 62;

    private ProbeResultTable() {
    }

    /**
     * 拼出结果页视图：上方是总结行与总 Token 行，下方是横向可滑的能力明细表。
     *
     * @param summaryLine 如「测试完成。共 5 个模型，未得出结论 1 个。」
     * @param tokenLine   总消耗文案；空串则不显示这一行
     * @param rows        每个模型一行；调用方负责按原顺序传入
     */
    static View build(Context ctx, String summaryLine, String tokenLine, List<Row> rows) {
        int primary = ThemeTokens.get(ctx, ThemeTokens.AC_TEXT);
        int secondary = ThemeTokens.get(ctx, ThemeTokens.AC_TEXT_SECONDARY);
        int divider = ThemeTokens.get(ctx, ThemeTokens.AC_DIVIDER);
        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(ctx, 14);
        root.setPadding(pad, dp(ctx, 4), pad, dp(ctx, 2));

        TextView sum = new TextView(ctx);
        sum.setText(summaryLine == null ? "" : summaryLine);
        sum.setTextSize(13);
        sum.setTextColor(primary);
        root.addView(sum);
        if (tokenLine != null && tokenLine.length() > 0) {
            TextView tk = new TextView(ctx);
            tk.setText(tokenLine);
            tk.setTextSize(11);
            tk.setTextColor(secondary);
            tk.setPadding(0, dp(ctx, 2), 0, dp(ctx, 4));
            root.addView(tk);
        }
        if (rows == null || rows.isEmpty()) return root;

        LinearLayout table = new LinearLayout(ctx);
        table.setOrientation(LinearLayout.VERTICAL);

        LinearLayout head = new LinearLayout(ctx);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setBackgroundColor(divider);
        head.addView(cell(ctx, Strings.get(R.string.capabilityprobe_068), COL_MODEL_DP,
                secondary, Gravity.LEFT, true));
        head.addView(cell(ctx, Strings.get(R.string.capabilityprobe_069), COL_ITEM_DP,
                secondary, Gravity.CENTER, true));
        head.addView(cell(ctx, Strings.get(R.string.capabilityprobe_070), COL_ITEM_DP,
                secondary, Gravity.CENTER, true));
        head.addView(cell(ctx, Strings.get(R.string.capabilityprobe_071), COL_ITEM_DP,
                secondary, Gravity.CENTER, true));
        head.addView(cell(ctx, Strings.get(R.string.capabilityprobe_072), COL_ITEM_DP,
                secondary, Gravity.CENTER, true));
        head.addView(cell(ctx, Strings.get(R.string.capabilityprobe_062), COL_USAGE_DP,
                secondary, Gravity.RIGHT, true));
        table.addView(head);

        for (int r = 0; r < rows.size(); r++) {
            Row row = rows.get(r);
            if (row == null) continue;
            LinearLayout line = new LinearLayout(ctx);
            line.setOrientation(LinearLayout.HORIZONTAL);
            line.addView(cell(ctx, row.label, COL_MODEL_DP, primary, Gravity.LEFT, false));
            boolean ok = row.rep != null && row.rep.ok();
            for (int i = 0; i < CapabilityProbe.ITEM_COUNT; i++) {
                String icon;
                int color = secondary;
                if (!ok) {
                    icon = i == 0 ? "✗" : "—";
                    if (i == 0) color = 0xFFC62828;
                } else {
                    CapabilityProbe.Item item = row.rep.items[i];
                    icon = CapabilityProbe.stateIcon(item);
                    color = iconColor(item, secondary);
                }
                line.addView(cell(ctx, icon, COL_ITEM_DP, color, Gravity.CENTER, true));
            }
            String usage = ok && row.rep.totalTokens() > 0
                    ? String.valueOf(row.rep.totalTokens()) : "—";
            line.addView(cell(ctx, usage, COL_USAGE_DP, secondary, Gravity.RIGHT, false));
            table.addView(line);
            if (r < rows.size() - 1) {
                View sep = new View(ctx);
                sep.setLayoutParams(new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 1));
                sep.setBackgroundColor(divider);
                table.addView(sep);
            }
        }

        HorizontalScrollView hsv = new HorizontalScrollView(ctx);
        hsv.setHorizontalScrollBarEnabled(true);
        hsv.setLayoutParams(new ScrollView.LayoutParams(
                ScrollView.LayoutParams.MATCH_PARENT, ScrollView.LayoutParams.WRAP_CONTENT));
        hsv.addView(table, new HorizontalScrollView.LayoutParams(
                HorizontalScrollView.LayoutParams.WRAP_CONTENT,
                HorizontalScrollView.LayoutParams.WRAP_CONTENT));

        ScrollView sv = new ScrollView(ctx);
        sv.setFillViewport(false);
        int want = dp(ctx, 30) + rows.size() * dp(ctx, 26);
        int max = dp(ctx, 230);
        sv.setLayoutParams(new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, Math.min(want, max)));
        sv.addView(hsv);
        root.addView(sv);
        TextView legend = new TextView(ctx);
        legend.setText(Strings.get(R.string.capabilityprobe_076));
        legend.setTextSize(10);
        legend.setTextColor(secondary);
        legend.setPadding(0, dp(ctx, 3), 0, dp(ctx, 1));
        root.addView(legend);
        return root;
    }

    private static int iconColor(CapabilityProbe.Item item, int secondary) {
        if (item == null || item.skipped || item.pass == null) return secondary;
        return item.pass.booleanValue() ? 0xFF2E7D32 : 0xFFC62828;
    }

    private static TextView cell(Context ctx, String text, int widthDp, int color,
                                 int gravity, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setText(text == null ? "" : text);
        tv.setTextSize(bold ? 11 : 12);
        tv.setTextColor(color);
        tv.setGravity(gravity | Gravity.CENTER_VERTICAL);
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        tv.setPadding(dp(ctx, 1), dp(ctx, 4), dp(ctx, 1), dp(ctx, 4));
        if (bold) tv.setTypeface(tv.getTypeface(), Typeface.BOLD);
        tv.setLayoutParams(new LinearLayout.LayoutParams(
                dp(ctx, widthDp), LinearLayout.LayoutParams.WRAP_CONTENT));
        return tv;
    }

    private static int dp(Context c, int v) {
        return (int) (v * c.getResources().getDisplayMetrics().density + 0.5f);
    }
}
