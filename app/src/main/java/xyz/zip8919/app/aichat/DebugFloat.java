package xyz.zip8919.app.aichat;

import android.content.Context;
import android.content.Intent;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.widget.TextView;

/**
 * 调试模式的悬浮球：一个覆盖在应用之上的小圆球，点一下打开抓包记录页。
 *
 * <p><b>为什么不用 Activity + Dialog</b>：悬浮球要压在「任何页面」上面，而且切换
 * 页面时不消失，Activity 做不到。这里用 {@link WindowManager} 挂一个独立的
 * {@code TYPE_PHONE} 窗口。API 26+ 必须换成 {@code TYPE_APPLICATION_OVERLAY}
 * （老类型在 8.0 上直接抛 {@code BadTokenException}）。
 *
 * <p><b>权限</b>：{@code targetSdk 18} 下 {@code SYSTEM_ALERT_WINDOW} 在安装时就已授予，
 * 4.4 词典笔上不需要用户手动去系统设置里开；API 23+ 才需要引导用户打开
 * 「显示在其他应用上层」。这里统一用 {@link #canDraw(Context)} 判断，不行就提示去开。
 *
 * <p><b>拖动与点击</b>：按下超过系统 slop 才算拖动，否则抬起就是点击。点击打开
 * {@link DebugCaptureActivity}（单例入口，已在栈里就拉回前面，不叠新页）。
 *
 * <p><b>样式</b>：球体颜色跟当前外观（深色/浅色）走 {@link ThemeTokens}，默认外观下
 * 用半透明深灰圆球；不依赖 Activity 主题，用 Application Context 创建。
 *
 * <p><b>何时挂、何时摘</b>：{@link #setEnabled(Context, boolean)} 是唯一开关；
 * 开关存 {@link DebugCapture#isEnabled}，进程冷启时 {@link AcApp} 调
 * {@link #restore(Context)} 按开关恢复。所有 WindowManager 调用都包 try：
 * 悬浮窗权限被系统收回时 addView 会抛，不能把进程带崩。
 */
final class DebugFloat {

    private static final String TAG = "DebugFloat";

    /** 球直径（dp）。 */
    private static final int BALL_DP = 44;
    /** 球默认贴右边的边距。 */
    private static final int EDGE_MARGIN_DP = 8;
    /** 球默认在屏幕竖向的位置（占屏高比例）。 */
    private static final float DEFAULT_Y_FRACTION = 0.36f;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static Context appCtx;
    private static View ballView;
    private static WindowManager.LayoutParams ballLp;
    private static WindowManager wm;
    /** 球当前是否挂在窗口上。 */
    private static boolean attached;
    /** 拖动中按下时的坐标减去窗口坐标，用于跟手。 */
    private static float touchDownRawX, touchDownRawY;
    private static int touchDownLpX, touchDownLpY;
    private static boolean dragging;

    /** 监听「有新记录 / 被清空」，用来更新球上的计数小字。 */
    private static final Object CAP_LOCK = new Object();
    private static int pendingRefresh;

    private DebugFloat() {
    }

    // ---------- 开关 ----------

    /**
     * 打开或关闭调试模式：写开关 + 立即挂/摘球。
     * 返回 false 表示要挂球但系统没给悬浮窗权限（调用方去引导用户）。
     */
    static boolean setEnabled(Context ctx, boolean enabled) {
        if (ctx == null) return false;
        DebugCapture.setEnabled(ctx, enabled);
        appCtx = ctx.getApplicationContext();
        if (!enabled) {
            hide();
            return true;
        }
        if (!canDraw(ctx)) return false;
        show();
        return true;
    }

    /** 冷启恢复：开关是开着的就把球挂回来。没权限时不抛、不提示（用户会自己再点开关）。 */
    static void restore(Context ctx) {
        if (ctx == null) return;
        appCtx = ctx.getApplicationContext();
        if (!DebugCapture.isEnabled(ctx)) return;
        if (!canDraw(ctx)) return;
        show();
    }

