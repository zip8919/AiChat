package xyz.zip8919.app.aichat;

import android.os.Bundle;
import android.view.View;
import android.webkit.WebView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

/**
 * F5 主题预览页（交互方案 8、实现方案 8.5）。
 *
 * <p>用真实组件样例而非截图；只用 1 个 WebView 实例展示气泡与代码块，
 * 放在 ScrollView 之外避免嵌套滚动。切换浅/深与「当前主题/内置默认」时
 * 按 token 重新设色，预览页没有流式输出，重灌 WebView 是安全的。
 */
public class ThemePreviewActivity extends ThemedActivity {

    /**
     * 只读预览。反馈附件里的主题只是想看一眼长什么样，
     * 此时隐藏「应用」按钮，避免看文件顺手把当前主题改掉。
     */
    static final String EXTRA_READ_ONLY = "read_only";
    /** 预览页标题（主题名）。不传时沿用资源里的默认标题。 */
    static final String EXTRA_TITLE = "theme_title";
    /** 标题下方的一行说明（主题简介、作者）。 */
    static final String EXTRA_DESCRIPTION = "theme_description";

    private ThemeRepository repo;
    private AppearanceManager am;
    private String themeId;
    private boolean darkMode;
    private boolean useTheme = true;
    private int percent = 100;
    private boolean readOnly;

