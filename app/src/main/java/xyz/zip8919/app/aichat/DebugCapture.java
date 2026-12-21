package xyz.zip8919.app.aichat;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 调试模式：抓包记录的统一存储。
 *
 * <p><b>为什么单独一份，不复用 {@link RequestDiag}</b>：RequestDiag 只记对话请求的
 * 最近 3 次，是给「偶发没回应」事后排查用的，格式是给人读的纯文本；这里要的是
 * 「像抓包软件一样」的列表——任意 HTTP 请求、按条看请求/状态/耗时/响应、能导出。
 * 两者生命周期、保留条数、内容粒度都不同，硬塞进一个类会把两边都改坏。
 *
 * <p><b>不变量</b>：
 * <ol>
 *   <li>记录绝不能影响请求：所有方法吞掉自己的异常，不向外抛。</li>
 *   <li>不落磁盘 {@code Authorization} 原文：上传前经 {@code maskHeader} 脱敏。</li>
 *   <li>体积有上限：单条响应正文 {@value #MAX_RESPONSE} 字符，最多保留
 *       {@value #KEEP} 条，超出的按「旧 → 新」挤出最早的。</li>
 *   <li>记录只在调试模式打开时写入（{@link #isEnabled} 为真）。</li>
 * </ol>
 *
 * <p><b>线程</b>：记录可以从任意线程（对话请求线程、工具线程）写入，UI 线程读。
 * 全部经 {@code synchronized (LOCK)} 串行化；每条记录只追加一次、写完不再改，
 * 所以读到的总是完整条目。
 *
 * <p><b>在途记录（{@link #active}）</b>：请求发出后、响应回来前，条目先放在内存里，
 * 不进索引文件。列表页把在途条目排在磁盘记录之前、每秒刷新一次，所以正在请求的
 * 请求也会出现在最上面；请求结束时由 {@code DebugNet.Recorder.finish} 调
 * {@link #complete} 落盘并移出内存。进程被杀时内存自然清空，不会留下「永远在请求」
 * 的脏条目——这正是放在内存而不落盘的原因。
 */
final class DebugCapture {

    private static final String TAG = "DebugCapture";

    private static final String PREFS_NAME = "aichat_settings";
    private static final String KEY_ENABLED = "debug_mode_enabled";

    private static final String DIR_NAME = "debug_capture";
    private static final String INDEX_FILE = "index.json";

    /** 最多保留多少条抓包记录。 */
    static final int KEEP = 60;
    /** 单条请求体上限（字符）。 */
    static final int MAX_REQUEST = 65536;
    /** 单条响应正文上限（字符）。 */
    static final int MAX_RESPONSE = 131072;
    /** 列表里 URL 显示上限。 */
    static final int MAX_URL_HINT = 200;
    /**
     * 在途请求实时显示正文的截取上限（字符）。
     * 抓包页每秒刷新、流式回复 200ms 更新一次快照；整段响应 128 KB 每拍都拷贝
     * 会在 4.4 设备上明显卡顿，这里只留够看清当前进度的开头。
     */
    static final int MAX_LIVE_PREVIEW = 8192;

    /** 在途阶段：建连 / 等待响应 / 接收数据。 */
    static final String PHASE_CONNECTING = "connecting";
    static final String PHASE_WAITING = "waiting";
    static final String PHASE_RECEIVING = "receiving";

    private static final Object LOCK = new Object();

    /** 正在请求中的记录（内存，不落盘）。最新发起的在前。 */
    private static final List<Entry> active = new ArrayList<Entry>();

    /** 在途记录上限：请求线程异常退出时残留的条目不能无限涨。 */
    private static final int MAX_ACTIVE = 30;


    /** 记录变化计数（新增 / 完成 / 清空），列表页轮询时用来判断要不要刷新。 */
    private static int changeSeq;

    private DebugCapture() {
    }

    // ---------- 开关 ----------

    static boolean isEnabled(Context ctx) {
        if (ctx == null) return false;
        try {
            return ctx.getSharedPreferences(PREFS_NAME, 0).getBoolean(KEY_ENABLED, false);
        } catch (Throwable t) {
            return false;
        }
    }

    static void setEnabled(Context ctx, boolean enabled) {
        if (ctx == null) return;
        try {
            SharedPreferences p = ctx.getSharedPreferences(PREFS_NAME, 0);
            p.edit().putBoolean(KEY_ENABLED, enabled).apply();
        } catch (Throwable t) {
            LogUtil.w(TAG, "setEnabled failed: %s", t.getMessage());
        }
    }

    // ---------- 一条记录 ----------

    /**
     * 一次 HTTP 请求的抓包结果。字段全部是值拷贝，不持有连接与流。
     */
    static final class Entry {
        String id;
        long startedAt;
        long durationMs;
        String method;
        String url;
        String requestHeaders;
        String requestBody;
        /** -1 表示没拿到状态码（连接失败、超时）。 */
        int code;
        String responseHeaders;
        String responseBody;
        String error;
        /** 流式请求：记录实际读到的响应总字符数（正文可能被截断存储）。 */
        int responseChars;
        boolean responseTruncated;
        /** 在途阶段（{@link #PHASE_CONNECTING} / {@link #PHASE_WAITING} / {@link #PHASE_RECEIVING}）。 */
        String phase;
        /** 从发出请求到收到响应头（或首字节）的耗时，未知为 -1。 */
        long firstByteMs = -1;
        /** 二进制下载已收到的字节数，非下载类请求为 -1。 */
        long receivedBytes = -1;
        /** 正在请求中（只存在于 {@link #active} 列表里，不落盘）。 */
        boolean active;

        String statusText() {
            if (active) {
                String p = phaseText();
                return p.length() > 0 ? p : Strings.get(R.string.debugcapture_033);
            }
            if (code <= 0) return error == null || error.length() == 0 ? "-" : "ERR";
            return String.valueOf(code);
        }

        /** 在途阶段显示名；已结束或未知阶段返回空串。 */
        String phaseText() {
            if (!active) return "";
            if (PHASE_CONNECTING.equals(phase)) return Strings.get(R.string.debugcapture_038);
            if (PHASE_WAITING.equals(phase)) return Strings.get(R.string.debugcapture_039);
            if (PHASE_RECEIVING.equals(phase)) return Strings.get(R.string.debugcapture_040);
            return "";
        }

        String timeText() {
            return new SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(new Date(startedAt));
        }

        String durationText() {
            if (durationMs < 0) return "-";
            if (durationMs < 1000) return durationMs + " ms";
            return String.format(Locale.US, "%.1f s", durationMs / 1000.0);
        }

        /** 请求进行中：耗时显示为「已等 N 毫秒」，由列表每秒刷新一次。 */
        String durationTextForDisplay() {
            if (!active) return durationText();
            long ms = Math.max(0L, System.currentTimeMillis() - startedAt);
            if (ms < 1000) return ms + " ms";
            return String.format(Locale.US, "%.1f s", ms / 1000.0);
        }

        String hostPath() {
            String u = url == null ? "" : url;
            int scheme = u.indexOf("://");
            String rest = scheme >= 0 ? u.substring(scheme + 3) : u;
            int slash = rest.indexOf('/');
            return slash >= 0 ? rest : rest + "/";
        }

        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("id", id);
                o.put("startedAt", startedAt);
                o.put("durationMs", durationMs);
                o.put("method", nz(method));
                o.put("url", nz(url));
                o.put("requestHeaders", nz(requestHeaders));
                o.put("requestBody", nz(requestBody));
                o.put("code", code);
                o.put("responseHeaders", nz(responseHeaders));
                o.put("responseBody", nz(responseBody));
                o.put("error", nz(error));
                o.put("responseChars", responseChars);
                o.put("responseTruncated", responseTruncated);
                o.put("phase", nz(phase));
                o.put("firstByteMs", firstByteMs);
                o.put("receivedBytes", receivedBytes);
            } catch (Throwable ignored) {
            }
            return o;
        }

        static Entry fromJson(JSONObject o) {
            Entry e = new Entry();
            e.id = o.optString("id", "");
            e.startedAt = o.optLong("startedAt", 0L);
            e.durationMs = o.optLong("durationMs", -1L);
            e.method = o.optString("method", "");
            e.url = o.optString("url", "");
            e.requestHeaders = o.optString("requestHeaders", "");
            e.requestBody = o.optString("requestBody", "");
            e.code = o.optInt("code", -1);
            e.responseHeaders = o.optString("responseHeaders", "");
            e.responseBody = o.optString("responseBody", "");
            e.error = o.optString("error", "");
            e.responseChars = o.optInt("responseChars", 0);
            e.responseTruncated = o.optBoolean("responseTruncated", false);
            e.phase = o.optString("phase", "");
            e.firstByteMs = o.optLong("firstByteMs", -1L);
            e.receivedBytes = o.optLong("receivedBytes", -1L);
            return e;
        }
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    // ---------- 写入 ----------

    /**
     * 写入一条抓包记录（新在前）。
     *
     * @param filtered 已被调用方裁剪过的文本（长度≤上限），这里不再二次截断
     */
    static void add(Context ctx, Entry e) {
        if (ctx == null || e == null) return;
        if (!isEnabled(ctx)) return;
        try {
            final Context app = ctx.getApplicationContext();
            synchronized (LOCK) {
                File dir = dir(app);
                if (!dir.exists() && !dir.mkdirs()) return;
                if (e.id == null || e.id.length() == 0) {
                    e.id = "cap-" + e.startedAt + "-" + Integer.toHexString(e.hashCode() & 0xffff);
                }
                writeText(new File(dir, e.id + ".json"), e.toJson().toString());
                JSONArray idx = readIndex(dir);
                JSONArray next = new JSONArray();
                next.put(e.id);
                for (int i = 0; i < idx.length(); i++) {
                    String id = idx.optString(i, "");
                    if (id.length() == 0 || id.equals(e.id)) continue;
                    next.put(id);
                    if (next.length() >= KEEP) break;
                }
                writeText(new File(dir, INDEX_FILE), next.toString());
                // 清掉索引之外的文件（被挤出的最旧记录、写一半的残留）
                File[] files = dir.listFiles();
                if (files != null) {
                    for (int i = 0; i < files.length; i++) {
                        String name = files[i].getName();
                        if (INDEX_FILE.equals(name) || !name.endsWith(".json")) continue;
                        String id = name.substring(0, name.length() - 5);
                        boolean keep = false;
                        for (int k = 0; k < next.length(); k++) {
                            if (next.optString(k, "").equals(id)) {
                                keep = true;
                                break;
                            }
                        }
                        if (!keep) files[i].delete();
                    }
                }
            }
            bumpChange();
            DebugFloat.onCaptureChanged();
        } catch (Throwable t) {
            LogUtil.w(TAG, "add failed: %s", t.getMessage());
        }
    }

    // ---------- 在途记录 ----------

    /**
     * 登记一条正在请求中的记录：只放内存、不落盘，列表页会把它排在最前面。
     * 请求结束时由 {@code DebugNet.Recorder.finish} 落盘并调 {@link #activeRemove}。
     * 同 id 重复登记只保留最早那条（避免并发线程重复加）。
     */
    static void activeAdd(Entry e) {
        if (e == null) return;
        synchronized (LOCK) {
            if (e.id == null || e.id.length() == 0) return;
            for (int i = 0; i < active.size(); i++) {
                if (e.id.equals(active.get(i).id)) return;
            }
            e.active = true;
            e.durationMs = -1;
            active.add(0, e);
            while (active.size() > MAX_ACTIVE) active.remove(active.size() - 1);
        }
        bumpChange();
        DebugFloat.onCaptureChanged();
    }

    /**
     * 在途条目内容变了：用同一 id 的新快照替换内存里那条（还没在途列表里就忽略）。
     * 只替换「在途」的那一份，不动磁盘记录。
     */
    static void updateActive(Entry s) {
        if (s == null || s.id == null || s.id.length() == 0) return;
        synchronized (LOCK) {
            for (int i = 0; i < active.size(); i++) {
                Entry cur = active.get(i);
                if (s.id.equals(cur.id)) {
                    s.active = true;
                    active.set(i, s);
                    break;
                }
            }
        }
    }

    /** 请求结束：从在途列表移除（是否落盘由调用方另行 {@link #add}）。 */
    static void activeRemove(String id) {
        if (id == null || id.length() == 0) return;
        boolean removed = false;
        synchronized (LOCK) {
            for (int i = active.size() - 1; i >= 0; i--) {
                if (id.equals(active.get(i).id)) {
                    active.remove(i);
                    removed = true;
                }
            }
        }
        if (removed) {
            bumpChange();
            DebugFloat.onCaptureChanged();
        }
    }

    /** 正在请求中的记录快照（最新发起的在前）。 */
    static List<Entry> activeList() {
        synchronized (LOCK) {
            return new ArrayList<Entry>(active);
        }
    }

    /** 变更计数：列表页轮询它，变了才重读磁盘。 */
    static int changeSeq() {
        synchronized (LOCK) {
            return changeSeq;
        }
    }

    /** 在途条目的内容变了（请求头、状态码、响应体等）：计数 +1，列表页下一拍刷新。 */
    static void touchActive() {
        bumpChange();
    }

    private static void bumpChange() {
        synchronized (LOCK) {
            changeSeq++;
        }
    }

    // ---------- 读取 ----------

    /**
     * 列表页用的合并视图：在途记录在前（最新发起的在最上），磁盘记录在后。
     * 在途条目的 {@code active} 为 true，耗时按当前时间实时算。
     */
    static List<Entry> listForDisplay(Context ctx) {
        List<Entry> out = new ArrayList<Entry>();
        List<Entry> live = activeList();
        out.addAll(live);
        List<Entry> disk = list(ctx);
        if (!live.isEmpty()) {
            for (int i = 0; i < disk.size(); i++) {
                Entry d = disk.get(i);
                boolean dup = false;
                for (int k = 0; k < live.size(); k++) {
                    if (d.id != null && d.id.equals(live.get(k).id)) {
                        dup = true;
                        break;
                    }
                }
                if (!dup) out.add(d);
            }
        } else {
            out.addAll(disk);
        }
        return out;
    }

    /** 所有记录，新在前。读不到的条目跳过。 */
    static List<Entry> list(Context ctx) {
        List<Entry> out = new ArrayList<Entry>();
        if (ctx == null) return out;
        synchronized (LOCK) {
            try {
                File dir = dir(ctx.getApplicationContext());
                JSONArray idx = readIndex(dir);
                for (int i = 0; i < idx.length(); i++) {
                    String id = idx.optString(i, "");
                    if (id.length() == 0) continue;
                    String raw = readText(new File(dir, id + ".json"));
                    if (raw.length() == 0) continue;
                    try {
                        Entry e = Entry.fromJson(new JSONObject(raw));
                        if (e.url == null || e.url.length() == 0) e.url = "";
                        out.add(e);
                    } catch (Throwable ignored) {
                        // 单条损坏不影响其余条目
                    }
                }
            } catch (Throwable t) {
                LogUtil.w(TAG, "list failed: %s", t.getMessage());
            }
        }
        return out;
    }

    /** 单条记录，用于详情页；找不到返回 null。 */
    static Entry get(Context ctx, String id) {
        if (ctx == null || id == null || id.length() == 0) return null;
        synchronized (LOCK) {
            try {
                File f = new File(dir(ctx.getApplicationContext()), id + ".json");
                String raw = readText(f);
                if (raw.length() == 0) return null;
                return Entry.fromJson(new JSONObject(raw));
            } catch (Throwable t) {
                return null;
            }
        }
    }

    static void clear(Context ctx) {
        if (ctx == null) return;
        synchronized (LOCK) {
            try {
                File dir = dir(ctx.getApplicationContext());
                File[] files = dir.listFiles();
                if (files != null) {
                    for (int i = 0; i < files.length; i++) {
                        if (!INDEX_FILE.equals(files[i].getName())) files[i].delete();
                    }
                }
                writeText(new File(dir, INDEX_FILE), "[]");
            } catch (Throwable t) {
                LogUtil.w(TAG, "clear failed: %s", t.getMessage());
            }
        }
        bumpChange();
    }

    // ---------- 导出 ----------

    static String exportFileName() {
        return "capture-"
                + new SimpleDateFormat("MMdd-HHmmss", Locale.US).format(new Date()) + ".txt";
    }

    /**
     * 导出文本：每条记录一块，含时间、方法、URL、状态、耗时、请求头/体、响应头/体。
     * 按「旧 → 新」排，方便顺着时间看。
     */
    static String exportText(Context ctx) {
        StringBuilder sb = new StringBuilder();
        sb.append(Strings.get(R.string.debugcapture_001)).append('\n');
        sb.append(Strings.get(R.string.debugcapture_002)).append(deviceLine()).append('\n');
        sb.append(Strings.get(R.string.debugcapture_003)).append(
                new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
                        .format(new Date(System.currentTimeMillis()))).append("\n\n");
        List<Entry> list = list(ctx);
        for (int i = list.size() - 1; i >= 0; i--) {
            Entry e = list.get(i);
            sb.append("========== ").append(e.method).append(' ')
                    .append(e.url).append(" ==========\n");
            sb.append(Strings.get(R.string.debugcapture_004)).append(' ').append(e.timeText()).append('\n');
            sb.append(Strings.get(R.string.debugcapture_005)).append(' ').append(e.statusText()).append('\n');
            sb.append(Strings.get(R.string.debugcapture_006)).append(' ').append(e.durationText()).append('\n');
            if (e.firstByteMs >= 0) {
                sb.append(Strings.get(R.string.debugcapture_042)).append(' ')
                        .append(e.firstByteMs).append(" ms\n");
            }
            if (e.receivedBytes >= 0) {
                sb.append(Strings.get(R.string.debugcapture_043,
                        AttachmentText.formatBytes(e.receivedBytes))).append('\n');
            }
            if (e.responseChars > 0) {
                sb.append(Strings.get(R.string.debugcapture_037, e.responseChars)).append('\n');
            }
            if (e.requestHeaders != null && e.requestHeaders.length() > 0) {
                sb.append("\n--- ").append(Strings.get(R.string.debugcapture_007)).append(" ---\n");
                sb.append(e.requestHeaders).append('\n');
            }
            if (e.requestBody != null && e.requestBody.length() > 0) {
                sb.append("\n--- ").append(Strings.get(R.string.debugcapture_008)).append(" ---\n");
                sb.append(e.requestBody).append('\n');
            }
            if (e.responseHeaders != null && e.responseHeaders.length() > 0) {
                sb.append("\n--- ").append(Strings.get(R.string.debugcapture_009)).append(" ---\n");
                sb.append(e.responseHeaders).append('\n');
            }
            if (e.error != null && e.error.length() > 0) {
                sb.append("\n--- ").append(Strings.get(R.string.debugcapture_010)).append(" ---\n");
                sb.append(e.error).append('\n');
            }
            if (e.responseBody != null && e.responseBody.length() > 0) {
                sb.append("\n--- ").append(Strings.get(R.string.debugcapture_011)).append(" ---\n");
                sb.append(e.responseBody);
                if (e.responseTruncated) {
                    sb.append("\n[")
                            .append(Strings.get(R.string.debugcapture_012, e.responseChars))
                            .append("]\n");
                }
                sb.append('\n');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    // ---------- 脱敏 ----------

    /**
     * 把请求头里带敏感值的行脱敏后拼成多行文本。
     * 规则：Authorization / X-Api-Key / api-key / key 参数一律只留长度，其余原样。
     */
    static String headersText(String headerBlock) {
        if (headerBlock == null || headerBlock.length() == 0) return "";
        String[] lines = headerBlock.split("\n");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int colon = line.indexOf(':');
            if (colon > 0) {
                String name = line.substring(0, colon).trim().toLowerCase(Locale.US);
                if (isSecretHeader(name)) {
                    String v = line.substring(colon + 1).trim();
                    sb.append(line.substring(0, colon)).append(": ")
                            .append(v.length() <= 12 ? "<hidden>"
                                    : "<hidden len=" + v.length() + ">");
                    if (i < lines.length - 1) sb.append('\n');
                    continue;
                }
            }
            sb.append(line);
            if (i < lines.length - 1) sb.append('\n');
        }
        return sb.toString();
    }

    private static boolean isSecretHeader(String lowerName) {
        return lowerName.equals("authorization")
                || lowerName.equals("x-api-key")
                || lowerName.equals("api-key")
                || lowerName.equals("cookie")
                || lowerName.equals("set-cookie");
    }

    /**
     * URL 的查询串里可能带 key / token / api_key / access_token 之类的值，一并脱敏。
     */
    static String maskUrl(String url) {
        if (url == null) return "";
        int q = url.indexOf('?');
        if (q < 0) return url;
        String base = url.substring(0, q);
        String query = url.substring(q + 1);
        StringBuilder sb = new StringBuilder(base).append('?');
        String[] parts = query.split("&");
        for (int i = 0; i < parts.length; i++) {
            String p = parts[i];
            int eq = p.indexOf('=');
            String k = eq >= 0 ? p.substring(0, eq) : p;
            String v = eq >= 0 ? p.substring(eq + 1) : "";
            if (isSecretParam(k.toLowerCase(Locale.US))) {
                sb.append(k).append('=').append("<hidden>");
            } else {
                sb.append(p);
            }
            if (i < parts.length - 1) sb.append('&');
        }
        return sb.toString();
    }

    private static boolean isSecretParam(String k) {
        return k.equals("key") || k.equals("api_key") || k.equals("apikey")
                || k.equals("token") || k.equals("access_token") || k.equals("authorization");
    }

    // ---------- 内部 ----------

    private static File dir(Context ctx) {
        return new File(ctx.getFilesDir(), DIR_NAME);
    }

    private static JSONArray readIndex(File dir) {
        try {
            String raw = readText(new File(dir, INDEX_FILE));
            if (raw.length() == 0) return new JSONArray();
            return new JSONArray(raw);
        } catch (Throwable t) {
            return new JSONArray();
        }
    }

    private static String readText(File f) {
        if (f == null || !f.exists()) return "";
        FileInputStream in = null;
        try {
            in = new FileInputStream(f);
            byte[] buf = new byte[(int) Math.min(f.length(), 8L * 1024 * 1024)];
            int off = 0;
            while (off < buf.length) {
                int n = in.read(buf, off, buf.length - off);
                if (n <= 0) break;
                off += n;
            }
            return new String(buf, 0, off, "UTF-8");
        } catch (Throwable t) {
            return "";
        } finally {
            if (in != null) {
                try { in.close(); } catch (Throwable ignored) { }
            }
        }
    }

    private static void writeText(File f, String content) {
        FileOutputStream out = null;
        try {
            out = new FileOutputStream(f);
            out.write(content.getBytes("UTF-8"));
            out.flush();
        } catch (Throwable t) {
            LogUtil.w(TAG, "writeText failed: %s", t.getMessage());
        } finally {
            if (out != null) {
                try { out.close(); } catch (Throwable ignored) { }
            }
        }
    }

    private static String deviceLine() {
        try {
            return android.os.Build.MODEL + " / Android " + android.os.Build.VERSION.RELEASE
                    + " (API " + android.os.Build.VERSION.SDK_INT + ")";
        } catch (Throwable t) {
            return "-";
        }
    }
}
