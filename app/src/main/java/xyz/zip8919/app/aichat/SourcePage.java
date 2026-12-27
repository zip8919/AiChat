package xyz.zip8919.app.aichat;

/**
 * 「查看文件」里的源码页 HTML。
 *
 * <p>单独成类的原因：这段字符串决定了看到的三件事——有没有颜色、会不会折行、
 * 截断提示写没写对——全是纯字符串逻辑，放在 ViewerController 里就只能靠真机眼看。
 * 现在它可以在 JVM 单测里断言。
 *
 * <p>两个上限都是防 ANR 的，不是产品限制：
 * <ul>
 *   <li>WebView 排版十万级字符的 {@code <pre>} 在 API 18 上要好几秒；</li>
 *   <li>高亮是逐字符 + 正则扫描，常数比排版小但也不是零。</li>
 * </ul>
 * 超出的部分直接不显示，正文本身仍在消息里，也照样发给模型。
 */
final class SourcePage {

    /** 一屏最多显示多少字符。 */
    static final int MAX_DISPLAY_CHARS = 400 * 1024;

    /** 超过这个长度就不高亮，只保证能滑。 */
    static final int MAX_HIGHLIGHT_CHARS = 120 * 1024;

    private SourcePage() {
    }

    /**
     * @param lang      高亮语言，空串表示纯文本（折行显示）
     * @param code      完整正文；内部按上限截断
     * @param rotateCss 旋转/尺寸补偿 CSS，可空
     * @param toolbarInset 顶部工具栏占位像素
     */
    static String build(String lang, String code, String rotateCss, int toolbarInset) {
        return build(lang, code, rotateCss, toolbarInset, "#FFFFFF", false);
    }

    /**
     * 页面底色（{@code #RRGGBB}）。字体色一律固定、不随背景反色——
     * 用户明确要求「背景变颜色，但是字体颜色不变」。深色模式走带 dark 的重载。
     */
    static String build(String lang, String code, String rotateCss, int toolbarInset,
            String bgColor) {
        return build(lang, code, rotateCss, toolbarInset, bgColor, false);
    }

    /**
     * 页面底色（{@code #RRGGBB}）与明暗。浅色字色固定不随背景反色——
     * 用户明确要求「背景变颜色，但是字体颜色不变」；深色模式（{@code dark=true}）改为
     * 亮色正文与语法高亮，否则深底上的深色字看不清。
     */
    static String build(String lang, String code, String rotateCss, int toolbarInset,
            String bgColor, boolean dark) {
        String bg = bgColor == null ? "#FFFFFF" : bgColor;
        String safe = code == null ? "" : code;
        boolean truncated = safe.length() > MAX_DISPLAY_CHARS;
        String shown = truncated ? safe.substring(0, MAX_DISPLAY_CHARS) : safe;
        boolean highlight = lang != null && lang.length() > 0 && shown.length() <= MAX_HIGHLIGHT_CHARS;
        String body = highlight ? CodeHighlighter.highlight(shown, lang) : Html.esc(shown);
        // 纯文本（日志、md）折行；代码保持原样横向滚动，否则缩进全乱
        boolean wrap = lang == null || lang.length() == 0;
        String fg = dark ? "#E6EDF3" : "#24292E";
        String kw = dark ? "#FF7B72" : "#d73a49";
        String str = dark ? "#A5D6FF" : "#032f62";
        String cmt = dark ? "#9BA3AE" : "#6a737d";
        String num = dark ? "#79C0FF" : "#005cc5";
        String type = dark ? "#D2A8FF" : "#6f42c1";
        String bannerBg = dark ? "#3A3222" : "#fff8e1";
        String bannerBorder = dark ? "#5C4B26" : "#ffe082";
        String bannerFg = dark ? "#E8C98A" : "#8d6e63";

        StringBuilder sb = new StringBuilder(body.length() + 1024);
        sb.append("<!DOCTYPE html><html><head>")
          .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0,user-scalable=yes\">")
          .append("<style>")
          .append("*{margin:0;padding:0;}")
          .append("html,body{width:100%;min-height:100%;background:").append(bg).append(";")
          .append("-webkit-transform-origin:0 0;transform-origin:0 0;}")
          .append("body{padding:").append(toolbarInset).append("px 10px 30px 10px;")
          .append("-webkit-box-sizing:border-box;box-sizing:border-box;}")
          .append(".doc-wrap{").append(rotateCss == null ? "" : rotateCss).append("}")
          .append(".banner{background:").append(bannerBg).append(";border:1px solid ").append(bannerBorder)
          .append(";border-radius:6px;padding:6px 8px;font-size:12px;color:").append(bannerFg).append(";line-height:1.45;margin-bottom:8px;}")
          .append("pre{margin:0;font-family:monospace;font-size:13px;line-height:1.45;color:").append(fg).append(";")
          .append(wrap ? "white-space:pre-wrap;word-wrap:break-word;" : "white-space:pre;")
          .append("}")
          .append(".tk-kw{color:").append(kw).append(";font-weight:bold;}")
          .append(".tk-str{color:").append(str).append(";}")
          .append(".tk-cmt{color:").append(cmt).append(";font-style:italic;}")
          .append(".tk-num{color:").append(num).append(";}")
          .append(".tk-type{color:").append(type).append(";}")
          .append(".tk-fn{color:").append(type).append(";}")
          .append(".tk-op{color:").append(kw).append(";}")
          .append("</style>")
          .append("<script>var vZoom=1;function viewerZoom(f){")
          .append("if(f===0){vZoom=1;}else{vZoom=Math.min(5,Math.max(0.1,vZoom*f));}")
          .append("var t='scale('+vZoom+')';")
          .append("document.body.style.webkitTransform=t;document.body.style.transform=t;}")
          .append(ViewerBg.SET_BG_JS)
          .append("</script></head><body><div class=\"doc-wrap\">");
        if (truncated) {
            sb.append(Strings.get(R.string.sourcepage_001))
              .append(MAX_DISPLAY_CHARS / 1024).append(Strings.get(R.string.sourcepage_002))
              .append(safe.length()).append(Strings.get(R.string.sourcepage_003));
        } else if (!highlight && shown.length() > 0 && lang != null && lang.length() > 0) {
            sb.append(Strings.get(R.string.sourcepage_004));
        }
        sb.append("<pre><code>").append(body).append("</code></pre>")
          .append("</div></body></html>");
        return sb.toString();
    }
}
