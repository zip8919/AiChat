package xyz.zip8919.app.aichat;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;

public class ConversationManagerActivity extends ThemedActivity {
    private static final String TAG = "ConvMgrActivity";
    private static final String PREFS_NAME = "aichat_ui_state";
    private static final String KEY_SCROLL_POS = "history_scroll_pos";
    /** 「工具」入口的一次性引导：只提示一次，之后再进来就不打扰。 */
    private static final String KEY_TOOLS_HINT_SHOWN = "tools_entry_hint_shown";

    /**
     * 只查看模式。调用页（反馈选择器、工具页等）带上这个标记进入时，本页只展示对话内容：
     * 点会话在原页展开，不切到主界面、不新建、不清空、不进工具，返回键直接回调用页。
     *
     * <p>这样做是因为主界面是栈底页面，任何「跳回主界面」的路径都会把调用页与它上面
     * 已填的内容一起挤出返回路径，用户看到的是一次无法回退的跳转。
     */
    static final String EXTRA_VIEW_ONLY = "view_only";

    /**
     * 只有「从本页点进某个会话、再返回」才恢复上次的滚动位置。
     * 冷启动（进程重启）和新建会话都必须回到顶部，否则会停在旧位置，
     * 显得新会话/最新记录被藏起来了。
     */
    private static boolean restoreScrollNextTime = false;

    private ConversationManager conversationManager;
    // 进入本页时缓存「当前会话」引用：onCreate 时它必然已存在（由主界面建立），
    // 之后重命名用它同步标题，避免再调用有副作用的 getCurrentConversation() 造出幽灵会话
    private Conversation currentConversationRef;
    private List<Conversation> conversations = new ArrayList<Conversation>();
    private ConversationAdapter adapter;
    private ListView listView;
    private SharedPreferences uiState;
    private LinearLayout selectionActions;
    private TextView selectionCount;
    private Button selectModeButton;
    private Button selectionCancelButton;
    private TextView sortToggle;
    private boolean selectionMode = false;

    /**
     * 是否从存储管理进入。
     *
     * <p>此时点击会话不再「切换过去并关页」——那样会直接回到存储页，看起来像点了没反应，
     * 而且主界面也不在跳转链路上。改为弹出该会话的体积详情，与「看谁占空间」的语境一致。
     */
    private boolean fromStorage = false;

    /**
     * 只查看模式：从反馈页、工具页等非聊天界面点进来查看某条会话。
     *
     * <p>此时本页不是「回到主界面」的叉路，而是一层独立的查看页：点会话就在本页显示
     * 这段对话，不能切到主界面、不能新建会话、清空历史、跳工具页——本页一旦关掉，
     * 调用页的返回路径与已填内容都会丢。返回键直接回到调用页。
     */
    private boolean browseMode = false;
    /** 只查看模式下点开的会话内容容器；相同时不再重复渲染。 */
    private String viewingId;
    /** 只查看模式下当前展示的会话内容区。 */
    private ConversationReader reader;

    /** 从「最占空间」跳进来时要定位的会话 id。 */
    private String highlightId;

