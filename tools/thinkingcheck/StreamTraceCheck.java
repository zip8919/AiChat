package xyz.zip8919.app.aichat;

import java.io.ByteArrayInputStream;
import java.nio.charset.Charset;

/**
 * 流式回复「内容到了、却没上屏」这条链路的离线验证（纯 JDK，不依赖 Android）。
 *
 * <p>覆盖三个点：
 * <ol>
 *   <li>{@link SseRound} 每一轮都把「收到什么」报给调用方（分片数、正文长度、工具数），
 *       这是区分「服务端没回内容」与「内容没画出来」的唯一依据；</li>
 *   <li>空流、只有 usage、正文分片这三种情况报出来的数字互不混淆；</li>
 *   <li>{@link StreamTrace} 的轨迹超长时保留最后一段，且不会把正文写进去。</li>
 * </ol>
 *
 * <p>运行：{@code tools/thinkingcheck/run.sh}。
 */
public final class StreamTraceCheck {

    private static int failed = 0;
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        // ---- 1. 正文分片：shape 里应能看到 content>0 ----
        final StringBuilder rec = new StringBuilder();
        SseRound.Shape recShape = new SseRound.Shape() {
            public void mark(String key, Object value) {
                if (rec.length() > 0) rec.append(';');
                rec.append(key).append('=').append(value);
            }
        };
        SseRound.Trace tr = new SseRound.Trace() {
            public void onFirstByte(long now) {}
            public void onFirstData(long now, int chunks) {}
            public void onEnd(long now, int chunks, boolean doneMark) {}
            public SseRound.Shape shape() { return recShape; }
        };
        String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\n"
                + "data: {\"choices\":[{\"delta\":{\"content\":\"，世界\"}}]}\n\n"
                + "data: [DONE]\n\n";
        SseRound.Result r = SseRound.read(true, in(sse), null, new SseRound.Abort() {
            public boolean isAborted() { return false; }
        }, null, tr, SseRound.Park.NONE);
        String body = rec.toString();
        check("正文分片被报出 content 长度：" + body,
                body.contains("round-shape") && body.contains("content=5") && !body.contains("empty=true"));
        check("正文内容完整", "你好，世界".equals(r.content.toString()));

        // ---- 2. 只有 usage 的空流：必须报 empty=true ----
        rec.setLength(0);
        SseRound.Result e = SseRound.read(true,
                in("data: {\"choices\":[],\"usage\":{\"total_tokens\":3}}\n\ndata: [DONE]\n\n"),
                null, new SseRound.Abort() {
                    public boolean isAborted() { return false; }
                }, null, tr, SseRound.Park.NONE);
        String eb = rec.toString();
        check("空回复被标记：" + eb, eb.contains("empty=true"));

        // ---- 3. 完全没有 data 行：chunks=0 且带错误 ----
        rec.setLength(0);
        SseRound.read(true, in("HTTP/1.1 502 Bad Gateway\n"), null, new SseRound.Abort() {
            public boolean isAborted() { return false; }
        }, null, tr, SseRound.Park.NONE);
        String nb = rec.toString();
        check("无 data 行时 chunks=0：" + nb, nb.contains("chunks=0") && nb.contains("err=y"));

        // ---- 4. 轨迹：只留最近若干条，且能读出 ----
        StreamTrace st = new StreamTrace();
        for (int i = 0; i < 40; i++) st.mark("k" + i, i);
        String sum = st.summary();
        check("轨迹保留最后一条", sum.contains("k39=39"));
        check("轨迹长度有上限", sum.length() <= 1200);
        st.reset();
        check("reset 后为空", st.summary().length() == 0);

        System.out.println();
        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
        if (failed != 0) System.exit(1);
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
