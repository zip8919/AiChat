package xyz.zip8919.app.aichat;

/**
 * 「查看文件」里的 Markdown 预览页。
 *
 * <p>为什么单独一层 HTML 壳，而不是直接把 {@link MarkdownPipeline#render} 的结果丢给
 * WebView：commonmark 只产出裸标签，没有任何样式。裸标签在 Chromium 上会挤成
 * 一整段黑字——标题和正文一样大、代码块没有底色、表格没有边框，看起来像是
 * 「渲染失败」。这份壳就是那个缺失的样式表。
 *
 * <p>截断放在渲染<b>之前</b>：{@code MarkdownPipeline} 里有五六个正则（代码保护、
 * 公式、脚注、上下标），十万级字符跑下来在 API 18 上要好几秒，先截再渲染才救得回来。
 */
final class MarkdownPage {

    /** Markdown 渲染比纯文本贵得多，上限相应收紧。 */
    static final int MAX_CHARS = 64 * 1024;

    private MarkdownPage() {
    }

    /**
     * @param bodyHtml   已渲染好的 HTML 片段
     * @param totalChars 原文总字符数（用于截断提示）
     * @param rotateCss  旋转/尺寸补偿 CSS，可空
     * @param toolbarInset 顶部工具栏占位像素
     */
    static String build(String bodyHtml, int totalChars, String rotateCss, int toolbarInset) {
        return build(bodyHtml, totalChars, rotateCss, toolbarInset, "#FFFFFF", false);
    }

    /**
     * 页面底色（{@code #RRGGBB}）。表格单元格背景跟随该色，浅色字体颜色显式固定、
     * 不随背景反色（用户要求「字体颜色不变」），深色模式走 {@code dark} 重载。
     */
    static String build(String bodyHtml, int totalChars, String rotateCss, int toolbarInset,
            String bgColor) {
        return build(bodyHtml, totalChars, rotateCss, toolbarInset, bgColor, false);
    }

