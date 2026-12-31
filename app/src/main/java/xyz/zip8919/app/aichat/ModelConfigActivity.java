package xyz.zip8919.app.aichat;

import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 管理模型：提供商 / 模型两个页签，顶部切换（与「小工具」页同一套分段交互）。
 *
 * <p>此前是一个页面上下两个 ListView、所有编辑都是 AlertDialog：模型多起来以后
 * 既看不到谁配了什么，也没法批量操作，更没法判断某个提供商到底通不通。
 *
 * <p>本页只做「列表 + 入口 + 批量」，单个对象的字段编辑都在
 * {@link ProviderEditActivity} / {@link ModelEditActivity}，避免弹窗里塞六个输入框。
 *
 * <p>数据一律现读现写 {@link ConfigManager}（内存里的 COW 列表就是唯一真相），
 * 编辑页保存后回 onResume 重新拉一遍，不做跨页缓存。
 */
public class ModelConfigActivity extends ThemedActivity {

    private static final String TAG = "ModelConfig";

    private static final int REQ_PROVIDER = 3001;
    private static final int REQ_MODEL = 3002;

    /** 排序方式。 */
    private static final int SORT_CUSTOM = 0;
    private static final int SORT_NAME = 1;
    private static final int SORT_PROVIDER = 2;
    private static final int SORT_FEATURE = 3;

    private ConfigManager cfg;

    // 页签
    private Button tabProvider, tabModel;
    private LinearLayout panelProvider, panelModel;
    private boolean modelTab;

    // 提供商
    private ListView providerList;
    private TextView providerEmpty;
    private ConfigRowAdapter providerAdapter;
    private LinearLayout providerSelBar;
    private TextView providerSelCount;
    private Button providerMulti;

    // 模型
    private ListView modelList;
    private TextView modelEmpty, modelStatus;
    private ConfigRowAdapter modelAdapter;
    private EditText modelSearch;
    private Spinner filterProvider, sortMode;
    private Button sortDir, modelTestAll, modelMulti, modelProbeUnprobed;
    private LinearLayout modelSelBar;
    private TextView modelSelCount;

