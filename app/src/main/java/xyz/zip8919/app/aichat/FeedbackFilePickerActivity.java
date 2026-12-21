package xyz.zip8919.app.aichat;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.DateFormat;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AbsListView;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * 反馈页的「应用内文件」选择器。
 *
 * <p>分类做成顶部横向页签而不是列表跳转：词典笔屏幕只有 258dp，一次能看到的
 * 文件本来就不多，再套一层分类页会让人每选一个文件都要退两级。页签之间
 * 切换不丢已勾选项，所以「会话 + 日志 + 配置」可以一次凑齐再返回。
 *
 * <p><b>每个分类是一页，翻页而不是换数据</b>。早期六个分类共用一个 ListView，
 * 切类型时先 {@code items.clear()} 再 {@code notifyDataSetChanged()}；
 * 4.4 的 AbsListView 在同一帧里仍按旧行号向适配器要视图，而数据已经清空，
 * {@code items.get(position)} 当场抛 IndexOutOfBoundsException ——
 * 表现就是「列表里只要有内容，点一下别的类型就闪退」。现在每页一套列表与
 * 独立数据，切类型只是滑到另一页，正在显示的那一页不会被清空；
 * 适配器另外做了行号与单行渲染的兜底。
 *
 * <p>选中只记路径，真正的读取与打码在点「添加」时统一做：{@code config.json}
 * 要先写一份打码副本，放在主线程做会让界面顿一下，放大文件时更明显。
 *
 * <p>两个轻量预览：会话沿用存储页的详情弹窗（条数 / 体积 / 时间，可跳去查看），
 * 主题直接进 {@link ThemePreviewActivity} 的只读模式，不另写一套预览。
 */
public class FeedbackFilePickerActivity extends ThemedActivity {

    private static final String TAG = "FeedbackFilePicker";

    /** 调用方已选数量，用于本次还能选几个。 */
    static final String EXTRA_SELECTED_COUNT = "selected_count";
    /** 结果：文件绝对路径，与 masked / names 一一对应。 */
    static final String EXTRA_PATHS = "paths";
    /** 结果：上传时使用的文件名。会话用标题而不是一串 id，方便在反馈里辨认。 */
    static final String EXTRA_NAMES = "names";
    /** 结果：该项是否为打码副本。 */
    static final String EXTRA_MASKED = "masked";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** 跨页签的已选集合：key 是文件绝对路径。 */
    private final LinkedHashMap<String, FeedbackFileSource.Item> chosen =
            new LinkedHashMap<String, FeedbackFileSource.Item>();

    private int page = FeedbackFileSource.CAT_CONVERSATION;
    private int alreadyAttached;
    private boolean preparing;

