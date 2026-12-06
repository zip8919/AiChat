package xyz.zip8919.app.aichat;

import java.util.ArrayList;
import java.util.List;

/**
 * 崩溃日志解析。
 *
 * <p><b>为什么单独拆一个类</b>：解析规则要能离线断言，堆栈文本的格式一旦被
 * 改坏，界面上「崩在哪」就会变成空。拆出来不碰 Android 运行时，可以用 JVM
 * 桩工程直接跑断言（见 AGENTS.md §11.5）。
 *
 * <p><b>格式由 {@link CrashCatcher} 决定</b>，两边必须一起改：
 * <pre>
 * ========== CRASH 2026-12-06 10:23:11 ==========
 * thread : main
 * device : Xiaomi Redmi
 * android: 4.4.2 (API 19)
 * abi    : armeabi-v7a
 * app    : 1.27.3 (1273)
 * trace  :
 * java.lang.NullPointerException: 崩溃信息
 *     at xyz.zip8919.app.aichat.MainActivity.onCreate(MainActivity.java:123)
 * Caused by: java.lang.IllegalStateException: 根因
 *     at ...
 * </pre>
 */
final class CrashKit {

    /** 分段起始标记。与 {@link CrashCatcher} 的写入格式必须一致。 */
    static final String SECTION_MARK = "========== CRASH ";

    private static final String TRACE_KEY = "trace";

    private CrashKit() {
    }

    /**
     * 解析整份崩溃日志。
     *
     * @return 崩溃记录，按时间从新到旧（crash.log 里新分段追加在后面）
     */
    static List<CrashRecord> parse(String text) {
        List<CrashRecord> out = new ArrayList<CrashRecord>();
        if (text == null || text.length() == 0) return out;
        int pos = 0;
        while (true) {
            int start = text.indexOf(SECTION_MARK, pos);
            if (start < 0) break;
            int next = text.indexOf(SECTION_MARK, start + SECTION_MARK.length());
            int end = next < 0 ? text.length() : next;
            CrashRecord rec = parseSection(text.substring(start, end));
            if (rec != null) out.add(rec);
            pos = end;
        }
        // 日志里新分段在后面，界面要最新的在前
        for (int i = 0, n = out.size(); i < n / 2; i++) {
            CrashRecord tmp = out.get(i);
            out.set(i, out.get(n - 1 - i));
            out.set(n - 1 - i, tmp);
        }
        return out;
    }

