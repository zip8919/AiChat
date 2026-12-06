package xyz.zip8919.app.aichat;

import android.content.Context;
import android.content.Intent;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Reader;
import java.io.Writer;
import java.util.UUID;

/**
 * 跨 Activity 传大段代码的通道。
 *
 * <p><b>为什么不能直接 {@code putExtra}。</b>Activity 之间的 Intent 要经 Binder 事务
 * 序列化，系统对单次事务的总量有硬上限（各版本约 1MB，且是整个进程共享的预算）。
 * 预览 / 运行一个 4MB 的 html 或 js 文件时，把全文塞进 extra 会在
 * {@code Instrumentation.execStartActivity} 里抛
 * {@code android.os.TransactionTooLargeException: data parcel size 4703012 bytes}，
 * 表现为「点开预览直接闪退」——而且这跟 Android 版本无关，API 19 到 API 37 一律必崩。
 *
 * <p><b>做法。</b>小段代码（{@link #INLINE_LIMIT} 字符以内）仍然直接走 extra，不改行为；
 * 超过这个量就写进 cache 目录下的临时文件，Intent 只带路径。文件留在 cache 里，
 * 目标页在屏幕旋转、进程被回收后重建时还能再读到同一份内容，所以读取后不删，
 * 只按 {@link #MAX_AGE_MS} 清理过期残留。
 *
 * <p>全程只用 API 18 及以下的 IO 接口（{@code FileInputStream} / {@code Reader}），
 * 不碰 {@code java.nio.file}。
 */
final class CodePayload {

    private static final String TAG = "CodePayload";

    /** cache 下的存放目录名。 */
    private static final String DIR = "code-payload";

    /**
     * 多长的代码还允许直接塞 extra。取值留足余量：一个字符在 parcel 里最坏按
     * UTF-16 占 2 字节，128K 字符约 256KB，离 1MB 的 Binder 上限还有很大一截，
     * 同一事务里还有别的 extra 和 Intent 本身的开销。
     */
    static final int INLINE_LIMIT = 128 * 1024;

    /** 临时文件最长保留时间；超过就算上一轮没读完的残留。 */
    private static final long MAX_AGE_MS = 6L * 60 * 60 * 1000;

    /** 路径 extra 的键名后缀，和真正的内容 extra 区分开。 */
    private static final String PATH_SUFFIX = "_path";

    private CodePayload() {
    }

    /**
     * 把代码挂到 Intent 上：够小直接进 extra，太大改走临时文件。
     *
     * @param key  内容 extra 的键名
     * @param code 代码全文，可为 null（null 时按空 extra 处理，行为同 {@code putExtra(key, null)}）
     */
    static void put(Context ctx, Intent intent, String key, String code) {
        if (intent == null || key == null) return;
        if (code == null || code.length() <= INLINE_LIMIT) {
            intent.putExtra(key, code);
            return;
        }
        String path = write(ctx, code);
        if (path == null) {
            // 写不进去就宁可让目标页拿到空内容，也不能把几 MB 塞进 Binder。
            // 用户看到的是「没有内容」，不是「点开就闪退」。
            LogUtil.e(TAG, "put: spill failed, dropping payload len=%d", code.length());
            intent.removeExtra(key);
            return;
        }
        intent.removeExtra(key);
        intent.putExtra(key + PATH_SUFFIX, path);
        LogUtil.i(TAG, "put: spilled len=%d -> %s", code.length(), path);
    }

    /**
     * 从 Intent 取回代码：优先读临时文件，其次读内联 extra。
     *
     * @return 代码全文；Intent 为 null、没带内容、临时文件已丢失时返回 null
     */
    static String read(Intent intent, String key) {
        if (intent == null || key == null) return null;
        String path = intent.getStringExtra(key + PATH_SUFFIX);
        if (path != null && !path.isEmpty()) {
            String code = readFile(path);
            if (code != null) return code;
            // 文件被系统清缓存清掉了：退回内联 extra（通常也没有），别抛异常。
            LogUtil.w(TAG, "read: spill file missing: %s", path);
        }
        return intent.getStringExtra(key);
    }

    /** Intent 里是否带了内容（内联或临时文件都算）。 */
    static boolean has(Intent intent, String key) {
        if (intent == null || key == null) return false;
        if (intent.hasExtra(key)) return true;
        String path = intent.getStringExtra(key + PATH_SUFFIX);
        return path != null && !path.isEmpty();
    }

    /** 读完就不必再留着的场合（例如一次性预览）调用，删不掉也不影响功能。 */
    static void discard(Intent intent, String key) {
        if (intent == null || key == null) return;
        intent.removeExtra(key);
        String path = intent.getStringExtra(key + PATH_SUFFIX);
        intent.removeExtra(key + PATH_SUFFIX);
        if (path == null || path.isEmpty()) return;
        try {
            File f = new File(path);
            if (f.isFile() && !f.delete()) {
                LogUtil.w(TAG, "discard: delete failed %s", path);
            }
        } catch (Throwable t) {
            LogUtil.w(TAG, "discard: " + t.getMessage());
        }
    }

    // ---------------------------------------------------------------- 内部

    private static File dir(Context ctx) {
        File d = new File(ctx.getCacheDir(), DIR);
        if (!d.isDirectory() && !d.mkdirs()) {
            LogUtil.w(TAG, "dir: mkdirs failed %s", d.getAbsolutePath());
        }
        return d;
    }

    private static String write(Context ctx, String code) {
        if (ctx == null) return null;
        try {
            File d = dir(ctx);
            prune(d);
            File f = new File(d, UUID.randomUUID().toString() + ".txt");
            Writer w = new OutputStreamWriter(new FileOutputStream(f), "UTF-8");
            try {
                w.write(code);
                w.flush();
            } finally {
                try { w.close(); } catch (Throwable ignored) { }
            }
            return f.getAbsolutePath();
        } catch (Throwable t) {
            LogUtil.e(TAG, "write failed: " + t.getMessage());
            return null;
        }
    }

    private static String readFile(String path) {
        try {
            File f = new File(path);
            if (!f.isFile()) return null;
            Reader r = new InputStreamReader(new FileInputStream(f), "UTF-8");
            try {
                StringBuilder sb = new StringBuilder((int) Math.min(f.length(), Integer.MAX_VALUE));
                char[] buf = new char[8192];
                int n;
                while ((n = r.read(buf)) > 0) {
                    sb.append(buf, 0, n);
                }
                return sb.toString();
            } finally {
                try { r.close(); } catch (Throwable ignored) { }
            }
        } catch (Throwable t) {
            LogUtil.e(TAG, "readFile failed: " + t.getMessage());
            return null;
        }
    }

    /** 清掉过期残留。每次写新文件前顺手做一次，目录里不会堆历史文件。 */
    private static void prune(File d) {
        try {
            File[] list = d.listFiles();
            if (list == null) return;
            long now = System.currentTimeMillis();
            for (int i = 0; i < list.length; i++) {
                File f = list[i];
                if (!f.isFile()) continue;
                if (now - f.lastModified() > MAX_AGE_MS) {
                    // 删失败只记日志：残留占的是 cache，下次再清
                    if (!f.delete()) LogUtil.w(TAG, "prune: delete failed %s", f.getName());
                }
            }
        } catch (Throwable t) {
            LogUtil.w(TAG, "prune: " + t.getMessage());
        }
    }
}
