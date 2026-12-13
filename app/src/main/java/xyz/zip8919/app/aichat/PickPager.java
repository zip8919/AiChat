package xyz.zip8919.app.aichat;

import android.content.Context;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.widget.HorizontalScrollView;

/**
 * 横向翻页容器：每个功能区占一页，手指左右拖动跟手，松手吸附到最近一页。
 *
 * <p>为什么不直接用 ViewPager：工程不带 support 库，API 19 的 framework 里没有
 * 任何可用的翻页控件，只能自己拿 {@link HorizontalScrollView} 改。
 *
 * <p>为什么不靠惯性滑动自己停在两页之间：{@link HorizontalScrollView} 一次甩动
 * 能滑过好几页，停下来的位置是随机的。这里把 {@link #fling(int)} 置空，松手时按
 * 「拖过的页数 + 拖动方向」自己算目标页再吸附过去，一屏永远只停一页。
 *
 * <p>拖动过程中 {@link OnPageChangedListener} 会按当前滚动位置实时回调，页签高亮
 * 与说明文字跟着走，不会出现「松手后才跳一下」的滞后感。
 */
public class PickPager extends HorizontalScrollView {

    private static final String TAG = "PickPager";

    /** 当前停在哪一页。拖动经过半页就会回调，不等到松手。 */
    public interface OnPageChangedListener {
        void onPageChanged(int page);
    }

    private OnPageChangedListener listener;
    /** 单页宽度。内容区就是整屏宽，由调用方按屏幕宽传进来。 */
    private int pageWidth;
    private int pageCount = 1;
    private int page;
    private boolean swipeEnabled = true;

    private int downX;
    private int downY;
    private boolean dragging;

    public PickPager(Context context) {
        super(context);
        init();
    }

    public PickPager(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public PickPager(Context context, AttributeSet attrs, int defStyle) {
        super(context, attrs, defStyle);
        init();
    }

    private void init() {
        setHorizontalScrollBarEnabled(false);
        setOverScrollMode(OVER_SCROLL_NEVER);
        setFillViewport(true);
    }

    public void setPageWidth(int width) {
        pageWidth = width;
    }

    public void setPageCount(int count) {
        pageCount = count < 1 ? 1 : count;
    }

    public int getPage() {
        return page;
    }

    public void setOnPageChangedListener(OnPageChangedListener l) {
        listener = l;
    }

    /** 生成打码副本期间要锁住翻页，否则半路切走会留下写了一半的缓存目录。 */
    public void setSwipeEnabled(boolean enabled) {
        swipeEnabled = enabled;
    }

    private int width() {
        if (pageWidth > 0) return pageWidth;
        return getWidth();
    }

    /** 页签点击走这里；不动画时用于首次定位。 */
    public void scrollToPage(int target, boolean animate) {
        if (target < 0) target = 0;
        if (target >= pageCount) target = pageCount - 1;
        int w = width();
        if (w <= 0) return;   // 还没量过，onSizeChanged 里会补一次定位
        if (animate) smoothScrollTo(target * w, 0);
        else scrollTo(target * w, 0);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (pageWidth <= 0) pageWidth = w;
        // 布局宽度变了（横竖屏、字号变化）要按新页宽重新定位，否则会停在两页中间
        post(new Runnable() {
            public void run() {
                scrollTo(page * width(), 0);
            }
        });
    }

    @Override
    protected void onScrollChanged(int l, int t, int oldl, int oldt) {
        super.onScrollChanged(l, t, oldl, oldt);
        int w = width();
        if (w <= 0) return;
        int p = Math.round((float) l / w);
        if (p < 0) p = 0;
        if (p >= pageCount) p = pageCount - 1;
        if (p != page) {
            page = p;
            if (listener != null) {
                // 回调发生在布局/滚动过程中（onSizeChanged 里补定位也会走到这里），
                // 监听方要碰 View 树与资源；它一旦抛出，异常会穿过 dispatchTouchEvent
                // 直接杀进程，用户看到的是「滑一下页签就闪退」。兜住并留堆栈，
                // 页签高亮可能没跟上，但手势本身还能继续。
                try {
                    listener.onPageChanged(p);
                } catch (Throwable e) {
                    LogUtil.e(TAG, "onPageChanged " + p + " failed", e);
                }
            }
        }
    }

    @Override
    public boolean onInterceptTouchEvent(MotionEvent ev) {
        if (!swipeEnabled) return false;
        return super.onInterceptTouchEvent(ev);
    }

    @Override
    public boolean onTouchEvent(MotionEvent ev) {
        if (!swipeEnabled) return false;
        int action = ev.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            downX = (int) ev.getX();
            downY = (int) ev.getY();
            dragging = false;
        } else if (action == MotionEvent.ACTION_MOVE) {
            int dx = Math.abs((int) ev.getX() - downX);
            int dy = Math.abs((int) ev.getY() - downY);
            // 横向位移明显大于纵向才算翻页，否则是列表在上下滚
            if (dx > dp(6) && dx > dy) dragging = true;
        }
        boolean handled = super.onTouchEvent(ev);
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            if (dragging) {
                settle((int) ev.getX() - downX);
                dragging = false;
            }
        }
        return handled;
    }

    /**
     * 惯性滑动关掉：{@link HorizontalScrollView} 一次甩动能越过好几页，
     * 停下来是半页还是两页全看速度。这里一律不甩，松手自己吸。
     */
    @Override
    public void fling(int velocityX) {
    }

    /**
     * 松手后该停在哪一页。先按当前滚动位置取整，再看拖动方向：轻扫一下也要能
     * 翻过去，不能因为松手瞬间回弹到原位就白扫一次。
     */
    int pageForSwipe(int dx) {
        int target = page;
        int w = width();
        if (w > 0) target = Math.round((float) getScrollX() / w);
        if (dx < -dp(36)) target = page + 1;
        else if (dx > dp(36)) target = page - 1;
        if (target < 0) target = 0;
        if (target >= pageCount) target = pageCount - 1;
        return target;
    }

    private void settle(int dx) {
        int w = width();
        if (w <= 0) return;
        smoothScrollTo(pageForSwipe(dx) * w, 0);
    }

    private int dp(int value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }
}
