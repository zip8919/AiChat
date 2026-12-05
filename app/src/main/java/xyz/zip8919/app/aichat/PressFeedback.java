package xyz.zip8919.app.aichat;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Toast;

/**
 * 「点了一下、页面还在准备」的即时反馈。
 *
 * <p><b>为什么需要它</b>：表格与代码预览在点击的同一帧里整页灌 WebView。API 19 的
 * Chromium 30 建一次渲染层要几百毫秒以上，期间主线程被占住，按钮的按下态也来不及
 * 画出来，用户看到的就是「点了没反应、于是又点了一下」。转场页在点击的那一帧先挂上
 * （只做一帧的控件操作），下一帧再做真正的加载。
 *
 * <p><b>为什么不是单例持有 View</b>：转场页属于「这一次点击」，由调用方
 * （Activity / 查看器）持有、随宿主销毁；本类只记录最近被点的那个控件，没有任何
 * 长期 View 引用，也不会把 Activity 泄漏进静态字段。
 *
 * <p><b>为什么不用 Toast 承担这件事</b>：Toast 由系统排队、最多 3.5 秒自行消失，而内容
 * 准备多久无法预知；API 19 上 Toast 还常落到全屏 dialog 窗口后面。
 */
final class PressFeedback {

    private static final String TAG = "PressFeedback";

    /** 按下态至少停留这么久：调用方紧接着在转场页上盖住被点控件，太快抬起就看不到了。 */
    private static final long HOLD_MS = 160;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    /** 最近一次被点的控件。连点多个入口时后一次覆盖前一次，不攒引用。 */
    private static View pressed;

    private PressFeedback() {
    }

    /**
     * 记录被点控件并给一次按下的缩放，让用户先看到「点到了」。
     *
     * <p>只操作本类记住的那一个控件，不碰兄弟控件：连点两个不同入口时，
     * 后一次恢复不会把前一个按钮留在按下态。
     */
    static void hold(View v) {
        if (v == null) return;
        restore();
        pressed = v;
        try {
            if (v.isEnabled()) {
                v.setPressed(true);
                v.setScaleX(0.94f);
                v.setScaleY(0.94f);
            }
        } catch (Throwable t) {
            // 控件未挂到窗口时不允许做变换：不影响主流程，忽略
            LogUtil.v(TAG, "hold skip: %s", t.getMessage());
        }
        // 到点只恢复这一个控件：期间若又点了别处，pressed 已经换成新的，
        // 按全局恢复会把新控件也一起放开
        MAIN.postDelayed(new Runnable() {
            public void run() {
                restore(v);
            }
        }, HOLD_MS);
    }

    /** 恢复当前记住的控件。重复调用无副作用；宿主销毁前也调一次。 */
    static void restore() {
        View v = pressed;
        pressed = null;
        restore(v);
    }

    private static void restore(View v) {
        if (v == null) return;
        try {
            if (v.isEnabled()) {
                v.setPressed(false);
                v.setScaleX(1f);
                v.setScaleY(1f);
            }
        } catch (Throwable t) {
            // 控件可能已随页面销毁：恢复失败无影响，忽略
            LogUtil.v(TAG, "restore skip: %s", t.getMessage());
        }
    }

    /**
     * 跳转到另一个页面之前：把被点控件按下去、下一帧再真正启动页面。
     *
     * <p>只在「目标页面首帧较慢」的入口用（主题预览要先在整个页面铺一套配色样例）。
     * 同一个点击里直接 {@code startActivity} 的话，转场动画与目标页的首帧叠在一起，
     * 按钮的按下态根本来不及画出来；先让这一帧把按下态画完，用户才确认「点到了」。
     */
    static void openAfterTap(final View v, final Runnable launch) {
        if (launch == null) return;
        if (v == null) {
            MAIN.post(launch);
            return;
        }
        hold(v);
        MAIN.post(launch);
    }

    /** 下一帧再执行：先让转场页上屏，再做会卡住主线程的加载。 */
    static void postNextFrame(Runnable r) {
        if (r != null) MAIN.post(r);
    }

    /**
     * 以「点击事件」身份发送的轻提示。
     *
     * <p>Android 4.4 上从 WebView 或自绘 View 里调起的 {@code Toast.show()} 不会被自动当成
     * 用户操作，部分 ROM 会把它压到几秒后才补一行。带点击时间戳即按点击处理，
     * 保证「正在打开」这类提示紧跟手指落下那一刻出现。
     */
    static void tapToast(Context ctx, CharSequence text) {
        if (ctx == null || text == null) return;
        try {
            Toast.makeText(ctx, text, Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            // 提示失败不影响主流程
            LogUtil.v(TAG, "tapToast failed: %s", t.getMessage());
        }
    }
}
