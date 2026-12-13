package xyz.zip8919.app.aichat;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import ru.noties.jlatexmath.JLatexMathDrawable;

/**
 * 数学公式渲染：{@code $...$} / {@code $$...$$} / {@code \ce{...}} / 裸 {@code \command}
 * 统一转成 jlatexmath 位图，再包成 {@code <img src="data:image/png;base64,…">} 内联进 HTML。
 *
 * <p>从 {@link MessageHtmlRenderer} 抽出（约 700 行）。这里全部是无状态静态方法，
 * 唯一的共享状态是公式位图缓存——同一公式在长对话里会被反复渲染，缓存按字符数
 * 做上限淘汰，避免 base64 图片把堆吃掉。
 *
 * <p>本类不碰 markdown AST，也不碰消息结构；输入输出都是纯字符串，
 * 可以直接用 JVM 桩单测（{@link #ceToLatex} 已按此设计）。
 */
final class MathRenderer {

    private static final String TAG = "MathRenderer";

    // 公式位图缓存：key = formula + 块级/行内标记。按字符数而非条目数限制，
    // 因为单条 base64 HTML 可达数十 KB。
    private static final int LATEX_CACHE_MAX_BYTES = 2 * 1024 * 1024;

    // 标签扫描长度上限：超过这个长度还没遇到 '>' 的 '<' 当普通字符处理，
    // 避免正文里一个未闭合的尖括号把后面整段吃掉。
    private static final int MAX_TAG_LEN = 2048;
    private static final Map<String, String> latexCache =
            Collections.synchronizedMap(new LinkedHashMap<String, String>());

    /**
     * 流式中间帧标记：只渲染、不写 latexCache。
     *
     * <p>流式每 200ms 一帧，正文里增长中的裸命令（{@code \al} → {@code \alpha}）
     * 每帧都是一个新 key；照常写入会把 2MB 上限挤满、把稳定公式整批淘汰，
     * 整页重灌时全部 miss。调用方用 try/finally 复位，线程池复用不会串味。
     */
    private static final ThreadLocal<Boolean> TRANSIENT = new ThreadLocal<Boolean>();

    /**
     * 流式帧专用小缓存。
     *
     * <p>TRANSIENT 期间「不写 latexCache」是为了不让半截公式挤掉稳定缓存，但代价是
     * 同一帧里重复出现的公式、以及相邻两帧之间没变化的公式，全都要重画位图。
     * 一条含 5 个行内公式的回答按 5 tick/s 输出，就是每秒 25 次 jlatexmath 排版 +
     * 25 次 Bitmap 绘制 + 25 次 base64 编码，主线程明显掉帧。
     *
     * <p>这里给中间帧一个独立的小 LRU（16 条 / 256K 字符），它不参与 latexCache 的
     * 2MB 预算，因此既不会挤掉稳定公式，也不会被稳定公式挤掉。清主题时两者一起清。
     */
    private static final int FRAME_CACHE_MAX_ENTRIES = 16;
    private static final int FRAME_CACHE_MAX_CHARS = 256 * 1024;
    private static final Map<String, String> frameCache =
            Collections.synchronizedMap(new LinkedHashMap<String, String>());

    /** 进入流式帧；返回进入前的状态，供 {@link #endTransient(boolean)} 还原。 */
    static boolean beginTransient() {
        boolean prev = Boolean.TRUE.equals(TRANSIENT.get());
        TRANSIENT.set(Boolean.TRUE);
        return prev;
    }

    static void endTransient(boolean prev) {
        if (prev) TRANSIENT.set(Boolean.TRUE);
        else TRANSIENT.remove();
    }

    private MathRenderer() {
    }

    /** 当前缓存的公式条数，仅用于日志。 */
    static int cacheSize() {
        return latexCache.size();
    }

    /**
     * 清空公式位图缓存。
     *
     * <p>key 里已经带了字色和降级底色，理论上不会串色；这里仍提供显式清空：
     * 一是切主题后旧图占着 2 MB 上限纯属浪费，二是万一将来 key 维度变少，
     * 忘记清就等于「公式颜色不跟随」。宁可多清一次。
     */
    static void clearCache() {
        synchronized (latexCache) {
            latexCache.clear();
        }
        synchronized (frameCache) {
            frameCache.clear();
        }
    }

    /** 往流式帧缓存里放一条（超限按插入顺序淘汰最旧的）。 */
    private static void putFrame(String key, String imgTag) {
        synchronized (frameCache) {
            frameCache.put(key, imgTag);
            int total = 0;
            for (String v : frameCache.values()) total += v.length();
            java.util.Iterator<Map.Entry<String, String>> it = frameCache.entrySet().iterator();
            while ((frameCache.size() > FRAME_CACHE_MAX_ENTRIES || total > FRAME_CACHE_MAX_CHARS)
                    && it.hasNext()) {
                Map.Entry<String, String> e = it.next();
                total -= e.getValue().length();
                it.remove();
            }
        }
    }
    /**
     * 行内公式占位符：解析后原位回填成 {@code <img class="math-inline">}。
     *
     * <p>块级与行内都用占位符，是因为已经生成的 HTML 不能再回到文本流里：
     * 公式图带 {@code alt="原始公式"}，后续 {@link #renderBareLatexCommands}、
     * {@code preProcessExtensions}、{@code HtmlSanitizer} 都按纯文本改写，
     * 会把 alt 里的 {@code \frac} 再渲染一张图、把属性引号提前闭合，标签当场被撕碎
     * （现象是公式位置只剩「图 + 半句源码 + ">」）。占位符里的内容全是字母数字，
     * 上述规则怎么扫都碰不到。
     */
    private static String inlinePlaceholder(int index) {
        return "@@MATH" + index + "@@";
    }

    /**
     * 块级公式占位符。独占一行：{@code $$…$$} / {@code \[…\]} / 包住 {@code \ce} 的块级写法都用它。
     *
     * <p>前缀 {@code MATHBLOCK} 与行内的 {@code MATH} 不互为前缀：两套占位符共用
     * 一个列表，回填时按前缀区分，块级还要额外处理外层段落。
     */
    private static String blockPlaceholder(int index) {
        return "@@MATHBLOCK" + index + "@@";
    }

