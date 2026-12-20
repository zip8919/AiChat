package xyz.zip8919.app.aichat;

import android.content.DialogInterface;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * 调试模式的抓包记录页：列表看每一次 HTTP 请求，点开看详情，底部导出 / 清空。
 *
 * <p><b>这一屏要解决的事</b>：像抓包软件一样，把请求方法、状态码、耗时、时间、
 * URL、请求体与响应体摆出来，一眼能看出发了什么、回了什么。
 *
 * <p><b>入口</b>：设置 → 调试与性能 → 调试模式，或点悬浮球。悬浮球打开时用
 * {@code FLAG_ACTIVITY_SINGLE_TOP}，已经在栈里就拉回前面，不叠新页。
 *
 * <p><b>列表刷新</b>：每次 {@code onResume} 重新读磁盘（记录来自后台线程，状态
 * 可能在页面不在前台时变了）。列表数据换掉后适配器必须兜住越界行号：4.4 会在
 * 清空数据后仍按旧行号要视图。
 *
 * <p><b>4.4 兼容</b>：所有动态创建的 View 自己按 {@link ThemeTokens} 着色；
 * 弹窗走 {@link AcDialog}（4.4 上不能提前碰 Window）；单行 middle 省略的 TextView
 * 一律经 {@link TextKit#oneLine} 绑定（4.4 StaticLayout 的越界坑，见 1.29.3）。
 */
public class DebugCaptureActivity extends ThemedActivity {

    private static final String TAG = "DebugCaptureActivity";

    private final List<DebugCapture.Entry> items = new ArrayList<DebugCapture.Entry>();
    private CaptureAdapter adapter;
    private TextView emptyView;
    private TextView countView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            setContentView(R.layout.activity_debug_capture);
        } catch (Throwable t) {
            LogUtil.w(TAG, "setContentView failed: %s", t.getMessage());
            finish();
            return;
        }
        setTitle(Strings.get(R.string.debugcapture_001));
        countView = (TextView) findViewById(R.id.debug_capture_count);
        emptyView = (TextView) findViewById(R.id.debug_capture_empty);
        ListView list = (ListView) findViewById(R.id.debug_capture_list);
        adapter = new CaptureAdapter();
        list.setAdapter(adapter);
        list.setEmptyView(emptyView);
        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            public void onItemClick(android.widget.AdapterView<?> parent, View view,
                                    int position, long id) {
                if (position < 0 || position >= items.size()) return;
                openDetail(items.get(position));
            }
        });
        Button export = (Button) findViewById(R.id.debug_capture_export);
        Button clear = (Button) findViewById(R.id.debug_capture_clear);
        export.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { doExport(); }
        });
        clear.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { confirmClear(); }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    /**
     * 重新读磁盘刷新列表。读取放后台线程：最多 60 个 JSON 文件，4.4 上主线程读会卡。
     * 回主线程时先看页面是否还在，避免已关闭的页面收到回调。
     */
    private void refresh() {
        final android.content.Context app = getApplicationContext();
        new Thread(new Runnable() {
            public void run() {
                final List<DebugCapture.Entry> now = DebugCapture.list(app);
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (isFinishing()) return;
                        items.clear();
                        items.addAll(now);
                        if (adapter != null) adapter.notifyDataSetChanged();
                        if (countView != null) {
                            countView.setText(items.isEmpty() ? ""
                                    : Strings.get(R.string.debugcapture_016, items.size()));
                        }
                        if (emptyView != null) {
                            emptyView.setText(Strings.get(R.string.debugcapture_013));
                        }
                    }
                });
            }
        }, "aichat-capture-list").start();
    }

    // ---------- 详情 ----------

    private void openDetail(final DebugCapture.Entry e) {
        if (e == null) return;
        TextView view = new TextView(this);
        view.setTextSize(12);
        view.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_TEXT));
        view.setPadding(14, 14, 14, 14);
        view.setTextIsSelectable(true);
        view.setLineSpacing(0, 1.15f);
        view.setText(detailText(e));
        final android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(view);

        AcDialog.builder(this)
                .setTitle(Strings.get(R.string.debugcapture_017))
                .setView(sv)
                .setPositiveButton(Strings.get(R.string.debugcapture_018),
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                copyToClipboard(detailText(e));
                            }
                        })
                .setNegativeButton(Strings.get(R.string.cancel), null)
                .show();
    }

    private void copyToClipboard(String text) {
        if (ClipUtil.copyGuarded(this, text)) {
            AcToast.show(this, Strings.get(R.string.debugcapture_019));
        }
    }

    /** 详情正文：时间、方法、URL、状态、耗时、请求头/体、响应头/体。 */
    private String detailText(DebugCapture.Entry e) {
        StringBuilder sb = new StringBuilder();
        sb.append(Strings.get(R.string.debugcapture_004)).append(' ').append(e.timeText()).append('\n');
        sb.append(Strings.get(R.string.debugcapture_005)).append(' ').append(e.statusText()).append('\n');
        sb.append(Strings.get(R.string.debugcapture_006)).append(' ').append(e.durationText()).append('\n');
        sb.append(e.method).append(' ').append(e.url).append('\n');
        if (e.requestHeaders != null && e.requestHeaders.length() > 0) {
            sb.append("\n--- ").append(Strings.get(R.string.debugcapture_007)).append(" ---\n");
            sb.append(e.requestHeaders).append('\n');
        }
        if (e.requestBody != null && e.requestBody.length() > 0) {
            sb.append("\n--- ").append(Strings.get(R.string.debugcapture_008)).append(" ---\n");
            sb.append(e.requestBody).append('\n');
        }
        if (e.responseHeaders != null && e.responseHeaders.length() > 0) {
            sb.append("\n--- ").append(Strings.get(R.string.debugcapture_009)).append(" ---\n");
            sb.append(e.responseHeaders).append('\n');
        }
        if (e.error != null && e.error.length() > 0) {
            sb.append("\n--- ").append(Strings.get(R.string.debugcapture_010)).append(" ---\n");
            sb.append(e.error).append('\n');
        }
        if (e.responseBody != null && e.responseBody.length() > 0) {
            sb.append("\n--- ").append(Strings.get(R.string.debugcapture_011)).append(" ---\n");
            sb.append(e.responseBody);
            if (e.responseTruncated) {
                sb.append("\n[").append(Strings.get(R.string.debugcapture_012, e.responseChars))
                        .append("]\n");
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    // ---------- 导出 / 清空 ----------

    private void doExport() {
        if (items.isEmpty()) {
            AcToast.show(this, Strings.get(R.string.debugcapture_022));
            return;
        }
        final String text = DebugCapture.exportText(this);
        final String name = DebugCapture.exportFileName();
        new Thread(new Runnable() {
            public void run() {
                final String path = StorageManager.getInstance(getApplicationContext())
                        .saveExport(name, text);
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (isFinishing()) return;
                        if (path == null) {
                            AcToast.showLong(DebugCaptureActivity.this,
                                    Strings.get(R.string.debugcapture_023));
                            return;
                        }
                        AcToast.showLong(DebugCaptureActivity.this,
                                Strings.get(R.string.debugcapture_024, path));
                        try {
                            FileActions.share(DebugCaptureActivity.this, new File(path));
                        } catch (Throwable t) {
                            LogUtil.w(TAG, "share failed: %s", t.getMessage());
                        }
                    }
                });
            }
        }, "aichat-capture-export").start();
    }

    private void confirmClear() {
        if (items.isEmpty()) {
            AcToast.show(this, Strings.get(R.string.debugcapture_025));
            return;
        }
        AcDialog.builder(this)
                .setTitle(Strings.get(R.string.debugcapture_026))
                .setMessage(Strings.get(R.string.debugcapture_027))
                .setPositiveButton(Strings.get(R.string.debugcapture_028),
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                DebugCapture.clear(DebugCaptureActivity.this);
                                DebugFloat.onCaptureChanged();
                                refresh();
                                AcToast.show(DebugCaptureActivity.this,
                                        Strings.get(R.string.debugcapture_029));
                            }
                        })
                .setNegativeButton(Strings.get(R.string.cancel), null)
                .show();
    }

    // ---------- 适配器 ----------

    private final class CaptureAdapter extends BaseAdapter {

        public int getCount() {
            return items.size();
        }

        public Object getItem(int position) {
            if (position < 0 || position >= items.size()) return null;
            return items.get(position);
        }

        public long getItemId(int position) {
            return position;
        }

        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            if (row == null) {
                row = LayoutInflater.from(DebugCaptureActivity.this)
                        .inflate(R.layout.item_debug_capture, parent, false);
            }
            if (position < 0 || position >= items.size()) return row;
            DebugCapture.Entry e = items.get(position);
            TextView method = (TextView) row.findViewById(R.id.item_debug_method);
            TextView status = (TextView) row.findViewById(R.id.item_debug_status);
            TextView time = (TextView) row.findViewById(R.id.item_debug_time);
            TextView url = (TextView) row.findViewById(R.id.item_debug_url);
            TextView meta = (TextView) row.findViewById(R.id.item_debug_meta);

            method.setText(e.method == null ? "" : e.method);
            status.setText(e.statusText());
            time.setText(e.timeText());
            url.setText(e.url == null ? "" : e.url);
            meta.setText(TextKit.oneLine(composeMeta(e)));

            // 动态行自己着色：ListView 的 item 不在 Activity 的 inflater 上，钩子够不到
            try {
                row.setBackgroundDrawable(ThemeRecolor.cardBg(DebugCaptureActivity.this));
                int text = ThemeTokens.get(DebugCaptureActivity.this, ThemeTokens.AC_TEXT);
                int secondary = ThemeTokens.get(DebugCaptureActivity.this,
                        ThemeTokens.AC_TEXT_SECONDARY);
                method.setTextColor(text);
                url.setTextColor(text);
                time.setTextColor(secondary);
                meta.setTextColor(secondary);
                int badge = statusColor(e);
                status.setTextColor(0xFFFFFFFF);
                android.graphics.drawable.GradientDrawable g =
                        new android.graphics.drawable.GradientDrawable();
                g.setCornerRadius(4 * getResources().getDisplayMetrics().density);
                g.setColor(badge);
                status.setBackgroundDrawable(g);
                status.setPadding(dp(5), dp(1), dp(5), dp(1));
            } catch (Throwable t) {
                // 着色失败只是配色不理想，绝不能因此闪退
            }
            return row;
        }

        /** 状态码 → 徽章颜色。2xx 绿、3xx 蓝、4xx 橙、5xx 红、连接失败 红。 */
        private int statusColor(DebugCapture.Entry e) {
            if (e.code <= 0) return 0xFFD32F2F;
            if (e.code < 300) return 0xFF2E7D32;
            if (e.code < 400) return 0xFF1565C0;
            if (e.code < 500) return 0xFFEF6C00;
            return 0xFFD32F2F;
        }

        private String composeMeta(DebugCapture.Entry e) {
            StringBuilder sb = new StringBuilder();
            sb.append(e.durationText());
            if (e.responseBody != null && e.responseBody.length() > 0) {
                sb.append(" · ").append(e.responseBody.length()).append(" B");
            }
            if (e.error != null && e.error.length() > 0) {
                sb.append(" · ").append(e.error);
            }
            return sb.toString();
        }

        private int dp(int v) {
            return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
        }
    }
}
