package xyz.zip8919.app.aichat;

import android.content.DialogInterface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;

/**
 * 模型编辑页：选提供商、填模型 ID，四项连通性测试实时展示 AI 回复。
 *
 * <p><b>为什么把「测试连通性」和「能力探测」合成一个按钮</b>：旧版分成
 * 「测试连通性」（只发一次最小对话）和「探测思考档位与图片输入」两个入口，
 * 用户得点两次、看两段不同格式的结果，而档位强度其实测不出可信差异。
 * 现在一次跑完基础连通、工具调用、视觉能力、关闭思考四项，每项下面显示
 * 模型这次实际回复的内容，测试完的结论直接写回能力开关。
 *
 * <p><b>新建模型的保存门禁</b>：新建模型点保存时若本次还没跑过测试，
 * 弹出选择「开始测试 / 跳过并保存 / 取消」——默认所有能力开关都打开，
 * 用户可以测试后保存，也可以明确跳过直接保存。已保存过的模型编辑时直接保存，
 * 不再打扰。
 *
 * <p>模型名（API ID）与显示名分开：请求里永远发 {@code name}，界面上优先显示 displayName。
 * 这个区分很关键——把显示名发出去，端点会直接 404。
 */
public class ModelEditActivity extends ThemedActivity {

    public static final String EXTRA_MODEL = "model";
    /** 新建时预选的提供商（从提供商编辑页进来）。 */
    public static final String EXTRA_PROVIDER = "provider";
    /** 从模型详情弹窗点「测试连通性」进来时自动开始测试。 */
    public static final String EXTRA_AUTO_TEST = "auto_test";

    private static final String TAG = "ModelEdit";

    private ConfigManager cfg;
    private ModelInfo editing;

    private TextView title, providerInfo;
    private Spinner providerSpinner;
    private EditText nameEt, displayEt;
    private CheckBox visionCb, thinkingCb, toolCb;
    private Button testBtn, saveBtn, deleteBtn, defaultBtn;
    private LinearLayout testItems;
    /** 本次测试的 Token 合计（四项相加）；没有用量时隐藏。 */
    private TextView tokenTotal;
    /** 四项表格下方的「重试未通过项」：四项里有多个失败时一次排队重测，不用逐项点。 */
    private TextView retryAllBtn;
    /** 批量重试队列：待重测的项下标，串行消费。 */
    private final ArrayList<Integer> retryQueue = new ArrayList<Integer>();

    /** 一项测试对应的界面控件与最近一次结论的 Token。 */
    private static final class TestRow {
        TextView title;
        TextView status;
        TextView usage;
        TextView reply;
        TextView note;
        TextView retry;
        int promptTokens;
        int completionTokens;
        int totalTokens;
        /** 该项最近一次结论（未测/正在测为 null）；决定行尾按钮与重试后的自动补测。 */
        CapabilityProbe.Item item;
        /** 行尾按钮当前动作（CapabilityProbe.ACTION_*）。 */
        int action;
    }

    private final TestRow[] rows = new TestRow[CapabilityProbe.ITEM_COUNT];

    /**
     * 测试得到的「能否关闭思考」结论；null 表示没测出来。
     *
     * <p>新建模型时还没法写回配置（记录尚不存在），只能随保存一起落盘。
     */
    private Boolean probedOffBlocked;
    /** 本次进入页面后是否已经跑过连通性测试（新建模型保存门禁用）。 */
    private boolean testedThisSession;
    /** 本次测试取得结论的时间；新建模型保存时写进 probedAt，列表徽标与「只测未测试」要靠它。 */
    private long testedAt;
    /** 基础连通性的本次结论；新建模型保存时写进 basicOk。 */
    private Boolean probedBasicOk;

    /** 下拉里每一项对应的提供商唯一标识；空串表示「（未指定）」。 */
    private final List<String> providerKeys = new ArrayList<String>();
    private String presetProvider;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private boolean busy;
    /** 测试或单项重试进行中置 false 时，线程在下一个请求前（或自动重试等待中）退出。 */
    private volatile boolean running;

    @Override
    protected void onDestroy() {
        running = false;
        super.onDestroy();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_model_edit);
        cfg = ConfigManager.getInstance();

        title = (TextView) findViewById(R.id.me_title);
        providerInfo = (TextView) findViewById(R.id.me_provider_info);
        providerSpinner = (Spinner) findViewById(R.id.me_provider);
        nameEt = (EditText) findViewById(R.id.me_name);
        displayEt = (EditText) findViewById(R.id.me_display_name);
        visionCb = (CheckBox) findViewById(R.id.me_vision);
        thinkingCb = (CheckBox) findViewById(R.id.me_thinking);
        toolCb = (CheckBox) findViewById(R.id.me_tool);
        testBtn = (Button) findViewById(R.id.me_test);
        saveBtn = (Button) findViewById(R.id.me_save);
        deleteBtn = (Button) findViewById(R.id.me_delete);
        defaultBtn = (Button) findViewById(R.id.me_set_default);
        testItems = (LinearLayout) findViewById(R.id.me_test_items);
        tokenTotal = (TextView) findViewById(R.id.me_token_total);