    // Extract \ce{...} → convert to LaTeX → render with jlatexmath → @@MATHn@@ image.
    static String extractAndRenderCe(String text, float density, List<String> mathTags) {
        StringBuilder out = new StringBuilder();
        // 反引号计数随 out 增量维护：旧实现每处 \ce{ 都从 0 重扫 out 全长，
        // k 处就是 O(k·n) ≈ O(n²)。这里每个字符只计一次，整体 O(n)。
        int backticks = 0;
        int i = 0;
        while (i < text.length()) {
            if (text.charAt(i) == '\\' && i + 3 < text.length()
                    && text.charAt(i + 1) == 'c' && text.charAt(i + 2) == 'e'
                    && text.charAt(i + 3) == '{'
                    && !insideBacktickSpan(backticks)) {
                i += 4;
                int depth = 1, cs = i;
                while (i < text.length() && depth > 0) {
                    if (text.charAt(i) == '{') depth++;
                    else if (text.charAt(i) == '}') depth--;
                    i++;
                }
                if (depth > 0) {
                    // 未找到配对 } (流式分片/截断)：原样输出剩余文本，避免 substring 越界
                    out.append(text, cs - 4, text.length());
                    backticks += countBackticks(text, cs - 4, text.length());
                    break;
                }
                int ce = i;
                String formula = text.substring(cs, ce - 1);

                int pfx = stripMathWrapOut(text, ce, out);
                // stripMathWrapOut 只回退尾部空白与 $ / \[ / \]，不会删掉反引号，
                // 所以 backticks 无需回退；今后若让它删别的字符，必须同步这里。

                // Convert \ce content to proper LaTeX and render as image
                String latex = ceToLatex(formula);
                boolean isBlock = (pfx == 2); // $$ → block, $ or bare → inline
                String imgHtml = renderLatexImg(latex, isBlock, density);
                mathTags.add(imgHtml);
                if (isBlock) {
                    out.append('\n').append(blockPlaceholder(mathTags.size() - 1)).append('\n');
                } else {
                    out.append(inlinePlaceholder(mathTags.size() - 1));
                }

                if (pfx > 0) i = skipMathSuffix(text, i, pfx);
            } else {
                char c = text.charAt(i);
                out.append(c);
                if (c == '`') backticks++;
                i++;
            }
        }
        return out.toString();
    }
    /**
     * {@code \ce{…}} 内容 → jlatexmath 能画的 LaTeX。
     *
     * <ul>
     *   <li>下标：{@code H2O} → {@code H_{2}O}，{@code C6H12O6} → {@code C_{6}H_{12}O_{6}}；</li>
     *   <li>上标：{@code Ca^2+} → {@code Ca^{2+}}；同位素 {@code ^{227}_{90}Th} 原样透传；</li>
     *   <li>箭头：{@code ->} / {@code <-} 不带条件走 {@code \longrightarrow} / {@code \longleftarrow}；</li>
     *   <li>带条件：{@code ->[上]} → {@code \xrightarrow{上}}，{@code ->[上][下]} →
     *       {@code \xrightarrow[下]{上}}；</li>
     *   <li>可逆：{@code <=>} → {@code \rightleftharpoons}，条件叠在箭头上下，见 {@link #appendCeArrow}；</li>
     *   <li>汉字、空格：见 {@link #appendPlainText}；{@code \Delta} 这类裸命令原样透传。</li>
     * </ul>
     *
     * <p><b>不要用 jlatexmath 里没有的宏</b>：{@code \xrightleftharpoons}、{@code \sffamily} 之类都会抛
     * ParseException，整条公式退化成源码文本。这个库里没有可扩展的可逆箭头，条件只能叠在普通可逆箭头上。
     *
     * <p><b>不要用衬线字体</b>：{@code \text}、{@code \mathrm} 在 jlatexmath-android 里映射到默认文本字体，
     * 4.4 设备上多半没有衬线字，汉字会画成空白或乱码。正文整体切 {@code \mathsf}、汉字再切一次
     * {@code \sf}，两边用的是同一套无衬线字体。
     */
    static String ceToLatex(String formula) {
        StringBuilder out = new StringBuilder(formula.length() * 2);
        int i = 0, len = formula.length();
        boolean justHadLetter = false;

        // 正文整体切无衬线，收尾补右花括号
        out.append("\\mathsf{");
        int textRun = -1;

        while (i < len) {
            char c = formula.charAt(i);

            // 空白与汉字紧挨在一起时并成一段文本：拆开就是「浓 硫酸」这种断词
            boolean plainChar = isCjkChar(c) || Character.isWhitespace(c);
            if (textRun < 0 && plainChar) textRun = i;
            if (textRun >= 0 && !plainChar) {
                appendPlainText(out, formula.substring(textRun, i));
                textRun = -1;
            }

            // Pass through LaTeX commands like \Delta, \text{...}, etc.
            if (c == '\\' && i + 1 < len && Character.isLetter(formula.charAt(i + 1))) {
                int start = i;
                i++;
                while (i < len && Character.isLetter(formula.charAt(i))) i++;
                String cmd = formula.substring(start, i);
                // Handle \text{...} and other commands with braces
                if (i < len && formula.charAt(i) == '{') {
                    i++;
                    int bd = 1, bs = i;
                    while (i < len && bd > 0) {
                        if (formula.charAt(i) == '{') bd++;
                        else if (formula.charAt(i) == '}') bd--;
                        i++;
                    }
                    // 未闭合时 i 停在 len，i-1 可能小于 bs（`\text{` 正好在串尾），
                    // substring 起止颠倒会抛 StringIndexOutOfBounds。截断到 bs 更安全
                    // —— 模型输出的半截公式不应该让渲染线程崩掉进程。
                    String arg = formula.substring(bs, Math.max(bs, i - 1));
                    if (cmd.equals("\\text")) {
                        // 文字模式下 \mathsf 不生效，汉字要显式切到无衬线
                        out.append("\\text{\\sf ").append(arg).append("}");
                    } else {
                        out.append(cmd).append("{").append(arg).append("}");
                    }
                } else {
                    out.append(cmd);
                }
                justHadLetter = false;
                continue;
            }

            // Arrow with optional conditions: ->[above][below]
            boolean isArrow = false;
            boolean isBidirectional = false;
            String arrowCmd = null;
            int arrowLen = 0;

            if (c == '-' && i + 1 < len && formula.charAt(i + 1) == '>') {
                // ->
                arrowLen = 2;
                int j = i + 2;
                if (j < len && formula.charAt(j) == '[') arrowCmd = "\\xrightarrow";
                else arrowCmd = "\\longrightarrow";
                isArrow = true;
            } else if (c == '<' && i + 1 < len && formula.charAt(i + 1) == '-') {
                // <-
                arrowLen = 2;
                int j = i + 2;
                if (j < len && formula.charAt(j) == '[') arrowCmd = "\\xleftarrow";
                else arrowCmd = "\\longleftarrow";
                isArrow = true;
            } else if (c == '<' && i + 2 < len
                    && formula.charAt(i + 1) == '=' && formula.charAt(i + 2) == '>') {
                // <=> 可逆箭头：不用 \rightleftharpoons，见 SAFE_REVERSIBLE
                arrowLen = 3;
                arrowCmd = SAFE_REVERSIBLE;
                isArrow = true;
                isBidirectional = true;
            } else if (unicodeArrowCmd(c) != null) {
                // 模型直接打出来的 Unicode 箭头（⇌、→ 这类）。字体里没有这些码位，
                // 原样交给 jlatexmath 就是一片空白，见 unicodeArrowCmd 的注释。
                boolean reversible = isReversibleArrow(c);
                arrowLen = 1;
                isArrow = true;
                isBidirectional = reversible;
                // 单步箭头后面紧跟 [条件] 时用 xrightarrow / xleftarrow，与 -> 同一套写法；
                // 可逆箭头没有原生条件版本，条件仍叠在上下（见 appendCeArrow）。
                boolean hasCond = i + 1 < len && formula.charAt(i + 1) == '[';
                if (hasCond && !reversible) {
                    arrowCmd = (c == '\u2190' || c == '\u27F5')
                            ? "\\xleftarrow" : "\\xrightarrow";
                } else {
                    arrowCmd = unicodeArrowCmd(c);
                }
            }

            if (isArrow) {
                i += arrowLen;
                String above = null, below = null;
                if (i < len && formula.charAt(i) == '[') {
                    int end = bracketEnd(formula, i);
                    above = extractBracketArg(formula, i);
                    i = end;
                    // 空方括号 <>[] 当作没写条件
                    above = above.length() > 0 ? ceToLatex(above) : null;
                }
                if (i < len && formula.charAt(i) == '[') {
                    int end = bracketEnd(formula, i);
                    below = extractBracketArg(formula, i);
                    i = end;
                    below = below.length() > 0 ? ceToLatex(below) : null;
                }
                appendCeArrow(out, arrowCmd, above, below, isBidirectional);
                justHadLetter = false;
                continue;
            }

            // Superscript ^
            if (c == '^') {
                i++;
                out.append("^{");
                while (i < len && (Character.isDigit(formula.charAt(i))
                        || formula.charAt(i) == '+' || formula.charAt(i) == '-')) {
                    out.append(formula.charAt(i));
                    i++;
                }
                out.append("}");
                justHadLetter = false;
                continue;
            }

            // Subscript with _ (already LaTeX-compatible, just pass through)
            if (c == '_') {
                i++;
                out.append("_{");
                if (i < len && formula.charAt(i) == '{') {
                    i++;
                    int bd = 1;
                    while (i < len && bd > 0) {
                        if (formula.charAt(i) == '{') bd++;
                        else if (formula.charAt(i) == '}') bd--;
                        if (bd > 0) out.append(formula.charAt(i));
                        i++;
                    }
                } else {
                    while (i < len && Character.isDigit(formula.charAt(i))) {
                        out.append(formula.charAt(i));
                        i++;
                    }
                }
                out.append("}");
                justHadLetter = false;
                continue;
            }

            // Digit after element letter → subscript
            if (Character.isDigit(c) && justHadLetter) {
                out.append("_{");
                while (i < len && Character.isDigit(formula.charAt(i))) {
                    out.append(formula.charAt(i));
                    i++;
                }
                out.append("}");
                justHadLetter = false;
                continue;
            }

            if (Character.isLetter(c)) {
                // 汉字交给上面的文本段统一输出（textRun 已记下起点）
                if (textRun < 0) {
                    out.append(c);
                    justHadLetter = true;
                }
                i++;
            } else {
                if (textRun < 0) out.append(c);
                justHadLetter = false;
                i++;
            }
        }
        if (textRun >= 0) appendPlainText(out, formula.substring(textRun));
        out.append('}');
        return out.toString();
    }