    private LinearLayout tabs;
    private TextView hint;
    private PickPager pager;
    private TextView countView;
    private Button addButton;
    private Page[] pages;
    /** 文本文件的查看器（html / svg 可预览、js 可运行）；懒建，随本页销毁一起收。 */
    private ViewerController viewer;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_feedback_file_picker);

        Intent intent = getIntent();
        alreadyAttached = intent == null ? 0 : intent.getIntExtra(EXTRA_SELECTED_COUNT, 0);
        if (alreadyAttached < 0) alreadyAttached = 0;
        if (alreadyAttached > FeedbackApi.MAX_FILES) alreadyAttached = FeedbackApi.MAX_FILES;

        tabs = (LinearLayout) findViewById(R.id.pick_tabs);
        hint = (TextView) findViewById(R.id.pick_hint);
        pager = (PickPager) findViewById(R.id.pick_pager);
        countView = (TextView) findViewById(R.id.pick_count);
        addButton = (Button) findViewById(R.id.pick_add);

        findViewById(R.id.pick_back).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (preparing) {
                    AcToast.show(FeedbackFilePickerActivity.this,
                            Strings.get(R.string.feedbackfilepickeractivity_031));
                    return;
                }
                finish();
            }
        });

        addButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (preparing) return;
                add();
            }
        });

        buildTabs();
        buildPages();

        pager.setPageCount(FeedbackFileSource.CATEGORY_COUNT);
        pager.setPageWidth(getResources().getDisplayMetrics().widthPixels);
        pager.setOnPageChangedListener(new PickPager.OnPageChangedListener() {
            public void onPageChanged(int index) {
                applyPage(index);
                // 拖动去远处时中间页会依次回调，这里不马上扫目录，等停稳了再扫
                scheduleLoad();
            }
        });

        applyPage(FeedbackFileSource.CAT_CONVERSATION);
        ensureLoaded(FeedbackFileSource.CAT_CONVERSATION);
    }

    /** 停稳后再加载当前页，避免一次滑动把途经的几类目录全扫一遍。 */
    private final Runnable pendingLoad = new Runnable() {
        public void run() {
            if (isFinishing() || isDestroyed()) return;
            // 这条 Runnable 是延迟投递的，Activity 可能在 140ms 内被系统回收；
            // 真在这里抛出（列表已 setAdapter(null)、视图已 detach），用户只是
            // 切了个页签就会整页退出，所以单独兜一层并留证据。
            try {
                ensureLoaded(page);
            } catch (Throwable t) {
                LogUtil.e(TAG, "pendingLoad page=" + page + " failed", t);
            }
        }
    };

    private void scheduleLoad() {
        MAIN.removeCallbacks(pendingLoad);
        MAIN.postDelayed(pendingLoad, 140);
    }

    // ------------------------------------------------------------ 页签

    private void buildTabs() {
        tabs.removeAllViews();
        for (int i = 0; i < FeedbackFileSource.CATEGORY_COUNT; i++) {
            final int cat = i;
            LinearLayout tab = new LinearLayout(this);
            tab.setOrientation(LinearLayout.VERTICAL);
            tab.setGravity(Gravity.CENTER_HORIZONTAL);
            tab.setPadding(dp(10), dp(8), dp(10), 0);
            tab.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            TextView label = new TextView(this);
            label.setTextSize(13);
            label.setText(FeedbackFileSource.categoryName(i));
            label.setTag("label");
            tab.addView(label);

            View line = new View(this);
            LinearLayout.LayoutParams lineLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(2));
            lineLp.topMargin = dp(5);
            line.setLayoutParams(lineLp);
            line.setTag("line");
            tab.addView(line);

            tab.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (preparing) return;
                    goPage(cat);
                }
            });
            tabs.addView(tab);
        }
    }

    private void paintTabs() {
        int on = getResources().getColor(R.color.primary);
        int off = getResources().getColor(R.color.text_secondary);
        for (int i = 0; i < tabs.getChildCount(); i++) {
            LinearLayout tab = (LinearLayout) tabs.getChildAt(i);
            boolean active = i == page;
            TextView label = (TextView) tab.findViewWithTag("label");
            View line = tab.findViewWithTag("line");
            if (label != null) {
                label.setTextColor(active ? on : off);
                label.getPaint().setFakeBoldText(active);
            }
            if (line != null) {
                line.setBackgroundColor(active ? on : 0x00000000);
            }
        }
    }

    /** 点了页签：已经在那一页就只补一次加载，否则滑过去（滑动会回调 onPageChanged）。 */
    private void goPage(int cat) {
        if (cat == page) {
            applyPage(cat);
            ensureLoaded(cat);
            return;
        }
        int w = getResources().getDisplayMetrics().widthPixels;
        if (w <= 0) {
            applyPage(cat);
            ensureLoaded(cat);
            return;
        }
        pager.scrollToPage(cat, true);
    }

    /** 页签高亮、说明文字、页签条自动跟随，切页与滑动共用。 */
    private void applyPage(int index) {
        // 不依赖调用方把下标夹在 0..5：PickPager 现在会夹紧，但页宽取整、
        // 以后改动页数或换容器都可能送来越界值；越界会让 categoryHint 落到
        // default 分支、高亮全灭，看起来像「切到某一栏就空白」。
        if (index < 0 || index >= FeedbackFileSource.CATEGORY_COUNT) index = 0;
        page = index;
        // 这三步分别碰资源、Theme/字体、HorizontalScrollView 的测量值，任一处在
        // 4.4 上抛异常（资源被换、paint 为空、父容器不是 ScrollView）都会让
        // onScrollChanged 里的回调直接崩掉整个手势；兜住后用户仍能滑动与勾选，
        // 只是页签高亮可能没跟上。
        try {
            paintTabs();
            hint.setText(FeedbackFileSource.categoryHint(index));
            scrollTabsTo(index);
        } catch (Throwable t) {
            LogUtil.e(TAG, "applyPage index=" + index + " failed", t);
        }
    }

    /**
     * 页签多到一屏放不下，切到靠右的类型时要把它滚进可视区，
     * 否则高亮在屏幕外，用户看不出当前在哪一类。
     */
    private void scrollTabsTo(int index) {
        if (index < 0 || index >= tabs.getChildCount()) return;
        View tab = tabs.getChildAt(index);
        View parent = (View) tabs.getParent();
        if (!(parent instanceof HorizontalScrollView)) return;
        HorizontalScrollView bar = (HorizontalScrollView) parent;
        int x = tab.getLeft() - dp(48);
        if (x < 0) x = 0;
        bar.smoothScrollTo(x, 0);
    }

    // ------------------------------------------------------------ 页面

    /** 一页 = 一个分类：自己的列表、自己的数据、自己的加载状态。 */
    private final class Page {
        final int cat;
        final ListView list;
        final TextView empty;
        final TextView loading;
        final List<FeedbackFileSource.Item> items = new ArrayList<FeedbackFileSource.Item>();
        PickAdapter adapter;
        int seq;
        boolean loaded;
        boolean loadingNow;

        Page(int cat, View root) {
            this.cat = cat;
            this.list = (ListView) root.findViewById(R.id.page_list);
            this.empty = (TextView) root.findViewById(R.id.page_empty);
            this.loading = (TextView) root.findViewById(R.id.page_loading);
        }
    }

    private void buildPages() {
        LinearLayout box = (LinearLayout) findViewById(R.id.pick_pages);
        box.removeAllViews();
        int w = getResources().getDisplayMetrics().widthPixels;
        pages = new Page[FeedbackFileSource.CATEGORY_COUNT];

        for (int i = 0; i < FeedbackFileSource.CATEGORY_COUNT; i++) {
            View root = LayoutInflater.from(this).inflate(R.layout.item_pick_page, box, false);
            root.setLayoutParams(new LinearLayout.LayoutParams(
                    w, ViewGroup.LayoutParams.MATCH_PARENT));
            box.addView(root);

            Page p = new Page(i, root);
            p.adapter = new PickAdapter(p);
            p.list.setAdapter(p.adapter);
            p.list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
                public void onItemClick(AdapterView<?> parent, View view, int pos, long id) {
                    Page holder = pageOf(parent);
                    if (holder == null || pos < 0 || pos >= holder.items.size()) return;
                    if (preparing) return;
                    toggle(holder.items.get(pos));
                }
            });
            pages[i] = p;
        }
    }

    /** 从 ListView 找回它属于哪一页，避免点错分类勾错文件。 */
    private Page pageOf(AdapterView<?> parent) {
        if (pages == null) return null;
        for (int i = 0; i < pages.length; i++) {
            // 理论上 buildPages 会把 6 个槽位填满，但回调是异步的：
            // 如果以后改成懒建页，这里必须容忍空槽，不能直接 pages[i].list。
            if (pages[i] != null && pages[i].list == parent) return pages[i];
        }
        return null;
    }

    private void ensureLoaded(int index) {
        if (pages == null || index < 0 || index >= pages.length) return;
        Page p = pages[index];
        if (p == null || p.loaded || p.loadingNow) return;
        try {
            loadPage(p);
        } catch (Throwable t) {
            // new Thread().start() 在 512MB 的 4.4 机器上会抛 "pthread_create failed"；
            // 那是本页唯一在 onCreate 之外创建线程的地方，兜住后该栏显示空态，
            // 其它栏、已勾选项都不受影响。
            failPage(p, "start", t);
        }
    }

    private void loadPage(final Page p) {
        final int seq = ++p.seq;
        p.loadingNow = true;
        // 状态条只是占位提示，取资源/设置可见性失败不该挡住真正的加载，
        // 记一条 warn 继续走下面的后台线程。
        try {
            p.empty.setVisibility(View.GONE);
            p.loading.setVisibility(View.VISIBLE);
            p.loading.setText(R.string.feedbackfilepickeractivity_034);
        } catch (Throwable t) {
            LogUtil.w(TAG, "loadPage ui cat=" + p.cat + " failed: " + t.getMessage());
        }

        final int cat = p.cat;
        try {
            new Thread(new Runnable() {
                public void run() {
                    List<FeedbackFileSource.Item> got = null;
                    Throwable failure = null;
                    try {
                        got = FeedbackFileSource.list(getApplicationContext(), cat);
                    } catch (Throwable t) {
                        // list() 自己已经包了 Throwable，这一层是防它以后被改窄，
                        // 也防 getApplicationContext() 在已销毁的 Activity 上返回
                        // 意外结果；统一走同一个写回入口，证据不会丢。
                        failure = t;
                    }
                    final List<FeedbackFileSource.Item> result = got;
                    final Throwable err = failure;
                    MAIN.post(new Runnable() {
                        public void run() {
                            // 三个前置条件缺一不可：Activity 正在收尾、页面已销毁，
                            // 或者期间又发起了一轮加载（seq 变过），都不能再碰视图。
                            if (isFinishing() || isDestroyed() || seq != p.seq) return;
                            if (err != null) {
                                failPage(p, "list", err);
                                return;
                            }
                            try {
                                p.loadingNow = false;
                                p.loaded = true;
                                p.items.clear();
                                if (result != null) p.items.addAll(result);
                                p.adapter.notifyDataSetChanged();
                                p.loading.setVisibility(View.GONE);
                                boolean none = p.items.isEmpty();
                                p.empty.setVisibility(none ? View.VISIBLE : View.GONE);
                                p.empty.setText(FeedbackFileSource.categoryEmpty(cat));
                                // 空列表上 setSelection(0) 在 4.4 的 ListView 里仍会
                                // 按旧行号布局并取视图，是这条路径最容易越界的地方；
                                // 判空之后再选，没内容就只显示空态文案。
                                if (!none && !p.items.isEmpty()) p.list.setSelection(0);
                            } catch (Throwable t) {
                                // 写回列表本身失败（notify 撞上布局中、空态文案取不到）：
                                // 整栏降级，用户看到「读取失败：文件」而不是被踢回编辑页。
                                failPage(p, "post", t);
                            }
                        }
                    });
                }
            }, "feedback-pick-load").start();
        } catch (Throwable t) {
            failPage(p, "thread", t);
        }
    }

    /**
     * 把一栏降级成空态：记录分类与阶段，界面只显示「读取失败：<栏名>」。
     *
     * <p><b>为什么连这里也要 try/catch</b>：它在 catch 块里被调用，如果 setText /
     * notify 再抛（Activity 已在销毁途中、ListView 正在布局），异常会从 catch 里
     * 逃出去，一次失败变成两次崩溃，用户照样被踢回反馈页。
     *
     * <p><b>兜住后用户看到什么</b>：这一栏空白 + 顶部说明照旧，可以再点一次同一
     * 个页签重试（{@code loaded} 不置 true），其它栏与已勾选项完全不受影响。
     */
    private void failPage(Page p, String stage, Throwable t) {
        if (p == null) return;
        LogUtil.e(TAG, "cat=" + p.cat + " stage=" + stage + " failed", t);
        p.loadingNow = false;
        p.loaded = false;
        try {
            p.items.clear();
            p.adapter.notifyDataSetChanged();
            p.loading.setVisibility(View.GONE);
            p.empty.setVisibility(View.VISIBLE);
            p.empty.setText(Strings.get(R.string.mainactivity_023,
                    FeedbackFileSource.categoryName(p.cat)));
        } catch (Throwable again) {
            // 已经在失败处理里，这里再抛没人接；视图状态补不上可以接受，
            // 堆栈已由上一行 LogUtil.e 落盘。
            LogUtil.w(TAG, "failPage ui cat=" + p.cat + " failed: " + again.getMessage());
        }
    }

    // ------------------------------------------------------------ 勾选

    private void toggle(FeedbackFileSource.Item item) {
        if (chosen.containsKey(item.key())) {
            chosen.remove(item.key());
            notifyCurrentPage();
            refreshBar();
            return;
        }
        if (item.file.length() > FeedbackApi.MAX_FILE_BYTES) {
            AcToast.show(this, Strings.get(R.string.feedbackcomposeactivity_014,
                    item.file.getName()));
            return;
        }
        if (available() <= 0) {
            AcToast.show(this, Strings.get(R.string.feedbackfilepickeractivity_035));
            return;
        }
        chosen.put(item.key(), item);
        notifyCurrentPage();
        refreshBar();
    }

    private void notifyCurrentPage() {
        if (pages == null || page < 0 || page >= pages.length) return;
        Page p = pages[page];
        if (p == null || p.adapter == null) return;
        p.adapter.notifyDataSetChanged();
    }

    private int available() {
        return FeedbackApi.MAX_FILES - alreadyAttached - chosen.size();
    }

    private void refreshBar() {
        countView.setText(Strings.get(R.string.feedbackfilepickeractivity_029, chosen.size()));
        addButton.setEnabled(!chosen.isEmpty() && !preparing);
        addButton.setText(preparing
                ? R.string.feedbackfilepickeractivity_031
                : R.string.feedbackfilepickeractivity_030);
    }

    // ------------------------------------------------------------ 添加

    /**
     * 把勾选项交给反馈页。打码副本在这里生成：失败的那一项跳过并提示，
     * 不影响其余文件；一个都没成功就留在本页，用户还能重试或换一个文件。
     */
    private void add() {
        if (chosen.isEmpty()) return;
        preparing = true;
        refreshBar();
        pager.setSwipeEnabled(false);
        loadingOf(page).setVisibility(View.VISIBLE);
        loadingOf(page).setText(R.string.feedbackfilepickeractivity_031);

        final List<FeedbackFileSource.Item> picked =
                new ArrayList<FeedbackFileSource.Item>(chosen.values());
        new Thread(new Runnable() {
            public void run() {
                final ArrayList<String> paths = new ArrayList<String>();
                final ArrayList<String> names = new ArrayList<String>();
                final ArrayList<Boolean> masked = new ArrayList<Boolean>();
                int skipped = 0;
                for (int i = 0; i < picked.size(); i++) {
                    FeedbackFileSource.Item it = picked.get(i);
                    File send = it.file;
                    if (it.masked) {
                        send = FeedbackFileSource.maskedCopy(getApplicationContext(), it.file);
                        if (send == null) {
                            skipped++;
                            continue;
                        }
                    }
                    paths.add(send.getAbsolutePath());
                    names.add(uploadName(it));
                    masked.add(Boolean.valueOf(it.masked));
                }
                final boolean[] flags = new boolean[paths.size()];
                for (int i = 0; i < flags.length; i++) flags[i] = masked.get(i).booleanValue();
                final int miss = skipped;
                MAIN.post(new Runnable() {
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        // 打码线程可能跑了好几秒，回来时页面可能已被系统回收；
                        // setResult / finish / 恢复按钮任何一步失败都不值得再崩一次，
                        // 兜住并记一条，用户最多是停在原页。
                        try {
                            preparing = false;
                            pager.setSwipeEnabled(true);
                            TextView busy = loadingOf(page);
                            if (busy != null) busy.setVisibility(View.GONE);
                            refreshBar();
                            if (miss > 0) {
                                AcToast.show(FeedbackFilePickerActivity.this,
                                        Strings.get(R.string.feedbackfilepickeractivity_032));
                            }
                            if (paths.isEmpty()) return;
                            Intent intent = new Intent();
                            intent.putStringArrayListExtra(EXTRA_PATHS, paths);
                            intent.putStringArrayListExtra(EXTRA_NAMES, names);
                            intent.putExtra(EXTRA_MASKED, flags);
                            setResult(Activity.RESULT_OK, intent);
                            finish();
                        } catch (Throwable t) {
                            LogUtil.e(TAG, "add callback failed", t);
                        }
                    }
                });
            }
        }, "feedback-pick-add").start();
    }

    private TextView loadingOf(int index) {
        if (pages == null || index < 0 || index >= pages.length
                || pages[index] == null) {
            // 页没建好时退回顶部说明栏：只要有一个能放「正在准备文件…」的
            // TextView 就不至于 NPE，切换页签时的提示也就不会缺。
            return (TextView) findViewById(R.id.pick_hint);
        }
        return pages[index].loading;
    }

    // ------------------------------------------------------------ 预览

    private String previewTitle(FeedbackFileSource.Item it) {
        if (it.title != null && it.title.length() > 0) return it.title;
        return it.file.getName();
    }

    /** 文件大小与修改时间，各分类共用一行说明。 */
    private String previewMeta(FeedbackFileSource.Item it) {
        String size = Formatter.formatShortFileSize(this, it.file.length());
        String time = DateFormat.format("yyyy-MM-dd HH:mm", it.updatedAt).toString();
        if (it.category == FeedbackFileSource.CAT_CONVERSATION && it.messageCount >= 0) {
            return Strings.get(R.string.feedbackfilepickeractivity_036, it.messageCount, size, time);
        }
        return Strings.get(R.string.feedbackfilepickeractivity_037, size, time);
    }

    /**
     * 各类文件的说明。配置文件和日志会原样交给服务端，这里写清内容是什么、
     * 哪些地方已经打码，用户点「查看」之前就知道自己要上传什么。
     */
    private String previewDescription(FeedbackFileSource.Item it) {
        switch (it.category) {
            case FeedbackFileSource.CAT_CONVERSATION:
                return Strings.get(R.string.feedbackfilepickeractivity_042);
            case FeedbackFileSource.CAT_FILE:
                return Strings.get(R.string.feedbackfilepickeractivity_043);
            case FeedbackFileSource.CAT_IMAGE:
                return Strings.get(R.string.feedbackfilepickeractivity_044);
            case FeedbackFileSource.CAT_LOG:
                return Strings.get(R.string.feedbackfilepickeractivity_045);
            case FeedbackFileSource.CAT_CONFIG:
                return it.masked
                        ? Strings.get(R.string.feedbackfilepickeractivity_046)
                        : Strings.get(R.string.feedbackfilepickeractivity_047);
            default:
                return "";
        }
    }

    /** 行内「查看 / 预览」按分类分派。 */
    private void openDetail(FeedbackFileSource.Item item) {
        switch (item.category) {
            case FeedbackFileSource.CAT_CONVERSATION:
                showConversation(item);
                break;
            case FeedbackFileSource.CAT_THEME:
                showThemeDetail(item);
                break;
            default:
                showFileDetail(item);
                break;
        }
    }

    /** 会话详情：与存储页同一套信息，但去掉删除，避免在反馈流程里误删会话。 */
    private void showConversation(final FeedbackFileSource.Item it) {
        AcDialog.builder(this)
                .setTitle(previewTitle(it))
                .setMessage(previewMeta(it) + "\n\n"
                        + Strings.get(R.string.feedbackfilepickeractivity_042))
                .setPositiveButton(Strings.get(R.string.feedbackfilepickeractivity_025),
                        new android.content.DialogInterface.OnClickListener() {
                            public void onClick(android.content.DialogInterface d, int w) {
                                openConversation(it);
                            }
                        })
                .setNegativeButton(Strings.get(R.string.feedbackfilepickeractivity_038), null)
                .show();
    }

    /**
     * 查看这条会话的内容。
     *
     * <p>走「只查看」的对话页而不是主界面：主界面是栈底页面，切过去之后返回键直接
     * 退出应用，反馈编辑页与已选的附件一起丢；而且主界面会把这条会话变成「当前会话」，
     * 用户只是看一眼，不该改到聊天状态。只查看页返回键就回到本页，勾选与页签都还在。
     */
    private void openConversation(FeedbackFileSource.Item it) {
        if (it.conversationId == null || it.conversationId.length() == 0) return;
        LogUtil.i(TAG, "openConversation: %s (%s)", it.conversationId, it.title);
        Intent i = new Intent(this, ConversationManagerActivity.class);
        i.putExtra(ConversationManagerActivity.EXTRA_VIEW_ONLY, true);
        i.putExtra(StorageActivity.EXTRA_HIGHLIGHT_ID, it.conversationId);
        startActivity(i);
    }

    /**
     * 主题：先在弹窗里给出名称、作者、说明与文件信息，再从「预览效果」进只读预览页。
     * 只给一个直接跳转的话，用户在列表里分不清哪份是哪套。
     */
    private void showThemeDetail(final FeedbackFileSource.Item it) {
        final String id = themeIdOf(it);
        Theme theme = id == null ? null : ThemeRepository.getInstance().find(id);
        StringBuilder msg = new StringBuilder();
        msg.append(previewMeta(it));
        if (theme != null) {
            String desc = theme.description == null ? "" : theme.description.trim();
            if (desc.length() > 0) msg.append("\n\n").append(desc);
            String author = theme.author == null ? "" : theme.author.trim();
            if (author.length() > 0) {
                msg.append('\n').append(Strings.get(R.string.feedbackfilepickeractivity_050, author));
            }
        } else {
            msg.append("\n\n").append(Strings.get(R.string.feedbackfilepickeractivity_049));
        }
        AcDialog.builder(this)
                .setTitle(previewTitle(it))
                .setMessage(msg.toString())
                .setPositiveButton(Strings.get(R.string.feedbackfilepickeractivity_026),
                        new android.content.DialogInterface.OnClickListener() {
                            public void onClick(android.content.DialogInterface d, int w) {
                                previewTheme(it);
                            }
                        })
                .setNegativeButton(Strings.get(R.string.feedbackfilepickeractivity_038), null)
                .show();
    }

    private void previewTheme(FeedbackFileSource.Item it) {
        String id = themeIdOf(it);
        Theme theme = id == null ? null : ThemeRepository.getInstance().find(id);
        if (theme == null || theme.fileMissing || theme.versionIncompatible) {
            AcToast.show(this, Strings.get(R.string.feedbackfilepickeractivity_033));
            return;
        }
        Intent i = new Intent(this, ThemePreviewActivity.class);
        i.putExtra("theme_id", id);
        i.putExtra(ThemePreviewActivity.EXTRA_READ_ONLY, true);
        startActivity(i);
    }

    private static String themeIdOf(FeedbackFileSource.Item it) {
        if (it == null || it.file == null) return null;
        String name = it.file.getName();
        return name.endsWith(".actheme") ? name.substring(0, name.length() - 8) : name;
    }

    /**
     * 文本类文件的「查看」：交给文件查看器（源码 + 高亮），html / svg 右上角可切渲染
     * 预览、js 右上角可直接运行。与存储页的「预览」同一个实现。
     */
    private void previewText(final java.io.File f) {
        if (viewer == null) viewer = new ViewerController(this);
        FileActions.previewCode(this, viewer, f);
    }

    /**
     * 其它分类（已保存文件、图片、日志、配置）的详情：说明 + 文件本身。
     * 图片进图片查看器，文本类进文本查看器并带高亮，其余交给系统应用打开。
     */
    private void showFileDetail(final FeedbackFileSource.Item it) {
        final boolean image = FileActions.isImage(it.file.getName());
        final boolean text = !image && !FileActions.isBinaryName(it.file.getName());

        AcDialog.builder(this)
                .setTitle(previewTitle(it))
                .setMessage(previewMeta(it) + "\n\n" + previewDescription(it))
                .setPositiveButton((image || text)
                                ? Strings.get(R.string.feedbackfilepickeractivity_025)
                                : Strings.get(R.string.feedbackfilepickeractivity_048),
                        new android.content.DialogInterface.OnClickListener() {
                            public void onClick(android.content.DialogInterface d, int w) {
                                if (image) {
                                    FileActions.previewImage(FeedbackFilePickerActivity.this, it.file);
                                } else if (text) {
                                    // 文本类（含 html / svg / js）：走文件查看器，
                                    // html/svg 可切渲染预览、js 可直接运行
                                    previewText(it.file);
                                } else {
                                    FileActions.open(FeedbackFilePickerActivity.this, it.file);
                                }
                            }
                        })
                .setNegativeButton(Strings.get(R.string.feedbackfilepickeractivity_038), null)
                .show();
    }

    // ------------------------------------------------------------ 适配器

    /**
     * 上传时显示的文件名。会话文件本身叫「<id>.json」，直接上传后没人认得出；
     * 换成会话标题，并去掉文件名里不能用的字符、限长 60。
     */
    private static String uploadName(FeedbackFileSource.Item it) {
        if (it.category != FeedbackFileSource.CAT_CONVERSATION) return it.file.getName();
        String base = it.title.length() > 0 ? it.title : it.file.getName();
        base = base.replaceAll("[\\\\/:*?\"<>|\\r\\n]", "_").trim();
        if (base.length() == 0) base = "conversation";
        if (base.length() > 60) base = base.substring(0, 60);
        return base + ".json";
    }

    /**
     * 一页的列表适配器。
     *
     * <p><b>行号必须自己兜底</b>：ListView 的数据刚换掉、还没重新布局时，
     * 仍可能拿旧行号来要视图，直接 {@code items.get(position)} 会越界。
     * 4.4 上这是「切类型闪退」的成因，不是理论风险。
     *
     * <p><b>单行渲染失败不能拖垮整页</b>：文件名、时间、图标、缩略图任何一项
     * 出问题，都退化成「文件名 + 图标」，列表照常能用。
     */
    private final class PickAdapter extends BaseAdapter {

        private final Page page;

        PickAdapter(Page page) {
            this.page = page;
        }

        public int getCount() {
            return page.items.size();
        }

        public Object getItem(int position) {
            if (position < 0 || position >= page.items.size()) return null;
            return page.items.get(position);
        }

        public long getItemId(int position) {
            return position;
        }

        public View getView(int position, View convertView, ViewGroup parent) {
            View row = convertView;
            // 整行渲染都包在 try 里，不只是 bind：inflate 走的是 Activity 的
            // Factory2（会现场刷主题），再加上 ThemeRecolor 与监听注册，
            // 任何一处抛异常都会沿 AbsListView.layoutChildren 冒到主线程。
            // 这里返回 null 会让 ListView 自己 NPE，所以失败时必须给占位行。
            try {
                if (row == null) {
                    row = LayoutInflater.from(FeedbackFilePickerActivity.this)
                            .inflate(R.layout.item_feedback_pick_file, parent, false);
                    ThemeRecolor.applyTo(row);
                    // 行里的「查看 / 预览」只建一次监听，靠 tag 拿当前行数据，滚动时不重复 new
                    TextView action = (TextView) row.findViewById(R.id.pick_action);
                    action.setOnClickListener(new View.OnClickListener() {
                        public void onClick(View v) {
                            if (preparing) return;
                            Object tag = v.getTag();
                            if (!(tag instanceof FeedbackFileSource.Item)) return;
                            openDetail((FeedbackFileSource.Item) tag);
                        }
                    });
                }
                if (position < 0 || position >= page.items.size()) return row;

                FeedbackFileSource.Item it = page.items.get(position);
                try {
                    bind(row, it);
                } catch (Throwable t) {
                    LogUtil.w(TAG, "bind row %d failed: %s", position, t.getMessage());
                    degrade(row, it);
                }
                return row;
            } catch (Throwable t) {
                // 连行布局都建不出来（资源被并行改动、ROM inflater 异常、主题刷色
                // 中途失败）：给一行纯文字占位，用户看到「读取失败：文件」，
                // 列表照常可以滚动与勾选其它行。
                LogUtil.e(TAG, "getView pos=" + position + " failed", t);
                return fallbackRow(row);
            }
        }

        /**
         * getView 彻底失败时的占位行。
         *
         * <p><b>为什么必须返回非空</b>：AbsListView 拿到 null 会直接 NPE，
         * 那比「这一行没内容」严重得多。已有 convertView 就原样复用（至少尺寸对），
         * 否则临时造一个 TextView，参数用 AbsListView.LayoutParams，
         * 避免 ListView 在 setupChild 里做类型转换。
         */
        private View fallbackRow(View row) {
            if (row != null) return row;
            try {
                TextView tv = new TextView(FeedbackFilePickerActivity.this);
                tv.setTextSize(12);
                tv.setPadding(dp(14), dp(12), dp(14), dp(12));
                tv.setText(Strings.get(R.string.mainactivity_023,
                        FeedbackFileSource.categoryName(page.cat)));
                tv.setLayoutParams(new AbsListView.LayoutParams(
                        AbsListView.LayoutParams.MATCH_PARENT,
                        AbsListView.LayoutParams.WRAP_CONTENT));
                return tv;
            } catch (Throwable t) {
                // 连 new TextView 都失败说明进程已经在 OOM 边缘；
                // 已经没有更安全的返回值了（null 会让 ListView NPE），
                // 原样把 row 交回去，至少维持住当前这一帧。
                LogUtil.e(TAG, "fallbackRow failed", t);
                return row;
            }
        }
    }

    private void bind(View row, FeedbackFileSource.Item it) {
        ImageView icon = (ImageView) row.findViewById(R.id.pick_icon);
        TextView name = (TextView) row.findViewById(R.id.pick_name);
        TextView meta = (TextView) row.findViewById(R.id.pick_meta);
        TextView note = (TextView) row.findViewById(R.id.pick_note);
        TextView action = (TextView) row.findViewById(R.id.pick_action);
        TextView state = (TextView) row.findViewById(R.id.pick_state);

        FileIconBinder.bind(icon, it.file);
        // 会话用标题、主题用主题名，其余用文件名：只给文件名时用户认不出是哪一份
        boolean hasTitle = it.title != null && it.title.length() > 0
                && !it.title.equals(it.file.getName());
        // 会话标题是用户文本，可能带换行：4.4 上 middle 省略的单行 TextView 遇换行
        // 会在 onMeasure 里越界（见 TextKit.oneLine），必须先单行化
        name.setText(TextKit.oneLine(hasTitle ? it.title : it.file.getName()));

        String size = Formatter.formatShortFileSize(this, it.file.length());
        String time = DateFormat.format("MM-dd HH:mm", it.updatedAt).toString();
        if (it.category == FeedbackFileSource.CAT_CONVERSATION && it.messageCount >= 0) {
            meta.setText(Strings.get(R.string.feedbackfilepickeractivity_036,
                    it.messageCount, size, time));
        } else if (it.category == FeedbackFileSource.CAT_THEME && hasTitle) {
            // 主题名与文件名不同时两行都写：名称在上，文件名在下
            meta.setText(Strings.get(R.string.feedbackfilepickeractivity_051,
                    it.file.getName(), size));
        } else {
            meta.setText(Strings.get(R.string.feedbackfilepickeractivity_037, size, time));
        }
        if (it.noteRes != 0) {
            note.setVisibility(View.VISIBLE);
            note.setText(it.noteRes);
        } else {
            note.setVisibility(View.GONE);
        }

        action.setTag(it);
        action.setVisibility(View.VISIBLE);
        if (it.category == FeedbackFileSource.CAT_THEME) {
            action.setText(R.string.feedbackfilepickeractivity_026);
        } else {
            action.setText(R.string.feedbackfilepickeractivity_025);
        }

        boolean picked = chosen.containsKey(it.key());
        state.setText(picked
                ? R.string.feedbackfilepickeractivity_028
                : R.string.feedbackfilepickeractivity_027);
        state.setTextColor(getResources().getColor(
                picked ? R.color.primary : R.color.text_secondary));
    }

    /** 这一行渲染失败时的降级形态：保留文件名与勾选状态，其余留空。 */
    private void degrade(View row, FeedbackFileSource.Item it) {
        TextView name = (TextView) row.findViewById(R.id.pick_name);
        TextView meta = (TextView) row.findViewById(R.id.pick_meta);
        TextView note = (TextView) row.findViewById(R.id.pick_note);
        TextView action = (TextView) row.findViewById(R.id.pick_action);
        TextView state = (TextView) row.findViewById(R.id.pick_state);
        if (name != null) name.setText(TextKit.oneLine(it.file.getName()));
        if (meta != null) meta.setText("");
        if (note != null) note.setVisibility(View.GONE);
        if (action != null) action.setVisibility(View.GONE);
        if (state != null) {
            boolean picked = chosen.containsKey(it.key());
            state.setText(picked
                    ? R.string.feedbackfilepickeractivity_028
                    : R.string.feedbackfilepickeractivity_027);
        }
    }

    @Override
    protected void onDestroy() {
        if (viewer != null) {
            viewer.destroy();
            viewer = null;
        }
        if (pages != null) {
            for (int i = 0; i < pages.length; i++) {
                Page p = pages[i];
                if (p == null) continue;
                p.seq++;
                p.loadingNow = false;
                p.list.setAdapter(null);
            }
        }
        super.onDestroy();
    }

    /** 生成打码副本期间不接受返回：半途退出会留下写了一半的缓存目录。 */
    @Override
    public void onBackPressed() {
        if (preparing) {
            AcToast.show(this, Strings.get(R.string.feedbackfilepickeractivity_031));
            return;
        }
        super.onBackPressed();
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }
}
