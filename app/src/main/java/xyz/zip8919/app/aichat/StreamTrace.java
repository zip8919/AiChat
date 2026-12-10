package xyz.zip8919.app.aichat;

import java.util.ArrayList;
import java.util.List;

/**
 * 一条回复「到过哪里、为什么没上屏」的时间线。
 *
 * <p>「气泡出来了、等多久都是空白的」这类反馈，事后只看日志很难定位：
 * 服务端正常返回、日志里 {@code rounds done} 也正常，用户屏幕上却什么都没有。
 * 可能断在四层，而且每层的失败都是静默的：
 * <ol>
 *   <li>请求层：字节到了，但解析出来一个可见字符都没有；</li>
 *   <li>渲染层：HTML 产出了，但渲染线程 / 序号守卫把它丢了；</li>
 *   <li>渐显层：片段交进去了，但定时器不跑、显示进度不再前进；</li>
 *   <li>页面层：脚本下发成功（{@code evaluateJavascript} 不报错），页面却没有执行——
 *       换版的一瞬间、旧文档正在被替换，脚本落在行将销毁的页面上。</li>
 * </ol>
 *
 * <p>旧实现里「本轮到达的正文」「上一帧进度」「最近一次整段落地」这三个值只存在于
 * 局部变量中，请求结束就没了。这里把它们记成一条简短的轨迹（只记数字与时间，
 * 不记正文），收尾时如果有内容到达却没有落到页面上，一并写进日志与请求诊断记录，
 * 用户导出诊断就能直接看到卡在哪一层。
 *
 * <p>只在请求线程上写（{@link #mark(String, Object)} 内部加了锁，
 * {@link #summary()} 可在任意线程读）。
 */
final class StreamTrace {

    private static final int MAX_LINES = 24;

    private final List<String> lines = new ArrayList<String>();

    /** 开始时刻，用于给每条记录算相对时间。 */
    private long t0 = System.currentTimeMillis();

    void reset() {
        t0 = System.currentTimeMillis();
        synchronized (lines) {
            lines.clear();
        }
    }

    /**
     * 记一条：{@code 标签=值}，前面带相对毫秒数。
     *
     * @param key   短的英文标签（{@code round-text} / {@code tail} / {@code smooth}），日志里能对齐
     * @param value 只放数字、布尔、枚举这类短值，不放正文
     */
    void mark(String key, Object value) {
        String line = (System.currentTimeMillis() - t0) + "ms " + key + "=" + value;
        synchronized (lines) {
            if (lines.size() >= MAX_LINES) lines.remove(0);
            lines.add(line);
        }
    }

    /** 一条可读的轨迹，用于日志与诊断记录（一行，分号分隔；太长时只留后半段）。 */
    String summary() {
        StringBuilder sb = new StringBuilder();
        synchronized (lines) {
            for (int i = 0; i < lines.size(); i++) {
                if (sb.length() > 0) sb.append(" | ");
                sb.append(lines.get(i));
            }
        }
        if (sb.length() > 900) return "…" + sb.substring(sb.length() - 900);
        return sb.toString();
    }
}
