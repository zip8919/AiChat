package xyz.zip8919.app.aichat;

import java.io.ByteArrayInputStream;
import java.nio.charset.Charset;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 流式回复「内容到了、却没上屏」这条链路的离线验证（纯 JDK，不依赖 Android）。
 *
 * <p>覆盖四个点：
 * <ol>
 *   <li>{@link SseRound} 每一轮都把「收到什么」报给调用方（分片数、正文长度、工具数），
 *       这是区分「服务端没回内容」与「内容没画出来」的唯一依据；</li>
 *   <li>空流、只有 usage、正文分片这三种情况报出来的数字互不混淆；</li>
 *   <li>坏 JSON data 行被跳过时只计数并通过 shape 的 bad 标记上报；</li>
 *   <li>{@link StreamTrace} 的轨迹超长时保留最后一段，且不会把正文写进去。</li>
 * </ol>
 *
 * <p>断言以结构化值（{@code Result} 字段与按 key 收集的 shape 标记）为准，
 * 日志/轨迹文本只作辅证。
 *
 * <p>运行：{@code tools/thinkingcheck/run.sh}。
 */
public final class StreamTraceCheck {

    private static int failed = 0;
    private static int passed = 0;

    /** 按 key 收集 shape 标记；round-shape 的复合值拆成字段表供按 key 断言。 */
    private static final class Marks implements SseRound.Shape {
        final Map<String, Object> values = new LinkedHashMap<String, Object>();

        public void mark(String key, Object value) {
            values.put(key, value);
        }

        boolean has(String key) {
            return values.containsKey(key);
        }

        Object get(String key) {
            return values.get(key);
        }

        Map<String, String> roundShapeFields() {
            Map<String, String> out = new LinkedHashMap<String, String>();
            Object v = values.get("round-shape");
            if (v == null) return out;
            for (String part : String.valueOf(v).trim().split("\\s+")) {
                int at = part.indexOf('=');
                if (at > 0) out.put(part.substring(0, at), part.substring(at + 1));
            }
            return out;
        }
    }

    public static void main(String[] args) throws Exception {
        // ---- 1. 正文分片：shape 报出 chunks/content/empty/err，Result 字段一致 ----
        Marks m1 = new Marks();
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"，世界\"}}]}\n\n"
                + "data: [DONE]\n\n";
        SseRound.Result r = read(sse, m1);
        Map<String, String> f1 = m1.roundShapeFields();
        check("正文分片报出 content 长度=5：" + m1.values,
                r.chunks == 2 && r.content.length() == 5
                        && m1.has("round-shape")
                        && "2".equals(f1.get("chunks"))
                        && "5".equals(f1.get("content"))
                        && "false".equals(f1.get("empty"))
                        && "-".equals(f1.get("err"))
                        && !m1.has("bad"));
        check("正文内容完整且无错误",
                "你好，世界".equals(r.content.toString())
                        && !r.emptyReply && r.error == null);

        // ---- 2. 只有 usage 的空流：emptyReply 为真，shape 报 empty=true ----
        Marks m2 = new Marks();
        SseRound.Result e = read(
                "data: {\"choices\":[],\"usage\":{\"total_tokens\":3}}\n\ndata: [DONE]\n\n", m2);
        Map<String, String> f2 = m2.roundShapeFields();
        check("空回复被标记且 content=0：" + m2.values,
                e.emptyReply && e.error != null && e.content.length() == 0
                        && "true".equals(f2.get("empty"))
                        && "0".equals(f2.get("content"))
                        && "y".equals(f2.get("err")));

        // ---- 3. 完全没有 data 行：chunks=0 且带错误 ----
        Marks m3 = new Marks();
        SseRound.Result n = read("HTTP/1.1 502 Bad Gateway\n", m3);
        Map<String, String> f3 = m3.roundShapeFields();
        check("无 data 行时 chunks=0 且报错：" + m3.values,
                n.chunks == 0 && n.error != null
                        && "0".equals(f3.get("chunks"))
                        && "0".equals(f3.get("content"))
                        && "y".equals(f3.get("err")));

        // ---- 4. 坏 JSON data 行：跳过但计数，并按 key 报 bad=2；正文照常解析 ----
        Marks m4 = new Marks();
        SseRound.Result b = read("data: {broken\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
                + "data: not-json\n\n"
                + "data: [DONE]\n\n", m4);
        Map<String, String> f4 = m4.roundShapeFields();
        check("坏行被计数并报 bad=2：" + m4.values,
                b.badLines == 2
                        && "你好".equals(b.content.toString())
                        && b.error == null && !b.emptyReply
                        && m4.get("bad") instanceof Number
                        && ((Number) m4.get("bad")).intValue() == 2
                        && "3".equals(f4.get("chunks"))
                        && "2".equals(f4.get("content"))
                        && "-".equals(f4.get("err")));

        // ---- 5. 轨迹：只留最近若干条，且能读出 ----
        StreamTrace st = new StreamTrace();
        for (int i = 0; i < 40; i++) st.mark("k" + i, i);
        String sum = st.summary();
        String[] lines = sum.split(" \\| ");
        check("轨迹保留最后一条", lines.length > 0 && lines[lines.length - 1].endsWith(" k39=39"));
        check("轨迹只保留最近 24 条", lines.length == 24
                && lines[0].endsWith(" k16=16") && sum.length() <= 1200);
        st.reset();
        check("reset 后为空", st.summary().length() == 0);

        System.out.println();
        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
        if (failed != 0) System.exit(1);
    }

    private static SseRound.Result read(String sse, final Marks marks) {
        SseRound.Trace trace = new SseRound.Trace() {
            public void onFirstByte(long now) {}
            public void onFirstData(long now, int chunks) {}
            public void onEnd(long now, int chunks, boolean doneMark) {}
            public SseRound.Shape shape() { return marks; }
        };
        try {
            return SseRound.read(true, in(sse), null, new SseRound.Abort() {
                public boolean isAborted() { return false; }
            }, null, trace, SseRound.Park.NONE);
        } catch (Exception ex) {
            check("读取失败：" + ex, false);
            return new SseRound.Result();
        }
    }

    private static ByteArrayInputStream in(String s) {
        return new ByteArrayInputStream(s.getBytes(Charset.forName("UTF-8")));
    }

    private static void check(String what, boolean ok) {
        if (ok) {
            passed++;
        } else {
            failed++;
            System.out.println("  [FAIL] " + what);
        }
    }
}
