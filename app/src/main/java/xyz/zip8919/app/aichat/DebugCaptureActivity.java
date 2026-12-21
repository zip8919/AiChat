package xyz.zip8919.app.aichat;

import android.content.DialogInterface;
import android.os.Bundle;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ListView;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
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
 * <p><b>列表刷新</b>：每次 {@code onResume} 重新读磁盘，之后每秒看一次变更计数：
 * 正在请求中的条目（在途记录，内存里）排在最上面显示「进行中」和实时耗时，请求结束
 * 落盘后自动换成带状态码的那一条。列表数据换掉后适配器必须兜住越界行号：4.4 会在
 * 清空数据后仍按旧行号要视图。
 *
 * <p><b>4.4 兼容</b>：所有动态创建的 View 自己按 {@link ThemeTokens} 着色；
 * 弹窗走 {@link AcDialog}（4.4 上不能提前碰 Window）；单行 middle 省略的 TextView
 * 一律经 {@link TextKit#oneLine} 绑定（4.4 StaticLayout 的越界坑，见 1.29.3）。
 */
public class DebugCaptureActivity extends ThemedActivity {

    private static final String TAG = "DebugCaptureActivity";

    /** 列表轮询间隔（毫秒）：在途条目的耗时与完成状态按这个节拍刷新。 */
    private static final long POLL_MS = 1000L;

    private final List<DebugCapture.Entry> items = new ArrayList<DebugCapture.Entry>();
    /** 刷新得到的全部记录；筛选只改 {@link #items}，导出与清空仍按全部记录判断。 */
    private final List<DebugCapture.Entry> allItems = new ArrayList<DebugCapture.Entry>();
    private CaptureAdapter adapter;
    private TextView emptyView;
    private TextView countView;
    private Spinner filterType;
    private EditText filterKeyword;
    /** 列表刷新轮询：每秒一拍，在途条目的耗时与完成状态靠它更新。 */
    private final android.os.Handler pollHandler = new android.os.Handler();
    private int seenSeq = -1;
    private boolean pollRunning;
    private Runnable pollTask;
    /** 正在展示的详情弹窗：内容更新回调（在途条目状态变化时刷新弹窗文字）。 */
    private Runnable detailUpdater;
    /** 详情弹窗里当前这条记录的 id，用于在列表刷新时找回最新状态。 */
    private String detailId;
    private TextView detailView;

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
        bindFilter();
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

    /** 状态筛选下拉 + 关键字输入：都只过滤当前已加载的记录，不额外读盘。 */
    private void bindFilter() {
        filterType = (Spinner) findViewById(R.id.debug_capture_filter_type);
        filterKeyword = (EditText) findViewById(R.id.debug_capture_filter_keyword);
        String[] types = new String[] {
                Strings.get(R.string.debugcapture_045),
                Strings.get(R.string.debugcapture_033),
                Strings.get(R.string.debugcapture_046),
                Strings.get(R.string.debugcapture_047),
                Strings.get(R.string.debugcapture_048),
                Strings.get(R.string.debugcapture_049),
                Strings.get(R.string.debugcapture_050)
        };
        ArrayAdapter<String> typeAdapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, types);
        typeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        filterType.setAdapter(typeAdapter);
        filterType.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                applyFilter();
            }

            public void onNothingSelected(AdapterView<?> parent) {
                // 下拉关闭但未选中时保留上一次筛选条件
            }
        });
        filterKeyword.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {
            }

            public void onTextChanged(CharSequence s, int start, int before, int count) {
            }

            public void afterTextChanged(Editable s) {
                applyFilter();
            }
        });
    }

    /**
     * 按状态类型与关键字过滤当前快照：类型 0 全部、1 进行中、2 2xx、3 3xx、
     * 4 4xx、5 5xx、6 失败或中断；关键字匹配方法、URL、状态文字与错误。
     */
    private void applyFilter() {
        int type = filterType == null ? 0 : filterType.getSelectedItemPosition();
        if (type < 0) type = 0;
        String kw = filterKeyword == null ? "" : filterKeyword.getText().toString().trim().toLowerCase(Locale.US);
        List<DebugCapture.Entry> filtered = new ArrayList<DebugCapture.Entry>();
        for (int i = 0; i < allItems.size(); i++) {
            DebugCapture.Entry e = allItems.get(i);
            if (e != null && matchesFilter(e, type, kw)) filtered.add(e);
        }
        items.clear();
        items.addAll(filtered);
        if (adapter != null) adapter.notifyDataSetChanged();
        updateCount();
        if (emptyView != null) {
            emptyView.setText(Strings.get(allItems.isEmpty()
                    ? R.string.debugcapture_013 : R.string.debugcapture_051));
        }
    }

    private boolean matchesFilter(DebugCapture.Entry e, int type, String kw) {
        if (type == 1) {
            if (!e.active) return false;
        } else if (type >= 2 && type <= 5) {
            if (e.active) return false;
            if (type == 2 && (e.code < 200 || e.code >= 300)) return false;
            if (type == 3 && (e.code < 300 || e.code >= 400)) return false;
            if (type == 4 && (e.code < 400 || e.code >= 500)) return false;
            if (type == 5 && e.code < 500) return false;
        } else if (type == 6) {
            if (e.active || e.code > 0) return false;
        }
        if (kw.length() == 0) return true;
        return containsLower(e.method, kw) || containsLower(e.url, kw)
                || containsLower(e.error, kw) || containsLower(e.statusText(), kw)
                || containsLower(e.phaseText(), kw)
                || (e.code > 0 && String.valueOf(e.code).contains(kw));
    }

    private static boolean containsLower(String text, String lowerKeyword) {
        if (text == null || text.length() == 0) return false;
        return text.toLowerCase(Locale.US).indexOf(lowerKeyword) >= 0;
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        startPolling();
    }

    @Override
    protected void onPause() {
        stopPolling();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        stopPolling();
        super.onDestroy();
    }

    /**
     * 每秒看一次变更计数：有变化（新请求发出、在途条目状态更新、请求完成）或仍有
     * 在途条目时就重读列表；变化计数变了就刷新，借助变更计数判断，避免每秒都读盘。
     * 纯读盘在后台线程，回主线程更新界面。
     */
    private void startPolling() {
        if (pollRunning) return;
        pollRunning = true;
        pollTask = new Runnable() {
            public void run() {
                if (!pollRunning || isFinishing()) return;
                int seq = DebugCapture.changeSeq();
                boolean hasActive = !DebugCapture.activeList().isEmpty();
                if (seq != seenSeq || hasActive) {
                    seenSeq = seq;
                    refresh();
                }
                pollHandler.postDelayed(this, POLL_MS);
            }
        };
        pollHandler.postDelayed(pollTask, 0);
    }

    private void stopPolling() {
        pollRunning = false;
        if (pollTask != null) {
            pollHandler.removeCallbacks(pollTask);
            pollTask = null;
        }
    }

    /**
     * 重新读磁盘刷新列表。读取放后台线程：最多 60 个 JSON 文件，4.4 上主线程读会卡。
     * 回主线程时先看页面是否还在，避免已关闭的页面收到回调。
     */
    private int refreshGen;

    private void refresh() {
        final android.content.Context app = getApplicationContext();
        final int gen = ++refreshGen;
        new Thread(new Runnable() {
            public void run() {
                final List<DebugCapture.Entry> now = DebugCapture.listForDisplay(app);
                // 在途快照的耗时按「现在」算，取刷新时刻的变更计数
                final int seq = DebugCapture.changeSeq();
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (isFinishing()) return;
                        // 已有更新一轮的结果落地了：这一份旧数据丢弃，避免旧数据盖掉新数据
                        if (gen != refreshGen) return;
                        allItems.clear();
                        allItems.addAll(now);
                        seenSeq = seq;
                        applyFilter();
                        if (detailUpdater != null) detailUpdater.run();
                    }
                });
            }
        }, "aichat-capture-list").start();
    }

    // ---------- 详情 ----------

    private void openDetail(final DebugCapture.Entry e) {
        if (e == null) return;
        detailId = e.id;
        detailView = new TextView(this);
        detailView.setTextSize(12);
        detailView.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_TEXT));
        detailView.setPadding(14, 14, 14, 14);
        detailView.setTextIsSelectable(true);
        detailView.setLineSpacing(0, 1.15f);
        detailView.setText(detailText(e));
        final android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(detailView);

        // 在途条目的内容会变：列表每一拍刷新后，按 id 找回最新状态重设弹窗文字
        detailUpdater = new Runnable() {
            public void run() {
                if (detailView == null || detailId == null) return;
                DebugCapture.Entry cur = findById(detailId);
                if (cur == null) return;
                detailView.setText(detailText(cur));
            }
        };

        AcDialog.builder(this)
                .setTitle(Strings.get(R.string.debugcapture_017))
                .setView(sv)
                .setPositiveButton(Strings.get(R.string.debugcapture_018),
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                DebugCapture.Entry cur = findById(detailId);
                                copyToClipboard(detailText(cur == null ? e : cur));
                            }
                        })
                .setNegativeButton(Strings.get(R.string.cancel), null)
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    public void onDismiss(DialogInterface d) {
                        detailUpdater = null;
                        detailView = null;
                        detailId = null;
                    }
                })
                .show();
    }

    /**
     * 按 id 在当前列表里找最新那条（在途与磁盘合并视图）。在途条目与 Recorder 是
     * 同一个对象，字段由请求线程实时改写，所以优先返回它。
     */
    private DebugCapture.Entry findById(String id) {
        if (id == null) return null;
        for (int i = 0; i < allItems.size(); i++) {
            DebugCapture.Entry e = allItems.get(i);
            if (e != null && id.equals(e.id) && e.active) return e;
        }
        for (int i = 0; i < allItems.size(); i++) {
            DebugCapture.Entry e = allItems.get(i);
            if (e != null && id.equals(e.id)) return e;
        }
        return null;
    }

    /** 底部计数：无筛选时显示总条数，有筛选时显示「筛选后 / 总数」。 */
    private void updateCount() {
        if (countView == null) return;
        if (allItems.isEmpty()) {
            countView.setText("");
            return;
        }
        boolean filtered = (filterType != null && filterType.getSelectedItemPosition() > 0)
                || (filterKeyword != null && filterKeyword.getText().toString().trim().length() > 0);
        if (filtered) {
            countView.setText(Strings.get(R.string.debugcapture_052, items.size(), allItems.size()));
        } else {
            countView.setText(Strings.get(R.string.debugcapture_016, allItems.size()));
        }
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
        sb.append(Strings.get(R.string.debugcapture_006)).append(' ')
                .append(e.durationTextForDisplay()).append('\n');
        if (e.active) {
            String phase = e.phaseText();
            if (phase.length() > 0) {
                sb.append(Strings.get(R.string.debugcapture_041)).append(' ').append(phase).append('\n');
            }
        }
        if (e.firstByteMs >= 0) {
            sb.append(Strings.get(R.string.debugcapture_042)).append(' ')
                    .append(e.firstByteMs).append(" ms\n");
        }
        if (e.receivedBytes >= 0) {
            sb.append(Strings.get(R.string.debugcapture_043,
                    AttachmentText.formatBytes(e.receivedBytes))).append('\n');
        }
        if (e.responseChars > 0) {
            sb.append(Strings.get(R.string.debugcapture_037, e.responseChars)).append('\n');
        }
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
        if (e.active) {
            sb.append('\n').append(Strings.get(R.string.debugcapture_035)).append('\n');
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
        if (allItems.isEmpty()) {
            AcToast.show(this, Strings.get(R.string.debugcapture_022));
            return;
        }
        // 导出的是磁盘上的已完成记录；只有进行中的请求时提示稍后再导，
        // 不生成一份只有半截记录的导出文件
        if (DebugCapture.list(this).isEmpty()) {
            AcToast.show(this, Strings.get(R.string.debugcapture_034));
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
        if (allItems.isEmpty()) {
            AcToast.show(this, Strings.get(R.string.debugcapture_025));
            return;
        }
        // 清空只清磁盘记录；进行中的请求结束时还会照常落盘
        if (DebugCapture.list(this).isEmpty()) {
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

        /** 状态码 → 徽章颜色。进行中 蓝、2xx 绿、3xx 蓝、4xx 橙、5xx 红、连接失败 红。 */
        private int statusColor(DebugCapture.Entry e) {
            if (e.active) return 0xFF1976D2;
            if (e.code <= 0) return 0xFFD32F2F;
            if (e.code < 300) return 0xFF2E7D32;
            if (e.code < 400) return 0xFF1565C0;
            if (e.code < 500) return 0xFFEF6C00;
            return 0xFFD32F2F;
        }

        private String composeMeta(DebugCapture.Entry e) {
            StringBuilder sb = new StringBuilder();
            sb.append(e.durationTextForDisplay());
            if (e.receivedBytes >= 0) {
                sb.append(" · ").append(Strings.get(R.string.debugcapture_043,
                        AttachmentText.formatBytes(e.receivedBytes)));
            } else if (e.responseChars > 0) {
                sb.append(" · ").append(Strings.get(R.string.debugcapture_037, e.responseChars));
            } else if (!e.active && e.responseBody != null && e.responseBody.length() > 0) {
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