    /**
     * 一步反应里的箭头。
     *
     * <p>{@code <=>} 的条件用 上面压、下面垫的写法叠上去：库里没有能挂条件的可逆箭头。
     * 叠出来的宽度只跟箭头本身一样，公式整体短一截；换成 {@code \xrightarrow} 拼两行虽然更长，
     * 但上下两条线在窄屏上更挤，一侧没条件时还会画成「长箭头挂着偏在一边的条件」。
     * 宁可短一点，也不能把条件丢了——丢条件等于改写反应。
     *
     * <p>{@code ->} / {@code <-} 带条件时用 {@code \xrightarrow[下]{上}}，库里原生支持。
     */
    /**
     * 可逆箭头的安全写法。
     *
     * <p>库的符号表把 {@code \rightleftharpoons} 映射到 msam10 的 173 号槽位，而这个码位
     * 在 Unicode 里是 U+00AD（软连字符，格式类字符）。Android 的绘制路径是
     * {@code Canvas.drawChars}，字体栈会把格式字符当零宽不可见处理——公式其它部分都在，
     * 只有可逆符号空着。桌面 AWT 不做这层过滤，所以同一串在桌面上正常，
     * 这也是为什么单元渲染看不出问题。
     *
     * <p>改用「上箭头向右 + 下箭头向左」叠加：形态与可逆符号一致，两枚箭头来自
     * cmsy10（码位 33 / 195），不会被当成格式字符跳过。
     */
    private static final String SAFE_REVERSIBLE = "\\overset{\\rightarrow}{\\leftarrow}";

    /**
     * Unicode 箭头 → jlatexmath 认得的命令；不是箭头返回 null。
     *
     * <p><b>为什么必须换</b>：模型写化学式时经常直接打出 {@code ⇌}，而不是
     * {@code \rightleftharpoons}。jlatexmath 的字体只覆盖 ASCII 与符号表里的码位，
     * {@code cmr10} / {@code msam10} 的 cmap 里都没有 U+21CC 这些码位——解析不报错，
     * 绘制时该处空白。用户看到的就是「其它都在，只有可逆符号没显示」，
     * 与 {@code \xrightleftharpoons} 那种整条退化是两种现象。
     */
    private static String unicodeArrowCmd(char c) {
        switch (c) {
            case '\u21CC': return "\\rightleftharpoons";
            case '\u21CB': return "\\leftrightharpoons";
            case '\u21C4': return "\\rightleftarrows";
            case '\u21C6': return "\\leftrightarrows";
            case '\u2192': return "\\rightarrow";
            case '\u2190': return "\\leftarrow";
            case '\u27F6': return "\\longrightarrow";
            case '\u27F5': return "\\longleftarrow";
            case '\u27F9': return "\\Rightarrow";
            case '\u27FA': return "\\Leftrightarrow";
            default: return null;
        }
    }