        buildTestRows();

        String modelName = getIntent().getStringExtra(EXTRA_MODEL);
        presetProvider = getIntent().getStringExtra(EXTRA_PROVIDER);
        if (modelName != null) editing = cfg.getModel(modelName);

        findViewById(R.id.me_back).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { finish(); }
        });
        saveBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { save(); }
        });
        // 「设为默认」= 先按当前输入落库，再把它设为默认。已保存的模型不必先点保存再来一次，
        // 新建的模型也能一步到位（否则新模型根本没有标识可设）。
        defaultBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { saveInternal(true); }
        });
        deleteBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { confirmDelete(); }
        });
        testBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (busy) {
                    // 测试进行中（包括自动重试等待）再点一次 = 停止
                    running = false;
                    retryQueue.clear();
                    testBtn.setText(Strings.get(R.string.capabilityprobe_058));
                } else {
                    runTest();
                }
            }
        });

        buildProviderSpinner();
        fillFields();
        providerSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                updateProviderInfo();
            }
            public void onNothingSelected(AdapterView<?> p) { }
        });
        updateProviderInfo();
        LogUtil.i(TAG, "onCreate: %s model=%s provider=%s",
                editing == null ? "new" : "edit", modelName, presetProvider);

        if (getIntent().getBooleanExtra(EXTRA_AUTO_TEST, false)) {
            ui.post(new Runnable() {
                public void run() {
                    if (!isFinishing()) runTest();
                }
            });
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    /** 设置某一行尾的动作按钮（无 / 测试 / 重试 / 停止）的文案与显隐。 */
    private void setRowAction(int index, int action) {
        if (index < 0 || index >= rows.length) return;
        TestRow r = rows[index];
        if (r == null) return;
        r.action = action;
        String text = CapabilityProbe.actionText(action);
        r.retry.setText(text);
        r.retry.setVisibility(action == CapabilityProbe.ACTION_NONE ? View.GONE : View.VISIBLE);
        if (!busy) updateRetryAll();
    }

    /** 把四项测试的结果行放进页面，初始状态都是「等待测试」。 */
    private void buildTestRows() {
        int[] titleIds = {
                R.string.capabilityprobe_027, R.string.capabilityprobe_028,
                R.string.capabilityprobe_029, R.string.capabilityprobe_030
        };
        int primary = ThemeTokens.get(this, ThemeTokens.AC_TEXT);
        int secondary = ThemeTokens.get(this, ThemeTokens.AC_TEXT_SECONDARY);
        testItems.addView(ProbeDetailView.tableHead(this));
        LayoutInflater inf = LayoutInflater.from(this);
        for (int i = 0; i < CapabilityProbe.ITEM_COUNT; i++) {
            final int idx = i;
            View row = inf.inflate(R.layout.item_model_test, testItems, false);
            TestRow h = new TestRow();
            h.title = (TextView) row.findViewById(R.id.mt_title);
            h.status = (TextView) row.findViewById(R.id.mt_status);
            h.usage = (TextView) row.findViewById(R.id.mt_usage);
            h.reply = (TextView) row.findViewById(R.id.mt_reply);
            h.note = (TextView) row.findViewById(R.id.mt_note);
            h.retry = (TextView) row.findViewById(R.id.mt_retry);
            h.title.setText(Strings.get(titleIds[i]));
            h.title.setTextColor(primary);
            h.status.setText(Strings.get(R.string.capabilityprobe_031));
            h.status.setTextColor(secondary);
            h.usage.setText("");
            h.usage.setTextColor(secondary);
            h.reply.setTextColor(secondary);
            h.note.setTextColor(secondary);
            h.retry.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_PRIMARY));
            h.retry.setVisibility(View.GONE);
            h.retry.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    TestRow r = rows[idx];
                    if (r == null) return;
                    if (r.action == CapabilityProbe.ACTION_STOP) {
                        // 正在测试/429 重试等待中：点一下立即停止（队列里的也一并停掉）
                        running = false;
                        retryQueue.clear();
                        testBtn.setText(Strings.get(R.string.capabilityprobe_058));
                    } else if (r.action != CapabilityProbe.ACTION_NONE) {
                        retestItem(idx);
                    }
                }
            });
            rows[i] = h;
            testItems.addView(row);
        }
        retryAllBtn = new TextView(this);
        retryAllBtn.setTextSize(13);
        retryAllBtn.setGravity(Gravity.CENTER);
        retryAllBtn.setPadding(0, dp(10), 0, dp(10));
        retryAllBtn.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_PRIMARY));
        retryAllBtn.setVisibility(View.GONE);
        retryAllBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { retestFailed(); }
        });
        testItems.addView(retryAllBtn);
    }

    private void buildProviderSpinner() {
        List<String> labels = new ArrayList<String>();
        providerKeys.clear();
        providerKeys.add("");
        labels.add(Strings.get(R.string.modeleditactivity_001));
        for (ProviderInfo p : cfg.getProviders()) {
            providerKeys.add(p.name);
            labels.add(p.label());
        }
        ArrayAdapter<String> a = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, labels);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        providerSpinner.setAdapter(a);
    }

    private void fillFields() {
        if (editing == null) {
            title.setText(Strings.get(R.string.modeleditactivity_002));
            deleteBtn.setVisibility(View.GONE);
            // 新建模型默认打开所有能力开关，测试或跳过都由用户决定
            visionCb.setChecked(true);
            thinkingCb.setChecked(true);
            toolCb.setChecked(true);
            selectProvider(presetProvider);
        } else {
            title.setText(editing.label());
            deleteBtn.setVisibility(View.VISIBLE);
            nameEt.setText(editing.name);
            displayEt.setText(editing.displayName == null ? "" : editing.displayName);
            visionCb.setChecked(editing.supportsVision);
            thinkingCb.setChecked(editing.supportsThinking);
            toolCb.setChecked(editing.supportsTools);
            selectProvider(editing.provider);
        }
        updateDefaultButton();
    }

    /** 已是默认模型时禁用按钮并把文案换掉，避免重复点击产生「设了没反应」的错觉。 */
    private void updateDefaultButton() {
        if (defaultBtn == null) return;
        if (busy) {
            defaultBtn.setEnabled(false);
            return;
        }
        boolean isDefault = editing != null && cfg.isDefaultModel(editing);
        defaultBtn.setEnabled(!isDefault);
        defaultBtn.setText(isDefault ? Strings.get(R.string.modeleditactivity_005) : Strings.get(R.string.modeleditactivity_006));
    }

    private void selectProvider(String key) {
        if (key == null) return;
        for (int i = 0; i < providerKeys.size(); i++) {
            if (key.equals(providerKeys.get(i))) {
                providerSpinner.setSelection(i, false);
                return;
            }
        }
    }

    private String selectedProvider() {
        int pos = providerSpinner.getSelectedItemPosition();
        if (pos < 0 || pos >= providerKeys.size()) return "";
        return providerKeys.get(pos);
    }

    private void updateProviderInfo() {
        String key = selectedProvider();
        ProviderInfo p = key.length() == 0 ? null : cfg.getProvider(key);
        if (p == null) {
            providerInfo.setText(Strings.get(R.string.modeleditactivity_007));
            return;
        }
        String url = Endpoint.chatUrl(p);
        String keyState = (p.apiKey == null || p.apiKey.trim().length() == 0)
                ? Strings.get(R.string.modeleditactivity_008) : "";
        providerInfo.setText(url + keyState);
    }

    // ---- 连通性测试（四项） ----

    private void resetRows() {
        for (int i = 0; i < rows.length; i++) {
            TestRow r = rows[i];
            if (r == null) continue;
            r.status.setText(Strings.get(R.string.capabilityprobe_031));
            r.status.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_TEXT_SECONDARY));
            r.usage.setText("");
            r.reply.setText("");
            r.reply.setVisibility(View.GONE);
            r.note.setText("");
            r.note.setVisibility(View.GONE);
            r.item = null;
            setRowAction(i, CapabilityProbe.ACTION_NONE);
            r.promptTokens = 0;
            r.completionTokens = 0;
            r.totalTokens = 0;
        }
        if (tokenTotal != null) tokenTotal.setVisibility(View.GONE);
        if (retryAllBtn != null) retryAllBtn.setVisibility(View.GONE);
    }

    /** 当前有几项还能重试（按行尾动作算）。 */
    private int retryableCount() {
        int n = 0;
        for (int i = 0; i < rows.length; i++) {
            TestRow r = rows[i];
            if (r != null && r.action == CapabilityProbe.ACTION_RETRY) n++;
        }
        return n;
    }

    /** 刷新「重试未通过项」按钮：没有可重试的项就收起，测试中不显示。 */
    private void updateRetryAll() {
        if (retryAllBtn == null) return;
        int n = (busy || running) ? 0 : retryableCount();
        if (n <= 0) {
            retryAllBtn.setVisibility(View.GONE);
        } else {
            retryAllBtn.setText(Strings.get(R.string.capabilityprobe_087, n));
            retryAllBtn.setVisibility(View.VISIBLE);
        }
    }

    /**
     * 一次重试所有还能重试的项（未通过 / 未判定 / 已停止 / 未配置 Key）：
     * 逐项串行重测，跑完一项再接下一项（中途点测试按钮变成的「停止」随时可停）。
     */
    private void retestFailed() {
        if (busy) {
            AcToast.show(this, Strings.get(R.string.capabilityprobe_053));
            return;
        }
        final ArrayList<Integer> pending = new ArrayList<Integer>();
        for (int i = 0; i < rows.length; i++) {
            TestRow r = rows[i];
            if (r != null && r.action == CapabilityProbe.ACTION_RETRY) pending.add(Integer.valueOf(i));
        }
        if (pending.isEmpty()) {
            AcToast.show(this, Strings.get(R.string.capabilityprobe_088));
            return;
        }
        retryQueue.clear();
        retryQueue.addAll(pending);
        retryNextQueued();
    }

    /** 取队列里下一项去重测；跑完后由 {@link #onRetestQueueIdle()} 接着走。 */
    private void retryNextQueued() {
        if (isFinishing() || retryQueue.isEmpty()) return;
        if (busy) return;
        int index = retryQueue.remove(0).intValue();
        TestRow r = rows[index];
        if (r == null) {
            retryNextQueued();
            return;
        }
        retestItem(index);
    }

    /** 单次重测结束（busy 已归 false）：队列里还有就接着跑下一项。 */
    private void onRetestQueueIdle() {
        if (retryQueue.isEmpty()) {
            updateRetryAll();
            return;
        }
        // 已经跑完的项从「可重试」转成结论；队列里已排好的照旧跑，不必重算
        retryNextQueued();
    }

    /** 测试前的输入校验；通过返回提供商当前配置快照，否则提示并返回 null。 */
    private ProviderInfo readyProvider(String model) {
        if (model.length() == 0) {
            AcToast.show(this, Strings.get(R.string.modeleditactivity_015));
            return null;
        }
        String key = selectedProvider();
        ProviderInfo p = key.length() == 0 ? null : cfg.getProvider(key);
        if (p == null) {
            AcToast.show(this, Strings.get(R.string.modeleditactivity_016));
            return null;
        }
        if (CapabilityProbe.missingKey(p)) {
            AcToast.show(this, Strings.get(R.string.modeleditactivity_017));
            return null;
        }
        return p;
    }

    /** 把四项当前记录里的 Token 相加显示在结果下方。 */
    private void updateTokenTotal() {
        if (tokenTotal == null) return;
        int p = 0, c = 0, t = 0;
        for (int i = 0; i < rows.length; i++) {
            if (rows[i] == null) continue;
            p += rows[i].promptTokens;
            c += rows[i].completionTokens;
            t += rows[i].totalTokens;
        }
        String text = CapabilityProbe.totalTokenText(t, p, c);
        tokenTotal.setText(text);
        tokenTotal.setVisibility(text.length() == 0 ? View.GONE : View.VISIBLE);
    }

    /** 用当前输入框的值测试：不用先保存，「填好就能验」是这个按钮存在的意义。 */
    private void runTest() {
        if (busy) return;
        String model = nameEt.getText().toString().trim();
        ProviderInfo p = readyProvider(model);
        if (p == null) return;
        busy = true;
        running = true;
        testBtn.setText(Strings.get(R.string.modelconfigactivity_097));
        saveBtn.setEnabled(false);
        updateDefaultButton();
        resetRows();
        final ProviderInfo snap = p.copy();
        final String modelId = model;
        new Thread(new Runnable() {
            public void run() {
                final CapabilityProbe.Report rep = CapabilityProbe.probe(snap, modelId,
                        new CapabilityProbe.Listener() {
                            public void onItemStart(final int index) {
                                ui.post(new Runnable() {
                                    public void run() {
                                        if (isFinishing()) return;
                                        TestRow r = rows[index];
                                        if (r == null) return;
                                        r.status.setText(Strings.get(R.string.capabilityprobe_032));
                                        r.status.setTextColor(ThemeTokens.get(ModelEditActivity.this,
                                                ThemeTokens.AC_TEXT_SECONDARY));
                                        r.usage.setText("");
                                        r.reply.setText("");
                                        r.reply.setVisibility(View.GONE);
                                        r.note.setText("");
                                        r.note.setVisibility(View.GONE);
                                        r.item = null;
                                        setRowAction(index, CapabilityProbe.ACTION_STOP);
                                    }
                                });
                            }

                            public void onItemReply(final int index, final String reply) {
                                ui.post(new Runnable() {
                                    public void run() {
                                        if (isFinishing()) return;
                                        TestRow r = rows[index];
                                        if (r == null) return;
                                        r.reply.setText(reply == null || reply.length() == 0 ? ""
                                                : Strings.get(R.string.capabilityprobe_059, reply));
                                        r.reply.setVisibility(reply == null || reply.length() == 0
                                                ? View.GONE : View.VISIBLE);
                                    }
                                });
                            }

                            public void onItemDone(final int index, final CapabilityProbe.Item item) {
                                ui.post(new Runnable() {
                                    public void run() {
                                        if (isFinishing()) return;
                                        bindItemResult(index, item);
                                    }
                                });
                            }

                            public void onItemRetryWait(final int index, final int code,
                                    final int retry, final int max, final long delayMs) {
                                ui.post(new Runnable() {
                                    public void run() {
                                        if (isFinishing()) return;
                                        TestRow rr = rows[index];
                                        if (rr == null) return;
                                        rr.status.setText(Strings.get(R.string.capabilityprobe_057));
                                        rr.status.setTextColor(0xFFB26A00);
                                        rr.note.setText(CapabilityProbe.retryWaitText(
                                                code, retry, max, delayMs));
                                        rr.note.setVisibility(View.VISIBLE);
                                        setRowAction(index, CapabilityProbe.ACTION_STOP);
                                    }
                                });
                            }
                        }, new CapabilityProbe.Stop() {
                            public boolean stopped() { return !running; }
                        });
                ui.post(new Runnable() {
                    public void run() {
                        busy = false;
                        running = false;
                        if (isFinishing()) return;
                        testBtn.setEnabled(true);
                        testBtn.setText(Strings.get(R.string.activity_model_edit_011));
                        saveBtn.setEnabled(true);
                        if (!rep.ok()) {
                            AcToast.show(ModelEditActivity.this, rep.error);
                            TestRow r = rows[CapabilityProbe.ITEM_BASIC];
                            r.status.setText(Strings.get(R.string.capabilityprobe_035));
                            r.note.setText(rep.error);
                            r.note.setVisibility(View.VISIBLE);
                            updateDefaultButton();
                            return;
                        }
                        testedThisSession = true;
                        applyTestResults(rep, modelId);
                        updateTokenTotal();
                        updateDefaultButton();
                        updateRetryAll();
                    }
                });
            }
        }, "aichat-test-model").start();
        LogUtil.i(TAG, "connectivity test start: %s@%s", modelId, snap.name);
    }

    private void bindItemResult(int index, CapabilityProbe.Item item) {
        TestRow r = rows[index];
        if (r == null || item == null) return;
        int color = CapabilityProbe.passColor(item);
        if (color == 0) color = ThemeTokens.get(this, ThemeTokens.AC_TEXT_SECONDARY);
        r.status.setText(CapabilityProbe.stateIcon(item) + " "
                + CapabilityProbe.stateText(item));
        r.status.setTextColor(color);
        r.usage.setText(CapabilityProbe.usageText(item));
        if (item.reply != null && item.reply.length() > 0) {
            r.reply.setText(Strings.get(R.string.capabilityprobe_059, item.reply));
            r.reply.setVisibility(View.VISIBLE);
        } else {
            r.reply.setVisibility(View.GONE);
        }
        // 耗时已经进了用量列（usageText 带 ms/s），原因行不再重复显示它。
        String note = item.note == null ? "" : item.note;
        if (note.length() > 0) {
            r.note.setText(note);
            r.note.setVisibility(View.VISIBLE);
        } else {
            r.note.setVisibility(View.GONE);
        }
        r.promptTokens = item.promptTokens;
        r.completionTokens = item.completionTokens;
        r.totalTokens = item.totalTokens;
        r.item = item;
        setRowAction(index, CapabilityProbe.actionOf(item));
        LogUtil.i(TAG, "test item %d pass=%s skipped=%s ms=%d tokens=%d note=%s",
                index, item.pass, item.skipped, item.ms, item.totalTokens, item.note);
    }

    /** 单项重试：只重发这一项的请求，完成后把结论写回开关与已保存配置。 */
    private void retestItem(final int index) {
        if (busy) {
            // 正在测这一项时点别项的「重试」：明确告诉用户为什么没反应，别像按钮坏了
            AcToast.show(this, Strings.get(R.string.capabilityprobe_053));
            return;
        }
        final String model = nameEt.getText().toString().trim();
        final ProviderInfo p = readyProvider(model);
        if (p == null) return;
        busy = true;
        running = true;
        testBtn.setText(Strings.get(R.string.modelconfigactivity_097));
        saveBtn.setEnabled(false);
        updateDefaultButton();
        final TestRow r = rows[index];
        if (r != null) {
            r.status.setText(Strings.get(R.string.capabilityprobe_032));
            r.status.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_TEXT_SECONDARY));
            r.usage.setText("");
            r.reply.setText("");
            r.reply.setVisibility(View.GONE);
            r.note.setText("");
            r.note.setVisibility(View.GONE);
            r.item = null;
            setRowAction(index, CapabilityProbe.ACTION_STOP);
            r.promptTokens = 0;
            r.completionTokens = 0;
            r.totalTokens = 0;
        }
        updateTokenTotal();
        // 基础连通性重试通过后，当时被它跳过的后续项（工具/视觉/关闭思考）自动补测完
        final boolean[] follow = new boolean[CapabilityProbe.ITEM_COUNT];
        if (index == CapabilityProbe.ITEM_BASIC) {
            for (int j = CapabilityProbe.ITEM_BASIC + 1; j < CapabilityProbe.ITEM_COUNT; j++) {
                TestRow rj = rows[j];
                follow[j] = rj == null || rj.item == null || rj.item.skipped;
            }
        }
        final ProviderInfo snap = p.copy();
        new Thread(new Runnable() {
            public void run() {
                final List<CapabilityProbe.Item> results = CapabilityProbe.probeItemAndFollow(
                        snap, model, index, follow,
                        new CapabilityProbe.Listener() {
                            public void onItemStart(final int i) {
                                ui.post(new Runnable() {
                                    public void run() {
                                        if (isFinishing()) return;
                                        TestRow rr = rows[i];
                                        if (rr == null) return;
                                        rr.status.setText(Strings.get(R.string.capabilityprobe_032));
                                        rr.status.setTextColor(ThemeTokens.get(ModelEditActivity.this,
                                                ThemeTokens.AC_TEXT_SECONDARY));
                                        rr.usage.setText("");
                                        rr.reply.setText("");
                                        rr.reply.setVisibility(View.GONE);
                                        rr.note.setText("");
                                        rr.note.setVisibility(View.GONE);
                                        rr.item = null;
                                        setRowAction(i, CapabilityProbe.ACTION_STOP);
                                    }
                                });
                            }

                            public void onItemReply(final int i, final String reply) {
                                ui.post(new Runnable() {
                                    public void run() {
                                        if (isFinishing()) return;
                                        TestRow rr = rows[i];
                                        if (rr == null) return;
                                        rr.reply.setText(reply == null || reply.length() == 0 ? ""
                                                : Strings.get(R.string.capabilityprobe_059, reply));
                                        rr.reply.setVisibility(reply == null || reply.length() == 0
                                                ? View.GONE : View.VISIBLE);
                                    }
                                });
                            }

                            public void onItemDone(final int i, final CapabilityProbe.Item it) {
                                ui.post(new Runnable() {
                                    public void run() {
                                        if (isFinishing()) return;
                                        bindItemResult(i, it);
                                    }
                                });
                            }

                            public void onItemRetryWait(final int i, final int code,
                                    final int retry, final int max, final long delayMs) {
                                ui.post(new Runnable() {
                                    public void run() {
                                        if (isFinishing()) return;
                                        TestRow rr = rows[i];
                                        if (rr == null) return;
                                        rr.status.setText(Strings.get(R.string.capabilityprobe_057));
                                        rr.status.setTextColor(0xFFB26A00);
                                        rr.note.setText(CapabilityProbe.retryWaitText(
                                                code, retry, max, delayMs));
                                        rr.note.setVisibility(View.VISIBLE);
                                        setRowAction(i, CapabilityProbe.ACTION_STOP);
                                    }
                                });
                            }
                        }, new CapabilityProbe.Stop() {
                            public boolean stopped() { return !running; }
                        });
                ui.post(new Runnable() {
                    public void run() {
                        busy = false;
                        running = false;
                        if (isFinishing()) return;
                        testBtn.setEnabled(true);
                        testBtn.setText(Strings.get(R.string.activity_model_edit_011));
                        saveBtn.setEnabled(true);
                        for (int k = 0; k < results.size(); k++) {
                            CapabilityProbe.Item item = results.get(k);
                            onItemSettled(item.index, item, model);
                        }
                        updateTokenTotal();
                        updateDefaultButton();
                        onRetestQueueIdle();
                    }
                });
            }
        }, "aichat-retest-item").start();
        LogUtil.i(TAG, "retest item %d: %s@%s", index, model, snap.name);
    }

    /** 单项重试有结论后：同步能力开关、按需写回已保存模型。 */
    private void onItemSettled(int index, CapabilityProbe.Item item, String modelId) {
        if (item == null || item.skipped || item.pass == null) return;
        testedThisSession = true;
        if (index == CapabilityProbe.ITEM_BASIC) {
            probedBasicOk = item.pass;
        } else if (index == CapabilityProbe.ITEM_TOOL) {
            toolCb.setChecked(item.pass.booleanValue());
            testedAt = System.currentTimeMillis();
        } else if (index == CapabilityProbe.ITEM_VISION) {
            visionCb.setChecked(item.pass.booleanValue());
            testedAt = System.currentTimeMillis();
        } else if (index == CapabilityProbe.ITEM_OFF) {
            if (!CapabilityProbe.noThinkingNote(item.note)) {
                thinkingCb.setChecked(true);
                probedOffBlocked = Boolean.valueOf(!item.pass.booleanValue());
            }
            testedAt = System.currentTimeMillis();
        }
        LogUtil.i(TAG, "retest settled %d %s pass=%s", index, modelId, item.pass);
        if (editing == null) return;
        String name = nameEt.getText().toString().trim();
        String provider = selectedProvider();
        if (!editing.name.equals(name) || !editing.provider.equals(provider)) return;
        ModelInfo target = cfg.findModel(editing.provider, editing.name);
        if (target == null) return;
        CapabilityProbe.applyItem(target, item);
        cfg.bumpProbeRevision();
        cfg.save();
    }

    /** 测试完成后把结论写回能力开关，已保存的模型立即落盘。 */
    private void applyTestResults(CapabilityProbe.Report rep, String modelId) {
        CapabilityProbe.Item basic = rep.items[CapabilityProbe.ITEM_BASIC];
        if (basic.pass != null) probedBasicOk = basic.pass;
        CapabilityProbe.Item tool = rep.items[CapabilityProbe.ITEM_TOOL];
        CapabilityProbe.Item vision = rep.items[CapabilityProbe.ITEM_VISION];
        CapabilityProbe.Item off = rep.items[CapabilityProbe.ITEM_OFF];
        if (tool.pass != null) toolCb.setChecked(tool.pass.booleanValue());
        if (vision.pass != null) visionCb.setChecked(vision.pass.booleanValue());
        if (off.pass != null && !CapabilityProbe.noThinkingNote(off.note)) {
            // 无思考模型（没有推理正文）不打开「支持思考」；关不掉 → thinkingOffBlocked=true，能关 → false
            thinkingCb.setChecked(true);
            probedOffBlocked = Boolean.valueOf(!off.pass.booleanValue());
        }
        if (tool.pass != null || vision.pass != null || off.pass != null) {
            testedAt = System.currentTimeMillis();
        }
        LogUtil.i(TAG, "test done %s: basic=%s tool=%s vision=%s off=%s",
                modelId, rep.items[CapabilityProbe.ITEM_BASIC].pass, tool.pass,
                vision.pass, off.pass);
        if (editing != null) persistTest(rep);
    }

    /**
     * 把测试结论写进已保存的那条模型并落盘。
     *
     * <p>只处理「这条模型已经存在且没改名字/提供商」的情况：新建页面上还没保存的模型
     * 不能凭空出现，改名后按唯一键也找不到原记录，留给保存流程处理。
     */
    private void persistTest(CapabilityProbe.Report rep) {
        if (editing == null) return;
        String name = nameEt.getText().toString().trim();
        String provider = selectedProvider();
        if (!editing.name.equals(name) || !editing.provider.equals(provider)) {
            LogUtil.d(TAG, "test persisted on save only: name/provider changed");
            return;
        }
        ModelInfo target = cfg.findModel(editing.provider, editing.name);
        if (target == null) return;
        CapabilityProbe.applyTo(target, rep);
        cfg.bumpProbeRevision();
        cfg.save();
        LogUtil.i(TAG, "test persisted: %s@%s tools=%s vision=%s thinking=%s offBlocked=%s",
                target.name, target.provider, target.supportsTools,
                target.supportsVision, target.supportsThinking, target.thinkingOffBlocked);
    }

    // ---- 保存 / 删除 ----

    private void save() {
        saveInternal(false);
    }

    /**
     * 落库。
     *
     * @param makeDefault 同时设为默认模型。★ 必须先设默认再 save() ——
     *                    setDefaultModel 只改内存，早先的代码把 save 写在它前面，
     *                    改名后同步默认模型的那次修改其实一次都没落盘。
     */
    private void saveInternal(final boolean makeDefault) {
        if (busy) return;
        String name = nameEt.getText().toString().trim();
        String display = displayEt.getText().toString().trim();
        String provider = selectedProvider();
        if (name.length() == 0) {
            AcToast.show(this, Strings.get(R.string.modeleditactivity_033));
            nameEt.requestFocus();
            return;
        }
        if (provider.length() == 0) {
            AcToast.show(this, Strings.get(R.string.modeleditactivity_034));
            return;
        }
        if (cfg.getProvider(provider) == null) {
            AcToast.show(this, Strings.get(R.string.modeleditactivity_035, provider));
            return;
        }
        if (cfg.isModelNameTaken(provider, name, editing)) {
            AcToast.show(this, Strings.get(R.string.modeleditactivity_036, name));
            nameEt.requestFocus();
            return;
        }
        if (editing == null && !testedThisSession) {
            // 新建模型还没测过连通性：给一次「先测或跳过保存」的选择
            AcDialog.builder(this)
                    .setTitle(Strings.get(R.string.modeleditactivity_048))
                    .setMessage(Strings.get(R.string.modeleditactivity_049))
                    .setPositiveButton(Strings.get(R.string.modeleditactivity_051),
                            new DialogInterface.OnClickListener() {
                                public void onClick(DialogInterface d, int w) {
                                    runTest();
                                }
                            })
                    .setNeutralButton(Strings.get(R.string.modeleditactivity_050),
                            new DialogInterface.OnClickListener() {
                                public void onClick(DialogInterface d, int w) {
                                    doSave(makeDefault, true);
                                }
                            })
                    .setNegativeButton(Strings.get(R.string.modeleditactivity_052), null)
                    .show();
            return;
        }
        doSave(makeDefault, false);
    }

    private void doSave(boolean makeDefault, boolean skippedTest) {
        String name = nameEt.getText().toString().trim();
        String display = displayEt.getText().toString().trim();
        String provider = selectedProvider();
        boolean creating = editing == null;
        ModelInfo target = creating ? new ModelInfo() : editing;
        // 唯一键在改字段之前取：改完 name/provider 后旧键就还原不出来了。
        // 默认模型存的是唯一键，改名或换提供商都必须跟着更新，否则默认模型悬空。
        String oldKey = creating ? null : target.key();
        boolean wasDefault = !creating && cfg.isDefaultModel(target);
        target.name = name;
        target.displayName = display;
        target.provider = provider;
        target.supportsVision = visionCb.isChecked();
        target.supportsThinking = thinkingCb.isChecked();
        target.supportsTools = toolCb.isChecked();
        if (probedOffBlocked != null) {
            target.thinkingOffBlocked = probedOffBlocked.booleanValue();
        }
        if (testedAt > 0) target.probedAt = testedAt;
        if (probedBasicOk != null) target.basicOk = probedBasicOk.booleanValue();
        if (creating) {
            cfg.getModels().add(target);
        }
        if (wasDefault && oldKey != null && !oldKey.equals(target.key())) {
            cfg.setDefaultModel(target.key());
            LogUtil.i(TAG, "default model key '%s' -> '%s'", oldKey, target.key());
        }
        if (makeDefault) {
            cfg.setDefaultModel(target.key());
            LogUtil.i(TAG, "set as default: %s", target.key());
        }
        // 默认模型的变更必须在这里落盘：上面的 setDefaultModel 只动内存
        cfg.save();
        AcToast.show(this, skippedTest
                ? Strings.get(R.string.modeleditactivity_053)
                : (makeDefault ? Strings.get(R.string.modeleditactivity_037)
                        : Strings.get(R.string.modeleditactivity_038)));
        LogUtil.i(TAG, "save: %s@%s vision=%s thinking=%s tools=%s new=%s tested=%s",
                target.name, target.provider, target.supportsVision,
                target.supportsThinking, target.supportsTools, creating, testedThisSession);
        finish();
    }

    private void confirmDelete() {
        if (editing == null) return;
        AcDialog.builder(this)
                .setTitle(Strings.get(R.string.modeleditactivity_039))
                .setMessage(Strings.get(R.string.modeleditactivity_040, editing.label()))
                .setPositiveButton(Strings.get(R.string.modeleditactivity_041), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        boolean wasDefault = cfg.isDefaultModel(editing);
                        cfg.getModels().remove(editing);
                        if (wasDefault) {
                            List<ModelInfo> all = cfg.getModels();
                            cfg.setDefaultModel(all.isEmpty() ? "" : all.get(0).key());
                            LogUtil.i(TAG, "default model removed, fallback to %s",
                                    cfg.getDefaultModel());
                        }
                        cfg.save();
                        LogUtil.i(TAG, "delete model %s", editing.name);
                        AcToast.show(ModelEditActivity.this, Strings.get(R.string.modeleditactivity_042));
                        finish();
                    }
                })
                .setNegativeButton(Strings.get(R.string.modeleditactivity_043), null)
                .show();
    }
}