    /**
     * 当前是否允许画悬浮窗。
     * API 23+ 才需要 {@code Settings.canDrawOverlays}；4.4 直接看安装时权限。
     */
    static boolean canDraw(Context ctx) {
        if (ctx == null) return false;
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                return Settings.canDrawOverlays(ctx);
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 打开系统里「显示在其他应用上层」的授权页。4.4 上没这个入口，直接返回 false。 */
    static boolean openOverlaySettings(Context ctx) {
        if (ctx == null) return false;
        try {
            if (Build.VERSION.SDK_INT >= 23) {
                Intent it = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        android.net.Uri.parse("package:" + ctx.getPackageName()));
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                ctx.startActivity(it);
                return true;
            }
            // 4.4 没有悬浮窗权限页：退到本应用的系统信息页，用户可在那里看权限
            Intent it = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:" + ctx.getPackageName()));
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            ctx.startActivity(it);
            return true;
        } catch (Throwable t) {
            LogUtil.w(TAG, "openOverlaySettings failed: %s", t.getMessage());
            return false;
        }
    }

    // ---------- 挂 / 摘 ----------

    private static void show() {
        if (attached) return;
        if (appCtx == null) return;
        try {
            wm = (WindowManager) appCtx.getSystemService(Context.WINDOW_SERVICE);
            if (wm == null) return;
            if (ballView == null) ballView = buildBall(appCtx);
            if (ballLp == null) ballLp = buildLp(appCtx);
            try {
                wm.addView(ballView, ballLp);
            } catch (Throwable t) {
                // Android 8.0 起用 TYPE_PHONE 会 BadTokenException？不，是权限被收走；
                // 这里最稳的办法是用 TYPE_APPLICATION_OVERLAY 重试一次
                if (Build.VERSION.SDK_INT >= 26) {
                    try {
                        ballLp.type = WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
                        wm.addView(ballView, ballLp);
                    } catch (Throwable t2) {
                        LogUtil.w(TAG, "addView retry failed: %s", t2.getMessage());
                        return;
                    }
                } else {
                    LogUtil.w(TAG, "addView failed: %s", t.getMessage());
                    return;
                }
            }
            attached = true;
            updateBadge();
        } catch (Throwable t) {
            LogUtil.w(TAG, "show failed: %s", t.getMessage());
        }
    }

    private static void hide() {
        if (!attached || wm == null || ballView == null) {
            attached = false;
            return;
        }
        try {
            wm.removeView(ballView);
        } catch (Throwable t) {
            LogUtil.w(TAG, "removeView failed: %s", t.getMessage());
        }
        attached = false;
    }

    private static WindowManager.LayoutParams buildLp(Context ctx) {
        int type = Build.VERSION.SDK_INT >= 26
                ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                : WindowManager.LayoutParams.TYPE_PHONE;
        int ball = dp(ctx, BALL_DP);
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                ball,
                ball,
                type,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
        int screenH = ctx.getResources().getDisplayMetrics().heightPixels;
        lp.x = screenW - ball - dp(ctx, EDGE_MARGIN_DP);
        lp.y = (int) (screenH * DEFAULT_Y_FRACTION);
        return lp;
    }