    /** 可逆 / 双向箭头：条件叠在箭头上下（上面 overset、下面 underset）。 */
    private static boolean isReversibleArrow(char c) {
        return c == '\u21CC' || c == '\u21CB' || c == '\u21C4' || c == '\u21C6';
    }

    private static void appendCeArrow(StringBuilder out, String arrowCmd,
                                      String above, String below, boolean bidirectional) {
        if (bidirectional) {
            String arrow = below != null
                    ? "\\underset{" + below + "}{" + arrowCmd + "}" : arrowCmd;
            out.append(above != null ? "\\overset{" + above + "}{" + arrow + "}" : arrow);
            return;
        }
        if (above != null && below != null) {
            out.append(arrowCmd).append('[').append(below).append("]{").append(above).append('}');
        } else if (above != null) {
            out.append(arrowCmd).append('{').append(above).append('}');
        } else {
            out.append(arrowCmd);
        }
    }

    /**
     * 正文里的汉字与空白 → {@code \text{\sf 浓硫酸}}；空白写 {@code \ }。
     *
     * <p>汉字不能直接进数学模式：jlatexmath 会拿 TeX 字体挨个找字形，找不到就是空白或乱码框。
     * {@code \text{…}} 走文本字体，但默认是衬线，4.4 词典笔上一般没有，所以在里面切 {@code \sf}。
     *
     * <p>空白折成 {@code \ }：{@code "[浓硫酸, \Delta]"} 里的空格不这么写会被 TeX 吞掉。
     * 但 {@code \text{\ }} 在库里解析不了，所以段首的空白写在文本模式外，后面有汉字再重新开一段。
     */
    private static void appendPlainText(StringBuilder out, String run) {
        boolean open = false;
        for (int k = 0; k < run.length(); k++) {
            char ch = run.charAt(k);
            if (Character.isWhitespace(ch)) {
                if (open) out.append('}');
                out.append("\\ ");
                open = false;
            } else {
                if (!open) out.append("\\text{\\sf ");
                out.append(ch);
                open = true;
            }
        }
        if (open) out.append('}');
    }

    /**
     * 是否按汉字处理：CJK 统一表意文字、扩展 A、兼容表意文字，以及全角标点（，、。）等。
     *
     * <p>{@code isLetter} 对汉字也返回 true，不排除的话汉字会进数学模式按字母逐个排，
     * 相邻汉字之间还会插数学间距。
     */
    private static boolean isCjkChar(char c) {
        return (c >= '\u4E00' && c <= '\u9FFF')
                || (c >= '\u3400' && c <= '\u4DBF')
                || (c >= '\uF900' && c <= '\uFAFF')
                || (c >= '\u3000' && c <= '\u303F')
                || (c >= '\uFF00' && c <= '\uFFEF');
    }
    // Extract content inside [brackets], handling nested brackets
    private static String extractBracketArg(String s, int start) {
        int end = bracketEnd(s, start);
        int from = Math.min(start + 1, s.length());
        // 只有真的遇到配对的 ']' 才把末位剥掉；未闭合（end==len）时整段都是内容。
        int to = end > start && s.charAt(end - 1) == ']' ? end - 1 : end;
        if (to < from) to = from;
        return s.substring(from, to);
    }

