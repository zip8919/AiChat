package xyz.zip8919.app.aichat;

import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.util.Base64;
import android.view.View;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * 主题聊天预览页：用一套主题把聊天页里的各类控件按正常对话排一遍。
 *
 * <p>所有主题预览入口统一走这里：actheme 代码块右上角「预览」、外观页「预览」与
 * 「预览效果」、主题管理里的「预览」、反馈附件里的主题只读预览。页面结构与正常
 * 聊天页完全一致（{@link MessageHtmlRenderer#renderMessagesHtml} 渲染，
 * {@link MarkdownPipeline#buildThemePreviewPage} 拼页），只是样式换成这份主题，
 * 交互脚本换成空桥（{@link RendererAssets#PREVIEW_STUB_JS}），点了不写任何数据。
 *
 * <p>预览页保留原预览页的交互：浅色 / 深色切换、当前主题 ↔ 内置默认对照、按传入
 * 显示比例渲染、只读模式下不出现「应用此主题」、标题与说明行。
 *
 * <p>不改当前外观、不落盘主题文件：纯预览，退出即结束。
 */
public class ThemeChatPreviewActivity extends ThemedActivity {

    static final String EXTRA_THEME_TEXT = "theme_text";
    static final String EXTRA_THEME_ID = "theme_id";
    /** 只读预览（反馈附件里的主题）：不提供「应用此主题」，看完即走。 */
    static final String EXTRA_READ_ONLY = "read_only";
    /** 预览页标题（主题名）。不传时用主题自己的名字。 */
    static final String EXTRA_TITLE = "theme_title";
    /** 标题下方的一行说明（主题简介、作者）。 */
    static final String EXTRA_DESCRIPTION = "theme_description";
    /** 显示比例：仅用于「预览效果」入口，按该比例渲染字号，不改全局设置。 */
    static final String EXTRA_PERCENT = "percent";

    /** 打开预览页：主题文本走 {@link CodePayload}，大主题不会撑爆 Intent 事务。 */
    static Intent newIntent(Context ctx, String themeText) {
        Intent it = new Intent(ctx, ThemeChatPreviewActivity.class);
        CodePayload.put(ctx, it, EXTRA_THEME_TEXT, themeText);
        return it;
    }

    /** 按主题 id 打开预览页（外观页「预览」/ 主题管理等入口）：含内置与已保存的自定义主题。 */
    static Intent newIntentForTheme(Context ctx, String themeId) {
        Intent it = new Intent(ctx, ThemeChatPreviewActivity.class);
        it.putExtra(EXTRA_THEME_ID, themeId == null ? "" : themeId);
        return it;
    }

    private static final String TAG = "ThemeChatPreview";

    private Theme theme;
    private boolean darkMode;
    private WebView web;
    private TextView titleView;
    private TextView descView;
    private Button modeBtn;
    private Button sourceBtn;
    private Button applyBtn;
    private String sampleImage;
    private boolean readOnly;
    /** 「当前主题 ↔ 内置默认」对照：旧预览页就有，用来判断这套主题相对默认改了什么。 */
    private boolean useTheme = true;
    private int percent = 100;
    private String customTitle;
    private String customDesc;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_theme_chat_preview);
        String text = CodePayload.read(getIntent(), EXTRA_THEME_TEXT);
        // 入口二：按主题 id 打开（外观页预览 / 主题管理 / 反馈只读）。
        // id 为空（外观页显示「内置默认外观」）或该主题已丢失时回退到内置默认，
        // 不能因为没选主题就弹「无法打开主题预览」把用户挡在门外。
        Theme fromId = null;
        if (text == null || text.trim().length() == 0) {
            String themeId = getIntent().getStringExtra(EXTRA_THEME_ID);
            if (themeId != null && themeId.length() > 0) {
                fromId = ThemeRepository.getInstance().active(themeId);
            }
            if (fromId == null) {
                fromId = ThemeRepository.getInstance().find(BuiltinThemes.ID_DEFAULT);
            }
        }
        ThemeValidator.Result vr = null;
        if (fromId == null && text != null && text.trim().length() > 0) {
            try {
                vr = ThemeValidator.validate(text, FontRepository.getInstance().installedIds());
            } catch (Throwable t) {
                LogUtil.w(TAG, "validate failed: %s", t.getMessage());
            }
        }
        if (fromId == null && (vr == null || vr.blocked || vr.theme == null)) {
            AcToast.showLong(this, Strings.get(R.string.themechatpreviewactivity_002));
            finish();
            return;
        }
        theme = fromId != null ? fromId : vr.theme;
        readOnly = getIntent().getBooleanExtra(EXTRA_READ_ONLY, false);
        percent = AppearanceState.clampPercent(getIntent().getIntExtra(EXTRA_PERCENT, 100));
        customTitle = getIntent().getStringExtra(EXTRA_TITLE);
        customDesc = getIntent().getStringExtra(EXTRA_DESCRIPTION);
        boolean appDark = false;
        try {
            appDark = AppearanceManager.getInstance(this).isDark();
        } catch (Throwable ignored) {
        }
        // 当前外观是深色且主题有深色就用深色，否则用浅色；只有一侧时落到有定义的那侧
        darkMode = appDark ? theme.hasDark : !theme.hasLight;

        titleView = (TextView) findViewById(R.id.tcp_title);
        descView = (TextView) findViewById(R.id.tcp_desc);
        modeBtn = (Button) findViewById(R.id.tcp_mode);
        sourceBtn = (Button) findViewById(R.id.tcp_source);
        applyBtn = (Button) findViewById(R.id.tcp_apply);
        Button back = (Button) findViewById(R.id.tcp_back);
        web = (WebView) findViewById(R.id.tcp_webview);
        if (customTitle != null && customTitle.trim().length() > 0) {
            titleView.setText(customTitle.trim());
        } else if (theme.name != null && theme.name.trim().length() > 0) {
            titleView.setText(theme.name.trim());
        }
        if (percent != 100) {
            titleView.setText(Strings.get(R.string.themepreviewactivity_002, percent));
        }
        if (customDesc != null && customDesc.trim().length() > 0) {
            descView.setText(customDesc.trim());
            descView.setVisibility(View.VISIBLE);
        }
        // 应用按钮只在「按主题 id 打开、且不是只读」时出现：
        // 代码块里的主题还没保存成文件（没有 id），反馈里的只读预览不该改本机主题
        boolean canApply = !readOnly && theme.id != null && theme.id.length() > 0;
        if (!canApply) applyBtn.setVisibility(View.GONE);
        back.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                finish();
            }
        });
        modeBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                darkMode = !darkMode;
                render();
            }
        });
        sourceBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                useTheme = !useTheme;
                render();
            }
        });
        applyBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                applyTheme();
            }
        });

        WebSettings st = web.getSettings();
        st.setJavaScriptEnabled(true);
        st.setDefaultTextEncodingName("UTF-8");
        // 自定义字体是 @font-face 指向的 file:// 路径，需要放开文件访问
        st.setAllowFileAccess(true);
        st.setAllowFileAccessFromFileURLs(true);
        st.setAllowUniversalAccessFromFileURLs(true);
        st.setBuiltInZoomControls(false);
        st.setSupportZoom(false);
        st.setLoadWithOverviewMode(true);
        st.setUseWideViewPort(true);
        // 显示比例跟随传入的 percent：与聊天页同一个 setTextZoom 口径
        WebViewRefresher.applyInitialZoom(web, percent);
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                // 预览页不离开本页：链接点了不跳走
                return true;
            }
        });
        render();
    }

    /** 「应用此主题」：只改当前选中的主题，不改全局其它外观项。 */
    private void applyTheme() {
        if (theme == null || theme.id == null || theme.id.length() == 0) {
            AcToast.show(this, Strings.get(R.string.themepreviewactivity_003));
            return;
        }
        AppearanceManager am = AppearanceManager.getInstance(this);
        am.setThemeId(theme.id);
        AcToast.show(this, Strings.get(R.string.themepreviewactivity_004));
        finish();
    }

    private void render() {
        if (theme == null || web == null) return;
        modeBtn.setText(darkMode
                ? Strings.get(R.string.themepreviewactivity_005)
                : Strings.get(R.string.themepreviewactivity_006));
        sourceBtn.setText(useTheme
                ? Strings.get(R.string.themepreviewactivity_007)
                : Strings.get(R.string.themepreviewactivity_008));
        Theme shown = activeTheme();
        try {
            web.setBackgroundColor(tokenColor(shown, ThemeTokens.AC_BG));
        } catch (Throwable ignored) {
        }
        String body = MessageHtmlRenderer.renderMessagesHtml(buildMessages(shown), 0, this);
        String css = ThemeCssBuilder.themeStyleContent(shown, darkMode);
        String fontCss = ThemeCssBuilder.fontStyleContent(shown);
        String page = MarkdownPipeline.buildThemePreviewPage(body, css, fontCss);
        web.loadDataWithBaseURL(null, page, "text/html", "UTF-8", null);
    }

    /** 当前实际用于渲染的主题：对照「内置默认」时换回内置默认那套。 */
    private Theme activeTheme() {
        if (useTheme) return theme;
        Theme def = ThemeRepository.getInstance().find(BuiltinThemes.ID_DEFAULT);
        return def != null ? def : theme;
    }

    /** 与 {@link ThemeCssBuilder} 同一口径取主题色，给原生背景用。 */
    private int tokenColor(Theme t, String token) {
        String v = t != null && t.hasMode(darkMode) ? t.valueFor(token, darkMode) : null;
        if (v == null || v.length() == 0) v = ThemeResolver.builtinValue(token, darkMode);
        Integer c = ThemeTokens.parseColor(v);
        return c == null ? ThemeTokens.defaultColor(token, darkMode) : c.intValue();
    }

    /** 造一小组示例消息：气泡、附件、思考块、各类工具卡片、表格、列表、代码块、错误卡。 */
    private List<Message> buildMessages(Theme t) {
        List<Message> list = new ArrayList<Message>();
        sampleImage = makeSamplePng(tokenColor(t, ThemeTokens.AC_ACCENT));

        // 1) 用户消息 + 文本附件 + 图片附件
        Message user = new Message();
        user.role = Message.ROLE_USER;
        user.content = Strings.get(R.string.themechatpreviewactivity_010);
        user.timestamp = System.currentTimeMillis() - 120000L;
        user.attachments.add(new AttachmentText.File(
                Strings.get(R.string.themechatpreviewactivity_011),
                Strings.get(R.string.themechatpreviewactivity_012)));
        user.attachments.add(AttachmentText.File.image(
                Strings.get(R.string.themechatpreviewactivity_013),
                "", 0L, 96, 64, sampleImage));
        list.add(user);

        // 2) AI 消息：思考块 + 图片搜索 / 搜索 / 抓取 / 时间四类工具卡片 + 完整 Markdown
        Message ai = new Message();
        ai.role = Message.ROLE_ASSISTANT;
        ai.timestamp = System.currentTimeMillis() - 90000L;
        ai.finishedAt = System.currentTimeMillis() - 60000L;
        ai.promptTokens = 1280;
        ai.completionTokens = 920;
        StringBuilder sb = new StringBuilder();
        sb.append("[thinking]")
          .append(Strings.get(R.string.themechatpreviewactivity_014))
          .append("[/thinking]\n");
        sb.append(toolBlock(imageSearchPayload()));
        sb.append(toolBlock(searchPayload()));
        sb.append(toolBlock(fetchPayload()));
        sb.append(toolBlock(timePayload()));
        sb.append(Strings.get(R.string.themechatpreviewactivity_015));
        if (sampleImage != null && sampleImage.length() > 0) {
            sb.append("\n\n![")
              .append(Strings.get(R.string.themechatpreviewactivity_016))
              .append("](").append(sampleImage).append(")\n\n");
        }
        sb.append(Strings.get(R.string.themechatpreviewactivity_027));
        ai.content = sb.toString();
        ai.sources.add(new Message.Source(
                Strings.get(R.string.themechatpreviewactivity_017), "https://example.com"));
        ai.sources.add(new Message.Source(
                Strings.get(R.string.themechatpreviewactivity_018), "https://example.org"));
        list.add(ai);

        // 3) 失败的用户消息：展示错误卡片与操作按钮
        Message failed = new Message();
        failed.role = Message.ROLE_USER;
        failed.content = Strings.get(R.string.themechatpreviewactivity_025);
        failed.sendFailed = true;
        failed.errorDetail = Strings.get(R.string.themechatpreviewactivity_026);
        failed.timestamp = System.currentTimeMillis() - 30000L;
        list.add(failed);
        return list;
    }

    private static String toolBlock(JSONObject payload) {
        return WebSearchTool.TRACE_START + payload.toString() + WebSearchTool.TRACE_END + "\n";
    }

    private JSONObject imageSearchPayload() {
        JSONObject o = new JSONObject();
        try {
            o.put("tool", WebSearchTool.TOOL_IMAGE);
            o.put("query", Strings.get(R.string.themechatpreviewactivity_016));
            JSONArray imgs = new JSONArray();
            String[] names = {
                    Strings.get(R.string.themechatpreviewactivity_022),
                    Strings.get(R.string.themechatpreviewactivity_023)
            };
            for (int i = 0; i < names.length; i++) {
                JSONObject it = new JSONObject();
                it.put("image_url", sampleImage == null ? "" : sampleImage);
                it.put("title", names[i]);
                it.put("ref", String.valueOf(i + 1));
                imgs.put(it);
            }
            o.put("images", imgs);
        } catch (Exception ignored) {
        }
        return o;
    }

    private JSONObject searchPayload() {
        JSONObject o = new JSONObject();
        try {
            o.put("tool", WebSearchTool.TOOL_SEARCH);
            o.put("query", Strings.get(R.string.themechatpreviewactivity_017));
            JSONArray arr = new JSONArray();
            JSONObject it = new JSONObject();
            it.put("url", "https://example.com/theme");
            it.put("title", Strings.get(R.string.themechatpreviewactivity_017));
            it.put("site", "example.com");
            it.put("date", "2026-01-01");
            it.put("summary", Strings.get(R.string.themechatpreviewactivity_019));
            arr.put(it);
            o.put("results", arr);
            o.put("count", 1);
        } catch (Exception ignored) {
        }
        return o;
    }

    private JSONObject fetchPayload() {
        JSONObject o = new JSONObject();
        try {
            o.put("tool", WebSearchTool.TOOL_FETCH);
            o.put("title", Strings.get(R.string.themechatpreviewactivity_020));
            o.put("url", "https://example.com/page");
            o.put("content", Strings.get(R.string.themechatpreviewactivity_021));
        } catch (Exception ignored) {
        }
        return o;
    }

    private JSONObject timePayload() {
        JSONObject o = new JSONObject();
        try {
            o.put("tool", WebSearchTool.TOOL_TIME);
            o.put("datetime", "10:30");
            o.put("timezone", "UTC+8");
        } catch (Exception ignored) {
        }
        return o;
    }

    /** 生成一张小示例图（data URI），缩略图与正文图片共用。 */
    private static String makeSamplePng(int color) {
        try {
            int w = 96;
            int h = 64;
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            c.drawColor(color | 0xFF000000);
            Paint p = new Paint();
            p.setColor(0xFFFFFFFF);
            c.drawCircle(w / 2f, h / 2f, h / 3f, p);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 100, bos);
            bmp.recycle();
            return "data:image/png;base64,"
                    + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable t) {
            LogUtil.w(TAG, "makeSamplePng failed: %s", t.getMessage());
            return "";
        }
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            try {
                web.stopLoading();
                web.destroy();
            } catch (Throwable ignored) {
            }
            web = null;
        }
        super.onDestroy();
    }
}
