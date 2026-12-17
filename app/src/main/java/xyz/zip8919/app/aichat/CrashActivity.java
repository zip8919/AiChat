package xyz.zip8919.app.aichat;

import android.content.DialogInterface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ListView;
import android.widget.TextView;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 闪退记录页。
 *
 * <p><b>什么时候出现</b>：上一次运行崩溃了，下次启动时弹出来。
 * 崩溃发生时进程已经死了，弹不出任何界面——这是唯一能提示到用户的时机。
 *
 * <p><b>这一屏要解决的事</b>：让用户知道「上次崩在哪」，并决定要不要把
 * 记录交给开发者。所以位置是主角，堆栈是按需才看的细节。
 *
 * <p><b>为什么不让用户自己找日志</b>：崩溃日志躺在 {@code files/crash.log}，
 * 用户不会连 adb 也不会翻目录。把路径告诉他等于没给。
 */
public class CrashActivity extends ThemedActivity {

    private static final String TAG = "CrashActivity";

    private final List<CrashRecord> items = new ArrayList<CrashRecord>();
    private CrashAdapter adapter;
    private TextView emptyView;
    private TextView hintView;
    private Button uploadBtn;
    private boolean uploading;

    /** 多选态：普通动作区让位，底部换成选择操作。 */
    private boolean selecting;
    /** 已选记录的指纹集合：列表刷新后行位置会变，用指纹才对得上。 */
    private final Set<String> checked = new HashSet<String>();
    private View normalActions;
    private View selectActions;
    private TextView selectCount;
    private Button selectAllBtn;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_crash);
        setTitle(Strings.get(R.string.crashactivity_001));

        ListView list = (ListView) findViewById(R.id.crash_list);
        emptyView = (TextView) findViewById(R.id.crash_empty);
        hintView = (TextView) findViewById(R.id.crash_hint);
        uploadBtn = (Button) findViewById(R.id.crash_upload);
        adapter = new CrashAdapter();
        list.setAdapter(adapter);
        list.setEmptyView(emptyView);

        normalActions = findViewById(R.id.crash_normal_actions);
        selectActions = findViewById(R.id.crash_select_actions);
        selectCount = (TextView) findViewById(R.id.crash_select_count);
        selectAllBtn = (Button) findViewById(R.id.crash_select_all);

        uploadBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                upload();
            }
        });
        Button export = (Button) findViewById(R.id.crash_export);
        export.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                exportFile();
            }
        });
        Button dismiss = (Button) findViewById(R.id.crash_dismiss);
        dismiss.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                finish();
            }
        });
        Button multi = (Button) findViewById(R.id.crash_multi);
        multi.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                enterSelect(null);
            }
        });
        Button clear = (Button) findViewById(R.id.crash_clear);
        clear.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                confirmClearAll();
            }
        });
        selectAllBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                toggleSelectAll();
            }
        });
        Button delete = (Button) findViewById(R.id.crash_delete);
        delete.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                confirmDeleteSelected();
            }
        });
        Button cancelSelect = (Button) findViewById(R.id.crash_select_cancel);
        cancelSelect.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                exitSelect();
            }
        });

        load();
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 看过就算处理过了：下次启动不再打扰。日志文件本身留着，
        // 用户可以从「关于 → 闪退记录」再翻出来看。
        CrashStore.clearPending(this);
    }

    private void load() {
        CrashStore.loadAsync(this, new CrashStore.Callback() {
            public Handler handler() {
                return new Handler(Looper.getMainLooper());
            }

            public void onLoaded(List<CrashRecord> records) {
                items.clear();
                if (records != null) items.addAll(records);
                // 标出哪些已经上传过，界面上才能给出不同的说法
                for (int i = 0; i < items.size(); i++) {
                    items.get(i).uploaded = CrashStore.isUploaded(CrashActivity.this, items.get(i));
                }
                if (selecting) {
                    // 删完最后一条或外部清空后，多选态要自动退出
                    if (items.isEmpty()) {
                        exitSelect();
                    } else {
                        Set<String> alive = new HashSet<String>();
                        for (int i = 0; i < items.size(); i++) alive.add(items.get(i).fingerprint());
                        checked.retainAll(alive);
                        updateSelectUi();
                    }
                }
                adapter.notifyDataSetChanged();
                emptyView.setText(Strings.get(R.string.crashactivity_004));
                refreshHint();
                LogUtil.d(TAG, "loaded %d crash records", items.size());
            }
        });
    }

    /** 一键把本机的崩溃记录交给开发者。 */
    private void upload() {
        if (uploading) return;
        if (items.isEmpty()) {
            AcToast.show(this, Strings.get(R.string.crashactivity_004));
            return;
        }
        // 只发还没发过的那几份。用户可能连点两次，也可能从「关于 → 闪退记录」
        // 重新进一次，同一份日志不该再发一遍。
        final List<CrashRecord> pending = CrashStore.pendingUpload(this, items);
        if (pending.isEmpty()) {
            hintView.setText(Strings.get(R.string.crashactivity_023));
            AcToast.show(this, Strings.get(R.string.crashactivity_023));
            return;
        }
        uploading = true;
        uploadBtn.setEnabled(false);
        hintView.setText(Strings.get(R.string.crashactivity_010));
        final int count = pending.size();
        CrashApi.upload(this, pending, new CrashApi.Callback() {
            public void onSuccess(int uploaded) {
                uploading = false;
                uploadBtn.setEnabled(true);
                // 记下这几份已上传，下次同样的日志就不再发了
                CrashStore.markUploaded(CrashActivity.this, pending);
                for (int i = 0; i < pending.size(); i++) {
                    pending.get(i).uploaded = true;
                }
                adapter.notifyDataSetChanged();
                refreshHint();
                hintView.setText(Strings.get(R.string.crashactivity_011, uploaded));
                AcToast.show(CrashActivity.this, Strings.get(R.string.crashactivity_011, uploaded));
                LogUtil.i(TAG, "uploaded %d/%d crash records", uploaded, count);
            }

            public void onError(String message) {
                uploading = false;
                uploadBtn.setEnabled(true);
                refreshHint();
                hintView.setText(Strings.get(R.string.crashactivity_012, message));
                AcToast.show(CrashActivity.this, Strings.get(R.string.crashactivity_012, message));
            }
        });
    }

    /**
     * 底部提示语随「还有没有没发过的」变。
     *
     * <p>全部发过时不再让用户以为还有东西要发——按钮点下去只会得到一句「已上传过」。
     */
    private void refreshHint() {
        List<CrashRecord> pending = CrashStore.pendingUpload(this, items);
        if (items.isEmpty()) {
            hintView.setText(Strings.get(R.string.crashactivity_005));
        } else if (pending.isEmpty()) {
            hintView.setText(Strings.get(R.string.crashactivity_023));
        } else {
            hintView.setText(Strings.get(R.string.crashactivity_022, pending.size()));
        }
    }

    /** 进入多选态；带一条记录时直接把它勾上（长按行用）。 */
    private void enterSelect(CrashRecord first) {
        if (items.isEmpty()) {
            AcToast.show(this, Strings.get(R.string.crashactivity_004));
            return;
        }
        selecting = true;
        checked.clear();
        if (first != null) checked.add(first.fingerprint());
        if (normalActions != null) normalActions.setVisibility(View.GONE);
        if (selectActions != null) selectActions.setVisibility(View.VISIBLE);
        adapter.notifyDataSetChanged();
        updateSelectUi();
    }

    private void exitSelect() {
        selecting = false;
        checked.clear();
        if (normalActions != null) normalActions.setVisibility(View.VISIBLE);
        if (selectActions != null) selectActions.setVisibility(View.GONE);
        adapter.notifyDataSetChanged();
    }

    private void toggleCheck(CrashRecord r) {
        if (r == null) return;
        String fp = r.fingerprint();
        if (!checked.add(fp)) checked.remove(fp);
        adapter.notifyDataSetChanged();
        updateSelectUi();
    }

    private void updateSelectUi() {
        if (selectCount == null) return;
        selectCount.setText(Strings.get(R.string.crashactivity_026, checked.size(), items.size()));
        boolean all = !items.isEmpty() && checked.size() >= items.size();
        if (selectAllBtn != null) {
            selectAllBtn.setText(Strings.get(all
                    ? R.string.crashactivity_028 : R.string.crashactivity_027));
        }
    }

    private void toggleSelectAll() {
        boolean all = !items.isEmpty() && checked.size() >= items.size();
        checked.clear();
        if (!all) {
            for (int i = 0; i < items.size(); i++) checked.add(items.get(i).fingerprint());
        }
        adapter.notifyDataSetChanged();
        updateSelectUi();
    }

    /** 当前勾选的记录。按列表顺序返回，删除确认里显示条数用得上。 */
    private List<CrashRecord> selectedRecords() {
        List<CrashRecord> out = new ArrayList<CrashRecord>();
        for (int i = 0; i < items.size(); i++) {
            CrashRecord r = items.get(i);
            if (checked.contains(r.fingerprint())) out.add(r);
        }
        return out;
    }

    private void confirmDeleteSelected() {
        final List<CrashRecord> selected = selectedRecords();
        if (selected.isEmpty()) {
            AcToast.show(this, Strings.get(R.string.crashactivity_038));
            return;
        }
        AcDialog.builder(this)
                .setTitle(Strings.get(R.string.crashactivity_032))
                .setMessage(Strings.get(R.string.crashactivity_033))
                .setPositiveButton(Strings.get(R.string.crashactivity_034),
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                deleteRecords(selected);
                            }
                        })
                .setNegativeButton(Strings.get(R.string.crashactivity_030), null)
                .show();
    }

    private void confirmDeleteOne(final CrashRecord r) {
        if (r == null) return;
        AcDialog.builder(this)
                .setTitle(Strings.get(R.string.crashactivity_039))
                .setMessage(Strings.get(R.string.crashactivity_033))
                .setPositiveButton(Strings.get(R.string.crashactivity_034),
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                List<CrashRecord> one = new ArrayList<CrashRecord>();
                                one.add(r);
                                deleteRecords(one);
                            }
                        })
                .setNegativeButton(Strings.get(R.string.crashactivity_030), null)
                .show();
    }

    /** 删除选中的记录：写盘在后台，完成后重新读列表。 */
    private void deleteRecords(final List<CrashRecord> selected) {
        new Thread(new Runnable() {
            public void run() {
                final int removed = CrashStore.deleteRecords(CrashActivity.this, selected);
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (removed < 0) {
                            AcToast.show(CrashActivity.this, Strings.get(R.string.crashactivity_037));
                            return;
                        }
                        if (removed > 0) {
                            AcToast.show(CrashActivity.this,
                                    Strings.get(R.string.crashactivity_035, removed));
                        }
                        exitSelect();
                        load();
                    }
                });
            }
        }, "crash-delete").start();
    }

    private void confirmClearAll() {
        if (items.isEmpty()) {
            AcToast.show(this, Strings.get(R.string.crashactivity_004));
            return;
        }
        AcDialog.builder(this)
                .setTitle(Strings.get(R.string.crashactivity_031))
                .setMessage(Strings.get(R.string.crashactivity_033))
                .setPositiveButton(Strings.get(R.string.crashactivity_025),
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                clearAll();
                            }
                        })
                .setNegativeButton(Strings.get(R.string.crashactivity_030), null)
                .show();
    }

    private void clearAll() {
        new Thread(new Runnable() {
            public void run() {
                final boolean ok = CrashStore.clearAll(CrashActivity.this);
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (!ok) {
                            AcToast.show(CrashActivity.this, Strings.get(R.string.crashactivity_037));
                            return;
                        }
                        AcToast.show(CrashActivity.this, Strings.get(R.string.crashactivity_036));
                        exitSelect();
                        load();
                    }
                });
            }
        }, "crash-clear").start();
    }

    /** 导出成文本文件，用户自己拿去发。 */
    private void exportFile() {
        if (items.isEmpty()) {
            AcToast.show(this, Strings.get(R.string.crashactivity_004));
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < items.size(); i++) {
            CrashRecord r = items.get(i);
            sb.append("========== CRASH ").append(r.time).append(" ==========\n");
            sb.append("thread : ").append(r.thread).append('\n');
            sb.append("device : ").append(r.device).append('\n');
            sb.append("android: ").append(r.os).append('\n');
            sb.append("abi    : ").append(r.abi).append('\n');
            sb.append("app    : ").append(r.appVersion).append('\n');
            sb.append("trace  :\n").append(r.stack).append("\n\n");
        }
        String name = "crash_log_"
                + new SimpleDateFormat("MMdd_HHmm", Locale.US).format(new Date()) + ".log";
        String path = StorageManager.getInstance(getApplicationContext()).saveExport(name, sb.toString());
        if (path == null) {
            AcToast.show(this, Strings.get(R.string.crashactivity_014));
            return;
        }
        AcToast.showLong(this, Strings.get(R.string.crashactivity_013, path));
        FileActions.share(this, new File(path));
    }

    /** 完整堆栈。放在弹窗里，不占着列表。 */
    private void showStack(final CrashRecord r) {
        String text = r.stack;
        if (text == null || text.length() == 0) {
            text = Strings.get(R.string.crashactivity_017);
        }
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(11);
        view.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_TEXT));
        view.setPadding(16, 16, 16, 16);
        view.setTextIsSelectable(true);

        AcDialog.builder(this)
                .setTitle(Strings.get(R.string.crashactivity_018))
                .setView(view)
                .setPositiveButton(Strings.get(R.string.crashactivity_019),
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                if (ClipUtil.copyGuarded(CrashActivity.this, r.stack)) {
                                    AcToast.show(CrashActivity.this,
                                            Strings.get(R.string.crashactivity_020));
                                }
                            }
                        })
                .setNegativeButton(Strings.get(R.string.crashactivity_008), null)
                .setNeutralButton(Strings.get(R.string.crashactivity_040),
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                confirmDeleteOne(r);
                            }
                        })
                .show();
    }

    private final class CrashAdapter extends BaseAdapter {

        public int getCount() {
            return items.size();
        }

        public Object getItem(int position) {
            // 4.4 的 AbsListView 在数据清空后仍会按旧行号要视图，这里必须兜住
            if (position < 0 || position >= items.size()) return null;
            return items.get(position);
        }

        public long getItemId(int position) {
            return position;
        }

        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            if (row == null) {
                row = LayoutInflater.from(CrashActivity.this)
                        .inflate(R.layout.item_crash, parent, false);
            }
            if (position < 0 || position >= items.size()) return row;
            final CrashRecord r = items.get(position);
            try {
                bind(row, r);
            } catch (Throwable t) {
                LogUtil.w(TAG, "bind row %d failed: %s", position, t.getMessage());
                ((TextView) row.findViewById(R.id.item_crash_location))
                        .setText(Strings.get(R.string.crashactivity_017));
            }
            return row;
        }
    }

    /** 一行：异常类型 + 位置 + 时间与机型。位置用醒目色，它是最有用的信息。 */
    private void bind(View row, final CrashRecord r) {
        TextView title = (TextView) row.findViewById(R.id.item_crash_title);
        TextView location = (TextView) row.findViewById(R.id.item_crash_location);
        TextView meta = (TextView) row.findViewById(R.id.item_crash_meta);
        TextView uploaded = (TextView) row.findViewById(R.id.item_crash_uploaded);
        CheckBox check = (CheckBox) row.findViewById(R.id.item_crash_check);

        title.setText(r.errorTypeShort());
        location.setText(r.location.length() > 0
                ? r.location : Strings.get(R.string.crashactivity_017));
        // 已经发出去的那份标一下，用户不用猜哪几条还欠着
        uploaded.setVisibility(r.uploaded ? View.VISIBLE : View.GONE);
        if (check != null) {
            check.setVisibility(selecting ? View.VISIBLE : View.GONE);
            check.setChecked(checked.contains(r.fingerprint()));
        }

        StringBuilder sb = new StringBuilder();
        if (r.time.length() > 0) sb.append(r.time);
        if (r.device.length() > 0) {
            if (sb.length() > 0) sb.append(" · ");
            sb.append(r.device);
        }
        meta.setText(sb.toString());

        row.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (selecting) {
                    toggleCheck(r);
                } else {
                    showStack(r);
                }
            }
        });
        row.setOnLongClickListener(new View.OnLongClickListener() {
            public boolean onLongClick(View v) {
                if (selecting) return false;
                enterSelect(r);
                return true;
            }
        });
        // 列表行是 LayoutInflater 出来的，不在 Activity 的 inflater 上，
        // ThemeApplier 刷不到，要自己着色一次
        ThemeRecolor.applyTo(row);
    }
}
