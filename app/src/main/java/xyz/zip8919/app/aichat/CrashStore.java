package xyz.zip8919.app.aichat;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;

import java.util.ArrayList;
import java.util.List;

/**
 * 闪退记录的本地存储。
 *
 * <p><b>为什么单独一个类</b>：闪退页要回答两个问题——「上次是不是闪退过」与
 * 「闪退的细节是什么」。前者是一行标记，后者是 crash.log 里的分段文本，
 * 两者的读写时机不同，混在一起会出现「标记清了但日志还在」这类不一致。
 *
 * <p><b>标记为什么要单独存</b>：崩溃发生时进程已经死了，来不及弹任何界面。
 * 只能下次启动时凭这个标记决定要不要把用户引到闪退页。标记放在
 * {@code aichat_prefs} 里，和「首启已完成」同一份——都是「跑过一次之后
 * 才需要的状态」。
 */
final class CrashStore {

    private static final String PREFS_NAME = "aichat_prefs";
    /** 有未查看的闪退记录时置 1，用户看过或主动清掉后清 0。 */
    private static final String KEY_PENDING = "crash_pending";
    /** 上次闪退的时间戳（毫秒）。0 表示没有过闪退。 */
    private static final String KEY_LAST_TIME = "crash_last_time";
    /**
     * 已上传过的崩溃日志指纹，用 {@code \n} 分隔。
     *
     * <p>存指纹而不是存崩溃时间：同一份日志可能被反复打开、反复点上传，
     * 指纹能认出「这份和上次那份是同一份」，时间则认不出。
     */
    private static final String KEY_UPLOADED = "crash_uploaded";
    /** 最多留多少个已上传指纹。设备上最多留 5 段崩溃，留 50 个足够覆盖反复上传。 */
    private static final int MAX_UPLOADED = 50;

    private CrashStore() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    /**
     * 记一次闪退。
     *
     * <p>崩溃发生时由 {@link CrashCatcher} 调用。这里必须同步写（{@code commit}）：
     * 进程马上就要死，{@code apply} 的异步写盘不保证落地，标记丢了这次闪退就
     * 永远不会被用户看到。
     */
    static void markCrash(Context ctx, long time) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit()
                    .putBoolean(KEY_PENDING, true)
                    .putLong(KEY_LAST_TIME, time)
                    .commit();
        } catch (Throwable ignored) {
            // 标记写不进去不能让崩溃处理链再断一次
        }
    }

    /** 有没有待查看的闪退记录。 */
    static boolean hasPending(Context ctx) {
        if (ctx == null) return false;
        try {
            return prefs(ctx).getBoolean(KEY_PENDING, false);
        } catch (Throwable t) {
            return false;
        }
    }

    /** 上次闪退的时间戳（毫秒），没有过闪退时返回 0。 */
    static long lastCrashTime(Context ctx) {
        if (ctx == null) return 0;
        try {
            return prefs(ctx).getLong(KEY_LAST_TIME, 0);
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * 清掉待查看标记。
     *
     * <p>用户已经看过闪退页（或主动关掉）时调用。下次启动不再打扰。
     */
    static void clearPending(Context ctx) {
        if (ctx == null) return;
        try {
            prefs(ctx).edit().putBoolean(KEY_PENDING, false).commit();
        } catch (Throwable ignored) {
            // 同上，写不进去也不影响后续流程
        }
    }

    /**
     * 记下这些崩溃日志已经上传过。
     *
     * <p>上传成功后调用。下次再进闪退页，同一份日志就不会再发一遍。
     */
    static void markUploaded(Context ctx, List<CrashRecord> records) {
        if (ctx == null || records == null || records.isEmpty()) return;
        try {
            java.util.LinkedHashSet<String> set = new java.util.LinkedHashSet<String>();
            String old = prefs(ctx).getString(KEY_UPLOADED, "");
            if (old != null && old.length() > 0) {
                String[] parts = old.split("\n");
                for (int i = 0; i < parts.length; i++) {
                    if (parts[i].length() > 0) set.add(parts[i]);
                }
            }
            for (int i = 0; i < records.size(); i++) {
                set.add(records.get(i).fingerprint());
            }
            // 超出上限就丢最旧的：LinkedHashSet 按插入顺序迭代，尾部即最旧
            while (set.size() > MAX_UPLOADED) {
                java.util.Iterator<String> it = set.iterator();
                it.next();
                it.remove();
            }
            StringBuilder sb = new StringBuilder();
            java.util.Iterator<String> it = set.iterator();
            while (it.hasNext()) {
                sb.append(it.next());
                if (it.hasNext()) sb.append('\n');
            }
            prefs(ctx).edit().putString(KEY_UPLOADED, sb.toString()).commit();
        } catch (Throwable t) {
            LogUtil.w(TAG, "markUploaded failed: %s", t.getMessage());
        }
    }

    /**
     * 这条崩溃日志是不是已经上传过。
     *
     * <p>判断依据是内容指纹：同一份日志无论从哪个入口进、点几次上传，
     * 都认得出是同一份。
     */
    static boolean isUploaded(Context ctx, CrashRecord record) {
        if (ctx == null || record == null) return false;
        try {
            String fp = record.fingerprint();
            String old = prefs(ctx).getString(KEY_UPLOADED, "");
            if (old == null || old.length() == 0) return false;
            String[] parts = old.split("\n");
            for (int i = 0; i < parts.length; i++) {
                if (fp.equals(parts[i])) return true;
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 还没上传过的崩溃记录。用户真正要发的是这些。 */
    static List<CrashRecord> pendingUpload(Context ctx, List<CrashRecord> records) {
        List<CrashRecord> out = new ArrayList<CrashRecord>();
        if (records == null) return out;
        for (int i = 0; i < records.size(); i++) {
            CrashRecord r = records.get(i);
            if (!isUploaded(ctx, r)) out.add(r);
        }
        return out;
    }

    /**
     * 读出本机的闪退记录，新的在前。
     *
     * <p>读文件放在后台线程：crash.log 最多 128 KB，在主线程读会卡一下。
     */
    static void loadAsync(final Context ctx, final Callback callback) {
        final Context app = ctx == null ? null : ctx.getApplicationContext();
        new Thread(new Runnable() {
            public void run() {
                final List<CrashRecord> out = new ArrayList<CrashRecord>();
                if (app != null) {
                    try {
                        String text = readCrashLog(app);
                        if (text != null && text.length() > 0) {
                            out.addAll(CrashKit.parse(text));
                        }
                    } catch (Throwable t) {
                        LogUtil.w(TAG, "read crash log failed: %s", t.getMessage());
                    }
                }
                Handler caller = callback.handler();
                caller.post(new Runnable() {
                    public void run() {
                        callback.onLoaded(out);
                    }
                });
            }
        }, "crash-read").start();
    }

    interface Callback {
        /** 回调所在的线程的 Handler。读文件在后台线程，结果要切回这里。 */
        Handler handler();

        void onLoaded(List<CrashRecord> records);
    }

    /** 读 crash.log 全文。路径由 {@link CrashCatcher} 决定，不要自己拼。 */
    private static String readCrashLog(Context ctx) {
        java.io.File f = CrashCatcher.crashLogFile(ctx);
        if (f == null || !f.isFile() || f.length() <= 0) return "";
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), "UTF-8");
        } catch (Throwable t) {
            return "";
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static final String TAG = "CrashStore";
}