    /**
     * 是否按体积排序。
     *
     * <p>只影响本页展示：排序作用在副本上，不改 ConversationManager 内部列表的顺序
     * （那个顺序被主界面的会话切换依赖）。所以排序后删除要靠 {@link #loadConversations()}
     * 重载，而不能靠「监听列表变短」判断删除成功。
     */
    private boolean sortBySize = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_conversation_manager);

        this.uiState = getSharedPreferences(PREFS_NAME, 0);
        this.fromStorage = getIntent() != null
                && getIntent().getBooleanExtra(StorageActivity.EXTRA_FROM_STORAGE, false);
        this.highlightId = getIntent() == null ? null
                : getIntent().getStringExtra(StorageActivity.EXTRA_HIGHLIGHT_ID);
        this.browseMode = getIntent() != null
                && getIntent().getBooleanExtra(EXTRA_VIEW_ONLY, false);
        if (browseMode) {
            // 只查看时没有「回到主界面」这条路，标题写清在看什么。
            // 这里原本误用了布局里「删除选中」按钮的那条文案，标题一路显示成「删除选中」。
            TextView heading = (TextView) findViewById(R.id.conv_mgr_title);
            if (heading != null) heading.setText(R.string.conversationmanageractivity_058);
        }
        if (highlightId != null) LogUtil.i(TAG, "highlight conversation: %s", highlightId);
        this.conversationManager = ConversationManager.getInstance();
        // 此刻「当前会话」必已由主界面建立，缓存引用即可安全同步标题；
        // 之后即使在本页删掉当前会话，也不会再触发 getCurrentConversation() 的惰性创建
        this.currentConversationRef = this.conversationManager.getCurrentConversation();
        this.listView = (ListView) findViewById(R.id.conversation_list);
        this.selectionActions = (LinearLayout) findViewById(R.id.selection_actions);
        this.selectionCount = (TextView) findViewById(R.id.selection_count);
        this.selectModeButton = (Button) findViewById(R.id.select_mode_button);
        this.selectionCancelButton = (Button) findViewById(R.id.selection_cancel_button);
        this.sortToggle = (TextView) findViewById(R.id.sort_toggle);

        initButtons();
        if (browseMode) applyBrowseMode();
        loadConversations();
        updateSelectionBar();
    }

    /**
     * 只查看模式的骨架：隐藏「新建 / 清空」这类会改动历史的按钮，在原页里加一块
     * 只读内容区。列表点开时内容的去处由 {@link #viewConversation(Conversation)} 决定。
     */
    private void applyBrowseMode() {
        findViewById(R.id.new_conversation_button).setVisibility(View.GONE);
        findViewById(R.id.clear_history_button).setVisibility(View.GONE);
        findViewById(R.id.tools_entry_button).setVisibility(View.GONE);
        // 只查看是「挑一条看」，没有批量操作：选择栏连同「全选 / 反选 / 删除选中」一起收起。
        // 顺序也有讲究：整行先隐藏，再摆好里面各控件的显隐，避免收起瞬间闪一下浅色横条。
        findViewById(R.id.selection_bar).setVisibility(View.GONE);
        selectionActions.setVisibility(View.GONE);
        findViewById(R.id.select_mode_button).setVisibility(View.GONE);
        findViewById(R.id.selection_cancel_button).setVisibility(View.GONE);
        if (sortToggle != null) sortToggle.setVisibility(View.GONE);
        selectionCount.setTextColor(ThemeTokens.get(this, ThemeTokens.AC_TEXT_SECONDARY));
        selectionCount.setText(R.string.conversationmanageractivity_052);
        // 标题栏放一个「在主页面打开」：只读区里看不过瘾时直接回主界面接着聊
        findViewById(R.id.open_in_main_button).setVisibility(View.VISIBLE);
        findViewById(R.id.open_in_main_button).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                openInMainPage();
            }
        });

        ViewGroup holder = (ViewGroup) listView.getParent();
        if (holder == null) return;
        int index = holder.indexOfChild(listView);
        float weight = listView.getLayoutParams() instanceof LinearLayout.LayoutParams
                ? ((LinearLayout.LayoutParams) listView.getLayoutParams()).weight : 1f;
        reader = ConversationReader.create(this);
        // 列表与内容区上下平分：列表负责挑，内容负责看，窄屏上各有半屏。
        // 列表原本是 weight=1 且高度 0dp，这里仍按同一套权重，只是再插一份给内容区。
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, weight);
        listView.setLayoutParams(listLp);
        LinearLayout.LayoutParams readerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, weight * 1.4f);
        // 先给布局参数再挂载：内容区由本页插入列表下方，ConversationReader 自己不 addView，
        // 否则同一个 View 会被挂两次，框架抛 IllegalStateException（点了就闪退的原因）。
        reader.root().setLayoutParams(readerLp);
        holder.addView(reader.root(), index + 1);
        reader.root().setVisibility(View.GONE);
    }

    /**
     * 只查看模式下的「在主页面打开」。
     *
     * <p>用户原话是「清除所有界面回到主页面」，所以这里不能只是 REORDER_TO_FRONT：
     * 那样本页、反馈页、附件选择器会一起压在栈里，按返回又一层层弹回来。
     * {@code CLEAR_TOP | SINGLE_TOP} 让系统把主界面之上的页面全部收掉并复用同一个
     * 实例（主界面持有 WebView、请求状态，不能新开一个）；再带
     * {@link MainActivity#EXTRA_CLOSE_UPPER}，主界面收到后做最后收尾。
     *
     * <p>没选会话时用「列表里高亮的那条」，再没有就只回主界面、不动当前会话——
     * 用户点的是标题栏按钮，期望是回主界面，不该因为没选而被无视。
     */
    private void openInMainPage() {
        String id = viewingId;
        if (id == null) id = highlightId;
        LogUtil.i(TAG, "openInMainPage: id=%s", id);
        Intent it = new Intent(this, MainActivity.class);
        if (id != null) it.putExtra("conversation_id", id);
        it.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        it.putExtra(MainActivity.EXTRA_CLOSE_UPPER, true);
        startActivity(it);
        finish();
    }

    /**
     * 只查看模式下打开一条会话：内容画在下方，列表保持不动。
     * 同一时刻只展示一条，再点另一条直接替换，不做多开。
     */
    private void viewConversation(Conversation conv) {
        if (conv == null || reader == null) return;
        if (conv.id != null && conv.id.equals(viewingId)
                && reader.root().getVisibility() == View.VISIBLE) {
            reader.hide();
            viewingId = null;
            if (adapter != null) adapter.setActiveId(null);
            return;
        }
        viewingId = conv.id;
        // 高亮跟着走：否则点第二条时底色还停在第一条，看不出下面显示的是哪条
        if (adapter != null) adapter.setActiveId(conv.id);
        reader.show(conv);
    }

    /**
     * 从反馈选择器进来时已经知道要看哪条：列表加载完就替用户点开，
     * 不用再让他自己找一遍。只认第一次，之后用户点别的照常切换。
     */
    private void adoptPendingView() {
        if (viewingId != null || highlightId == null) return;
        int idx = indexOfConversation(highlightId);
        if (idx < 0 || idx >= conversations.size()) return;
        LogUtil.i(TAG, "adoptPendingView: auto open id=%s", highlightId);
        viewConversation(conversations.get(idx));
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (browseMode) return;   // 只查看不改动「上次滚动位置」，免得影响下次打开历史页
        int first = listView.getFirstVisiblePosition();
        uiState.edit().putInt(KEY_SCROLL_POS, first).apply();
        LogUtil.d(TAG, "onPause: saved scroll pos=%d", first);
    }

    @Override
    protected void onDestroy() {
        if (reader != null) {
            reader.destroy();
            reader = null;
        }
        super.onDestroy();
    }

    private void initButtons() {
        // 「工具」入口只放在本页右上角（聊天页顶栏 3 个按钮已占 176dp，再加会挤出屏）。
        // 长按聊天页「历史」的旧路径保留，两条路都通。
        findViewById(R.id.tools_entry_button).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                LogUtil.d(TAG, "click: tools");
                startActivity(new Intent(ConversationManagerActivity.this, ToolsActivity.class));
            }
        });
        if (!browseMode && !uiState.getBoolean(KEY_TOOLS_HINT_SHOWN, false)) {
            uiState.edit().putBoolean(KEY_TOOLS_HINT_SHOWN, true).apply();
            AcToast.showLong(this, Strings.get(R.string.conversationmanageractivity_001));
        }

        findViewById(R.id.new_conversation_button).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (browseMode) {
                    // 新建会话只能在主界面里进行，从查看页跳过去会把调用页挤出返回路径
                    return;
                }
                LogUtil.d(TAG, "click: new conversation");
                Conversation conv = conversationManager.createNewConversation();
                LogUtil.i(TAG, "new conversation created: id=%s -> return to main", conv.id);
                // 新建会话后列表要回到顶部，不能停在旧位置
                restoreScrollNextTime = false;
                uiState.edit().remove(KEY_SCROLL_POS).apply();
                Intent result = new Intent();
                result.putExtra("conversation_id", conv.id);
                setResult(RESULT_OK, result);
                finish();
            }
        });

        findViewById(R.id.clear_history_button).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (browseMode) {
                    // 只查看时本页不是「历史管理」入口，清空会把别人的记录一起删掉
                    return;
                }
                if (selectionMode) {
                    LogUtil.d(TAG, "click: clear history ignored, selection mode on");
                    return;
                }
                if (conversations == null || conversations.isEmpty()) {
                    LogUtil.w(TAG, "click: clear history but list empty");
                    AcToast.show(ConversationManagerActivity.this, Strings.get(R.string.conversationmanageractivity_002));
                    return;
                }
                LogUtil.d(TAG, "click: clear history, %d conversations -> confirm dialog", conversations.size());
                AcDialog.builder(ConversationManagerActivity.this)
                        .setTitle(Strings.get(R.string.conversationmanageractivity_003))
                        .setMessage(Strings.get(R.string.conversationmanageractivity_004))
                        .setPositiveButton(Strings.get(R.string.conversationmanageractivity_005), new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface dialog, int which) {
                                clearAllHistory();
                            }
                        })
                        .setNegativeButton(Strings.get(R.string.conversationmanageractivity_006), null)
                        .show();
            }
        });

        selectModeButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (conversations == null || conversations.isEmpty()) {
                    LogUtil.w(TAG, "click: select mode but list empty");
                    AcToast.show(ConversationManagerActivity.this, Strings.get(R.string.conversationmanageractivity_007));
                    return;
                }
                enterSelectionMode();
            }
        });

        selectionCancelButton.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                LogUtil.d(TAG, "click: cancel selection");
                exitSelectionMode();
            }
        });

        // 按钮文案是「下一步切到哪种」，不是「当前是什么」：
        // 显示「按体积」时点下去就变成按体积排，不用让人猜现在的顺序。
        sortToggle.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                sortBySize = !sortBySize;
                sortToggle.setText(sortBySize ? Strings.get(R.string.conversationmanageractivity_008) : Strings.get(R.string.conversationmanageractivity_009));
                LogUtil.d(TAG, "click: sortBySize=%s", sortBySize);
                applySort();
            }
        });

        findViewById(R.id.selection_all_button).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                LogUtil.d(TAG, "click: select all");
                adapter.selectAll();
                updateSelectionBar();
            }
        });

        findViewById(R.id.selection_invert_button).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                LogUtil.d(TAG, "click: invert selection");
                adapter.invertSelection();
                updateSelectionBar();
            }
        });

        findViewById(R.id.selection_delete_button).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                LogUtil.d(TAG, "click: delete selected");
                confirmDeleteSelected();
            }
        });

        listView.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            public void onItemClick(AdapterView<?> parent, View view, int pos, long id) {
                if (pos < 0 || pos >= conversations.size()) {
                    LogUtil.w(TAG, "item click out of range: pos=%d size=%d", pos, conversations.size());
                    return;
                }
                if (selectionMode) {
                    LogUtil.d(TAG, "item click (selection mode): pos=%d", pos);
                    adapter.toggleSelection(pos);
                    updateSelectionBar();
                    return;
                }
                Conversation conv = conversations.get(pos);
                LogUtil.i(TAG, "item click: pos=%d id=%s title=%s", pos, conv.id, conv.title);
                if (fromStorage) {
                    showStorageDetail(conv);
                    return;
                }
                if (browseMode) {
                    // 只查看：原地切换内容，不关页、不交出会话 id，查看完返回键回到调用页
                    viewConversation(conv);
                    return;
                }
                // 返回本页时恢复滚动位置；冷启动/新建会话不恢复
                restoreScrollNextTime = true;
                Intent result = new Intent();
                result.putExtra("conversation_id", conv.id);
                setResult(RESULT_OK, result);
                finish();
            }
        });

        listView.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            public boolean onItemLongClick(AdapterView<?> parent, View view, int pos, long id) {
                if (selectionMode) {
                    LogUtil.d(TAG, "item long click ignored (selection mode): pos=%d", pos);
                    return true;
                }
                LogUtil.d(TAG, "item long click: pos=%d", pos);
                // 列表由后台线程重载，滑动/刷新瞬间长按可能拿到越界 pos
                if (pos < 0 || pos >= conversations.size()) return true;
                showActionDialog(conversations.get(pos));
                return true;
            }
        });
    }

    private void enterSelectionMode() {
        selectionMode = true;
        adapter.setSelectionMode(true);
        updateSelectionBar();
        LogUtil.i(TAG, "enterSelectionMode: %d conversations", conversations.size());
    }

    private void exitSelectionMode() {
        selectionMode = false;
        adapter.setSelectionMode(false);
        updateSelectionBar();
        LogUtil.i(TAG, "exitSelectionMode");
    }

    private void updateSelectionBar() {
        if (browseMode) {
            // 只查看模式没有选择功能：整行收起，列表直接顶到标题栏下方
            findViewById(R.id.selection_bar).setVisibility(View.GONE);
            return;
        }
        selectionActions.setVisibility(selectionMode ? View.VISIBLE : View.GONE);
        selectModeButton.setVisibility(selectionMode ? View.GONE : View.VISIBLE);
        selectionCancelButton.setVisibility(selectionMode ? View.VISIBLE : View.GONE);
        if (sortToggle != null) {
            sortToggle.setVisibility(selectionMode ? View.GONE : View.VISIBLE);
        }
        selectionCount.setText(selectionMode
                ? (Strings.get(R.string.conversationmanageractivity_010, adapter == null ? 0 : adapter.getSelectedCount(), conversations.size()))
                : (fromStorage ? Strings.get(R.string.conversationmanageractivity_011) : Strings.get(R.string.conversationmanageractivity_012)));
    }

    /** 按当前模式排序。作用在副本上，不动 ConversationManager 内部列表。 */
    private void applySort() {
        if (conversations == null) return;
        List<Conversation> sorted = new ArrayList<Conversation>(conversations);
        if (sortBySize) {
            java.util.Collections.sort(sorted, new java.util.Comparator<Conversation>() {
                public int compare(Conversation a, Conversation b) {
                    if (b.fileBytes > a.fileBytes) return 1;
                    if (b.fileBytes < a.fileBytes) return -1;
                    return 0;
                }
            });
        } else {
            java.util.Collections.sort(sorted, new java.util.Comparator<Conversation>() {
                public int compare(Conversation a, Conversation b) {
                    if (b.updatedAt > a.updatedAt) return 1;
                    if (b.updatedAt < a.updatedAt) return -1;
                    return 0;
                }
            });
        }
        conversations = sorted;
        if (adapter != null) {
            adapter.setConversations(conversations);
        }
    }

    /** 按 id 找列表下标。排序后位置会变，不能用「最占空间」列表里的顺序去猜。 */
    private int indexOfConversation(String id) {
        if (id == null || conversations == null) return -1;
        for (int i = 0; i < conversations.size(); i++) {
            if (id.equals(conversations.get(i).id)) return i;
        }
        return -1;
    }

    private void confirmDeleteSelected() {
        final List<String> ids = adapter.getSelectedIds();
        if (ids.isEmpty()) {
            LogUtil.w(TAG, "delete selected: nothing selected");
            AcToast.show(this, Strings.get(R.string.conversationmanageractivity_013));
            return;
        }
        AcDialog.builder(this)
                .setTitle(Strings.get(R.string.conversationmanageractivity_014))
                .setMessage(Strings.get(R.string.conversationmanageractivity_015, ids.size()))
                .setPositiveButton(Strings.get(R.string.conversationmanageractivity_017), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        deleteSelected(ids);
                    }
                })
                .setNegativeButton(Strings.get(R.string.conversationmanageractivity_018), null)
                .show();
    }

    private void deleteSelected(final List<String> ids) {
        LogUtil.i(TAG, "deleteSelected: %d ids=%s", ids.size(), ids.toString());
        final int removed = ids.size();
        // 每条删除都含「读会话文件 + 等保存队列 + 全量重写索引」，
        // N 条放主线程最坏卡几十秒。整批挪后台，UI 只做收尾。
        new Thread(new Runnable() {
            public void run() {
                // 批量接口：索引只重写一次，不再 N 条删 N 次全量序列化
                conversationManager.deleteConversations(ids);
                StorageActivity.invalidateCache();
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        exitSelectionMode();
                        AcToast.show(ConversationManagerActivity.this, Strings.get(R.string.conversationmanageractivity_019, removed));
                        loadConversations();
                        LogUtil.i(TAG, "deleteSelected done: removed=%d", removed);
                    }
                });
            }
        }, "aichat-delete-conversations").start();
    }

    private void loadConversations() {
        // 会话文件可能很多/很大，逐文件读盘 + 解析 JSON 放后台线程，避免主线程 ANR
        new Thread(new Runnable() {
            public void run() {
                final List<Conversation> loaded = conversationManager.loadConversations();
                LogUtil.d(TAG, "loadConversations(background): %d conversations",
                        loaded == null ? -1 : loaded.size());
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        conversations = loaded;
                        if (adapter == null) {
                            adapter = new ConversationAdapter(ConversationManagerActivity.this, conversations);
                            listView.setAdapter(adapter);
                        } else {
                            adapter.setConversations(conversations);
                        }
                        // 重载会把列表恢复成「按时间」，用户选的按体积排序要重新应用
                        applySort();
                        updateSelectionBar();
                        if (highlightId != null) {
                            // 从「最占空间」点进来：定位并高亮那一行。找不到（已删）就正常回到顶部。
                            // 只查看模式下不走这里：高亮要跟着「正在看的那条」走，
                            // 写死进来时那条会让用户点别的会话时底色停在第一条不变。
                            if (!browseMode) adapter.setHighlightId(highlightId);
                            int idx = indexOfConversation(highlightId);
                            if (idx >= 0) listView.setSelection(idx);
                        }
                        int savedPos = restoreScrollNextTime ? uiState.getInt(KEY_SCROLL_POS, 0) : 0;
                        restoreScrollNextTime = false;
                        if (highlightId == null) {
                            if (savedPos > 0 && savedPos < conversations.size()) {
                                listView.setSelection(savedPos);
                            } else {
                                listView.setSelection(0);
                            }
                        }
                        if (browseMode) adoptPendingView();
                    }
                });
            }
        }).start();
    }

    /**
     * 从存储管理进入时的点击反馈：体积详情 + 查看 + 删除。
     *
     * <p>不在这里切换会话——本页由存储页启动，切过去再 finish 会直接弹回存储页，
     * 用户看到的是「点了一下，什么也没发生」。要真看内容就走「查看」，
     * 直接回到主界面并把会话切过去，返回键回到本页。
     */
    private void showStorageDetail(final Conversation conv) {
        // 列表项可能只有索引元数据、没有 messages，条数优先取 messageCount
        int count = conv.messageCount > 0 ? conv.messageCount
                : (conv.messages == null ? 0 : conv.messages.size());
        String msg = Strings.get(R.string.conversationmanageractivity_021, count,
                StorageReport.size(conv.fileBytes),
                android.text.format.DateFormat.format("yyyy-MM-dd HH:mm", conv.updatedAt));
        AcDialog.builder(this)
                .setTitle(ConversationManager.normalizeTitle(conv.title))
                .setMessage(msg)
                .setPositiveButton(Strings.get(R.string.conversationmanageractivity_026), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        openConversation(conv);
                    }
                })
                .setNeutralButton(Strings.get(R.string.conversationmanageractivity_027), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        showDeleteDialog(conv);
                    }
                })
                .setNegativeButton(Strings.get(R.string.conversationmanageractivity_028), null)
                .show();
    }

    /**
     * 回到主界面并切到这条会话。
     *
     * <p>用 REORDER_TO_FRONT 而不是新开一个实例：主界面持有 WebView、请求状态与消息列表，
     * 开第二个实例等于让两个界面同时监听同一份数据。它被提到栈顶后，
     * 返回键自然落回本页，符合「看完回来继续清」的操作流。
     */
    private void openConversation(Conversation conv) {
        LogUtil.i(TAG, "openConversation from storage: id=%s", conv.id);
        Intent it = new Intent(this, MainActivity.class);
        it.putExtra("conversation_id", conv.id);
        it.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        startActivity(it);
    }

    private void showActionDialog(final Conversation conv) {
        String[] items = {Strings.get(R.string.conversationmanageractivity_029), Strings.get(R.string.conversationmanageractivity_030)};
        AcDialog.builder(this)
                .setTitle(Strings.get(R.string.conversationmanageractivity_031, conv.title))
                .setItems(items, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        LogUtil.d(TAG, "action dialog: id=%s which=%d (%s)", conv.id, which,
                                which == 0 ? Strings.get(R.string.conversationmanageractivity_032) : Strings.get(R.string.conversationmanageractivity_033));
                        if (which == 0) {
                            showRenameDialog(conv);
                        } else {
                            showDeleteDialog(conv);
                        }
                    }
                })
                .setNegativeButton(Strings.get(R.string.conversationmanageractivity_034), null)
                .show();
    }

    private void showRenameDialog(final Conversation conv) {
        final EditText input = new EditText(this);
        input.setText(conv.title);
        input.setSelectAllOnFocus(true);

        AcDialog.builder(this)
                .setTitle(Strings.get(R.string.conversationmanageractivity_035))
                .setView(input)
                .setPositiveButton(Strings.get(R.string.conversationmanageractivity_036), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        String newTitle = input.getText().toString().trim();
                        LogUtil.d(TAG, "rename: id=%s newTitle='%s'", conv.id, newTitle);
                        if (!newTitle.isEmpty()) {
                            conv.title = newTitle;
                            // 手动重命名后视为「标题已定稿」，避免异步自动标题回调把它覆盖
                            conv.titleGenerated = true;
                            conv.touch();
                            // conv 与缓存引用是同一对象时标题已一并更新；不再调用有副作用的
                            // getCurrentConversation()（current 为 null 时会凭空造出「新对话」）。
                            // 被重命名的会话不一定是 current：是就走统一的异步保存，
                            // 不是就单独排队写，别在 UI 线程序列化整个会话
                            if (currentConversationRef != null && currentConversationRef.id.equals(conv.id)) {
                                currentConversationRef.title = newTitle;
                                conversationManager.saveCurrentConversation();
                            } else {
                                conversationManager.saveConversationAsync(conv);
                            }
                            adapter.notifyDataSetChanged();
                            if (viewingId != null && viewingId.equals(conv.id) && reader != null) {
                                // 正在看的就是这条：标题跟着改，不必重新渲染正文
                                reader.updateTitle(newTitle);
                            }
                            AcToast.show(ConversationManagerActivity.this, Strings.get(R.string.conversationmanageractivity_037));
                            LogUtil.i(TAG, "rename ok: id=%s -> '%s'", conv.id, newTitle);
                        } else {
                            AcToast.show(ConversationManagerActivity.this, Strings.get(R.string.conversationmanageractivity_038));
                        }
                    }
                })
                .setNegativeButton(Strings.get(R.string.conversationmanageractivity_039), null)
                .show();
    }

    private void showDeleteDialog(final Conversation conv) {
        AcDialog.builder(this)
                .setTitle(Strings.get(R.string.conversationmanageractivity_040))
                .setMessage(Strings.get(R.string.conversationmanageractivity_041, conv.title))
                .setPositiveButton(Strings.get(R.string.conversationmanageractivity_043), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface dialog, int which) {
                        LogUtil.i(TAG, "delete confirmed: id=%s title=%s", conv.id, conv.title);
                        // 单条删除同样是重活：attachmentNames 要读整个会话 json（含 base64
                        // 图片，可达数 MB）、flushSaves 最长等 1.5s、再删文件 + 重写索引。
                        // 4.4 老机上放主线程就是几百 ms 到数秒的卡顿，批量删除早已挪后台。
                        new Thread(new Runnable() {
                            public void run() {
                                conversationManager.deleteConversation(conv.id);
                                StorageActivity.invalidateCache();
                                runOnUiThread(new Runnable() {
                                    public void run() {
                                        if (isFinishing() || isDestroyed()) return;
                                        // 期间列表可能已重载，按 id 移除才能保证移的是同一条
                                        for (int i = 0; i < conversations.size(); i++) {
                                            if (conv.id.equals(conversations.get(i).id)) {
                                                conversations.remove(i);
                                                break;
                                            }
                                        }
                                        if (adapter != null) adapter.notifyDataSetChanged();
                                        if (viewingId != null && viewingId.equals(conv.id)) {
                                            viewingId = null;
                                            if (reader != null) reader.hide();
                                        }
                                        LogUtil.d(TAG, "delete done: remaining=%d", conversations.size());
                                        AcToast.show(ConversationManagerActivity.this, Strings.get(R.string.conversationmanageractivity_044));
                                    }
                                });
                            }
                        }, "aichat-delete-one").start();
                    }
                })
                .setNegativeButton(Strings.get(R.string.conversationmanageractivity_045), null)
                .show();
    }

    private void clearAllHistory() {
        LogUtil.i(TAG, "clearAllHistory: deleting %d conversations", conversations.size());
        // 先收集 id，避免遍历时被 ConversationManager.deleteConversation 就地修改同一 List
        List<String> ids = new ArrayList<String>();
        for (int i = 0; i < conversations.size(); i++) {
            ids.add(conversations.get(i).id);
        }
        // 必须走 ConversationManager.deleteConversation：它会同步把 currentConversation 置空，
        // 否则回主界面后任一次保存都会把被清空的对话重新写回磁盘。
        new Thread(new Runnable() {
            public void run() {
                // 批量接口：索引只重写一次，不再 N 条删 N 次全量序列化
                conversationManager.deleteConversations(ids);
                StorageActivity.invalidateCache();
                runOnUiThread(new Runnable() {
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        conversations.clear();
                        adapter.notifyDataSetChanged();
                        viewingId = null;
                        if (reader != null) reader.hide();
                        LogUtil.i(TAG, "clearAllHistory done: %d remaining", conversations.size());
                        AcToast.show(ConversationManagerActivity.this, Strings.get(R.string.conversationmanageractivity_046));
                    }
                });
            }
        }, "aichat-clear-history").start();
    }

    @Override
    public void onBackPressed() {
        if (selectionMode) {
            LogUtil.d(TAG, "onBackPressed: exit selection mode");
            exitSelectionMode();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onResume() {
        super.onResume();
        LogUtil.d(TAG, "onResume");
        // 只查看页的内容区是在跑起来之后才建的，基类那次整树刷色刷不到它。
        // 回到本页时如果明暗跟建区时不一致，就按当前外观重画一遍，
        // 免得深色下还留着浅色气泡。
        if (browseMode && reader != null && reader.isStale()) {
            LogUtil.i(TAG, "appearance changed, rebuild reader for %s", viewingId);
            rebuildReader();
        }
    }

    /**
     * 外观（明暗）变了：拆掉旧内容区，按当前配色重新建一块，正在看的那条保持展开。
     *
     * <p>只处理「明暗」这一档：字号、主题色变化由正文页面自己吃（{@code ac-theme} /
     * {@code ac-font} 两段样式 + textZoom），重建整块内容区会把滚动位置清零，读长会话时
     * 每调一次字号就被弹回顶部，体验更差。
     */
    private void rebuildReader() {
        if (reader == null) return;
        final String keep = viewingId;
        ViewGroup holder = (ViewGroup) listView.getParent();
        if (holder == null) return;
        holder.removeView(reader.root());
        reader.destroy();
        reader = null;
        viewingId = null;

        int index = holder.indexOfChild(listView);
        reader = ConversationReader.create(this);
        LinearLayout.LayoutParams readerLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.4f);
        reader.root().setLayoutParams(readerLp);
        holder.addView(reader.root(), index + 1);
        // 明暗变了说明用户就是在这块内容区上看的，新的一块直接亮出来，
        // 不要「收起 — 再展开」，否则看起来像会话被关了又开。
        reader.root().setVisibility(keep == null ? View.GONE : View.VISIBLE);
        if (keep == null || adapter == null) return;
        for (int i = 0; i < conversations.size(); i++) {
            Conversation conv = conversations.get(i);
            if (conv != null && conv.id != null && conv.id.equals(keep)) {
                viewConversation(conv);
                break;
            }
        }
    }
}