    /**
     * 返回与 {@code start} 处 '[' 配对的 ']' 之后的位置；没有配对时返回字符串长度。
     *
     * <p>调用方原来用 {@code i += arg.length() + 2} 推进下标，一旦方括号未闭合，
     * arg 被截短、i 会落在串中间甚至越界，后续 charAt 直接抛异常。
     */
    private static int bracketEnd(String s, int start) {
        int depth = 0;
        for (int i = start; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '[') depth++;
            else if (c == ']') {
                depth--;
                if (depth <= 0) return i + 1;
            }
        }
        return s.length();
    }
    /**
     * 返回 {@code start} 处 '<' 所在标签结束后的位置（含 '>'）；不是完整标签时返回 -1。
     *
     * <p>引号内的 '>' 不算结束（{@code alt="a > b"}），否则标签下半截会被当成正文。
     * 超过 {@link #MAX_TAG_LEN} 字符仍未闭合就判定为「不是标签」：公式图是占位符、
     * 不含超长标签，正文里一个孤零零的 '<' 不该让整段文字被吞掉。
     */
    private static int findTagEnd(String text, int start) {
        char quote = 0;
        int limit = Math.min(text.length(), start + MAX_TAG_LEN);
        for (int k = start + 1; k < limit; k++) {
            char c = text.charAt(k);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '>') {
                return k + 1;
            } else if (c == '<') {
                return -1;
            }
        }
        return -1;
    }

    // Detect and render bare \command or \command{args} that aren't inside $...$ or backticks
    static String renderBareLatexCommands(String text, float density, List<String> mathTags) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        boolean inBacktick = false;
        while (i < text.length()) {
            if (text.charAt(i) == '`') {
                inBacktick = !inBacktick;
                out.append('`');
                i++;
                continue;
            }
            // HTML 标签整段原样跳过。模型自己写的 <img alt="\alpha">、<span title="\beta">
            // 里的源码不是正文，照正常规则扫会把属性值里的 \alpha 渲染成一张图插进引号里，
            // 引号提前闭合、属性后半截变成可见文本。公式产物已改走占位符，这里守的是
            // 模型与用户手写的标签。
            if (!inBacktick && text.charAt(i) == '<' && i + 1 < text.length()
                    && (Character.isLetter(text.charAt(i + 1)) || text.charAt(i + 1) == '/')) {
                int end = findTagEnd(text, i);
                if (end > i) {
                    out.append(text, i, end);
                    i = end;
                    continue;
                }
            }
            if (!inBacktick && text.charAt(i) == '\\' && i + 1 < text.length()
                    && Character.isLetter(text.charAt(i + 1))) {
                int start = i;
                i++;
                while (i < text.length() && Character.isLetter(text.charAt(i))) i++;
                if (i - start < 3) { out.append(text, start, i); continue; }
                while (i < text.length() && text.charAt(i) == '{') {
                    int depth = 1; i++;
                    while (i < text.length() && depth > 0) {
                        if (text.charAt(i) == '{') depth++;
                        else if (text.charAt(i) == '}') depth--;
                        i++;
                    }
                }
                String html = renderLatexImg(text.substring(start, i), false, density);
                mathTags.add(html);
                out.append(inlinePlaceholder(mathTags.size() - 1));
            } else {
                out.append(text.charAt(i));
                i++;
            }
        }
        return out.toString();
    }
    static String extractAndRenderLatex(String text, float density, List<String> mathTags) {
        StringBuilder out = new StringBuilder();
        int i = 0;
        boolean inBacktick = false;
        while (i < text.length()) {
            // Track inline code spans — don't extract math inside backticks
            if (text.charAt(i) == '`') {
                inBacktick = !inBacktick;
                out.append('`');
                i++;
                continue;
            }
            if (!inBacktick && text.startsWith("$$", i)) {
                int end = text.indexOf("$$", i + 2);
                if (end > i) {
                    String html = renderLatexImg(text.substring(i + 2, end).trim(), true, density);
                    mathTags.add(html);
                    out.append('\n').append(blockPlaceholder(mathTags.size() - 1)).append('\n');
                    i = end + 2; continue;
                }
            }
            if (!inBacktick && text.startsWith("\\[", i)) {
                int end = text.indexOf("\\]", i + 2);
                if (end > i) {
                    String html = renderLatexImg(text.substring(i + 2, end).trim(), true, density);
                    mathTags.add(html);
                    out.append('\n').append(blockPlaceholder(mathTags.size() - 1)).append('\n');
                    i = end + 2; continue;
                }
            }
            if (!inBacktick && text.charAt(i) == '$' && i + 1 < text.length()
                    && text.charAt(i + 1) != '$'
                    && !isWhitespaceChar(text.charAt(i + 1))
                    && (i == 0 || text.charAt(i - 1) != '$')) {
                // Closing delimiter must sit on the same line, and the span must
                // not begin/end with whitespace — otherwise a stray "$" would
                // swallow unrelated text up to the next unrelated "$".
                int end = i + 1;
                while (end < text.length() && text.charAt(end) != '$'
                        && text.charAt(end) != '\n') end++;
                if (end < text.length() && text.charAt(end) == '$' && end > i + 1
                        && !isWhitespaceChar(text.charAt(end - 1))) {
                    String html = renderLatexImg(text.substring(i + 1, end), false, density);
                    mathTags.add(html);
                    out.append(inlinePlaceholder(mathTags.size() - 1));
                    i = end + 1; continue;
                }
            }
            if (!inBacktick && text.startsWith("\\(", i)) {
                int end = text.indexOf("\\)", i + 2);
                if (end > i + 2) {
                    String html = renderLatexImg(text.substring(i + 2, end), false, density);
                    mathTags.add(html);
                    out.append(inlinePlaceholder(mathTags.size() - 1));
                    i = end + 2; continue;
                }
            }
            out.append(text.charAt(i));
            i++;
        }
        return out.toString();
    }
    /**
     * 裸 LaTeX 预规范化：只修 jlatexmath 一定抛异常或一定画不出的写法。
     *
     * <p>为什么必须在这里做：{@code \ce{…}} 有 {@link #ceToLatex} 兜底，但
     * {@code $…$} / {@code \[…\]} 分支把模型原文直接交给 jlatexmath。模型常写
     * amsmath 的 {@code \xrightleftharpoons}（库里没有，ParseException 后整条公式
     * 退化成源码块）和 {@code \mathrm{…浓硫酸…}}（数学字体无汉字字形，4.4 上画空白）。
     *
     * <p><b>支持边界</b>：只认 {@code {...}} / {@code [...]} 形式的参数；花括号按深度
     * 配对，{@code \{} / {@code \}} 当转义符号不参与配对；不处理 {@code \verb}、
     * {@code \begin{verbatim}} 这类改变 catcode 的写法；{@code \xrightarrow abc}
     * 这种单 token 参数不识别。任何结构不完整（缺右括号、结尾孤立反斜杠）都返回原串，
     * 宁可整条退化也不返回半条公式。
     *
     * <p><b>幂等</b>：输出里不再含不支持的宏，汉字一定落在 {@code \text{\sf …}} 内，
     * 二次调用结果不变，所以缓存 key 可以直接用规范化后的串。
     *
     * <p>不支持 {@code \xRightarrow} 之类时不要瞎猜：下面清单是对 0.2.0 实际解析出来的。
     */
    static String normalizeBareLatex(String formula) {
        if (formula == null || formula.length() == 0) return formula;
        try {
            int[] pos = new int[] {0};
            String normalized = parseMathSegment(formula, pos, '\0');
            if (normalized == null || pos[0] != formula.length()) return formula;
            if (!normalized.equals(formula)) {
                LogUtil.v(TAG, "latex normalize: %s -> %s",
                        LogUtil.preview(formula, 80), LogUtil.preview(normalized, 80));
            }
            return normalized;
        } catch (Throwable t) {
            // 规范化是锦上添花：任何意外都退回原串，让下游按原样渲染或走降级块。
            LogUtil.w(TAG, "latex normalize FAILED, keep original: %s",
                    LogUtil.preview(formula, 80));
            return formula;
        }
    }

    /**
     * 解析一段数学模式内容；{@code close == 0} 表示解析到串尾。
     *
     * <p>返回 null 表示结构不完整，调用方据此整串回退。递归只发生在花括号组和
     * {@code [...]} 参数上，避免把 {@code \text} 里的文字当数学重排。
     */
    private static String parseMathSegment(String s, int[] pos, char close) {
        StringBuilder out = new StringBuilder(s.length() + 16);
        int n = s.length();
        while (pos[0] < n) {
            char c = s.charAt(pos[0]);
            if (close != 0 && c == close) {
                pos[0]++;
                return out.toString();
            }
            if (c == '}') {
                // 顶层遇到未配对的右括号：公式本身已坏，交给上层回退原串
                return null;
            }
            if (c == '{') {
                pos[0]++;
                String inner = parseMathSegment(s, pos, '}');
                if (inner == null) return null;
                out.append('{').append(inner).append('}');
                continue;
            }
            if (c == '\\') {
                int next = pos[0] + 1;
                if (next >= n) return null;
                char n1 = s.charAt(next);
                if (!isAsciiLetter(n1)) {
                    // \{ \} \  \\ 成对透传；\{ 不参与括号配对，这是有意为之的边界
                    out.append(c).append(n1);
                    pos[0] = next + 1;
                    continue;
                }
                int start = pos[0];
                int k = next;
                while (k < n && isAsciiLetter(s.charAt(k))) k++;
                String cmd = s.substring(start, k);
                pos[0] = k;
                String arrow = degradeArrowFor(cmd);
                if (arrow != null) {
                    if (!appendDegradedArrow(s, pos, out, arrow)) return null;
                    continue;
                }
                if (cmd.equals("\\text") || cmd.equals("\\mbox")) {
                    if (!appendTextCommand(s, pos, out, cmd)) return null;
                    continue;
                }
                // 可逆箭头换成不会在 Android 上消失的写法，见 SAFE_REVERSIBLE：
                // 模型直接写 \rightleftharpoons 与 \ce{} 里的 <=> 都走这里
                if (cmd.equals("\\rightleftharpoons")) {
                    out.append(SAFE_REVERSIBLE);
                    continue;
                }
                // 其余命令原样保留；后面的 {...} 由循环递归处理，其中的汉字会被换成
                // \text{\sf …}，于是 \mathrm{CH_3 浓 H_2O} 变成
                // \mathrm{CH_3 \text{\sf 浓} H_2O}，ASCII 仍走数学字体。
                out.append(cmd);
                continue;
            }
            String unicodeArrow = unicodeArrowCmd(c);
            if (unicodeArrow != null) {
                // $…$ / \[…\] 里的 ⇌、→ 同样要换：字体缺码位时它是空白，不报错
                out.append(unicodeArrow);
                pos[0]++;
                continue;
            }
            if (isCjkChar(c)) {
                int end = pos[0];
                while (end < n && (isCjkChar(s.charAt(end))
                        || isWhitespaceChar(s.charAt(end)))) end++;
                // 尾随空白留给主循环（数学模式本来就吞空白），避免 `浓 ` 产生尾部 \ 
                int trimmed = end;
                while (trimmed > pos[0] && isWhitespaceChar(s.charAt(trimmed - 1))) trimmed--;
                appendPlainText(out, s.substring(pos[0], trimmed));
                pos[0] = trimmed;
                continue;
            }
            out.append(c);
            pos[0]++;
        }
        return close == 0 ? out.toString() : null;
    }

    /**
     * 不支持的 amsmath 箭头 → jlatexmath 能画的等价写法；支持的返回 null。
     *
     * <p>实测 0.2.0：{@code \xrightarrow} / {@code \xleftarrow} 原生支持，不动；
     * {@code \xrightleftharpoons}、{@code \xleftrightarrow}、{@code \xlongequal}、
     * {@code \xRightarrow}、{@code \xLeftarrow}、{@code \xLeftrightarrow}、
     * {@code \xmapsto}、{@code \longequal} 都不存在。这里只做同名降级，
     * 不认识的宏原样留给下游（让 ParseException 走 fallback，避免把别的语法改坏）。
     */
    private static String degradeArrowFor(String cmd) {
        if (cmd.equals("\\xrightleftharpoons")) return SAFE_REVERSIBLE;
        if (cmd.equals("\\xleftrightarrow")) return "\\leftrightarrow";
        if (cmd.equals("\\xlongequal")) return "=";
        if (cmd.equals("\\xRightarrow")) return "\\Rightarrow";
        if (cmd.equals("\\xLeftarrow")) return "\\Leftarrow";
        if (cmd.equals("\\xLeftrightarrow")) return "\\Leftrightarrow";
        if (cmd.equals("\\xmapsto")) return "\\mapsto";
        return null;
    }

    /**
     * 解析 {@code [下方]{上方}} 并压成 overset 包 underset 的箭头。
     *
     * <p>顺序与 {@link #appendCeArrow} 一致：先 underset 再 overset，保证只有一侧
     * 有条件时不会画成「箭头挂着一侧偏出去的条件」。空参数（{@code []}、{@code [\ ]}、
     * {@code {}}）当没写条件；缺花括号参数时只保留箭头，不吞后面的字符。
     */
    private static boolean appendDegradedArrow(String s, int[] pos,
                                               StringBuilder out, String arrow) {
        int n = s.length();
        while (pos[0] < n && isWhitespaceChar(s.charAt(pos[0]))) pos[0]++;
        String below = null;
        if (pos[0] < n && s.charAt(pos[0]) == '[') {
            pos[0]++;
            String arg = parseMathSegment(s, pos, ']');
            if (arg == null) return false;
            if (!isBlankLatexArg(arg)) below = arg;
        }
        while (pos[0] < n && isWhitespaceChar(s.charAt(pos[0]))) pos[0]++;
        String above = null;
        if (pos[0] < n && s.charAt(pos[0]) == '{') {
            pos[0]++;
            String arg = parseMathSegment(s, pos, '}');
            if (arg == null) return false;
            if (!isBlankLatexArg(arg)) above = arg;
        }
        String core = arrow;
        if (below != null) core = "\\underset{" + below + "}{" + core + "}";
        if (above != null) core = "\\overset{" + above + "}{" + core + "}";
        out.append(core);
        return true;
    }

    /**
     * {@code \text{…}} / {@code \mbox{…}}：参数含非 ASCII 时切到无衬线文本。
     *
     * <p>4.4 词典笔上 {@code \text} 默认走 java.awt.Font("Serif")，系统没有衬线汉字
     * 回退，汉字直接空白；{@code \sf} 会换成 SansSerif，系统回退里有 DroidSansFallback。
     * 已经是 {@code \text{\sf …}} 的原样返回，保证幂等。
     *
     * <p>参数按原始文本取（不做数学重排），因为 text 模式里 {@code _ ^ &} 都是字面量。
     */
    private static boolean appendTextCommand(String s, int[] pos,
                                             StringBuilder out, String cmd) {
        int n = s.length();
        if (pos[0] >= n || s.charAt(pos[0]) != '{') {
            out.append(cmd);
            return true;
        }
        pos[0]++;
        int contentStart = pos[0];
        int depth = 1;
        while (pos[0] < n) {
            char c = s.charAt(pos[0]);
            if (c == '\\' && pos[0] + 1 < n) {
                // \{ \} 不参与配对；极端写法不支持，这里按成对转义跳过
                pos[0] += 2;
                continue;
            }
            if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    String arg = s.substring(contentStart, pos[0]);
                    pos[0]++;
                    if (hasNonAscii(arg) && !startsWithSfSwitch(arg)) {
                        out.append("\\text{\\sf ").append(arg).append('}');
                    } else {
                        out.append(cmd).append('{').append(arg).append('}');
                    }
                    return true;
                }
            }
            pos[0]++;
        }
        return false;
    }

    /** 参数是否等于没写：空白与常见空白命令都算空。 */
    private static boolean isBlankLatexArg(String arg) {
        // 先删空白命令再 trim：顺序反过来会把 "[\ ]" 先削成 "\"，删不干净
        String t = arg.replace("\\ ", "").replace("\\,", "").replace("\\;", "")
                .replace("\\!", "").replace("\\quad", "").replace("\\qquad", "");
        return t.trim().length() == 0;
    }

    /** 是否已有 {@code \sf} 字体开关（避免二次调用变成 {@code \sf \sf}）。 */
    private static boolean startsWithSfSwitch(String arg) {
        int i = 0;
        while (i < arg.length() && isWhitespaceChar(arg.charAt(i))) i++;
        if (!arg.startsWith("\\sf", i)) return false;
        int after = i + 3;
        // \sffamily 是另一个（本库不支持的）宏，不能当成已切换
        return after >= arg.length() || !isAsciiLetter(arg.charAt(after));
    }

    private static boolean hasNonAscii(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) > 0x7F) return true;
        }
        return false;
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static String renderLatexImg(String formula, boolean block, float density) {
        // 公式字色跟随主题：早期固定白底黑字，深色模式下就是一块刺眼的白色方块。
        // 现在背景透明、字色取 ac_text。key 必须带上字色 —— 否则浅色下渲染的缓存
        // 会在切深色后被复用，公式永远不换色。
        int fgColor = 0xFF000000;
        // 渲染失败时的降级块：原来写死 #f6f8fa 浅底 + #555 灰字，深色模式下就是
        // 一块浅色方块。大公式在低内存机上渲染失败率不低，用户看到的
        // 「公式是浅色样式、重启后又好了」大多走的是这条降级分支。
        int fallbackBg = 0xFFF6F8FA;
        int fallbackFg = 0xFF555555;
        try {
            AppearanceManager am = AppearanceManager.getInstance();
            if (am != null && !am.isAppearanceDefault()) {
                boolean dark = am.isDark();
                fgColor = am.getEffectiveColor(ThemeTokens.AC_TEXT, dark);
                fallbackBg = am.getEffectiveColor(ThemeTokens.AC_SURFACE, dark);
                fallbackFg = am.getEffectiveColor(ThemeTokens.AC_TEXT_SECONDARY, dark);
            }
        } catch (Throwable ignored) {
        }
        // 缓存 key 用规范化后的串：\xrightleftharpoons 与手写 \overset{…}{\rightleftharpoons}
        // 是同一张图，不规范化就会各存一份；而规范化幂等，不会出现 key 抖动。
        // alt / 降级块仍用原始串，用户看到的应是模型实际写的那条。
        String normalized = normalizeBareLatex(formula);
        String key = normalized + (block ? "b" : "i") + ":" + Integer.toHexString(fgColor)
                + ":" + Integer.toHexString(fallbackBg) + ":" + Integer.toHexString(fallbackFg);
        boolean transientFrame = Boolean.TRUE.equals(TRANSIENT.get());
        String cached = transientFrame ? frameCache.get(key) : null;
        if (cached == null) cached = latexCache.get(key);
        if (cached != null) {
            LogUtil.v(TAG, "latex CACHE hit: block=%s %s", block, LogUtil.preview(formula, 80));
            return cached;
        }
        LogUtil.v(TAG, "latex render: block=%s %s", block, LogUtil.preview(formula, 80));

        String imgTag = null;
        float scale = Math.max(density, 2.5f);
        float textSize = (block ? 24f : 18f) * scale;

        try {
            JLatexMathDrawable d = JLatexMathDrawable.builder(normalized)
                    .textSize(textSize).background(0x00000000).color(fgColor).build();
            int w = d.getIntrinsicWidth();
            int h = d.getIntrinsicHeight();

            if (w > 0 && h > 0) {
                int maxW = (int)(400 * density);
                if (w > maxW) { float s = (float) maxW / w;
                    d = JLatexMathDrawable.builder(normalized).textSize(textSize * s)
                            .background(0x00000000).color(fgColor).build();
                    w = maxW; h = (int)(h * s);
                }

                d.setBounds(0, 0, w, h);
                Bitmap bmp = null;
                String b64 = null;
                try {
                    bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    Canvas c = new Canvas(bmp);
                    // 不再 drawColor(WHITE)：画布本身是透明的，铺白就是深色模式的病根
                    d.draw(c);

                    // Render to base64 data URI — no file:// access needed
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    bmp.compress(Bitmap.CompressFormat.PNG, 90, baos);
                    b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                } finally {
                    // compress/encode 抛异常时也要还掉这块 ARGB_8888 的 native 内存
                    if (bmp != null) bmp.recycle();
                }

                String alt = Html.escAttr(formula);
                // 一律用 <img> 输出，不再套 <svg><image>。
                //
                // 为什么改：API 19 的 WebView 是 Chromium 30，内联 <svg> 里的
                // <image xlink:href="data:..."> 不保证出图——页面里公式位置只剩一个
                // 空 svg（用户看到的「公式变成 svg 标签、不渲染」）。而流式增量绘制
                // 会把标签逐个 insertAdjacentHTML 进 DOM，SVG 元素走的是外来内容解析
                // 分支，属性（xlink:href 带上几十 KB 的 base64）还要被重新序列化一次，
                // 这条路径在老 WebView 上更容易出问题。
                //
                // 位图本来就有像素尺寸：块级用 width/height 属性把它缩到显示尺寸
                // （CSS 像素，与 density 无关），行内交给 CSS height:1.6em;width:auto。
                // <img> 是空元素，两种路径（整段 innerHTML、逐标签追加）行为一致。
                if (block) {
                    int dispW = Math.round((float) w / scale);
                    int dispH = Math.round((float) h / scale);
                    if (dispW < 1) dispW = 1;
                    if (dispH < 1) dispH = 1;
                    // 用 display:block 的 <span> 而不是 <div>：这两个元素在 markdown 里
                    // 常与正文挤在同一段（$$…$$ 前后没空行，or 列表项里），<div> 一旦落进
                    // <p> 会被浏览器就地闭合，段落直接断成两截、多出一处段间距。
                    // <span> 走行内元素规则，display:block 照样独占一行居中；
                    // 整段只有公式时由 MarkdownPipeline 回填时换成 <div>。
                    imgTag = "<span class=\"math-block\" style=\"display:block;\">" +
                        "<img src=\"data:image/png;base64," + b64 + "\"" +
                        " width=\"" + dispW + "\" height=\"" + dispH + "\"" +
                        " style=\"max-width:100%;height:auto;\"" +
                        " alt=\"" + alt + "\">" +
                        "</span>";
                } else {
                    imgTag = "<img class=\"math-inline\"" +
                        " src=\"data:image/png;base64," + b64 + "\"" +
                        " width=\"" + Math.max(1, Math.round((float) w / scale)) + "\"" +
                        " height=\"" + Math.max(1, Math.round((float) h / scale)) + "\"" +
                        " style=\"height:1.6em;width:auto;vertical-align:middle;\"" +
                        " alt=\"" + alt + "\">";
                }
            }
        } catch (Exception e) {
            LogUtil.w(TAG, "latex render FAILED for '%s': %s -> fallback", LogUtil.preview(formula, 80), e.getMessage());
        }

        // Clean fallback — monospace code-style, not debug-yellow
        if (imgTag == null) {
            String bgHex = String.format("#%06X", 0xFFFFFF & fallbackBg);
            String fgHex = String.format("#%06X", 0xFFFFFF & fallbackFg);
            if (block) {
                imgTag = "<span class=\"math-block\" style=\"display:block;background:" + bgHex
                    + ";padding:10px;border-radius:4px;\">"
                    + "<code style=\"font-size:14px;color:" + fgHex + ";\">"
                    + Html.esc(formula) + "</code></span>";
            } else {
                imgTag = "<code style=\"font-size:0.9em;background:" + bgHex
                    + ";padding:1px 5px;border-radius:3px;color:" + fgHex + ";\">"
                    + Html.esc(formula) + "</code>";
            }
        }

        if (transientFrame) {
            // 流式中间帧：位图照常返回给当前显示，但不进 latexCache（见 TRANSIENT 注释），
            // 只进独立的小 frameCache，让同一帧内重复公式与相邻帧的稳定公式不必重画。
            LogUtil.v(TAG, "latex transient (frame cache only): %s", LogUtil.preview(formula, 80));
            putFrame(key, imgTag);
            return imgTag;
        }
        synchronized (latexCache) {
            latexCache.put(key, imgTag);
            int totalBytes = 0;
            for (String v : latexCache.values()) totalBytes += v.length();
            int evicted = 0;
            Iterator<Map.Entry<String, String>> it = latexCache.entrySet().iterator();
            while (totalBytes > LATEX_CACHE_MAX_BYTES && it.hasNext()) {
                Map.Entry<String, String> e = it.next();
                it.remove();
                totalBytes -= e.getValue().length();
                evicted++;
            }
            if (evicted > 0) {
                LogUtil.v(TAG, "latex cache EVICT %d oldest (size now %d)",
                        evicted, latexCache.size());
            }
        }
        LogUtil.v(TAG, "latex cached (size=%d): %d chars html", latexCache.size(), imgTag.length());
        return imgTag;
    }
    // Strip leading $$, \[, or $ from output buffer and return prefix length (0/1/2).
    // Only strips if the math wrapper contains only this command and the matching
    // closer immediately follows in text at cmdEnd.
    // Looks backward past whitespace/newlines to find the delimiter,
    // and handles output buffer trimming internally.
    private static int stripMathWrapOut(String text, int cmdEnd, StringBuilder out) {
        int end = out.length();
        // Skip trailing whitespace
        while (end > 0) {
            char c = out.charAt(end - 1);
            if (c == ' ' || c == '\t' || c == '\n' || c == '\r') end--;
            else break;
        }
        // Check for "$$" prefix
        if (end >= 2 && out.charAt(end-2)=='$' && out.charAt(end-1)=='$') {
            int j = cmdEnd;
            while (j < text.length() && (text.charAt(j)==' ' || text.charAt(j)=='\t')) j++;
            if (j+1 < text.length() && text.charAt(j)=='$' && text.charAt(j+1)=='$') {
                out.setLength(end - 2);
                return 2;
            }
        }
        // Check for "\[" prefix (LaTeX display math)
        if (end >= 2 && out.charAt(end-2)=='\\' && out.charAt(end-1)=='[') {
            int j = cmdEnd;
            while (j < text.length() && (text.charAt(j)==' ' || text.charAt(j)=='\t' || text.charAt(j)=='\n')) j++;
            if (j+1 < text.length() && text.charAt(j)=='\\' && text.charAt(j+1)==']') {
                out.setLength(end - 2);
                return 2;
            }
        }
        // Check for single "$" prefix (but not "$$")
        if (end >= 1 && out.charAt(end-1)=='$' && (end < 2 || out.charAt(end-2)!='$')) {
            int j = cmdEnd;
            while (j < text.length() && (text.charAt(j)==' ' || text.charAt(j)=='\t')) j++;
            if (j < text.length() && text.charAt(j)=='$'
                    && (j+1 >= text.length() || text.charAt(j+1)!='$')) {
                out.setLength(end - 1);
                return 1;
            }
        }
        return 0;
    }
    // Skip closing math delimiter in text at position i
    private static int skipMathSuffix(String text, int i, int prefixLen) {
        while (i < text.length() && (text.charAt(i)==' ' || text.charAt(i)=='\t' || text.charAt(i)=='\n')) i++;
        if (prefixLen == 2 && i+1 < text.length() && text.charAt(i)=='$' && text.charAt(i+1)=='$') i+=2;
        else if (prefixLen == 2 && i+1 < text.length() && text.charAt(i)=='\\' && text.charAt(i+1)==']') i+=2;
        else if (prefixLen == 1 && i < text.length() && text.charAt(i)=='$') i++;
        return i;
    }
    // 当前位置是否落在反引号代码段内（此前反引号个数为奇数）。
    // 旧实现每次从 0 重扫 out 全长，O(n²)；改由调用方增量维护计数，整体 O(n)。
    private static boolean insideBacktickSpan(int backticks) {
        return (backticks & 1) == 1;
    }

    /** 统计 [start,end) 内的反引号个数，供增量维护 insideBacktickSpan 状态。 */
    private static int countBackticks(CharSequence s, int start, int end) {
        int n = 0;
        for (int k = start; k < end; k++) if (s.charAt(k) == '`') n++;
        return n;
    }
    private static boolean isWhitespaceChar(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r' || c == '\f';
    }
}