    /** 解析一个分段。分段不完整时返回带已有信息的记录，不丢内容。 */
    private static CrashRecord parseSection(String section) {
        CrashRecord rec = new CrashRecord();
        int markEnd = section.indexOf(SECTION_MARK) + SECTION_MARK.length();
        String head = section.substring(markEnd);
        // 头部形如 "2026-12-06 10:23:11 =========="
        int sep = head.indexOf("==========");
        rec.time = sep > 0 ? head.substring(0, sep).trim() : head.trim();

        String body = sep > 0 ? head.substring(sep + "==========".length()) : "";
        String[] lines = body.split("\r?\n");

        StringBuilder trace = new StringBuilder();
        boolean inTrace = false;
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            if (!inTrace) {
                // 头部区允许有空行：分段正文与头部之间本来就隔着一个换行，
                // 这里若不跳过，第一个空行会被当成「堆栈开始了」，
                // 后面 "thread : main" 就被读成了异常类型。
                if (line.trim().length() == 0) continue;
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String key = line.substring(0, colon).trim();
                    String value = line.substring(colon + 1).trim();
                    if (TRACE_KEY.equals(key)) {
                        inTrace = true;
                        continue;
                    }
                    applyField(rec, key, value);
                    continue;
                }
                // 没有冒号的行：堆栈正文已经开始
                inTrace = true;
            }
            if (trace.length() > 0) trace.append('\n');
            trace.append(line);
        }
        rec.stack = trace.toString().trim();
        applyTrace(rec);
        return rec;
    }

    private static void applyField(CrashRecord rec, String key, String value) {
        if ("thread".equals(key)) rec.thread = value;
        else if ("device".equals(key)) rec.device = value;
        else if ("android".equals(key)) rec.os = value;
        else if ("abi".equals(key)) rec.abi = value;
        else if ("app".equals(key)) rec.appVersion = value;
    }

    /**
     * 从堆栈里取异常类型、异常信息与崩溃位置。
     *
     * <p>类型与信息取最外层异常那一行（{@code java.lang.NullPointerException: 崩溃信息}），
     * 用户看到的就是它。
     *
     * <p>位置反过来：<b>优先取最深的一层根因</b>。外层异常常常是「在某处发生 NPE」，
     * 真正的出错点在 {@code Caused by} 后面；同一层里优先取本应用自己的帧
     * ——框架帧（android.os.Handler 之类）只说明崩在消息循环里，对定位没有帮助。
     */
    private static void applyTrace(CrashRecord rec) {
        List<String[]> blocks = splitCauseBlocks(rec.stack);
        if (blocks.size() > 0) {
            String head = firstNonEmpty(blocks.get(0));
            // 堆栈正文没有异常头（被截断的日志）时，head 可能是栈帧，
            // 那就不能拿它当异常类型，否则界面会显示「at xxx」当错误名。
            if (head.length() > 0 && !head.startsWith("at ")) {
                rec.errorType = typeOf(head);
                rec.message = messageOf(head);
            }
        }
        if (rec.errorType.length() == 0) rec.errorType = "UnknownError";

        // 从最深的根因往回找：优先取本应用自己的帧
        for (int b = blocks.size() - 1; b >= 0; b--) {
            String appFrame = firstFrame(blocks.get(b), true);
            if (appFrame.length() > 0) {
                rec.location = shortFrame(appFrame);
                return;
            }
        }
        // 一层都没命中本应用：退到根因层的第一帧，至少告诉用户崩在哪个调用上
        if (blocks.size() > 0) {
            String[] deepest = blocks.get(blocks.size() - 1);
            String frame = firstFrame(deepest, false);
            if (frame.length() > 0) rec.location = shortFrame(frame);
        }
    }

    /**
     * 按 {@code Caused by:} 把堆栈切成若干层。
     *
     * <p>第 0 层是最外层异常，往后每一层都是上一层的原因。
     */
    private static List<String[]> splitCauseBlocks(String stack) {
        List<String[]> blocks = new ArrayList<String[]>();
        List<String> current = new ArrayList<String>();
        String[] lines = stack.split("\r?\n");
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.startsWith("Caused by:")) {
                if (current.size() > 0) {
                    blocks.add(current.toArray(new String[current.size()]));
                    current = new ArrayList<String>();
                }
                current.add(trimmed);
                continue;
            }
            current.add(lines[i]);
        }
        if (current.size() > 0) blocks.add(current.toArray(new String[current.size()]));
        return blocks;
    }

    private static String firstNonEmpty(String[] lines) {
        for (int i = 0; i < lines.length; i++) {
            String t = lines[i].trim();
            if (t.length() > 0) return t;
        }
        return "";
    }

    /**
     * 取某一层里的第一帧。
     *
     * @param appOnly true 时只在本应用自己的帧里找
     */
    private static String firstFrame(String[] lines, boolean appOnly) {
        for (int i = 0; i < lines.length; i++) {
            String frame = frameOf(lines[i].trim());
            if (frame.length() == 0) continue;
            if (appOnly && !isAppFrame(frame)) continue;
            return frame;
        }
        return "";
    }

    /** "java.lang.NullPointerException: 崩溃信息" → "java.lang.NullPointerException" */
    private static String typeOf(String line) {
        int colon = line.indexOf(": ");
        return colon > 0 ? line.substring(0, colon).trim() : line.trim();
    }

    /** "java.lang.NullPointerException: 崩溃信息" → "崩溃信息" */
    private static String messageOf(String line) {
        int colon = line.indexOf(": ");
        return colon > 0 ? line.substring(colon + 2).trim() : "";
    }

    /**
     * 取堆栈帧里的定位信息。
     *
     * <p>栈帧形如 {@code at xyz.zip8919.app.aichat.MainActivity.onCreate(MainActivity.java:123)}，
     * 去掉 {@code at } 前缀后整段保留：类名与方法名用来判断是不是本应用的帧，
     * 括号里的文件名与行号要原样带到界面上。
     *
     * @return 形如 {@code xyz.zip8919.app.aichat.MainActivity.onCreate(MainActivity.java:123)}；
     *         取不到（非 at 开头的行）返回空串
     */
    private static String frameOf(String line) {
        if (!line.startsWith("at ")) return "";
        return line.substring(3).trim();
    }

    /** 是否是本应用自己的栈帧。 */
    private static boolean isAppFrame(String frame) {
        return frame.startsWith("xyz.zip8919.app.aichat.");
    }

    /**
     * 把栈帧缩成简短形式：
     * {@code xyz.zip8919.app.aichat.MainActivity.onCreate(MainActivity.java:123)}
     * → {@code MainActivity.onCreate(MainActivity.java:123)}。
     *
     * <p>包名去掉，位置才读得懂；文件名与行号留着，用户把这些信息报给开发者时
     * 开发者能直接定位到源码。
     */
    static String shortFrame(String frame) {
        int paren = frame.indexOf('(');
        String head = paren > 0 ? frame.substring(0, paren).trim() : frame.trim();
        String tail = paren > 0 ? frame.substring(paren) : "";
        int dot = head.lastIndexOf('.');
        if (dot < 0) return head + tail;
        String cls = head.substring(0, dot);
        String method = head.substring(dot + 1);
        int lastDot = cls.lastIndexOf('.');
        String simpleCls = lastDot >= 0 ? cls.substring(lastDot + 1) : cls;
        return simpleCls + "." + method + tail;
    }
}
