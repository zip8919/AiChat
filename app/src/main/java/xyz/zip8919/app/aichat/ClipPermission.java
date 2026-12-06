package xyz.zip8919.app.aichat;

import android.app.Activity;
import android.app.AppOpsManager;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Process;

/**
 * 剪贴板权限被系统拒绝时的引导。
 *
 * <p><b>为什么需要它</b>：部分厂商 ROM（HyperOS、ColorOS 等）有独立的「剪贴板管理」开关，
 * 用户或系统的隐私策略把应用的 {@code READ_CLIPBOARD} / {@code WRITE_CLIPBOARD}
 * 两个 appop 置为 {@code MODE_IGNORED}。此时
 * {@link android.content.ClipboardManager#setPrimaryClip} 与
 * {@code getPrimaryClip} 都被系统<b>静默丢弃</b>——不抛异常、不回调，
 * 应用侧拿到的返回值与成功时完全一样，于是界面照常提示「已复制」，剪贴板里其实什么都没有。
 *
 * <p>AOSP 侧已核实（android17-release）：{@code ClipboardService.clipboardAccessAllowed()}
 * 末尾是 {@code return appOpsResult == AppOpsManager.MODE_ALLOWED}，
 * 写入分支虽然不看窗口焦点，但过不去这道 appop 关卡，一样被拒。
 * 而 {@code AppOpsManager} 里这两个 op 的默认模式在 15/16/17 三版都是
 * {@code MODE_ALLOWED}，且 {@code AppOpsService} 全文没有任何 targetSdkVersion 分支，
 * 所以被拒只可能来自 ROM 的显式设置，与应用的 targetSdk 无关。
 *
 * <p><b>做法</b>：在真正读写剪贴板之前先读 appop 模式，被拒就弹一次引导，
 * 告诉用户去哪开，并给出跳转到系统应用详情页的按钮。
 *
 * <p><b>只处理 IGNORED</b>：读不到 appop（老系统、服务异常）时一律视为已授权，
 * 保持原有行为不变——宁可少提示，也不能因为检测本身的问题拦住正常功能。
 * API 18 上这两个 op 还没有独立模式，直接返回「已授权」。
 */
final class ClipPermission {

    private ClipPermission() {
    }

    /** 同一会话内已经引导过就不再弹，避免用户点复制时反复被打断。 */
    private static boolean guidedThisProcess = false;

    /**
     * 剪贴板是否可用。
     *
     * <p>两个 op 里任意一个被 IGNORED 都算不可用：写入被拒则复制没结果，
     * 读取被拒则粘贴拿不到内容，两者都会让用户看到「点了没反应」。
     */
    static boolean allowed(Context ctx) {
        if (ctx == null) return true;
        // API 18 上剪贴板不受 appop 管控，没有可查的模式。
        if (Build.VERSION.SDK_INT < 19) return true;
        try {
            AppOpsManager aom = (AppOpsManager) ctx.getSystemService(Context.APP_OPS_SERVICE);
            if (aom == null) return true;
            String pkg = ctx.getPackageName();
            int uid = Process.myUid();
            return !isIgnored(aom, "android:write_clipboard", uid, pkg)
                    && !isIgnored(aom, "android:read_clipboard", uid, pkg);
        } catch (Throwable t) {
            // checkOp 在部分 ROM 上对未声明的 op 会抛异常，检测失败不拦功能。
            LogUtil.w("ClipPermission", "check failed: %s", t.getMessage());
            return true;
        }
    }

    private static boolean isIgnored(AppOpsManager aom, String op, int uid, String pkg) {
        try {
            return aom.checkOp(op, uid, pkg) == AppOpsManager.MODE_IGNORED;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 权限被拒时弹引导；已授权返回 {@code true}，调用方继续原有流程。
     *
     * <p>需要在 Activity 上下文里调用：对话框要 Window token，用 Application 上下文
     * 会直接抛 BadTokenException。非 Activity 上下文一律返回 {@code true}，
     * 退化成原来的静默行为，而不是崩掉。
     */
    static boolean ensureOrGuide(Activity act) {
        if (act == null || act.isFinishing()) return true;
        if (allowed(act)) return true;
        if (guidedThisProcess) return false;
        guidedThisProcess = true;
        try {
            AcDialog.builder(act)
                    .setTitle(R.string.clippermission_001)
                    .setMessage(R.string.clippermission_002)
                    .setNegativeButton(R.string.clippermission_004, null)
                    .setPositiveButton(R.string.clippermission_003, new DialogInterface.OnClickListener() {
                        public void onClick(DialogInterface dialog, int which) {
                            openAppSettings(act);
                        }
                    })
                    .show();
        } catch (Throwable t) {
            // 弹窗失败只记日志，不让复制流程因此崩掉。
            LogUtil.w("ClipPermission", "guide failed: %s", t.getMessage());
            return true;
        }
        return false;
    }

    /**
     * 跳到系统应用详情页。
     *
     * <p>各 ROM 的剪贴板开关位置不统一（HyperOS 在「权限与隐私」，ColorOS 在
     * 「剪贴板管理」），没有能直达的公开 Action，应用详情页是各家都认的入口，
     * 用户从那里进权限项即可。API 9 起可用，4.4.2 上同样有效。
     */
    private static void openAppSettings(Activity act) {
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + act.getPackageName()));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            act.startActivity(i);
        } catch (Throwable t) {
            LogUtil.w("ClipPermission", "open settings failed: %s", t.getMessage());
            try {
                AcToast.showLong(act, Strings.get(R.string.clippermission_005));
            } catch (Throwable ignored) {
                // 连提示都失败就放弃，不能因此崩掉
            }
        }
    }

    /** 供诊断日志判断，不参与引导逻辑。 */
    static boolean canJumpToSettings(Context ctx) {
        if (ctx == null) return false;
        try {
            Intent i = new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            i.setData(Uri.parse("package:" + ctx.getPackageName()));
            return ctx.getPackageManager().resolveActivity(i, PackageManager.MATCH_DEFAULT_ONLY) != null;
        } catch (Throwable t) {
            return false;
        }
    }
}
