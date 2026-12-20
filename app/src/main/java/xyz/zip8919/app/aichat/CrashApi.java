package xyz.zip8919.app.aichat;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;

/**
 * 崩溃日志上报。
 *
 * <p>走反馈中心的公开接口 {@code POST /api/crash}：不需要 API key，
 * 应用里不放任何凭据——这是老设备用户装到的包里不该有的东西。
 * 服务端按来源 IP 限流，挡住的是批量灌数据，不是正常使用。
 *
 * <p>一次上报整批：设备上最多留 5 段崩溃，一起传比一条一条传省事，
 * 也省得用户点多次。
 */
final class CrashApi {

    private static final String TAG = "CrashApi";

    private static final int CONNECT_TIMEOUT = 20000;
    private static final int READ_TIMEOUT = 60000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** 单条堆栈的上限在 {@link CrashKit#MAX_STACK_CHARS}：指纹按它裁剪后的值算。 */

    interface Callback {
        void onSuccess(int count);

        void onError(String message);
    }

    private CrashApi() {
    }

    /**
     * 上报一批崩溃记录。
     *
     * @param records 本机解析出的崩溃记录，为空时直接回调成功 0 条
     */
    static void upload(final Context context, final List<CrashRecord> records,
                       final Callback callback) {
        if (records == null || records.isEmpty()) {
            postSuccess(callback, 0);
            return;
        }
        final Context app = context == null ? null : context.getApplicationContext();
        new Thread(new Runnable() {
            public void run() {
                HttpURLConnection conn = null;
                final String urlStr = FeedbackApi.BASE + "/api/crash";
                final DebugNet.Track cap = DebugNet.track("POST", urlStr);
                try {
                    String payload = buildPayload(app, records);
                    conn = (HttpURLConnection) new URL(urlStr).openConnection();
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setConnectTimeout(CONNECT_TIMEOUT);
                    conn.setReadTimeout(READ_TIMEOUT);
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    conn.setRequestProperty("Accept", "application/json");
                    conn.setRequestProperty("User-Agent", "AiChat-Android");
                    byte[] body = payload.getBytes("UTF-8");
                    conn.setFixedLengthStreamingMode(body.length);
                    final String hdrs = DebugNet.snapshotHeaders(conn);
                    final DebugNet.Recorder rec = DebugNet.startTrack(cap, hdrs);
                    if (rec != null) rec.request(null, payload);
                    OutputStream out = conn.getOutputStream();
                    try {
                        out.write(body);
                    } finally {
                        out.close();
                    }
                    int code = conn.getResponseCode();
                    if (rec != null) rec.status(code, DebugNet.readResponseHeaders(conn));
                    String text = readAll(code >= 200 && code < 300
                            ? conn.getInputStream() : conn.getErrorStream());
                    if (rec != null) {
                        rec.response(text);
                        rec.finish();
                    }
                    JSONObject data = new JSONObject(text);
                    if (code < 200 || code >= 300 || !data.optBoolean("ok")) {
                        postError(callback, data.optString("message",
                                Strings.get(R.string.crashactivity_012, "HTTP " + code)));
                        return;
                    }
                    postSuccess(callback, data.optInt("count", records.size()));
                } catch (Exception e) {
                    LogUtil.w(TAG, "upload failed: %s", e.getMessage());
                    DebugNet.endTrack(cap, e.getClass().getSimpleName() + ": " + e.getMessage());
                    postError(callback, Strings.get(R.string.crashactivity_012,
                            Strings.get(R.string.feedbackactivity_012)));
                } finally {
                    DebugNet.endTrack(cap, Strings.get(R.string.debugcapture_036));
                    if (conn != null) conn.disconnect();
                }
            }
        }, "crash-upload").start();
    }

    /** 把记录拼成上报用的 JSON。字段名与服务端 {@code crashlogs.js} 对齐。 */
    private static String buildPayload(Context ctx, List<CrashRecord> records) throws Exception {
        JSONArray arr = new JSONArray();
        for (int i = 0; i < records.size(); i++) {
            CrashRecord r = records.get(i);
            JSONObject o = new JSONObject();
            // 字段先裁剪再发：指纹是按裁剪后的值算的，
            // 这里发出去的和本地算指纹用的必须一模一样。
            o.put("appVersion", CrashKit.clip(
                    r.appVersion.length() > 0 ? r.appVersion : appVersion(ctx),
                    CrashKit.MAX_APP_VERSION));
            o.put("device", CrashKit.clip(
                    r.device.length() > 0 ? r.device : SystemInfo.deviceModel(),
                    CrashKit.MAX_DEVICE));
            o.put("os", CrashKit.clip(
                    r.os.length() > 0 ? r.os : androidVersionText(),
                    CrashKit.MAX_OS));
            o.put("thread", CrashKit.clip(r.thread, CrashKit.MAX_THREAD));
            // 崩溃发生的时刻。不是上传时刻：用户可能过几天才上传，
            // 服务端按这个字段算指纹去重，也要拿它排序看问题。
            o.put("crashTime", CrashKit.clip(r.time, CrashKit.MAX_CRASH_TIME));
            o.put("errorType", CrashKit.clip(r.errorType, CrashKit.MAX_ERROR_TYPE));
            o.put("message", CrashKit.clip(r.message, CrashKit.MAX_MESSAGE));
            o.put("location", CrashKit.clip(r.location, CrashKit.MAX_LOCATION));
            o.put("stack", CrashKit.clip(r.stack, CrashKit.MAX_STACK_CHARS));
            arr.put(o);
        }
        JSONObject root = new JSONObject();
        root.put("crashes", arr);
        return root.toString();
    }

    private static String appVersion(Context ctx) {
        try {
            return SystemInfo.appVersion(ctx);
        } catch (Throwable t) {
            return "";
        }
    }

    private static String androidVersionText() {
        try {
            return SystemInfo.androidVersion() + " (API " + SystemInfo.apiLevel() + ")";
        } catch (Throwable t) {
            return "";
        }
    }

    private static String readAll(InputStream in) {
        if (in == null) return "";
        BufferedReader br = null;
        try {
            br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = br.readLine()) != null) sb.append(line);
            return sb.toString();
        } catch (Throwable t) {
            return "";
        } finally {
            if (br != null) {
                try {
                    br.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void postSuccess(final Callback callback, final int count) {
        MAIN.post(new Runnable() {
            public void run() {
                callback.onSuccess(count);
            }
        });
    }

    private static void postError(final Callback callback, final String message) {
        MAIN.post(new Runnable() {
            public void run() {
                callback.onError(message);
            }
        });
    }
}
