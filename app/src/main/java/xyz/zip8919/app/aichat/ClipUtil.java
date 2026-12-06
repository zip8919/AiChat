package xyz.zip8919.app.aichat;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;

/**
 * 复制纯文本到剪贴板。
 *
 * <p>公告链接在打不开浏览器时才需要复制，写成一个地方，
 * 弹窗页与关于页都复用，避免两处各写一份出现行为不一致。
 */
final class ClipUtil {

    private ClipUtil() {
    }

    static boolean copy(Context ctx, String text) {
        if (ctx == null || text == null || text.length() == 0) return false;
        try {
            ClipboardManager cm = (ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null) return false;
            cm.setPrimaryClip(ClipData.newPlainText("aichat", text));
            return true;
        } catch (Throwable t) {
            LogUtil.w("ClipUtil", "copy failed: %s", t.getMessage());
            return false;
        }
    }

    /**
     * 复制，并在系统禁用了剪贴板权限时先弹引导。
     *
     * <p>权限被拒时 {@link #copy} 仍会返回 {@code true}——系统是静默丢弃的，不抛异常，
     * 调用方无法从返回值分辨。必须在写入前先查 appop，否则界面会照常提示「已复制」，
     * 剪贴板里其实什么都没有。
     *
     * @return {@code false} 表示权限被拒且已弹引导，调用方不要再提示成功
     */
    static boolean copyGuarded(Activity act, String text) {
        if (act == null) return copy(act, text);
        if (!ClipPermission.ensureOrGuide(act)) return false;
        return copy(act, text);
    }
}