    private View root;
    private ScrollView scroll;
    private TextView title, cardTitle, cardText, bubbleUser, bubbleAi, code, info;
    private LinearLayout card;
    private Button btnMode, btnSource, btnNormal, btnPrimary, btnApply, btnBack;
    private EditText input;
    private Spinner spinner;
    private Switch switchView;
    private WebView webView;
    /** 整页样例（卡片、气泡、WebView）所在的区域：准备期间整体压暗，出画后淡入。 */
    private View previewPane;
    /** 准备遮罩：转圈 + 「正在打开主题预览」，盖在样例区域上。 */
    private View progressOverlay;
    private boolean firstFrameDone;
    /** 本次 render 有没有推进来新的样例内容（切浅/深、切主题都算）。 */
    private boolean wantDemo;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_theme_preview);
        repo = ThemeRepository.getInstance();
        am = AppearanceManager.getInstance(this);
        String extra = getIntent().getStringExtra("theme_id");
        themeId = (extra == null || extra.length() == 0) ? am.getThemeId() : extra;
        darkMode = am.isDark();
        readOnly = getIntent().getBooleanExtra(EXTRA_READ_ONLY, false);
        bindViews();
        if (readOnly) btnApply.setVisibility(View.GONE);
        spinner.setAdapter(new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item,
                new String[]{Strings.get(R.string.themepreviewactivity_001)}));
        int percent = getIntent().getIntExtra("percent", 100);
        this.percent = percent;
        if (percent != 100) {
            title.setText(Strings.get(R.string.themepreviewactivity_002, percent));
        }
        // 反馈里的主题附件：标题与说明直接写在这里，用户点进来就知道在看哪一套
        String name = getIntent().getStringExtra(EXTRA_TITLE);
        if (name != null && name.trim().length() > 0) {
            title.setText(name.trim());
        }
        String intro = getIntent().getStringExtra(EXTRA_DESCRIPTION);
        if (intro != null && intro.trim().length() > 0) {
            info.setText(intro.trim());
            info.setSingleLine(false);
            info.setMaxLines(4);
        }
        wire();
        renderAfterFirstFrame();
    }

    private void bindViews() {
        root = findViewById(R.id.pv_root);
        // 预览页要能展示「与当前外观相反」的浅/深与主题配色，整块样例由 render()
        // 自行设色；若交给 Applier 重刷，onResume 会把预览结果覆盖掉。
        root.setTag(R.id.ac_no_recolor, Boolean.TRUE);
        scroll = (ScrollView) findViewById(R.id.pv_scroll);
        title = (TextView) findViewById(R.id.pv_title);
        card = (LinearLayout) findViewById(R.id.pv_card);
        cardTitle = (TextView) findViewById(R.id.pv_card_title);
        cardText = (TextView) findViewById(R.id.pv_card_text);
        bubbleUser = (TextView) findViewById(R.id.pv_bubble_user);
        bubbleAi = (TextView) findViewById(R.id.pv_bubble_ai);
        code = (TextView) findViewById(R.id.pv_code);
        info = (TextView) findViewById(R.id.pv_info);
        btnMode = (Button) findViewById(R.id.btn_toggle_mode);
        btnSource = (Button) findViewById(R.id.btn_toggle_source);
        btnNormal = (Button) findViewById(R.id.pv_btn_normal);
        btnPrimary = (Button) findViewById(R.id.pv_btn_primary);
        btnApply = (Button) findViewById(R.id.btn_apply);
        btnBack = (Button) findViewById(R.id.btn_back);
        input = (EditText) findViewById(R.id.pv_input);
        spinner = (Spinner) findViewById(R.id.pv_spinner);
        switchView = (Switch) findViewById(R.id.pv_switch);
        webView = (WebView) findViewById(R.id.pv_webview);
        previewPane = findViewById(R.id.pv_preview_pane);
        progressOverlay = findViewById(R.id.pv_progress);
    }

    private void wire() {
        btnMode.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                darkMode = !darkMode;
                render();
            }
        });
        btnSource.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                useTheme = !useTheme;
                render();
            }
        });
        // 样例区域第一帧出画：收起遮罩，整页淡入。页面每次重灌都会回调，
        // 只有第一次需要做这段转场，之后切浅深是即时的。
        webView.setWebViewClient(new android.webkit.WebViewClient() {
            public void onPageFinished(WebView view, String url) {
                revealDemo();
            }
        });
        btnApply.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (themeId == null || themeId.length() == 0) {
                    toast(Strings.get(R.string.themepreviewactivity_003));
                    return;
                }
                am.setThemeId(themeId);
                toast(Strings.get(R.string.themepreviewactivity_004));
                finish();
            }
        });
        btnBack.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { finish(); }
        });
    }

    /** 三层覆盖在这里只需要「主题 → 内置」两级：预览不叠加用户显式覆盖，避免误判效果。 */
    private int getToken(String token) {
        if (useTheme && themeId != null && themeId.length() > 0) {
            String v = repo.themeValue(themeId, token, darkMode);
            Integer c = ThemeTokens.parseColor(v);
            if (c != null) return c.intValue();
        }
        return ThemeTokens.defaultColor(token, darkMode);
    }

    /**
     * 首次渲染推迟到首帧之后。
     *
     * <p>onCreate 里同步 render 会和页面转场抢同一帧：258dp 的小屏上转场要几百毫秒，
     * 主线程被 setBackgroundColor / 换字号 / 灌 WebView 占住，用户点下去后看到的是
     * 「按钮没反应」。先让转场跑完（按钮的按下态正常显示），再整块上色。
     */
    private void renderAfterFirstFrame() {
        root.post(new Runnable() {
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                render();
            }
        });
    }

    private void render() {
        // 样例先在遮罩下面摆好，整页出画时再一起淡入；之后切浅深、切主题是即时的。
        beginDemo();
        btnMode.setText(darkMode ? Strings.get(R.string.themepreviewactivity_005) : Strings.get(R.string.themepreviewactivity_006));
        btnSource.setText(useTheme ? Strings.get(R.string.themepreviewactivity_007) : Strings.get(R.string.themepreviewactivity_008));

        int bg = getToken(ThemeTokens.AC_BG);
        int surface = getToken(ThemeTokens.AC_SURFACE);
        int text = getToken(ThemeTokens.AC_TEXT);
        int text2 = getToken(ThemeTokens.AC_TEXT_SECONDARY);
        int primary = getToken(ThemeTokens.AC_PRIMARY);
        int userBubble = getToken(ThemeTokens.AC_BUBBLE_USER);
        int aiBubble = getToken(ThemeTokens.AC_BUBBLE_AI);
        int codeBg = getToken(ThemeTokens.AC_CODE_BG);
        int codeText = getToken(ThemeTokens.AC_CODE_TEXT);
        int link = getToken(ThemeTokens.AC_LINK);

        root.setBackgroundColor(bg);
        scroll.setBackgroundColor(bg);
        title.setTextColor(text);
        card.setBackgroundColor(surface);
        cardTitle.setTextColor(text);
        cardText.setTextColor(text2);
        btnNormal.setBackgroundColor(surface);
        btnNormal.setTextColor(text);
        btnPrimary.setBackgroundColor(primary);
        btnPrimary.setTextColor(ThemeCssBuilder.contrastColor(primary));
        input.setBackgroundColor(surface);
        input.setTextColor(text);
        spinner.setBackgroundColor(surface);
        switchView.setTextColor(text);
        bubbleUser.setBackgroundColor(userBubble);
        bubbleUser.setTextColor(text);
        bubbleAi.setBackgroundColor(aiBubble);
        bubbleAi.setTextColor(text);
        code.setBackgroundColor(codeBg);
        code.setTextColor(codeText);
        info.setTextColor(text2);
        // 遮罩要用预览自己的底色：这块样例刻意画成与当前外观相反的一套，
        // 跟着 App 主题走会在深色样例上出现一块浅色底。
        if (progressOverlay != null) progressOverlay.setBackgroundColor(bg);
        TextView pt = (TextView) findViewById(R.id.pv_progress_text);
        if (pt != null) pt.setTextColor(text2);
        View spin = findViewById(R.id.pv_progress_spin);
        // setIndeterminateTintList 是 API 21+；API 19 上调它抛 NoSuchMethodError，
        // 版本判断跟着方法走，统一交给 ThemeApplier 分支处理。
        if (spin != null) {
            ThemeApplier.tintIndeterminate((android.widget.ProgressBar) spin, primary);
        }

        renderWebView(bg, text, userBubble, codeBg, codeText, link);
        applyScale();
    }

    /**
     * 让样例区域进入「准备中」：整块淡出，遮罩与转圈出现。
     *
     * <p>只在第一帧之前生效。这是「点开主题预览」的即时反馈——258dp 的小屏上
     * 点按到新页面完全画好之间有几百毫秒，不给反应用户会以为按钮没点到。
     */
    private void beginDemo() {
        if (firstFrameDone) return;
        wantDemo = true;
        if (previewPane != null) previewPane.setAlpha(0.25f);
        if (progressOverlay != null) {
            progressOverlay.setVisibility(View.VISIBLE);
            progressOverlay.setAlpha(0f);
            progressOverlay.animate().alpha(1f).setDuration(160).start();
        }
    }

    /**
     * 样例第一帧出画：遮罩淡出，整页淡入。
     *
     * <p>{@code onPageFinished} 只说明页面结构到了，绘制还要一帧，这里等下一帧再做
     * 淡入，与 WebView 自己的首绘接上，看起来是一次连续的转场。同一页可能回调多次
     * （重灌、返回前台），只有第一次做转场，之后保持静止。
     */
    private void revealDemo() {
        if (!wantDemo) return;
        wantDemo = false;
        root.post(new Runnable() {
            public void run() {
                fadeInDemo();
            }
        });
    }

    private void fadeInDemo() {
        firstFrameDone = true;
        if (isFinishing() || isDestroyed()) return;
        if (previewPane != null) {
            previewPane.animate().cancel();
            previewPane.animate().alpha(1f).setDuration(200).start();
        }
        final View ov = progressOverlay;
        if (ov != null && ov.getVisibility() == View.VISIBLE) {
            ov.animate().cancel();
            ov.animate().alpha(0f).setDuration(160).withEndAction(new Runnable() {
                public void run() {
                    // 回调可能落在页面已经退出的时刻：只收自己那一份，不碰新页面
                    if (ov.getVisibility() == View.VISIBLE && !wantDemo) {
                        ov.setVisibility(View.GONE);
                    }
                }
            }).start();
        }
    }

    /**
     * 按显示百分比缩放样例文字。
     *
     * <p>整块样例打了 {@code ac_no_recolor}，Applier 不会对它做整树缩放；不手动应用的话，
     * 「预览缩放效果」只改了标题，250% 的溢出根本看不到——而防溢出正是这个入口的唯一用途。
     * 基准值取布局里的初始 textSize，乘完即止（每次 render 都从基准重算，不会累积）。
     */
    private void applyScale() {
        float s = Math.max(0.5f, Math.min(2.5f, percent / 100f));
        TextView[] vs = {cardTitle, cardText, bubbleUser, bubbleAi, code, info};
        float[] base = {15f, 13f, 13f, 13f, 12f, 12f};
        for (int i = 0; i < vs.length; i++) {
            if (vs[i] != null) vs[i].setTextSize(base[i] * s);
        }
    }

    private void renderWebView(int bg, int text, int bubble, int codeBg, int codeText, int link) {
        String html = "<html><head>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<style>"
                + "body{background:" + ThemeCssBuilder.hexOf(bg) + ";color:"
                + ThemeCssBuilder.hexOf(text) + ";font-size:12px;padding:8px;margin:0;}"
                + ".b{background:" + ThemeCssBuilder.hexOf(bubble) + ";padding:6px;margin:4px 0;"
                + "border-radius:4px;color:" + ThemeCssBuilder.hexOf(text) + ";}"
                + "pre{background:" + ThemeCssBuilder.hexOf(codeBg) + ";color:"
                + ThemeCssBuilder.hexOf(codeText) + ";padding:6px;white-space:pre-wrap;word-wrap:break-word;}"
                + "a{color:" + ThemeCssBuilder.hexOf(link) + ";}"
                + "</style></head><body>"
                + Strings.get(R.string.themepreviewactivity_009)
                + Strings.get(R.string.themepreviewactivity_010)
                + Strings.get(R.string.themepreviewactivity_011)
                + "</body></html>";
        webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
    }

    @Override
    protected void onDestroy() {
        if (previewPane != null) previewPane.animate().cancel();
        if (progressOverlay != null) progressOverlay.animate().cancel();
        // 预览页会被反复进出，WebView 不 destroy 会连带 Activity 一起泄漏，
        // 4.4 低内存机上几次就 OOM。工程内其它 WebView 宿主都有这一步。
        if (webView != null) {
            try {
                webView.loadUrl("about:blank");
                webView.stopLoading();
                webView.removeAllViews();
                webView.destroy();
            } catch (Throwable ignored) {
                // 内核已崩或重复销毁：忽略，不能因为清理影响退出
            }
            webView = null;
        }
        super.onDestroy();
    }

    private void toast(String s) {
        AcToast.show(this, s);
    }
}