    /**
     * @param bgColor 页面背景（{@code #RRGGBB}）。表格单元格背景跟随该色。
     * @param dark    true 时用深色文字配色（正文、标题、表格、代码块、语法高亮换成在
     *                深底上可读的亮色）；浅色仍固定深色字，不随背景反色。
     */
    static String build(String bodyHtml, int totalChars, String rotateCss, int toolbarInset,
            String bgColor, boolean dark) {
        String bg = bgColor == null ? "#FFFFFF" : bgColor;
        String body = bodyHtml == null ? "" : bodyHtml;
        boolean truncated = totalChars > MAX_CHARS;
        String fg = dark ? "#E6EDF3" : "#24292e";
        String muted = dark ? "#9BA3AE" : "#6a737d";
        String line = dark ? "#3D444D" : "#eaecef";
        String tblBorder = dark ? "#484F58" : "#dfe2e5";
        String inlineBg = dark ? "#2D333B" : "#f3f4f6";
        String preBg = dark ? "#1E2228" : "#f6f8fa";
        String quoteBg = dark ? "#24292F" : "#f6f8fa";
        String quoteBar = dark ? "#484F58" : "#dfe2e5";
        String link = dark ? "#58A6FF" : "#0366d6";
        String kw = dark ? "#FF7B72" : "#d73a49";
        String str = dark ? "#A5D6FF" : "#032f62";
        String cmt = dark ? "#9BA3AE" : "#6a737d";
        String num = dark ? "#79C0FF" : "#005cc5";
        String type = dark ? "#D2A8FF" : "#6f42c1";
        String bannerBg = dark ? "#3A3222" : "#fff8e1";
        String bannerBorder = dark ? "#5C4B26" : "#ffe082";
        String bannerFg = dark ? "#E8C98A" : "#8d6e63";

        StringBuilder sb = new StringBuilder(body.length() + 2048);
        sb.append("<!DOCTYPE html><html><head>")
          .append("<meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0,user-scalable=yes\">")
          .append("<style>")
          .append("*{margin:0;padding:0;}")
          .append("html,body{width:100%;min-height:100%;background:").append(bg).append(";")
          .append("-webkit-transform-origin:0 0;transform-origin:0 0;}")
          .append("body{padding:").append(toolbarInset).append("px 12px 32px 12px;")
          .append("font-size:15px;line-height:1.65;color:").append(fg).append(";word-wrap:break-word;")
          .append("-webkit-box-sizing:border-box;box-sizing:border-box;}")
          .append(".doc-wrap{").append(rotateCss == null ? "" : rotateCss).append("}")
          .append("h1,h2,h3,h4,h5,h6{margin:18px 0 10px;font-weight:bold;line-height:1.3;}")
          .append("h1{font-size:22px;border-bottom:1px solid ").append(line).append(";padding-bottom:6px;}")
          .append("h2{font-size:19px;border-bottom:1px solid ").append(line).append(";padding-bottom:5px;}")
          .append("h3{font-size:17px;}h4{font-size:15px;}h5,h6{font-size:14px;color:").append(muted).append(";}")
          .append("p{margin:10px 0;}")
          .append("ul,ol{margin:10px 0 10px 22px;}")
          .append("li{margin:4px 0;}")
          .append("blockquote{margin:10px 0;padding:6px 12px;border-left:4px solid ").append(quoteBar).append(";")
          .append("color:").append(muted).append(";background:").append(quoteBg).append(";}")
          .append("code{font-family:monospace;font-size:13px;background:").append(inlineBg).append(";")
          .append("padding:1px 4px;border-radius:3px;}")
          .append("pre{background:").append(preBg).append(";padding:10px;border-radius:6px;")
          .append("overflow-x:auto;margin:10px 0;}")
          .append("pre code{background:none;padding:0;font-size:12.5px;line-height:1.5;}")
          .append("table{border-collapse:collapse;margin:12px 0;max-width:100%;}")
          // 字体色显式固定：浅色背景切换只改单元格背景，不碰 color；深色用亮色字。
          // th 不再写死 #f6f8fa 灰底，否则切深色背景时表头留一块白斑。
          .append("th,td{border:1px solid ").append(tblBorder).append(";padding:6px 10px;font-size:13px;text-align:left;")
          .append("color:").append(fg).append(";background:transparent;}")
          .append("img{max-width:100%;height:auto;}")
          .append("a{color:").append(link).append(";text-decoration:none;word-break:break-all;}")
          .append("hr{border:0;border-top:1px solid ").append(line).append(";margin:16px 0;}")
          .append(".banner{background:").append(bannerBg).append(";border:1px solid ").append(bannerBorder)
          .append(";border-radius:6px;padding:6px 8px;font-size:12px;color:").append(bannerFg)
          .append(";line-height:1.45;margin-bottom:10px;}")
          .append(".tk-kw{color:").append(kw).append(";font-weight:bold;}")
          .append(".tk-str{color:").append(str).append(";}")
          .append(".tk-cmt{color:").append(cmt).append(";font-style:italic;}")
          .append(".tk-num{color:").append(num).append(";}")
          .append(".tk-type,.tk-fn{color:").append(type).append(";}")
          .append(".tk-op{color:").append(kw).append(";}")
          .append("</style>")
          // 与源码页共用缩放实现：查看器的放大/缩小/复位按钮直接调 viewerZoom
          .append("<script>var vZoom=1;function viewerZoom(f){")
          .append("if(f===0){vZoom=1;}else{vZoom=Math.min(5,Math.max(0.1,vZoom*f));}")
          .append("var t='scale('+vZoom+')';")
          .append("document.body.style.webkitTransform=t;document.body.style.transform=t;}")
          .append(ViewerBg.SET_BG_JS)
          .append("</script></head><body><div class=\"doc-wrap\">");
        if (truncated) {
            sb.append(Strings.get(R.string.markdownpage_001))
              .append(MAX_CHARS / 1024).append(Strings.get(R.string.markdownpage_002))
              .append(totalChars).append(Strings.get(R.string.markdownpage_003));
        }
        sb.append(body)
          .append("</div></body></html>");
        return sb.toString();
    }
}
