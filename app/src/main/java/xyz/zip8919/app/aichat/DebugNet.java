package xyz.zip8919.app.aichat;

import android.content.Context;

import java.net.HttpURLConnection;
import java.util.Map;

/**
 * 调试模式的抓包埋点：把一次 HTTP 请求的「请求 / 状态 / 时间 / 响应」交给
 * {@link DebugCapture}，供悬浮窗查看与导出。
 *
 * <p><b>为什么集中在一个类</b>：各网络调用点（对话传输、工具调用、余额查询、反馈接口等）
 * 只需在「发请求前、拿到状态码后、读完响应后」各调一次，具体裁剪、脱敏、落盘都在这里，
 * 调用点不重复这些逻辑，也不会因为抓包影响自己的流程。
 *
 * <p><b>生命周期</b>：{@link #start} 建一个 {@code Recorder}（不落盘），期间用
 * {@link Recorder#request} / {@link Recorder#status} / {@link Recorder#response} /
 * {@link Recorder#fail} 填字段，最后 {@link Recorder#finish} 落一条。开关关闭时
 * {@code start} 返回 {@code null}，调用点只需判空。
 *
 * <p><b>不变量</b>：
 * <ol>
 *   <li>任何方法都不抛异常、不阻塞。</li>
 *   <li>不记 Authorization / api-key 原文；URL 里 key/token 之类的查询参数一并脱敏。</li>
 *   <li>正文都有长度上限（{@link DebugCapture#MAX_REQUEST} / {@link DebugCapture#MAX_RESPONSE}），
 *       超出记 {@code responseChars} 原始总长并标 {@code responseTruncated}。</li>
 * </ol>
 */
final class DebugNet {

    private static final String TAG = "DebugNet";

    private DebugNet() {
    }

    static boolean enabled() {
        return DebugCapture.isEnabled(Strings.context());
    }

