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
 * <p><b>生命周期</b>：{@link #start} 建一个 {@code Recorder}，并立即把这条记录登记为
 * 「在途」（内存里，不落盘），列表页会把它排在最上面显示「进行中」；期间用
 * {@link Recorder#request} / {@link Recorder#status} / {@link Recorder#response} /
 * {@link Recorder#fail} 填字段（每步同步到在途条目），最后 {@link Recorder#finish}
 * 落盘并移出在途。开关关闭时 {@code start} 返回 {@code null}，调用点只需判空。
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

    /** 开一条抓包记录；开关关着返回 null。 */
    static Recorder start(String method, String url) {
        return start(method, url, null);
    }

    /**
     * 开一条抓包记录，带上请求头快照（发请求前 {@link #snapshotHeaders} 拿到的）。
     * 适用于不能先于发送估出请求头、必须从连接取的调用点。
     */
    static Recorder start(String method, String url, String reqHeaders) {
        Context ctx = Strings.context();
        if (ctx == null) return null;
        if (!DebugCapture.isEnabled(ctx)) return null;
        try {
            Recorder r = new Recorder(ctx, method, url);
            if (reqHeaders != null && reqHeaders.length() > 0) {
                r.request(reqHeaders, null);
            }
            return r;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 一条记录对外的「句柄」：调用点只声明一条抓包，不用管它是否在记录。
     * 追踪对象在真正落盘/在途登记时才创建；{@link #startTrack} 与 {@link #endTrack}
     * 总是成对，结束时会做幂等收尾，保证在途列表不残留。
     */
    static final class Track {
        Recorder rec;
        final String method;
        final String url;

        Track(String method, String url) {
            this.method = method;
            this.url = url;
        }
    }

    /** 建一个调用点句柄（只在追踪真正开始时才落记录）。 */
    static Track track(String method, String url) {
        return new Track(method, url);
    }

    /**
     * 开始追踪一条请求：把「在途记录」放进内存列表，调用点拿到 Recorder 后填字段。
     * 开关关着返回 null，调用点判空即可。同一句柄重复调用返回同一个 Recorder。
     */
    static Recorder startTrack(Track t, String reqHeaders) {
        if (t == null) return null;
        if (t.rec != null) return t.rec;
        t.rec = start(t.method, t.url, reqHeaders);
        return t.rec;
    }

    static Recorder startTrack(Track t) {
        return startTrack(t, null);
    }

    /**
     * 收尾追踪：还没完成就记一条「请求中断」并落盘，保证在途列表不残留。
     * 幂等：已经 {@link Recorder#finish} 过的不会被再次记录。
     */
    static void endTrack(Track t, String errorIfUnfinished) {
        if (t == null || t.rec == null) return;
        Recorder r = t.rec;
        t.rec = null;
        if (!r.finished) {
            if (errorIfUnfinished != null && errorIfUnfinished.length() > 0) {
                r.fail(errorIfUnfinished);
            }
            r.finish();
        }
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
            // null 键对应 HTTP 状态行（如 HTTP/1.1 200 OK），放在最前面便于详情页直接看原因短语
            java.util.List<String> statusLine = fields.get(null);
            if (statusLine != null && !statusLine.isEmpty() && statusLine.get(0) != null) {
                sb.append(statusLine.get(0)).append('\n');
            }
            for (Map.Entry<String, java.util.List<String>> en : fields.entrySet()) {
                String k = en.getKey();
                if (k == null) continue; // 状态行已加在上面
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
        /** 请求线程自己改的字段。 */
        private final DebugCapture.Entry entry = new DebugCapture.Entry();
        /** 最近一次发布给列表线程的快照（整体替换，列表线程只读它）。 */
        private volatile DebugCapture.Entry snapshot;
        private boolean finished;

        Recorder(Context ctx, String method, String url) {
            this.app = ctx.getApplicationContext();
            entry.startedAt = System.currentTimeMillis();
            entry.durationMs = -1;
            entry.code = -1;
            entry.phase = DebugCapture.PHASE_CONNECTING;
            entry.method = method == null ? "GET" : method;
            entry.url = DebugCapture.maskUrl(url);
            entry.id = "cap-" + entry.startedAt + "-"
                    + Integer.toHexString(System.identityHashCode(this) & 0xffff);
            // 先登记为在途：列表页立刻能看到这一条「进行中」，不用等响应回来
            entry.active = true;
            snapshot = copy(entry);
            DebugCapture.activeAdd(snapshot);
        }

        /**
         * 内容变了：换一份快照更新在途条目并通知列表页刷新。
         * 快照各字段都是不可变值（字符串/基本类型），整体替换，列表线程读到的永远是
         * 一个自洽的版本。
         */
        private void touch() {
            try {
                DebugCapture.Entry s = copy(entry);
                s.active = true;
                snapshot = s;
                DebugCapture.updateActive(s);
                DebugCapture.touchActive();
            } catch (Throwable ignored) {
            }
        }

        private static DebugCapture.Entry copy(DebugCapture.Entry e) {
            DebugCapture.Entry s = new DebugCapture.Entry();
            s.id = e.id;
            s.startedAt = e.startedAt;
            s.durationMs = e.durationMs;
            s.method = e.method;
            s.url = e.url;
            s.requestHeaders = e.requestHeaders;
            s.requestBody = e.requestBody;
            s.code = e.code;
            s.responseHeaders = e.responseHeaders;
            s.responseBody = e.responseBody;
            s.error = e.error;
            s.responseChars = e.responseChars;
            s.responseTruncated = e.responseTruncated;
            s.phase = e.phase;
            s.firstByteMs = e.firstByteMs;
            s.receivedBytes = e.receivedBytes;
            s.active = e.active;
            return s;
        }

        /**
         * 记请求头与请求体（发出前）。两项各自独立：只传一项时另一项保持原值，
         * 避免调用点先经 {@code startTrack(cap, reqHdrs)} 设过请求头、再
         * {@code request(null, body)} 写请求体时把请求头冲成空串。
         */
        void request(String headers, String body) {
            try {
                entry.phase = DebugCapture.PHASE_WAITING;
                if (headers != null) entry.requestHeaders = headers;
                if (body != null) {
                    if (body.length() > DebugCapture.MAX_REQUEST) {
                        entry.requestBody = TextKit.cut(body, DebugCapture.MAX_REQUEST);
                    } else {
                        entry.requestBody = body;
                    }
                }
                touch();
            } catch (Throwable ignored) {
            }
        }

        /** 记响应状态码与响应头（拿到状态行后）。 */
        void status(int code, String responseHeaders) {
            try {
                entry.code = code;
                entry.phase = DebugCapture.PHASE_RECEIVING;
                if (entry.firstByteMs < 0) {
                    entry.firstByteMs = System.currentTimeMillis() - entry.startedAt;
                }
                entry.responseHeaders = responseHeaders == null ? "" : responseHeaders;
                touch();
            } catch (Throwable ignored) {
            }
        }

        /** 收到首个响应正文数据时记下首包耗时（比响应头时刻更精确）。 */
        void firstByte() {
            try {
                entry.firstByteMs = System.currentTimeMillis() - entry.startedAt;
                entry.phase = DebugCapture.PHASE_RECEIVING;
                touch();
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
                entry.phase = DebugCapture.PHASE_RECEIVING;
                if (entry.firstByteMs < 0) {
                    entry.firstByteMs = System.currentTimeMillis() - entry.startedAt;
                }
                if (body.length() > DebugCapture.MAX_RESPONSE) {
                    entry.responseBody = TextKit.cut(body, DebugCapture.MAX_RESPONSE);
                    entry.responseTruncated = true;
                } else {
                    entry.responseBody = body;
                    entry.responseTruncated = false;
                }
                touch();
            } catch (Throwable ignored) {
            }
        }

        /**
         * 在途请求的实时正文预览（流式回复已到达的显示内容）。
         * 只保留开头 {@link DebugCapture#MAX_LIVE_PREVIEW} 字符；完整正文在结束时由
         * {@link #response} 覆盖。请求头/状态里其它字段不动。
         */
        void partial(String text) {
            try {
                if (text == null || text.length() == 0) return;
                entry.responseChars = text.length();
                entry.responseBody = TextKit.cut(text, DebugCapture.MAX_LIVE_PREVIEW);
                entry.responseTruncated = text.length() > DebugCapture.MAX_LIVE_PREVIEW;
                entry.phase = DebugCapture.PHASE_RECEIVING;
                if (entry.firstByteMs < 0) {
                    entry.firstByteMs = System.currentTimeMillis() - entry.startedAt;
                }
                touch();
            } catch (Throwable ignored) {
            }
        }

        /** 流式进度：已收到的显示字符数（只更新在途条目里的实时字段，不落盘）。 */
        void progress(int chars) {
            try {
                if (chars <= entry.responseChars) return;
                entry.responseChars = chars;
                entry.phase = DebugCapture.PHASE_RECEIVING;
                if (entry.firstByteMs < 0) {
                    entry.firstByteMs = System.currentTimeMillis() - entry.startedAt;
                }
                touch();
            } catch (Throwable ignored) {
            }
        }

        /** 二进制下载进度：已收到的字节数。调用方负责节流（例如每 120ms 或每 64KB 一次）。 */
        void progressBytes(long bytes) {
            try {
                if (bytes < 0 || bytes <= entry.receivedBytes) return;
                entry.receivedBytes = bytes;
                entry.phase = DebugCapture.PHASE_RECEIVING;
                if (entry.firstByteMs < 0) {
                    entry.firstByteMs = System.currentTimeMillis() - entry.startedAt;
                }
                touch();
            } catch (Throwable ignored) {
            }
        }

        /** 记一次异常（连接失败、超时）。 */
        void fail(String error) {
            try {
                entry.error = error == null ? "" : error;
                touch();
            } catch (Throwable ignored) {
            }
        }

        /** 更新耗时、移出在途并落盘。重复调用只生效一次。 */
        void finish() {
            if (finished) return;
            finished = true;
            try {
                entry.durationMs = System.currentTimeMillis() - entry.startedAt;
                entry.active = false;
                if (entry.id == null || entry.id.length() == 0) {
                    entry.id = "cap-" + entry.startedAt + "-"
                            + Integer.toHexString(entry.hashCode() & 0xffff);
                }
                DebugCapture.add(app, entry);
                DebugCapture.activeRemove(entry.id);
            } catch (Throwable t) {
                LogUtil.w(TAG, "finish failed: %s", t.getMessage());
            }
        }
    }
}