    private static View buildBall(Context ctx) {
        final TextView tv = new TextView(ctx);
        tv.setGravity(Gravity.CENTER);
        tv.setIncludeFontPadding(false);
        tv.setText(Strings.get(R.string.debugcapture_020));
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setPadding(dp(ctx, 2), dp(ctx, 2), dp(ctx, 2), dp(ctx, 2));
        int bg = ThemeTokens.getSafe(ctx, ThemeTokens.AC_PRIMARY);
        int fg = 0xFFFFFFFF;
        try {
            AppearanceManager m = AppearanceManager.getInstance(ctx);
            boolean dark = m != null && m.isDark();
            bg = ThemeTokens.get(ctx, ThemeTokens.AC_PRIMARY, dark);
            fg = ThemeTokens.get(ctx, ThemeTokens.AC_SURFACE, dark);
        } catch (Throwable ignored) {
        }
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(bg);
        g.setStroke(Math.max(1, dp(ctx, 1)), 0x66FFFFFF);
        tv.setBackgroundDrawable(g);
        tv.setTextColor(fg);

        tv.setOnTouchListener(new View.OnTouchListener() {
            private final int slop = ViewConfiguration.get(tv.getContext()).getScaledTouchSlop();
            private boolean moved;

            public boolean onTouch(View v, MotionEvent ev) {
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        moved = false;
                        dragging = false;
                        touchDownRawX = ev.getRawX();
                        touchDownRawY = ev.getRawY();
                        if (ballLp == null) ballLp = buildLp(v.getContext());
                        touchDownLpX = ballLp.x;
                        touchDownLpY = ballLp.y;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (ballLp == null || wm == null) return true;
                        float dx = ev.getRawX() - touchDownRawX;
                        float dy = ev.getRawY() - touchDownRawY;
                        if (!moved && (Math.abs(dx) > slop || Math.abs(dy) > slop)) {
                            moved = true;
                            dragging = true;
                        }
                        if (moved) {
                            ballLp.x = touchDownLpX + (int) dx;
                            ballLp.y = touchDownLpY + (int) dy;
                            try {
                                wm.updateViewLayout(v, ballLp);
                            } catch (Throwable ignored) {
                            }
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (moved) {
                            // 松手后吸到左右最近的边，避免球悬在中间挡住内容
                            snapToEdge(v);
                            dragging = false;
                            return true;
                        }
                        dragging = false;
                        openCapture(v.getContext());
                        return true;
                    case MotionEvent.ACTION_CANCEL:
                        dragging = false;
                        return true;
                    default:
                        return false;
                }
            }
        });
        return tv;
    }

    /** 松手后把球吸到离得近的那一边。 */
    private static void snapToEdge(View v) {
        if (ballLp == null || wm == null || appCtx == null) return;
        try {
            int screenW = appCtx.getResources().getDisplayMetrics().widthPixels;
            int ball = dp(appCtx, BALL_DP);
            int margin = dp(appCtx, EDGE_MARGIN_DP);
            int centerX = ballLp.x + ball / 2;
            ballLp.x = centerX < screenW / 2 ? margin : screenW - ball - margin;
            int screenH = appCtx.getResources().getDisplayMetrics().heightPixels;
            if (ballLp.y < 0) ballLp.y = 0;
            if (ballLp.y > screenH - ball) ballLp.y = screenH - ball;
            wm.updateViewLayout(v, ballLp);
        } catch (Throwable t) {
            LogUtil.w(TAG, "snapToEdge failed: %s", t.getMessage());
        }
    }

    private static void openCapture(Context ctx) {
        try {
            Intent it = new Intent(ctx, DebugCaptureActivity.class);
            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            ctx.startActivity(it);
        } catch (Throwable t) {
            LogUtil.w(TAG, "openCapture failed: %s", t.getMessage());
        }
    }

    // ---------- 计数小字 ----------

    /** 记录变化（新添 / 清空）后刷新球上的小字。任意线程可调。 */
    static void onCaptureChanged() {
        if (appCtx == null) return;
        synchronized (CAP_LOCK) {
            if (pendingRefresh > 0) return;
            pendingRefresh = 1;
        }
        MAIN.post(new Runnable() {
            public void run() {
                synchronized (CAP_LOCK) {
                    pendingRefresh = 0;
                }
                updateBadge();
            }
        });
    }

    private static void updateBadge() {
        if (!attached || ballView == null || appCtx == null) return;
        final Context ctx = appCtx;
        // 读磁盘放后台：每次记录都会触发，最多 60 个 JSON 文件，主线程承担不起
        Thread t = new Thread(new Runnable() {
            public void run() {
                int n;
                try {
                    n = DebugCapture.list(ctx).size();
                } catch (Throwable e) {
                    return;
                }
                final int count = n;
                MAIN.post(new Runnable() {
                    public void run() {
                        if (!attached || ballView == null) return;
                        try {
                            TextView tv = (TextView) ballView;
                            tv.setText(count > 0
                                    ? Strings.get(R.string.debugcapture_021, count)
                                    : Strings.get(R.string.debugcapture_020));
                        } catch (Throwable ignored) {
                        }
                    }
                });
            }
        }, "aichat-debug-badge");
        t.setDaemon(true);
        t.start();
    }

    private static int dp(Context ctx, int v) {
        return (int) (v * ctx.getResources().getDisplayMetrics().density + 0.5f);
    }
}