    private boolean providerSelection;
    private boolean modelSelection;
    private boolean sortAscending = true;
    private int sortKind = SORT_NAME;
    private String filterProviderName = "";
    private String searchText = "";
    /** 批量探测进行中的标记；置 false 时当前批次的线程会在下一个请求前退出。 */
    private final AtomicBoolean probing = new AtomicBoolean(false);
    private int probeTotal;
    private int probeDone;
    /** 批量测试进行中展示四项详情的对话框；结束后关闭。 */
    private AlertDialog probeDialog;
    private ProbeDetailView probeView;
    /** 最近一次批量测试收集到的结果行（测试中「查看结果」与结束后的汇总页共用）。 */
    private List<ProbeResultTable.Row> probeRows;
    /** 最近一次批量测试的失败/未得出结论计数（测试中查看时取最新值）。 */
    private AtomicInteger probeFail;
    /** 详情弹窗底部的「重试未通过项」按钮：跑完后出现，点一下把所有可重试项串行重跑。 */
    private TextView retryAllBtn;
    private final Handler ui = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_model_config);
        cfg = ConfigManager.getInstance();

        bindViews();
        wireTabs();
        wireProviderPanel();
        wireModelPanel();

        showTab(false);
        LogUtil.i(TAG, "onCreate: providers=%d models=%d",
                cfg.getProviders().size(), cfg.getModels().size());
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 编辑页保存后回来：列表、筛选下拉、模型页的状态都要按新数据重建。
        // 但探测线程还在跑时不能重建：它每一步都按行的唯一键刷徽标，
        // 列表换一批新 Row 对象后，正在刷的那一行就找不到了，进度会停在原地。
        refreshProviderFilter();
        reloadProviders();
        if (!probing.get()) {
            reloadModels();
        }
    }

    @Override
    protected void onDestroy() {
        // 页面销毁后批量探测线程若还在跑，回调会因为 isFinishing 被丢掉，
        // 但仍会白跑一轮网络请求，这里直接叫停。
        probing.set(false);
        if (probeDialog != null && probeDialog.isShowing()) probeDialog.dismiss();
        probeDialog = null;
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void bindViews() {
        findViewById(R.id.mc_back).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { finish(); }
        });
        tabProvider = (Button) findViewById(R.id.mc_tab_provider);
        tabModel = (Button) findViewById(R.id.mc_tab_model);
        panelProvider = (LinearLayout) findViewById(R.id.mc_panel_provider);
        panelModel = (LinearLayout) findViewById(R.id.mc_panel_model);

        providerList = (ListView) findViewById(R.id.mc_provider_list);
        providerEmpty = (TextView) findViewById(R.id.mc_provider_empty);
        providerAdapter = new ConfigRowAdapter(this);
        providerList.setAdapter(providerAdapter);
        providerSelBar = (LinearLayout) findViewById(R.id.mc_provider_sel_bar);
        providerSelCount = (TextView) findViewById(R.id.mc_provider_sel_count);
        providerMulti = (Button) findViewById(R.id.mc_provider_multi);

        modelList = (ListView) findViewById(R.id.mc_model_list);
        modelEmpty = (TextView) findViewById(R.id.mc_model_empty);
        modelStatus = (TextView) findViewById(R.id.mc_model_status);
        modelAdapter = new ConfigRowAdapter(this);
        modelList.setAdapter(modelAdapter);
        modelSearch = (EditText) findViewById(R.id.mc_model_search);
        filterProvider = (Spinner) findViewById(R.id.mc_filter_provider);
        sortMode = (Spinner) findViewById(R.id.mc_sort_mode);
        sortDir = (Button) findViewById(R.id.mc_sort_dir);
        modelTestAll = (Button) findViewById(R.id.mc_model_test_all);
        modelProbeUnprobed = (Button) findViewById(R.id.mc_model_probe_unprobed);
        modelMulti = (Button) findViewById(R.id.mc_model_multi);
        modelSelBar = (LinearLayout) findViewById(R.id.mc_model_sel_bar);
        modelSelCount = (TextView) findViewById(R.id.mc_model_sel_count);

        // 页签按钮自身会按选中态换底色，豁免主题重着色（否则选中态被抹平）
        tabProvider.setTag(R.id.ac_no_recolor, Boolean.TRUE);
        tabModel.setTag(R.id.ac_no_recolor, Boolean.TRUE);
    }

    // ---- 页签 ----

    private void wireTabs() {
        tabProvider.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showTab(false); }
        });
        tabModel.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showTab(true); }
        });
    }

    private void showTab(boolean model) {
        modelTab = model;
        panelProvider.setVisibility(model ? View.GONE : View.VISIBLE);
        panelModel.setVisibility(model ? View.VISIBLE : View.GONE);
        int primary = ThemeTokens.get(this, ThemeTokens.AC_PRIMARY);
        int surface = AppearanceManager.getInstance(this)
                .getEffectiveColor(ThemeTokens.AC_SURFACE);
        int text = AppearanceManager.getInstance(this)
                .getEffectiveColor(ThemeTokens.AC_TEXT);
        tabProvider.setBackgroundColor(model ? surface : primary);
        tabProvider.setTextColor(model ? text : 0xFFFFFFFF);
        tabModel.setBackgroundColor(model ? primary : surface);
        tabModel.setTextColor(model ? 0xFFFFFFFF : text);
        // 切换页签时退出另一页的多选：两页的多选条同时亮着会让人不知道删的是哪边
        if (model) {
            exitProviderSelection();
            reloadModels();
        } else {
            exitModelSelection();
            reloadProviders();
        }
    }

    @Override
    public void onBackPressed() {
        if (providerSelection) { exitProviderSelection(); return; }
        if (modelSelection) { exitModelSelection(); return; }
        if (modelTab) { showTab(false); return; }
        super.onBackPressed();
    }

    // ================= 提供商 =================

    private void wireProviderPanel() {
        findViewById(R.id.mc_provider_new).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { openProviderEditor(null); }
        });
        providerMulti.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (providerSelection) {
                    exitProviderSelection();
                    return;
                }
                if (cfg.getProviders().isEmpty()) {
                    AcToast.show(ModelConfigActivity.this, Strings.get(R.string.modelconfigactivity_001));
                    return;
                }
                providerSelection = true;
                providerAdapter.setSelectionMode(true);
                providerMulti.setText(Strings.get(R.string.modelconfigactivity_002));
                updateProviderSelectionBar();
            }
        });
        providerList.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                ConfigRowAdapter.Row r = providerAdapter.rowAt(pos);
                if (r == null) return;
                if (providerSelection) {
                    providerAdapter.toggle(r.key);
                    updateProviderSelectionBar();
                } else {
                    openProviderEditor(r.key);
                }
            }
        });
        providerList.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            public boolean onItemLongClick(AdapterView<?> p, View v, int pos, long id) {
                ConfigRowAdapter.Row r = providerAdapter.rowAt(pos);
                if (r == null) return false;
                if (providerSelection) {
                    providerAdapter.toggle(r.key);
                    updateProviderSelectionBar();
                } else {
                    showProviderMenu(r.key);
                }
                return true;
            }
        });
        findViewById(R.id.mc_provider_sel_all).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                providerAdapter.checkAll(true);
                updateProviderSelectionBar();
            }
        });
        findViewById(R.id.mc_provider_sel_invert).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                providerAdapter.invert();
                updateProviderSelectionBar();
            }
        });
        findViewById(R.id.mc_provider_sel_delete).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { confirmBatchDeleteProviders(); }
        });
        findViewById(R.id.mc_provider_sel_exit).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { exitProviderSelection(); }
        });
    }

    private void exitProviderSelection() {
        if (!providerSelection) return;
        providerSelection = false;
        providerAdapter.setSelectionMode(false);
        providerMulti.setText(Strings.get(R.string.modelconfigactivity_003));
        providerSelBar.setVisibility(View.GONE);
    }

    private void updateProviderSelectionBar() {
        providerSelBar.setVisibility(providerSelection ? View.VISIBLE : View.GONE);
        providerSelCount.setText(Strings.get(R.string.modelconfigactivity_004, providerAdapter.checkedKeys().size()));
    }

    private void reloadProviders() {
        if (providerAdapter == null) return;
        List<ConfigRowAdapter.Row> rows = new ArrayList<ConfigRowAdapter.Row>();
        String def = defaultProviderOfDefaultModel();
        for (ProviderInfo p : cfg.getProviders()) {
            int count = cfg.modelsOf(p.name).size();
            StringBuilder sub = new StringBuilder();
            // 显示名与唯一标识不同时，把标识也带上，否则改了显示名就分不清是哪条地址
            if (!p.label().equals(p.name)) sub.append(p.name).append(" · ");
            sub.append(Endpoint.chatUrl(p));
            String keyState = (p.apiKey == null || p.apiKey.trim().length() == 0)
                    ? Strings.get(R.string.modelconfigactivity_006)
                    : Strings.get(R.string.modelconfigactivity_195);
            sub.append(" · ").append(keyState).append(" · ").append(count).append(Strings.get(R.string.modelconfigactivity_007));
            String badge = p.name.equals(def) ? Strings.get(R.string.modelconfigactivity_148) : "";
            rows.add(new ConfigRowAdapter.Row(p.name, p.label(), sub.toString(), badge));
        }
        providerAdapter.setRows(rows);
        boolean has = !rows.isEmpty();
        providerEmpty.setVisibility(has ? View.GONE : View.VISIBLE);
        providerList.setVisibility(has ? View.VISIBLE : View.GONE);
        updateProviderSelectionBar();
        LogUtil.d(TAG, "reloadProviders: %d", rows.size());
    }

    /** 默认模型所属的提供商，列表里标一个「默认」，让人一眼看到当前在用的。 */
    private String defaultProviderOfDefaultModel() {
        ModelInfo m = cfg.getDefaultModelInfo();
        return m == null || m.provider == null ? "" : m.provider;
    }

    private void openProviderEditor(String name) {
        Intent it = new Intent(this, ProviderEditActivity.class);
        if (name != null) it.putExtra(ProviderEditActivity.EXTRA_PROVIDER, name);
        startActivityForResult(it, REQ_PROVIDER);
    }

    private void showProviderMenu(final String name) {
        final ProviderInfo p = cfg.getProvider(name);
        if (p == null) return;
        String[] items = {Strings.get(R.string.modelconfigactivity_008), Strings.get(R.string.modelconfigactivity_009), Strings.get(R.string.modelconfigactivity_010), Strings.get(R.string.modelconfigactivity_011), Strings.get(R.string.modelconfigactivity_012)};
        AcDialog.builder(this)
                .setTitle(p.label())
                .setItems(items, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        if (w == 0) openProviderEditor(name);
                        else if (w == 1) duplicateProvider(p);
                        else if (w == 2) testProviderInline(p);
                        else if (w == 3) openModelEditor(null, name);
                        else confirmDeleteProviders(Collections.singletonList(name));
                    }
                })
                .setNegativeButton(Strings.get(R.string.modelconfigactivity_013), null)
                .show();
    }

    /**
     * 复制提供商：名称顺延（{@code name2}），Key 与地址照抄，模型<b>不复制</b>
     * （模型名是全局唯一键，硬复制必然撞名；用户要的是「再开一个同源账号」）。
     */
    private void duplicateProvider(ProviderInfo src) {
        ProviderInfo cp = src.copy();
        cp.name = nextProviderName(src.name);
        cp.displayName = src.label() + Strings.get(R.string.modelconfigactivity_014);
        cfg.getProviders().add(cp);
        cfg.save();
        reloadProviders();
        refreshProviderFilter();
        AcToast.show(this, Strings.get(R.string.modelconfigactivity_015, cp.label()));
        LogUtil.i(TAG, "duplicateProvider: %s -> %s", src.name, cp.name);
    }

    private String nextProviderName(String base) {
        String b = base == null || base.length() == 0 ? "provider" : base;
        for (int n = 2; n < 1000; n++) {
            String cand = b + n;
            if (!cfg.isProviderNameTaken(cand, null)) return cand;
        }
        return b + System.currentTimeMillis();
    }

    private void confirmBatchDeleteProviders() {
        Set<String> keys = new HashSet<String>(providerAdapter.checkedKeys());
        if (keys.isEmpty()) {
            AcToast.show(this, Strings.get(R.string.modelconfigactivity_016));
            return;
        }
        confirmDeleteProviders(new ArrayList<String>(keys));
    }

    private void confirmDeleteProviders(final List<String> names) {
        if (names == null || names.isEmpty()) return;
        final List<String> list = new ArrayList<String>(names);
        int models = 0;
        for (String n : list) models += cfg.modelsOf(n).size();
        StringBuilder sb = new StringBuilder();
        sb.append(list.size() == 1 ? Strings.get(R.string.modelconfigactivity_017) : Strings.get(R.string.modelconfigactivity_018)).append(list.size())
                .append(Strings.get(R.string.modelconfigactivity_019));
        if (models > 0) sb.append(Strings.get(R.string.modelconfigactivity_020)).append(models).append(Strings.get(R.string.modelconfigactivity_021));
        else sb.append(Strings.get(R.string.modelconfigactivity_022));
        AcDialog.builder(this)
                .setTitle(Strings.get(R.string.modelconfigactivity_023))
                .setMessage(sb.toString())
                .setPositiveButton(Strings.get(R.string.modelconfigactivity_024), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        deleteProviders(list);
                    }
                })
                .setNegativeButton(Strings.get(R.string.modelconfigactivity_025), null)
                .show();
    }

    private void deleteProviders(List<String> names) {
        int modelsRemoved = 0;
        for (String n : names) {
            ProviderInfo p = cfg.getProvider(n);
            if (p != null) {
                cfg.getProviders().remove(p);
                // 与旧版一致：提供商删掉，挂在它名下的模型就是孤儿，一并清掉
                for (ModelInfo m : cfg.modelsOf(n)) {
                    cfg.getModels().remove(m);
                    modelsRemoved++;
                }
            }
        }
        fixDefaultModel();
        cfg.save();
        exitProviderSelection();
        reloadProviders();
        refreshProviderFilter();
        reloadModels();
        AcToast.show(this, Strings.get(R.string.modelconfigactivity_026, names.size(), modelsRemoved));
        LogUtil.i(TAG, "deleteProviders: %d providers, %d models", names.size(), modelsRemoved);
    }

    /** 默认模型被删除 / 改名后可能悬空：回退到第一个，没有就清空。 */
    private void fixDefaultModel() {
        String cur = cfg.getDefaultModel();
        if (cur != null && cur.length() > 0 && cfg.findModel(cur) != null) return;
        List<ModelInfo> all = cfg.getModels();
        // 存唯一键：同名不同厂商的两条不能都变成默认
        String fallback = all.isEmpty() ? "" : all.get(0).key();
        LogUtil.i(TAG, "default model '%s' dangling, fallback to '%s'", cur, fallback);
        cfg.setDefaultModel(fallback);
    }

    /** 列表上的行内测试：结果弹一个对话框说清楚原因。 */
    private void testProviderInline(final ProviderInfo p) {
        AcToast.show(this, Strings.get(R.string.modelconfigactivity_029, p.label()));
        final ProviderInfo snap = p.copy();
        new Thread(new Runnable() {
            public void run() {
                final ProviderTester.Result r = ProviderTester.testProvider(snap);
                ui.post(new Runnable() {
                    public void run() {
                        if (isFinishing()) return;
                        AcDialog.builder(ModelConfigActivity.this)
                                .setTitle(snap.label() + (r.ok() ? Strings.get(R.string.modelconfigactivity_030) : Strings.get(R.string.modelconfigactivity_031)))
                                .setMessage(r.message)
                                .setPositiveButton(Strings.get(R.string.modelconfigactivity_032), null)
                                .show();
                    }
                });
            }
        }, "aichat-test-" + snap.name).start();
    }

    // ================= 模型 =================

    private void wireModelPanel() {
        findViewById(R.id.mc_model_new).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { openModelEditor(null, null); }
        });
        modelMulti.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (modelSelection) {
                    exitModelSelection();
                    return;
                }
                if (modelAdapter.getCount() == 0) {
                    AcToast.show(ModelConfigActivity.this, Strings.get(R.string.modelconfigactivity_033));
                    return;
                }
                modelSelection = true;
                modelAdapter.setSelectionMode(true);
                modelMulti.setText(Strings.get(R.string.modelconfigactivity_034));
                updateModelSelectionBar();
            }
        });
        modelList.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> p, View v, int pos, long id) {
                ConfigRowAdapter.Row r = modelAdapter.rowAt(pos);
                if (r == null) return;
                if (modelSelection) {
                    modelAdapter.toggle(r.key);
                    updateModelSelectionBar();
                } else {
                    // 单击一律弹模型详情：配置与最近测试结论摊开，下方按钮做操作
                    showModelDetail(r.key);
                }
            }
        });
        modelList.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            public boolean onItemLongClick(AdapterView<?> p, View v, int pos, long id) {
                ConfigRowAdapter.Row r = modelAdapter.rowAt(pos);
                if (r == null) return false;
                if (modelSelection) {
                    modelAdapter.toggle(r.key);
                    updateModelSelectionBar();
                } else {
                    showModelMenu(r.key);
                }
                return true;
            }
        });
        modelSearch.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s, int a, int b, int c) { }
            public void onTextChanged(CharSequence s, int a, int b, int c) { }
            public void afterTextChanged(Editable s) {
                searchText = s == null ? "" : s.toString().trim();
                reloadModels();
            }
        });
        sortMode.setAdapter(simpleAdapter(new String[]{Strings.get(R.string.modelconfigactivity_035), Strings.get(R.string.modelconfigactivity_036), Strings.get(R.string.modelconfigactivity_037), Strings.get(R.string.modelconfigactivity_038)}));
        sortMode.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                sortKind = pos;
                reloadModels();
            }
            public void onNothingSelected(AdapterView<?> p) { }
        });
        sortDir.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                sortAscending = !sortAscending;
                sortDir.setText(sortAscending ? Strings.get(R.string.modelconfigactivity_039) : Strings.get(R.string.modelconfigactivity_040));
                reloadModels();
            }
        });
        modelTestAll.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { startBatchProbe(null); }
        });
        modelProbeUnprobed.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                List<String> keys = new ArrayList<String>();
                for (int i = 0; i < modelAdapter.getCount(); i++) {
                    ConfigRowAdapter.Row row = modelAdapter.rowAt(i);
                    if (row == null) continue;
                    ModelInfo m = cfg.findModel(row.key);
                    if (m != null && m.probedAt == 0) keys.add(row.key);
                }
                if (keys.isEmpty()) {
                    AcToast.show(ModelConfigActivity.this, Strings.get(R.string.modelconfigactivity_042));
                    return;
                }
                startBatchProbe(keys);
            }
        });
        findViewById(R.id.mc_model_sel_all).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                modelAdapter.checkAll(true);
                updateModelSelectionBar();
            }
        });
        findViewById(R.id.mc_model_sel_invert).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                modelAdapter.invert();
                updateModelSelectionBar();
            }
        });
        findViewById(R.id.mc_model_sel_test).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Set<String> keys = new HashSet<String>(modelAdapter.checkedKeys());
                if (keys.isEmpty()) {
                    AcToast.show(ModelConfigActivity.this, Strings.get(R.string.modelconfigactivity_043));
                    return;
                }
                startBatchProbe(new ArrayList<String>(keys));
            }
        });
        findViewById(R.id.mc_model_sel_delete).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { confirmBatchDeleteModels(); }
        });
        findViewById(R.id.mc_model_sel_exit).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { exitModelSelection(); }
        });
    }

    private ArrayAdapter<String> simpleAdapter(String[] items) {
        ArrayAdapter<String> a = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, items);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        return a;
    }

    /** 筛选下拉：全部 + 每个提供商（用显示名）。 */
    private void refreshProviderFilter() {
        final List<String> names = new ArrayList<String>();
        names.add("");
        List<String> labels = new ArrayList<String>();
        labels.add(Strings.get(R.string.modelconfigactivity_046));
        for (ProviderInfo p : cfg.getProviders()) {
            names.add(p.name);
            labels.add(p.label());
        }
        ArrayAdapter<String> a = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, labels);
        a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        filterProvider.setAdapter(a);
        int target = 0;
        for (int i = 0; i < names.size(); i++) {
            if (names.get(i).equals(filterProviderName)) target = i;
        }
        final List<String> keys = names;
        // 第二个参数 false：重建 adapter 时不要把用户的筛选重置回「全部」
        filterProvider.setSelection(target, false);
        filterProvider.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                filterProviderName = pos >= 0 && pos < keys.size() ? keys.get(pos) : "";
                reloadModels();
            }
            public void onNothingSelected(AdapterView<?> p) { }
        });
    }

    private void reloadModels() {
        if (modelAdapter == null) return;
        List<ModelInfo> src = new ArrayList<ModelInfo>(cfg.getModels());
        String q = searchText.toLowerCase(Locale.US);
        List<ModelInfo> kept = new ArrayList<ModelInfo>();
        for (ModelInfo m : src) {
            if (filterProviderName != null && filterProviderName.length() > 0
                    && !filterProviderName.equals(m.provider)) {
                continue;
            }
            if (q.length() > 0) {
                // 模糊搜索：按空格拆词，每个词都要命中模型名、显示名或提供商，
                // 忽略大小写与 - _ . / : 分隔符（gpt4 能搜到 gpt-4o）
                String hay = m.label() + " " + m.name + " " + cfg.providerLabel(m.provider)
                        + " " + (m.provider == null ? "" : m.provider);
                if (!ProviderEditActivity.modelMatches(q, hay)) continue;
            }
            kept.add(m);
        }
        if (sortKind != SORT_CUSTOM) {
            Collections.sort(kept, comperator(sortKind, sortAscending));
        } else if (!sortAscending) {
            Collections.reverse(kept);
        }

        List<ConfigRowAdapter.Row> rows = new ArrayList<ConfigRowAdapter.Row>();
        for (ModelInfo m : kept) {
            // 副标题只放「提供商 · 模型 ID」；能力单独占一行，支持与不支持都写出来，
            // 词典笔窄屏上不再和右侧徽标抢宽度被截成省略号
            String sub = cfg.providerLabel(m.provider) + " · " + m.name;
            // 能力行只列「支持」的那几项（如「视觉 支持 · 工具 支持 · 思考 支持」），
            // 不支持的不再逐项写一长串，窄屏上三项也能一行看完；
            // 「思考 强制」是明确的能力结论，照常写出。
            StringBuilder caps = new StringBuilder();
            if (m.supportsVision) {
                caps.append(Strings.get(R.string.modelconfigactivity_186,
                        Strings.get(R.string.modelconfigactivity_189)));
            }
            if (m.supportsTools) {
                if (caps.length() > 0) caps.append(" · ");
                caps.append(Strings.get(R.string.modelconfigactivity_187,
                        Strings.get(R.string.modelconfigactivity_189)));
            }
            if (m.supportsThinking) {
                if (caps.length() > 0) caps.append(" · ");
                caps.append(Strings.get(R.string.modelconfigactivity_188,
                        (m.probedAt > 0 && m.thinkingOffBlocked)
                                ? Strings.get(R.string.modelconfigactivity_191)
                                : Strings.get(R.string.modelconfigactivity_189)));
            }
            if (caps.length() == 0) {
                caps.append(Strings.get(R.string.modelconfigactivity_197));
            }
            String badge;
            boolean badgeError = false;
            // 徽标只回答一件事：基础连通测过没有、通不通
            if (!m.basicOk) {
                badge = Strings.get(R.string.modelconfigactivity_193);
                badgeError = true;
            } else if (cfg.isDefaultModel(m)) {
                badge = Strings.get(R.string.modelconfigactivity_051);
            } else if (m.probedAt > 0) {
                badge = Strings.get(R.string.modelconfigactivity_152);
            } else {
                badge = Strings.get(R.string.modelconfigactivity_192);
            }
            // 行键用唯一键：同名不同提供商的两条要能分别勾选、分别打开编辑页
            ConfigRowAdapter.Row row = new ConfigRowAdapter.Row(m.key(), m.label(), sub, badge);
            row.caps = caps.toString();
            row.badgeError = badgeError;
            rows.add(row);
        }
        modelAdapter.setRows(rows);
        boolean has = !rows.isEmpty();
        modelEmpty.setVisibility(has ? View.GONE : View.VISIBLE);
        modelEmpty.setText(src.isEmpty() ? Strings.get(R.string.modelconfigactivity_053)
                : Strings.get(R.string.modelconfigactivity_054));
        modelList.setVisibility(has ? View.VISIBLE : View.GONE);
        updateModelSelectionBar();
        LogUtil.d(TAG, "reloadModels: shown=%d total=%d filter='%s' q='%s' sort=%d/%s",
                rows.size(), src.size(), filterProviderName, searchText, sortKind,
                sortAscending ? "asc" : "desc");
    }

    private Comparator<ModelInfo> comperator(final int mode, final boolean asc) {
        return new Comparator<ModelInfo>() {
            public int compare(ModelInfo a, ModelInfo b) {
                int r;
                if (mode == SORT_PROVIDER) {
                    r = cfg.providerLabel(a.provider)
                            .compareToIgnoreCase(cfg.providerLabel(b.provider));
                    if (r == 0) r = a.name.compareToIgnoreCase(b.name);
                } else if (mode == SORT_FEATURE) {
                    r = featureRank(a) - featureRank(b);
                    if (r == 0) r = a.name.compareToIgnoreCase(b.name);
                } else {
                    r = a.label().compareToIgnoreCase(b.label());
                    if (r == 0) r = a.name.compareToIgnoreCase(b.name);
                }
                return asc ? r : -r;
            }
        };
    }

    /** 能力排序：视觉在前，其次思考，最后按名字。 */
    private static int featureRank(ModelInfo m) {
        if (m.supportsVision) return 0;
        if (m.supportsThinking) return 1;
        return 2;
    }

    private void exitModelSelection() {
        if (!modelSelection) return;
        modelSelection = false;
        modelAdapter.setSelectionMode(false);
        modelMulti.setText(Strings.get(R.string.modelconfigactivity_055));
        modelSelBar.setVisibility(View.GONE);
    }

    private void updateModelSelectionBar() {
        modelSelBar.setVisibility(modelSelection ? View.VISIBLE : View.GONE);
        modelSelCount.setText(Strings.get(R.string.modelconfigactivity_056, modelAdapter.checkedKeys().size()));
    }

    private void openModelEditor(String modelName, String presetProvider) {
        openModelEditor(modelName, presetProvider, false);
    }

    private void openModelEditor(String modelName, String presetProvider, boolean autoTest) {
        Intent it = new Intent(this, ModelEditActivity.class);
        if (modelName != null) it.putExtra(ModelEditActivity.EXTRA_MODEL, modelName);
        if (presetProvider != null) it.putExtra(ModelEditActivity.EXTRA_PROVIDER, presetProvider);
        if (autoTest) it.putExtra(ModelEditActivity.EXTRA_AUTO_TEST, true);
        startActivityForResult(it, REQ_MODEL);
    }

    private void showModelMenu(final String name) {
        final ModelInfo m = cfg.getModel(name);
        if (m == null) return;
        String[] items = {Strings.get(R.string.modelconfigactivity_058), Strings.get(R.string.modelconfigactivity_059), Strings.get(R.string.modelconfigactivity_060), Strings.get(R.string.modelconfigactivity_061), Strings.get(R.string.modelconfigactivity_062)};
        AcDialog.builder(this)
                .setTitle(m.label())
                .setItems(items, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        if (w == 0) openModelEditor(name, null);
                        else if (w == 1) openModelEditor(name, null, true);
                        else if (w == 2) setDefault(name);
                        else if (w == 3) duplicateModel(m);
                        else confirmDeleteModels(Collections.singletonList(name));
                    }
                })
                .setNegativeButton(Strings.get(R.string.modelconfigactivity_063), null)
                .show();
    }

    /** 模型名全局唯一，副本顺延成 {@code id2}，显示名加「副本」。 */
    private void duplicateModel(ModelInfo src) {
        ModelInfo cp = src.copy();
        String base = src.name;
        for (int n = 2; n < 1000; n++) {
            String cand = base + n;
            if (!cfg.isModelNameTaken(src.provider, cand, null)) {
                cp.name = cand;
                break;
            }
        }
        cp.displayName = src.label() + Strings.get(R.string.modelconfigactivity_064);
        cfg.getModels().add(cp);
        cfg.save();
        reloadModels();
        AcToast.show(this, Strings.get(R.string.modelconfigactivity_065, cp.label()));
    }

    private void setDefault(String key) {
        ModelInfo m = cfg.findModel(key);
        cfg.setDefaultModel(m == null ? key : m.key());
        cfg.save();
        reloadModels();
        reloadProviders();
        AcToast.show(this, Strings.get(R.string.modelconfigactivity_066, m == null ? key : m.label()));
        LogUtil.i(TAG, "setDefault: %s", key);
    }

    /** 待删列表里是否包含当前默认模型（按唯一键比，不看模型 ID）。 */
    private boolean containsDefaultModel(List<String> keys) {
        for (String k : keys) {
            ModelInfo m = cfg.findModel(k);
            if (m != null && cfg.isDefaultModel(m)) return true;
        }
        return false;
    }

    private void confirmBatchDeleteModels() {
        Set<String> keys = new HashSet<String>(modelAdapter.checkedKeys());
        if (keys.isEmpty()) {
            AcToast.show(this, Strings.get(R.string.modelconfigactivity_067));
            return;
        }
        confirmDeleteModels(new ArrayList<String>(keys));
    }

    private void confirmDeleteModels(final List<String> names) {
        if (names == null || names.isEmpty()) return;
        final List<String> list = new ArrayList<String>(names);
        StringBuilder sb = new StringBuilder();
        sb.append(Strings.get(R.string.modelconfigactivity_068)).append(list.size() == 1 ? " " : Strings.get(R.string.modelconfigactivity_069))
                .append(list.size()).append(Strings.get(R.string.modelconfigactivity_070));
        if (containsDefaultModel(list)) {
            sb.append(Strings.get(R.string.modelconfigactivity_071));
        }
        AcDialog.builder(this)
                .setTitle(Strings.get(R.string.modelconfigactivity_072))
                .setMessage(sb.toString())
                .setPositiveButton(Strings.get(R.string.modelconfigactivity_073), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        int n = 0;
                        for (String name : list) {
                            ModelInfo m = cfg.getModel(name);
                            if (m != null) {
                                cfg.getModels().remove(m);
                                n++;
                            }
                        }
                        fixDefaultModel();
                        cfg.save();
                        exitModelSelection();
                        reloadModels();
                        reloadProviders();
                        AcToast.show(ModelConfigActivity.this, Strings.get(R.string.modelconfigactivity_074, n));
                        LogUtil.i(TAG, "deleteModels: %d", n);
                    }
                })
                .setNegativeButton(Strings.get(R.string.modelconfigactivity_076), null)
                .show();
    }

    // ---- 批量测试 ----

    private void reportBadge(final String name, final String text, final boolean error) {
        ui.post(new Runnable() {
            public void run() {
                if (isFinishing()) return;
                modelAdapter.setBadge(name, text, error);
            }
        });
    }

    // ---- 能力探测 ----

    /**
     * 批量测试能力：串行、逐个更新徽标；每项发最多 8 次请求，所以先讲清代价。
     *
     * <p>调用两次的交替意义：探测中再点一次就是停止，已测出的结论照样落库。
     *
     * @param only 只测这些模型的唯一键；null 表示「当前筛选出来的全部」
     */
    private void startBatchProbe(final List<String> only) {
        if (probing.get()) {
            probing.set(false);
            ui.post(new Runnable() {
                public void run() {
                    modelTestAll.setText(Strings.get(R.string.activity_model_config_015));
                    modelStatus.setText(Strings.get(R.string.modelconfigactivity_094, probeDone, probeTotal));
                }
            });
            return;
        }
        final List<String> targets = new ArrayList<String>();
        if (only != null) {
            targets.addAll(only);
        } else {
            for (int i = 0; i < modelAdapter.getCount(); i++) {
                ConfigRowAdapter.Row r = modelAdapter.rowAt(i);
                if (r != null) targets.add(r.key);
            }
        }
        if (targets.isEmpty()) {
            AcToast.show(this, Strings.get(R.string.modelconfigactivity_096));
            return;
        }
        int valid = 0;
        for (String k : targets) {
            ModelInfo m = cfg.findModel(k);
            if (m != null && cfg.getProvider(m.provider) != null) valid++;
        }
        confirmProbeCost(valid, targets);
    }

    /** 确认之后真正开始：先建详情弹窗，再起线程。 */
    private void runBatchProbe(final List<String> targets, int validTotal) {
        probing.set(true);
        if (retryAllBtn != null) retryAllBtn.setVisibility(View.GONE);
        probeTotal = validTotal;
        probeDone = 0;
        modelTestAll.setText(Strings.get(R.string.modelconfigactivity_080));
        modelStatus.setText(Strings.get(R.string.modelconfigactivity_098, probeTotal));
        final List<ProbeDetailView.Block> blocks = showBatchProbeDialog(targets);
        final AtomicInteger fail = new AtomicInteger(0);
        final List<ProbeResultTable.Row> rows =
                Collections.synchronizedList(new ArrayList<ProbeResultTable.Row>());
        probeRows = rows;
        probeFail = fail;

        new Thread(new Runnable() {
            public void run() {
                for (int i = 0; i < targets.size(); i++) {
                    if (!probing.get() || isFinishing()) break;
                    final String key = targets.get(i);
                    final ModelInfo m = cfg.findModel(key);
                    if (m == null) continue;
                    final ProbeDetailView.Block blk = blocks.get(i);
                    final ProviderInfo p = cfg.getProvider(m.provider);
                    if (p == null) {
                        reportBadge(key, Strings.get(R.string.modelconfigactivity_099), true);
                        rows.add(ProbeResultTable.Row.failed(m.label()));
                        fail.incrementAndGet();
                        probeDone++;
                        continue;
                    }
                    if (CapabilityProbe.missingKey(p)) {
                        // 未配置 Key：四个子项都没有可测的前提，直接标「未配置 Key」并跳过，
                        // 不发请求、不计入失败，也不占「等待测试」的位置
                        reportBadge(key, Strings.get(R.string.modelconfigactivity_006), true);
                        final String noKey = Strings.get(R.string.capabilityprobe_081);
                        final CapabilityProbe.Report skipRep = new CapabilityProbe.Report();
                        skipRep.error = Strings.get(R.string.capabilityprobe_084);
                        for (int k = 0; k < CapabilityProbe.ITEM_COUNT; k++) {
                            CapabilityProbe.Item it = skipRep.items[k];
                            it.pass = null;
                            it.note = noKey;
                        }
                        skipRep.items[CapabilityProbe.ITEM_BASIC].pass = Boolean.FALSE;
                        cfg.bumpProbeRevision();
                        cfg.save();
                        rows.add(ProbeResultTable.Row.of(m.label(), skipRep));
                        probeDone++;
                        final int done = probeDone;
                        ui.post(new Runnable() {
                            public void run() {
                                if (isFinishing() || probeView == null) return;
                                probeView.markNoKey(blk);
                                if (probing.get()) {
                                    modelStatus.setText(Strings.get(
                                            R.string.modelconfigactivity_103, done, probeTotal));
                                }
                                reloadModels();
                            }
                        });
                        continue;
                    }
                    reportBadge(key, Strings.get(R.string.modelconfigactivity_101), false);
                    final CapabilityProbe.Report rep = CapabilityProbe.probe(p, m.name,
                            new CapabilityProbe.Listener() {
                                public void onItemStart(final int index) {
                                    ui.post(new Runnable() {
                                        public void run() {
                                            if (isFinishing() || probeView == null) return;
                                            probeView.reset(blk, index);
                                        }
                                    });
                                }

                                public void onItemReply(final int index, final String reply) {
                                    ui.post(new Runnable() {
                                        public void run() {
                                            if (isFinishing() || probeView == null) return;
                                            probeView.reply(blk, index, reply);
                                        }
                                    });
                                }

                                public void onItemDone(final int index, final CapabilityProbe.Item item) {
                                    ui.post(new Runnable() {
                                        public void run() {
                                            if (isFinishing() || probeView == null) return;
                                            probeView.done(blk, index, item);
                                        }
                                    });
                                }

                                public void onItemRetryWait(final int index, final int code,
                                        final int retry, final int max, final long delayMs) {
                                    ui.post(new Runnable() {
                                        public void run() {
                                            if (isFinishing() || probeView == null) return;
                                            probeView.waiting(blk, index,
                                                    CapabilityProbe.retryWaitText(code, retry, max, delayMs));
                                        }
                                    });
                                }
                            },
                            new CapabilityProbe.Stop() {
                                public boolean stopped() { return !probing.get(); }
                            });
                    CapabilityProbe.applyTo(m, rep);
                    cfg.bumpProbeRevision();
                    cfg.save();
                    boolean failed = CapabilityProbe.failed(rep);
                    if (failed) fail.incrementAndGet();
                    rows.add(ProbeResultTable.Row.of(m.label(), rep));
                    probeDone++;
                    final int done = probeDone;
                    ui.post(new Runnable() {
                        public void run() {
                            if (isFinishing()) return;
                            if (probing.get()) {
                                modelStatus.setText(Strings.get(R.string.modelconfigactivity_103, done, probeTotal));
                            }
                            reloadModels();
                        }
                    });
                }
                final boolean stopped = !probing.get();
                probing.set(false);
                ui.post(new Runnable() {
                    public void run() {
                        if (isFinishing()) return;
                        // 详情弹窗不关：未通过的行带上「重试」随时可单测该项；
                        // 结果页点「返回」回到这里，点「关闭」才连同本弹窗一起关
                        if (probeView != null) {
                            probeView.finishRun();
                            probeView.refreshRetryButtons();
                        }
                        updateRetryAllButton();
                        if (probeDialog != null && probeDialog.isShowing()) {
                            android.widget.Button pb = probeDialog.getButton(DialogInterface.BUTTON_POSITIVE);
                            if (pb != null) pb.setText(Strings.get(R.string.modelconfigactivity_130));
                        }
                        modelTestAll.setText(Strings.get(R.string.activity_model_config_015));
                        modelStatus.setText(Strings.get(stopped ? R.string.modelconfigactivity_150 : R.string.modelconfigactivity_151,
                                probeTotal, fail.get()));
                        reloadModels();
                        int tt = probeView == null ? 0 : probeView.totalTokens();
                        int pt = probeView == null ? 0 : probeView.promptTokens();
                        int ct = probeView == null ? 0 : probeView.completionTokens();
                        showProbeSummary(rows, fail.get(), stopped, tt, pt, ct);
                    }
                });
            }
        }, "aichat-batch-probe").start();
        LogUtil.i(TAG, "startBatchProbe: %d targets", probeTotal);
    }

    /**
     * 批量测试的实时详情对话框：每个模型一块，展开后是「项目 / 结果 / 用量」表格，
     * 下方是 AI 回复与原因/耗时；等待测试与全部通过的块折叠成一行状态（通过还带用量），
     * 内容多时在弹窗内滚动。批量测试进行中不提供单项重试；结束后弹窗保留，
     * 未通过项行尾可点「重试」单测该项，结果页点「返回」也回到这里。
     */
    private List<ProbeDetailView.Block> showBatchProbeDialog(List<String> targets) {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(14);
        sv.setPadding(pad, dp(4), pad, dp(6));
        sv.addView(box);
        probeView = new ProbeDetailView(this, box, new ProbeDetailView.RetryListener() {
            public void onRetry(String key, int index) { retryBatchItem(key, index); }
            public void onStop(String key, int index) { stopBatchProbe(); }
        });
        probeView.clear();
        List<ProbeDetailView.Block> blocks = new ArrayList<ProbeDetailView.Block>();
        for (int i = 0; i < targets.size(); i++) {
            String key = targets.get(i);
            ModelInfo m = cfg.findModel(key);
            blocks.add(probeView.addBlock(key, m == null ? key : m.label()));
        }
        // 详情底部常驻「重试未通过项」：测试结束后不必先进结果页，详情里就能把所有
        // 未通过 / 未判定 / 已停止的项排队重跑一遍（也可以继续点单行的「重试」）。
        // 测试进行中隐藏，免得跟正在跑的批量抢同一条线程。
        retryAllBtn = new TextView(this);
        retryAllBtn.setTextSize(13);
        retryAllBtn.setGravity(Gravity.CENTER);
        retryAllBtn.setPadding(0, dp(10), 0, dp(10));
        retryAllBtn.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_PRIMARY));
        retryAllBtn.setVisibility(View.GONE);
        retryAllBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { retryFailedBatch(); }
        });
        box.addView(retryAllBtn);
        final AlertDialog d = AcDialog.builder(this)
                .setTitle(Strings.get(R.string.modelconfigactivity_110))
                .setView(sv)
                .setNegativeButton(Strings.get(R.string.capabilityprobe_079), null)
                .setPositiveButton(Strings.get(R.string.modelconfigactivity_097), null)
                .create();
        d.setCanceledOnTouchOutside(false);
        d.setOnCancelListener(new DialogInterface.OnCancelListener() {
            public void onCancel(DialogInterface dialog) { probing.set(false); }
        });
        probeDialog = d;
        d.show();
        // 停止/关闭都必须用 show() 后的手动监听：builder 里的按钮回调点完系统会自动 dismiss，
        // 之前「停止测试」一点测试页就跟着消失（线程还在收尾、结果也无处可看）。
        Button stopOrClose = d.getButton(DialogInterface.BUTTON_POSITIVE);
        if (stopOrClose != null) {
            stopOrClose.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (probing.get()) {
                        // 进行中 = 停止：只停线程并换文案，弹窗留着看剩余结论（与行内「停止」一致）
                        probing.set(false);
                        Button b = d.getButton(DialogInterface.BUTTON_POSITIVE);
                        if (b != null) b.setText(Strings.get(R.string.capabilityprobe_058));
                    } else {
                        d.dismiss();
                        if (probeDialog == d) probeDialog = null;
                    }
                }
            });
        }
        // 「查看结果」只打开汇总结果页，测试页保持在后面：不能用 builder 的回调，否则测试页会一起关掉
        Button viewResult = d.getButton(DialogInterface.BUTTON_NEGATIVE);
        if (viewResult != null) {
            viewResult.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { showProbeResultNow(); }
            });
        }
        return blocks;
    }

    /**
     * 批量测试结束后，详情弹窗里对某个模型的「未通过」项单独重测：
     * 只发这一项请求，结论写回能力开关与配置，刷新该行；同时间只允许一个单项重测。
     */
    private void retryBatchItem(final String key, final int index) {
        if (probing.get()) {
            AcToast.show(this, Strings.get(R.string.capabilityprobe_053));
            return;
        }
        final ModelInfo m = cfg.findModel(key);
        if (m == null) return;
        final ProviderInfo p = cfg.getProvider(m.provider);
        if (p == null) return;
        final ProbeDetailView.Block blk = probeView == null ? null : probeView.find(key);
        if (blk == null) return;
        // 基础连通性重试通过后，当时因它未通过而被跳过的后续项自动补测完
        final boolean[] follow = new boolean[CapabilityProbe.ITEM_COUNT];
        if (index == CapabilityProbe.ITEM_BASIC) {
            for (int j = CapabilityProbe.ITEM_BASIC + 1; j < CapabilityProbe.ITEM_COUNT; j++) {
                follow[j] = blk.items[j] == null || blk.items[j].skipped;
            }
        }
        probing.set(true);
        if (retryAllBtn != null) retryAllBtn.setVisibility(View.GONE);
        if (probeDialog != null && probeDialog.isShowing()) {
            Button pb = probeDialog.getButton(DialogInterface.BUTTON_POSITIVE);
            if (pb != null) pb.setText(Strings.get(R.string.modelconfigactivity_097));
        }
        probeView.reset(blk, index);
        final ProviderInfo snap = p.copy();
        new Thread(new Runnable() {
            public void run() {
                final List<CapabilityProbe.Item> results = CapabilityProbe.probeItemAndFollow(
                        snap, m.name, index, follow,
                        new CapabilityProbe.Listener() {
                            public void onItemStart(final int i) {
                                ui.post(new Runnable() {
                                    public void run() {
                                        if (isFinishing() || probeView == null) return;
                                        probeView.reset(blk, i);
                                    }
                                });
                            }

                            public void onItemReply(final int i, final String reply) {
                                ui.post(new Runnable() {
                                    public void run() {
                                        if (isFinishing() || probeView == null) return;
                                        probeView.reply(blk, i, reply);
                                    }
                                });
                            }

                            public void onItemDone(final int i, final CapabilityProbe.Item it) {
                                ui.post(new Runnable() {
                                    public void run() {
                                        if (isFinishing() || probeView == null) return;
                                        probeView.done(blk, i, it);
                                    }
                                });
                            }

                            public void onItemRetryWait(final int i, final int code,
                                    final int retry, final int max, final long delayMs) {
                                ui.post(new Runnable() {
                                    public void run() {
                                        if (isFinishing() || probeView == null) return;
                                        probeView.waiting(blk, i,
                                                CapabilityProbe.retryWaitText(code, retry, max, delayMs));
                                    }
                                });
                            }
                        }, new CapabilityProbe.Stop() {
                            public boolean stopped() { return !probing.get(); }
                        });
                for (int k = 0; k < results.size(); k++) {
                    CapabilityProbe.Item item = results.get(k);
                    if (item.pass != null) CapabilityProbe.applyItem(m, item);
                }
                cfg.bumpProbeRevision();
                cfg.save();
                probing.set(false);
                ui.post(new Runnable() {
                    public void run() {
                        if (isFinishing()) return;
                        if (probeDialog != null && probeDialog.isShowing() && probeView != null) {
                            probeView.finishRun();
                            if (probeView.find(key) != null) probeView.refreshRetryButtons();
                            Button pb = probeDialog.getButton(DialogInterface.BUTTON_POSITIVE);
                            if (pb != null) pb.setText(Strings.get(R.string.modelconfigactivity_130));
                        }
                        updateRetryAllButton();
                        reloadModels();
                    }
                });
            }
        }, "aichat-retry-batch-item").start();
    }

    /**
     * 批量重试所有「可重试」的项：把详情里判定为未通过 / 未判定 / 已停止 / 未配置 Key 的项
     * 排队，按界面顺序串行重跑。以前只能逐项点「重试」，弹窗里错几次就得点几次、还一次
     * 只允许跑一项；现在一个入口把剩下的全部跑完，中途点「停止」同样会立刻收手。
     *
     * <p>串行而不是并发：4.4 上几个 HTTPS 握手同时跑就卡，也更容易撞 429。
     */
    private void retryFailedBatch() {
        if (probing.get()) {
            AcToast.show(this, Strings.get(R.string.capabilityprobe_053));
            return;
        }
        if (probeView == null) return;
        final List<ProbeDetailView.Pending> pending = probeView.retryableItems();
        if (pending.isEmpty()) {
            AcToast.show(this, Strings.get(R.string.capabilityprobe_088));
            return;
        }
        probing.set(true);
        if (retryAllBtn != null) retryAllBtn.setVisibility(View.GONE);
        if (probeDialog != null && probeDialog.isShowing()) {
            Button pb = probeDialog.getButton(DialogInterface.BUTTON_POSITIVE);
            if (pb != null) pb.setText(Strings.get(R.string.modelconfigactivity_097));
        }
        new Thread(new Runnable() {
            public void run() {
                for (int n = 0; n < pending.size(); n++) {
                    if (!probing.get() || isFinishing()) break;
                    final ProbeDetailView.Pending pd = pending.get(n);
                    final ModelInfo m = cfg.findModel(pd.key);
                    if (m == null) continue;
                    final ProbeDetailView.Block blk = probeView == null ? null : probeView.find(pd.key);
                    if (blk == null) continue;
                    final ProviderInfo p = cfg.getProvider(m.provider);
                    if (p == null) continue;
                    final int index = pd.index;
                    final boolean[] follow = new boolean[CapabilityProbe.ITEM_COUNT];
                    if (index == CapabilityProbe.ITEM_BASIC) {
                        for (int j = CapabilityProbe.ITEM_BASIC + 1; j < CapabilityProbe.ITEM_COUNT; j++) {
                            follow[j] = blk.items[j] == null || blk.items[j].skipped;
                        }
                    }
                    ui.post(new Runnable() {
                        public void run() {
                            if (isFinishing() || probeView == null) return;
                            probeView.reset(blk, index);
                        }
                    });
                    final ProviderInfo snap = p.copy();
                    final List<CapabilityProbe.Item> results;
                    results = CapabilityProbe.probeItemAndFollow(snap, m.name, index, follow,
                            new CapabilityProbe.Listener() {
                                public void onItemStart(final int i) {
                                    ui.post(new Runnable() {
                                        public void run() {
                                            if (isFinishing() || probeView == null) return;
                                            probeView.reset(blk, i);
                                        }
                                    });
                                }

                                public void onItemReply(final int i, final String reply) {
                                    ui.post(new Runnable() {
                                        public void run() {
                                            if (isFinishing() || probeView == null) return;
                                            probeView.reply(blk, i, reply);
                                        }
                                    });
                                }

                                public void onItemDone(final int i, final CapabilityProbe.Item it) {
                                    ui.post(new Runnable() {
                                        public void run() {
                                            if (isFinishing() || probeView == null) return;
                                            probeView.done(blk, i, it);
                                        }
                                    });
                                }

                                public void onItemRetryWait(final int i, final int code,
                                        final int retry, final int max, final long delayMs) {
                                    ui.post(new Runnable() {
                                        public void run() {
                                            if (isFinishing() || probeView == null) return;
                                            probeView.waiting(blk, i,
                                                    CapabilityProbe.retryWaitText(code, retry, max, delayMs));
                                        }
                                    });
                                }
                            }, new CapabilityProbe.Stop() {
                                public boolean stopped() { return !probing.get(); }
                            });
                    for (int k = 0; k < results.size(); k++) {
                        CapabilityProbe.Item item = results.get(k);
                        if (item.pass != null) CapabilityProbe.applyItem(m, item);
                    }
                    cfg.bumpProbeRevision();
                    cfg.save();
                }
                probing.set(false);
                ui.post(new Runnable() {
                    public void run() {
                        if (isFinishing()) return;
                        if (probeDialog != null && probeDialog.isShowing() && probeView != null) {
                            probeView.finishRun();
                            probeView.refreshRetryButtons();
                            Button pb = probeDialog.getButton(DialogInterface.BUTTON_POSITIVE);
                            if (pb != null) pb.setText(Strings.get(R.string.modelconfigactivity_130));
                        }
                        updateRetryAllButton();
                        reloadModels();
                        // 重试把某些项从红变绿以后，旧的结果行还停在重试前：重算一次，
                        // 从「查看结果」再进来的表与汇总行才对得上。
                        refreshProbeRowsAfterRetry();
                    }
                });
            }
        }, "aichat-retry-batch-all").start();
    }

    /**
     * 批量重试结束：按详情里最新的每项结论回填 {@link #probeRows} 的对应行并重算失败数，
     * 这样「查看结果」重开的表与列表进度行显示的是重试后的结论。
     */
    private void refreshProbeRowsAfterRetry() {
        if (probeRows == null || probeView == null) return;
        List<ProbeResultTable.Row> snapshot;
        synchronized (probeRows) {
            snapshot = new ArrayList<ProbeResultTable.Row>(probeRows);
        }
        int failCount = 0;
        for (int i = 0; i < snapshot.size(); i++) {
            ProbeResultTable.Row row = snapshot.get(i);
            if (row == null || row.rep == null) {
                failCount++;
                continue;
            }
            CapabilityProbe.Report rep = row.rep;
            // 结果行与详情块一一对应、同顺序（都按 targets 建）：按序号取块，
            // 不用显示名去找——两个模型重名时按名字会错配。
            ProbeDetailView.Block blk = i < probeView.blockCount()
                    ? probeView.blockAt(i) : null;
            if (blk != null) {
                for (int j = 0; j < CapabilityProbe.ITEM_COUNT; j++) {
                    if (blk.items[j] != null) rep.items[j] = blk.items[j];
                }
            }
            if (CapabilityProbe.failed(rep)) failCount++;
        }
        if (probeFail != null) probeFail.set(failCount);
    }

    /** 按详情里当前可重试的项数刷新底部按钮：0 个就收起，测试中不显示。 */
    private void updateRetryAllButton() {
        if (retryAllBtn == null) return;
        int n = (probeView == null || probing.get()) ? 0 : probeView.retryableItems().size();
        if (n <= 0) {
            retryAllBtn.setVisibility(View.GONE);
        } else {
            retryAllBtn.setText(Strings.get(R.string.capabilityprobe_087, n));
            retryAllBtn.setVisibility(View.VISIBLE);
        }
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    /** 探测要发真实请求，先讲清代价再执行。 */
    private void confirmProbeCost(final int n, final List<String> targets) {
        AcDialog.builder(this)
                .setTitle(Strings.get(R.string.modelconfigactivity_110))
                .setMessage(Strings.get(R.string.modelconfigactivity_111, n))
                .setPositiveButton(Strings.get(R.string.modelconfigactivity_115), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) { runBatchProbe(targets, n); }
                })
                .setNegativeButton(Strings.get(R.string.modelconfigactivity_116), null)
                .show();
    }

    /** 模型详情弹窗：单击模型行打开，展示配置与最近测试结论。 */
    private void showModelDetail(final String key) {
        final ModelInfo m = cfg.findModel(key);
        if (m == null) return;
        View view = android.view.LayoutInflater.from(this)
                .inflate(R.layout.dialog_model_detail, null);
        TextView info = (TextView) view.findViewById(R.id.md_info);
        Button bDefault = (Button) view.findViewById(R.id.md_default);
        Button bEdit = (Button) view.findViewById(R.id.md_edit);
        Button bTest = (Button) view.findViewById(R.id.md_test);
        Button bDup = (Button) view.findViewById(R.id.md_duplicate);
        Button bDel = (Button) view.findViewById(R.id.md_delete);
        StringBuilder sb = new StringBuilder();
        sb.append(Strings.get(R.string.modelconfigactivity_165, m.name)).append("\n");
        sb.append(Strings.get(R.string.modelconfigactivity_166, cfg.providerLabel(m.provider))).append("\n");
        String basicText;
        if (!m.basicOk) {
            basicText = Strings.get(R.string.modelconfigactivity_183);
        } else if (m.probedAt > 0) {
            basicText = Strings.get(R.string.capabilityprobe_033);
        } else {
            basicText = Strings.get(R.string.modelconfigactivity_192);
        }
        sb.append(Strings.get(R.string.modelconfigactivity_194, basicText)).append("\n");
        sb.append(Strings.get(R.string.modelconfigactivity_167, onOffText(m.supportsVision))).append("\n");
        sb.append(Strings.get(R.string.modelconfigactivity_168, onOffText(m.supportsTools))).append("\n");
        sb.append(Strings.get(R.string.modelconfigactivity_169, onOffText(m.supportsThinking))).append("\n");
        String offText;
        if (!m.supportsThinking) {
            offText = Strings.get(R.string.modelconfigactivity_174);
        } else {
            offText = Strings.get(m.thinkingOffBlocked
                    ? R.string.modelconfigactivity_175 : R.string.modelconfigactivity_176);
        }
        sb.append(Strings.get(R.string.modelconfigactivity_170, offText)).append("\n");
        String testText = m.probedAt > 0
                ? new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
                        .format(new java.util.Date(m.probedAt))
                : Strings.get(R.string.modelconfigactivity_172);
        sb.append(Strings.get(R.string.modelconfigactivity_171, testText));
        if (cfg.isDefaultModel(m)) {
            sb.append("\n").append(Strings.get(R.string.modelconfigactivity_177));
        }
        info.setText(sb.toString());
        if (cfg.isDefaultModel(m)) {
            bDefault.setEnabled(false);
            bDefault.setText(Strings.get(R.string.modelconfigactivity_177));
        }
        final android.app.AlertDialog dialog = AcDialog.builder(this)
                .setTitle(m.label())
                .setView(view)
                .setNegativeButton(Strings.get(R.string.modelconfigactivity_063), null)
                .create();
        bDefault.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                dialog.dismiss();
                setDefault(key);
            }
        });
        bEdit.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                dialog.dismiss();
                openModelEditor(key, null);
            }
        });
        bTest.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                dialog.dismiss();
                openModelEditor(key, null, true);
            }
        });
        bDup.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                dialog.dismiss();
                duplicateModel(m);
            }
        });
        bDel.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                dialog.dismiss();
                confirmDeleteModels(Collections.singletonList(key));
            }
        });
        dialog.show();
    }

    private String onOffText(boolean on) {
        return Strings.get(on ? R.string.modelconfigactivity_173
                : R.string.modelconfigactivity_174);
    }

    /** 行内「停止」：与测试页的「停止测试」等价，线程在当前请求或自动重试等待后退出。 */
    private void stopBatchProbe() {
        if (probing.get()) probing.set(false);
    }

    /** 测试页的「查看结果」：用当前已收集到的模型结果打开汇总表格（测试中只含已完成模型）。 */
    private void showProbeResultNow() {
        if (probeRows == null) return;
        int tt = probeView == null ? 0 : probeView.totalTokens();
        int pt = probeView == null ? 0 : probeView.promptTokens();
        int ct = probeView == null ? 0 : probeView.completionTokens();
        showProbeSummary(probeRows, probeFail == null ? 0 : probeFail.get(),
                !probing.get(), tt, pt, ct);
    }

    private void showProbeSummary(List<ProbeResultTable.Row> rows, int failCount, boolean stopped,
            int totalTokens, int promptTokens, int completionTokens) {
        String summaryLine;
        if (probing.get() && !stopped) {
            summaryLine = Strings.get(R.string.modelconfigactivity_086, probeDone, probeTotal);
        } else {
            summaryLine = Strings.get(stopped
                    ? R.string.modelconfigactivity_120 : R.string.modelconfigactivity_121)
                    + Strings.get(R.string.capabilityprobe_075, probeTotal, failCount);
        }
        String tokenLine = CapabilityProbe.totalTokenText(totalTokens, promptTokens, completionTokens);
        List<ProbeResultTable.Row> copy;
        synchronized (rows) {
            copy = new ArrayList<ProbeResultTable.Row>(rows);
        }
        final AlertDialog testDialog = probeDialog;
        // 有没有可重试的项，决定是否给「重试未通过项」入口：全部通过就不必多一个按钮
        final int retryCount = probeView == null ? 0 : probeView.retryableItems().size();
        AlertDialog.Builder builder = AcDialog.builder(this)
                .setTitle(Strings.get(R.string.modelconfigactivity_129))
                .setView(ProbeResultTable.build(this, summaryLine, tokenLine, copy));
        if (retryCount > 0 && !probing.get()) {
            builder.setNeutralButton(Strings.get(R.string.capabilityprobe_087, retryCount),
                    new DialogInterface.OnClickListener() {
                        public void onClick(DialogInterface d, int w) {
                            retryFailedBatch();
                        }
                    });
        }
        builder.setNegativeButton(Strings.get(R.string.capabilityprobe_067), null)
                .setPositiveButton(Strings.get(R.string.modelconfigactivity_130),
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                // 测试仍在进行（途中点「查看结果」来的）：只关结果页回到测试页
                                if (probing.get()) return;
                                if (testDialog != null && testDialog.isShowing()) testDialog.dismiss();
                                if (probeDialog == testDialog) probeDialog = null;
                            }
                        })
                .show();
    }

}
