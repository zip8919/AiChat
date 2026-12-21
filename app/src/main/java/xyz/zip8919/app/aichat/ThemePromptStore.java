package xyz.zip8919.app.aichat;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 主题生成提示词的模板仓库。
 *
 * <p>模板原来硬编码在 {@link ThemeEditActivity#buildPrompt(String)} 里，改一个字都得重新发版。
 * 现在放到设置里可编辑，用户能按自己的模型口味调整（比如要求少写注释、只给 dark 一套）。
 *
 * <p>占位符分两类：
 * <ul>
 *   <li>{@code {desc}} —— 用户在「你想要什么样的主题」里填的需求，唯一必填占位符；</li>
 *   <li>设备类 —— 与系统提示词共用 {@link SystemInfo#fillPlaceholders}，
 *       如 {@code {app_version}}、{@code {api}}、{@code {model}}。</li>
 * </ul>
 *
 * <p>模板写坏了不能让功能直接不可用：缺 {@code {desc}} 时自动把需求追加到末尾。
 * 空模板就是空模板：用户清空并保存后不再回退内置默认（没有保存过时才用默认）。
 */
final class ThemePromptStore {

    private static final String PREFS = "aichat_settings";
    private static final String KEY_TEMPLATE = "theme_prompt_template";

    private ThemePromptStore() {
    }

    /**
     * 是否保存过自己的模板。键不存在算没改过（用内置默认）；保存过空串算改过
     * （空模板就是用户的模板，不再回退默认）。
     */
    static boolean isCustomized(Context ctx) {
        return prefs(ctx).contains(KEY_TEMPLATE);
    }

    /** 保存过什么就返回什么；没保存过（键不存在）才用内置默认。 */
    static String getTemplate(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (!p.contains(KEY_TEMPLATE)) return defaultTemplate();
        String s = p.getString(KEY_TEMPLATE, "");
        return s == null ? "" : s;
    }

    static void setTemplate(Context ctx, String template) {
        prefs(ctx).edit().putString(KEY_TEMPLATE, template == null ? "" : template).apply();
    }

    static void reset(Context ctx) {
        prefs(ctx).edit().remove(KEY_TEMPLATE).apply();
    }

    /**
     * 渲染最终提示词：先填 {@code {desc}}，再交给 SystemInfo 填设备类占位符。
     *
     * <p>顺序不能反：先填 desc 再填设备，是因为 desc 里可能出现用户手写的
     * {@code {api}} 之类字样——那不是占位符意图，先替换会把它吃掉；
     * 反过来先填设备、后填 desc，用户描述里的大括号就会原样留在提示词里，
     * 反而更安全。
     */
    static String render(Context ctx, String desc) {
        String tpl = getTemplate(ctx);
        String d = desc == null ? "" : desc.trim();
        String out;
        if (tpl.contains("{desc}")) {
            out = tpl.replace("{desc}", d);
        } else {
            // 自定义模板漏了占位符：需求直接补在末尾，别让用户白填一遍
            out = tpl + "\n\n【我的主题需求】\n" + d + "\n";
        }
        return SystemInfo.fillPlaceholders(out, ctx);
    }

    /** 内置默认模板：与 1.14.6 的硬编码版本一致，只把需求位置换成 {desc}。 */
    static String defaultTemplate() {
        return DEFAULT_TEMPLATE;
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, 0);
    }

    private static final String DEFAULT_TEMPLATE = buildDefault();

    private static String buildDefault() {
        StringBuilder b = new StringBuilder();
        b.append("为 AI 聊天应用生成 .actheme 主题文件。").append('\n');
        b.append("").append('\n');
        b.append("界面包含原生控件和消息 WebView；主题要同时提供浅色 light 与深色 dark 两套，每套的 tokens 控制原生界面与消息区基底色，css 作用于消息 WebView。").append('\n');
        b.append("布局：顶部有模型选择、思考等级、扫描按钮，中间是消息区，底部是输入框。").append('\n');
        b.append("").append('\n');
        b.append("可用设置：").append('\n');
        b.append("- tokens：16 个 #RRGGBB 颜色，键名固定：ac_primary, ac_primary_dark, ac_accent, ac_bg, ac_surface, ac_text, ac_text_secondary, ac_divider, ac_bubble_user, ac_bubble_ai, ac_danger, ac_track, ac_code_bg, ac_code_text, ac_link, ac_border。").append('\n');
        b.append("- css：作用在消息 WebView 的任意 CSS，可改颜色、圆角、边框、背景、间距、阴影、字体等。可用选择器：body, .msg, .msg.user, .msg.user .bubble, .msg.ai, .msg.ai .content, .msg-meta, .msg-menu-btn, .mdot, #older-hint, h1~h6, p, li, ul, ol, blockquote, a, strong, em, hr, mark, del, s, sup, sub, img, svg, table, th, td, .table-scroll, .svg-scroll, pre, pre code, code, pre .lang-tag, pre .copy-btn, pre .save-btn, pre .import-btn, pre .preview-btn, pre .run-btn, .tk-kw, .tk-str, .tk-cmt, .tk-num, .tk-type, .tk-fn, .tk-op, .tool-card, .tool-card-head, .tool-item, .tool-title, .tool-meta, .tool-summary, .tool-arrow, .tool-hint, .tool-status, .tool-trim, .tool-fold, .tool-imgs, .tool-img-cell, .tool-img-thumb, .tool-img-ref, .tool-fetch-content, .tool-error, .tool-empty, .tool-body, .thinking-block, .thinking-toggle, .stream-tail, .stream-tail.plain, .stream-ghost, .smooth-shown, .stream-new, .sources-block, .sources-head, .sources-body, .src-item, .src-arrow, .fn-ref, .fn-def, .attach-list, .attach-item, .attach-ico, .attach-thumb, .attach-body, .attach-name, .attach-sub, .attach-cut, .attach-view, .error-card, .err-title, .err-summary, .err-actions, .err-btn, .err-btn.retry, .retry-btn, .retry-reason, .math-block, .math-inline。").append('\n');
        b.append("- fonts：ui 与 mono，填 system 或已安装字体 id，不内嵌字体文件。").append('\n');
        b.append("- css 会被过滤：javascript:、expression(、@import、position:fixed、<script、外链 url()、固定像素 width/min-width、overflow-x、word-wrap、white-space:nowrap。").append('\n');
        b.append("").append('\n');
        b.append("设备环境：{brand} {model}，Android {android}（API {api}），WebView {webview}，屏幕 {screen} 像素，语言 {locale}。").append('\n');
        b.append("").append('\n');
        b.append("输出格式：").append('\n');
        b.append("```actheme").append('\n');
        b.append("{\n");
        b.append("  \"format\": \"actheme\",\n");
        b.append("  \"version\": 1,\n");
        b.append("  \"meta\": {\"name\": \"主题名\", \"author\": \"\", \"description\": \"\"},\n");
        b.append("  \"fonts\": {\"ui\": \"system\", \"mono\": \"system\"},\n");
        b.append("  \"light\": {\"tokens\": {...}, \"css\": \"...\"},\n");
        b.append("  \"dark\": {\"tokens\": {...}, \"css\": \"...\"}\n");
        b.append("}\n");
        b.append("```").append('\n');
        b.append("JSON 字段固定：format 为 actheme，version 为 1，meta.name 不超过 32 字，tokens 用上面 16 个键，css 为单行字符串、内部需要引号时用单引号，light/dark 都要写完整。").append('\n');
        b.append("").append('\n');
        b.append("【我的主题需求】").append('\n');
        b.append("{desc}").append('\n');
        return b.toString();
    }
}