    /** 开一条抓包记录；开关关着返回 null。 */
    static Recorder start(String method, String url) {
        Context ctx = Strings.context();
        if (ctx == null) return null;
        if (!DebugCapture.isEnabled(ctx)) return null;
        try {
            return new Recorder(ctx, method, url);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 便捷入口：从 HttpURLConnection 的连接对象与请求体直接记一条完整记录。
     * 适用于「一遍读完、不需要增量」的调用点（工具、余额、反馈等）。
     */
    static void record(Context ctx, HttpURLConnection conn, String method, String url,
                       String requestBody, int code, String responseBody, long ms, String error) {
        record(ctx, conn, null, method, url, requestBody, code, responseBody, ms, error);
    }

    static void record(Context ctx, HttpURLConnection conn, String reqHeaders,
                       String method, String url,
                       String requestBody, int code, String responseBody, long ms, String error) {
        if (ctx == null) return;
        try {
            if (!DebugCapture.isEnabled(ctx)) return;
            DebugCapture.Entry e = new DebugCapture.Entry();
            e.id = "cap-" + System.currentTimeMillis() + "-"
                    + Integer.toHexString((int) (Math.random() * 0xffff));
            e.startedAt = System.currentTimeMillis() - Math.max(0L, ms);
            e.durationMs = ms;
            e.method = method == null ? "GET" : method;
            e.url = DebugCapture.maskUrl(url);
            if (reqHeaders != null && reqHeaders.length() > 0) {
                e.requestHeaders = DebugCapture.headersText(reqHeaders);
            }
            if (conn != null) {
                e.responseHeaders = readResponseHeaders(conn);
            }
            // 正文保持原样（JSON 里的换行有意义），只做长度截断
            e.requestBody = clip(requestBody, DebugCapture.MAX_REQUEST);
            if (responseBody != null) {
                if (responseBody.length() > DebugCapture.MAX_RESPONSE) {
                    e.responseBody = TextKit.cut(responseBody, DebugCapture.MAX_RESPONSE);
                    e.responseChars = responseBody.length();
                    e.responseTruncated = true;
                } else {
                    e.responseBody = responseBody;
                    e.responseChars = responseBody.length();
                }
            }
            e.code = code;
            e.error = error == null ? "" : error;
            DebugCapture.add(ctx, e);
        } catch (Throwable t) {
            LogUtil.w(TAG, "record failed: %s", t.getMessage());
        }
    }

    /** 截断到上限，超了不标字符（调用方需要原始长度时自己记）。 */
    static String clip(String s, int max) {
        if (s == null) return "";
        if (s.length() <= max) return s;
        return TextKit.cut(s, max);
    }

    /**
     * 在请求前快照一次请求头。
     *
     * <p><b>为什么要在发请求前调</b>：Android 的实现（含 4.4）在连接建立之后
     * （调过 {@code getOutputStream} / {@code getResponseCode}）再调
     * {@code conn.getRequestProperties()} 会抛 {@code IllegalStateException}，
     * 而抓包记录是在响应回来后才写的。所以调用点要在 setRequestProperty 完成后、
     * 发出请求前拿一份文本，随 {@link #record} 一起交给 {@link DebugCapture}。
     * 任何异常都吞掉，拿不到就返回空串。
     */
    static String snapshotHeaders(HttpURLConnection conn) {
        if (conn == null) return "";
        try {
            return readHeaders(conn);
        } catch (Throwable t) {
            return "";
        }
    }

    /** 请求头文本（来自连接的各个请求属性），须在发请求前调用。 */
    static String readHeaders(HttpURLConnection conn) {
        if (conn == null) return "";
        try {
            Map<String, java.util.List<String>> fields = conn.getRequestProperties();
            if (fields == null || fields.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, java.util.List<String>> en : fields.entrySet()) {
                String k = en.getKey();
                if (k == null || "Host".equalsIgnoreCase(k)) continue;
                java.util.List<String> vs = en.getValue();
                if (vs == null || vs.isEmpty()) continue;
                sb.append(k).append(": ").append(vs.get(0)).append('\n');
            }
            return DebugCapture.headersText(sb.toString().trim());
        } catch (Throwable t) {
            return "";
        }
    }

    /**
     * 拼请求头文本：参数成对给（键、值），Authorization / api-key 这类敏感头写长度。
     */
    static String requestHeaders(String... kv) {
        if (kv == null || kv.length < 2) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            if (kv[i] == null || kv[i].length() == 0) continue;
            sb.append(kv[i]).append(": ").append(kv[i + 1] == null ? "" : kv[i + 1]).append('\n');
        }
        return DebugCapture.headersText(sb.toString().trim());
    }

    /** 响应头文本（来自 {@code getHeaderFields}）。 */
    static String readResponseHeaders(HttpURLConnection conn) {
        if (conn == null) return "";
        try {
            Map<String, java.util.List<String>> fields = conn.getHeaderFields();
            if (fields == null || fields.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, java.util.List<String>> en : fields.entrySet()) {
                String k = en.getKey();
                if (k == null) continue; // 状态行（null key）
                java.util.List<String> vs = en.getValue();
                if (vs == null || vs.isEmpty()) continue;
                sb.append(k).append(": ").append(vs.get(0)).append('\n');
            }
            return DebugCapture.headersText(sb.toString().trim());
        } catch (Throwable t) {
            return "";
        }
    }

    // ---------- 增量记录器 ----------

    /**
     * 一次请求的抓包记录器。请求线程局部使用，写完不共享。
     */
    static final class Recorder {
        private final Context app;
        private final DebugCapture.Entry entry = new DebugCapture.Entry();
        private boolean finished;

        Recorder(Context ctx, String method, String url) {
            this.app = ctx.getApplicationContext();
            entry.startedAt = System.currentTimeMillis();
            entry.durationMs = -1;
            entry.code = -1;
            entry.method = method == null ? "GET" : method;
            entry.url = DebugCapture.maskUrl(url);
        }

        /** 记请求头与请求体（发出前）。 */
        void request(String headers, String body) {
            try {
                entry.requestHeaders = headers == null ? "" : headers;
                if (body != null) {
                    if (body.length() > DebugCapture.MAX_REQUEST) {
                        entry.requestBody = TextKit.cut(body, DebugCapture.MAX_REQUEST);
                    } else {
                        entry.requestBody = body;
                    }
                }
            } catch (Throwable ignored) {
            }
        }

        /** 记响应状态码与响应头（拿到状态行后）。 */
        void status(int code, String responseHeaders) {
            try {
                entry.code = code;
                entry.responseHeaders = responseHeaders == null ? "" : responseHeaders;
            } catch (Throwable ignored) {
            }
        }

        /**
         * 记响应正文（读完或读取中途）。
         * 正文过长时截到上限并标 {@code responseChars} 原始长度。
         */
        void response(String body) {
            try {
                if (body == null) return;
                entry.responseChars = body.length();
                if (body.length() > DebugCapture.MAX_RESPONSE) {
                    entry.responseBody = TextKit.cut(body, DebugCapture.MAX_RESPONSE);
                    entry.responseTruncated = true;
                } else {
                    entry.responseBody = body;
                }
            } catch (Throwable ignored) {
            }
        }

        /** 记一次异常（连接失败、超时）。 */
        void fail(String error) {
            try {
                entry.error = error == null ? "" : error;
            } catch (Throwable ignored) {
            }
        }

        /** 更新耗时并落盘。重复调用只生效一次。 */
        void finish() {
            if (finished) return;
            finished = true;
            try {
                entry.durationMs = System.currentTimeMillis() - entry.startedAt;
                if (entry.id == null || entry.id.length() == 0) {
                    entry.id = "cap-" + entry.startedAt + "-"
                            + Integer.toHexString(entry.hashCode() & 0xffff);
                }
                DebugCapture.add(app, entry);
            } catch (Throwable t) {
                LogUtil.w(TAG, "finish failed: %s", t.getMessage());
            }
        }
    }
}
