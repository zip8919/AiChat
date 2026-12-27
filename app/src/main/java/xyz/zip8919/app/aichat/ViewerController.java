package xyz.zip8919.app.aichat;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.RelativeLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 全屏预览器：图片 / 表格 / HTML·SVG 代码，三种模式共用
 * {@code R.layout.dialog_image_viewer} 的骨架与同一套缩放、旋转、背景 JS。
 *
 * <p>从 MainActivity 抽出（约 830 行）。原先这些状态直接躺在 Activity 字段里：
 * 三个 AlertDialog、三个 WebView、三份旋转角/背景色、当前图片列表，
 * Activity 的 onDestroy 完全不知道它们的存在，只能靠 WebView 自己回收。
 * 现在由本类独占持有，生命周期收敛到 {@link #destroy()} 一处。
 *
 * <p>加载反馈统一在这里收口：四类查看器共用布局里的 {@code viewer_loading} 提示条（转圈 +
 * 说明），首次打开在对话框弹出那一刻就显示，页面出画后淡出；图片翻页 / 旋转再显示一次。
 * 页面（聊天页 / 只读页）自己已经把被点元素换成转圈的，这里不再重复闪一遍，见
 * {@link #pageBusy}。提示条与遮罩的颜色取主题主色与页面底色，深色、浅色都不会糊成一块。
 *
 * <p>注意：页面里的 CSS 类名（viewer-rot / preview-wrap / table-wrap / img-cell）
 * 和 JS 函数名（viewerZoom / viewerSetBg）被内联脚本与聊天页共享，改动会连带
 * 破坏已渲染消息里的按钮绑定，不要重命名。
 */
final class ViewerController {

    private static final String TAG = "ViewerController";

    /**
     * 预览页顶部工具栏（viewer_top_left / viewer_close 各 44dp + 4dp 边距）的高度。
     * 预览 WebView 铺满整个 dialog，页面内容必须下移这么多，否则会被工具栏盖住。
     */
    private static final int TOOLBAR_INSET_PX = 52;

    /** 点击到查看器执行之间超过这么久，就当作页面没有接管等待反馈（见 {@link #pageBusy}）。 */
    private static final long PAGE_BUSY_WINDOW_MS = 1500;

    /**
     * 打开提示的兜底时长。页面出画正常时 {@code onPageFinished} 早就把它收掉了，
     * 这个值只对「页面没出来 / 回调没来」生效；给到 8 秒是为了不误伤大文件与慢机。
     */
    private static final long LOADING_WATCHDOG_MS = 8000;

    private final Activity activity;

    // ---- 图片查看器状态 ----
    private AlertDialog imageDialog;
    private WebView imageWebView;
    private TextView imageCounter;
    private Button imagePrev, imageNext;
    /** 工具栏「源码」按钮：仅公式位图可见。 */
    private Button imageSourceBtn;
    private List<ImageInfo> imageList;
    private int imageIndex;
    private int imageRotation;

    // ---- 统一背景色（ARGB）----
    // 四类查看器共用一份，由 ViewerBg 持久化。用户手动选过色后全局生效；
    // 旋转 / 重新 load / 重开查看器都从这里读，不再回到按类型给的默认值。
    private int bgColor = ViewerBg.DEFAULT;

    // ---- 表格查看器状态 ----
    private AlertDialog tableDialog;
    private WebView tableWebView;
    private int tableRotation;
    /** 当前表格 HTML（切换背景明暗时需要重建页面）。 */
    private String tableHtml;

    // ---- 代码预览状态 ----
    private AlertDialog codeDialog;
    private WebView codeWebView;
    private int codeRotation;
    private String codeLang;
    private String codeText;

    // ---- 文件查看器状态（附件「查看文件」）----
    private AlertDialog docDialog;
    private WebView docWebView;
    private int docRotation;
    private String docName;
    private String docLang;
    /** 完整正文：预览/运行永远用完整版，截断只影响「源码」这一屏。 */
    private String docCode;
    private boolean docSourceMode;
    /** 文档 HTML 构建代际：后台构建完成时若已被更新的请求取代，直接丢弃。 */
    private int docLoadSeq;
    private Button docPreviewBtn;
    /** 文件查看器的「运行」按钮（JS 等脚本文件）；与「预览 / 源码」切换位分开。 */
    private Button docOpenJsBtn;

    // ---- 加载提示 ----
    // 四类查看器共用一个提示条：构建 HTML（后台线程跑 Markdown / 高亮）与 WebView
    // 首次渲染之间有几秒空白，不看提示用户会以为没点上。每个 dialog 各持一份引用，
    // 关闭时随 dialog 一起丢弃，不跨实例复用。
    //
    // 类型是 View 而不是 TextView：布局里 viewer_loading 是「转圈 + 文字」的
    // LinearLayout 容器。按 TextView 接收会在 findViewById 处抛 ClassCastException，
    // 结果是图片预览弹「查看图片失败」、表格/代码/附件预览直接闪退。
    private View imageLoading, tableLoading, codeLoading, docLoading;
    /** 首次加载完成后，旋转等重载不再重复弹提示。 */
    private boolean imageShownOnce, tableShownOnce, codeShownOnce, docShownOnce;
    /**
     * 这一次加载的提示起点。只认 {@code onPageFinished} 且晚于它的回调，
     * 用来挡掉「上一次加载迟到的完成回调」把新加载的提示提前收掉。
     */
    private long imageLoadAt, tableLoadAt, codeLoadAt, docLoadAt;
    /**
     * 聊天页 / 只读页里点图片或表格的时间。页面在点击那一刻就已经切到「打开中」，
     * 这里只用来判断第一张能否复用那段等待：点击到 Java 真正执行通常只差几毫秒。
     */
    private long imageTapAt, tableTapAt;
    /** 代码预览的点击时间与发起页面（同图片 / 表格，用于 pageBusy 与出画后收圈）。 */
    private long codeTapAt;
    private WebView codePage;
    /** 文件查看器的点击时间与发起页面：附件卡片点开时页面已换成转圈，出画 / 关闭都要收。 */
    private long docTapAt;
    private WebView docPage;
    /**
     * 这一轮加载「开始构建页面」的时刻。重载（旋转、切换预览）时 {@code onPageFinished}
     * 只认晚于它的回调，而这个时间戳同时是 {@link #armLoadingWatchdog} 的起点。
     */
    /**
     * 加载兜底：页面迟迟不出画就把提示收掉，并通知页面把「打开中」转圈也恢复。
     *
     * <p>只收提示条是不够的：onPageFinished 一直不来时，被点的图片 / 表格 / 附件卡片
     * 还是转圈状态，用户看到的就是「一直转圈」。提示条能收，页面上的圈也必须能收。
     */
    private final Runnable imageWatchdog = new Runnable() {
        public void run() {
            // 远程图下载还没回来：保留提示条，等下载线程回来后重新计时，
            // 免得网速慢时转圈先消失、画面还空着。
            if (imageList != null && imageIndex >= 0 && imageIndex < imageList.size()) {
                ImageInfo info = imageList.get(imageIndex);
                if (info != null && info.remote && info.loading) {
                    loadingWatchdog.postDelayed(this, LOADING_WATCHDOG_MS);
                    return;
                }
            }
            endLoading(imageLoading);
            releasePageBusy(imagePage);
        }
    };
    private final Runnable tableWatchdog = new Runnable() {
        public void run() { endLoading(tableLoading); releasePageBusy(tablePage); }
    };
    private final Runnable codeWatchdog = new Runnable() {
        public void run() { endLoading(codeLoading); releasePageBusy(codePage); }
    };
    private final Runnable docWatchdog = new Runnable() {
        public void run() { endLoading(docLoading); releasePageBusy(docPage); }
    };
    /** 兜底计时统一走这一个 Handler：同一次重新计时才能把上一次的回调撤掉。 */
    private final Handler loadingWatchdog = new Handler(Looper.getMainLooper());
    /** 发起点击的页面，对话框关闭时通知它收起「打开中」状态；不是从页面点进来的为 null。 */
    private WebView imagePage, tablePage;

    ViewerController(Activity activity) {
        this.activity = activity;
    }

    /** 图片项的数据载体，由聊天页 JS 传过来的 JSON 反序列化。 */
    private static final class ImageInfo {
        String src;
        String alt;
        String svg;   // 纯矢量 SVG 的原始标记（模型生成）
        String type;  // "raster" 或 "svg"
        /** 公式位图：查看页在位图下方显示 LaTeX 源码（alt 即原文）。 */
        boolean math;
        /** 远程图：src 里还是 http(s) 地址，出画前先下载并转成 data URI。 */
        boolean remote;
        /** 远程图下载中，阻止翻页回来重复起下载线程。 */
        boolean loading;
        /** 远程图下载失败；查看页给出失败提示，不再反复重试。 */
        boolean failed;
        String errorMsg;
    }

    // ==================== 图片 ====================

    void showImage(int index, String imagesJson) {
        showImage(index, imagesJson, 0L);
    }

    /**
     * @param tappedAt 用户在页面上点下图片的时间（{@link System#currentTimeMillis()}），
     *                 不给则按「刚刚点过」处理
     */
    void showImage(int index, String imagesJson, long tappedAt) {
        showImage(index, imagesJson, tappedAt, null);
    }

    /**
     * @param page 发起点击的页面（聊天页 / 只读页）。非空时，第一张出画后通知它收起
     *             「打开中」转圈；为空表示不是从页面点进来的，页面上没有要恢复的东西
     */
    void showImage(int index, String imagesJson, long tappedAt, final WebView page) {
        LogUtil.i(TAG, "showImage: idx=%d jsonLen=%d",
                index, imagesJson == null ? -1 : imagesJson.length());
        if (imageDialog != null && imageDialog.isShowing()) {
            imageDialog.dismiss();
        }

        List<ImageInfo> images = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(imagesJson);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject obj = arr.getJSONObject(i);
                ImageInfo info = new ImageInfo();
                info.src = obj.optString("src", "");
                info.alt = obj.optString("alt", "");
                info.type = obj.optString("type", "raster");
                info.svg = obj.optString("svg", "");
                info.math = obj.optBoolean("math", false);
                info.remote = obj.optBoolean("remote", false);
                if (info.remote || info.src.startsWith("http://") || info.src.startsWith("https://")) {
                    info.remote = (info.src != null && (info.src.startsWith("http://")
                            || info.src.startsWith("https://")));
                }
                images.add(info);
            }
        } catch (Exception e) {
            AcToast.show(activity, Strings.get(R.string.viewercontroller_001));
            releasePageBusy(page);
            return;
        }

        if (images.isEmpty() || index < 0 || index >= images.size()) {
            AcToast.show(activity, Strings.get(R.string.viewercontroller_002));
            releasePageBusy(page);
            return;
        }

        imageList = images;
        imageIndex = index;
        imageRotation = 0;
        // 默认背景：SVG 多为透明底深色线条，用白底；位图用黑底；公式位图用正文底色。
        // 用户手动选过色后（ViewerBg 持久化）一律用那个色，旋转/重载/重开都不再回退。
        // 默认背景：图片按 SVG / 位图 / 公式各自取；表格 / 代码 / 文件查看器未手动选过时
        // 跟外观明暗走（深色用主题代码底色），用户选过背景色后一律以所选为准。
        ImageInfo first = images.get(index);
        bgColor = ViewerBg.effective(activity, defaultViewerBg(first));

        View view = activity.getLayoutInflater().inflate(R.layout.dialog_image_viewer, null);
        imageWebView = (WebView) view.findViewById(R.id.viewer_webview);
        imageCounter = (TextView) view.findViewById(R.id.viewer_counter);
        imageLoading = view.findViewById(R.id.viewer_loading);
        imageShownOnce = false;
        imagePrev = (Button) view.findViewById(R.id.viewer_prev);
        imageNext = (Button) view.findViewById(R.id.viewer_next);
        Button zoomOut = (Button) view.findViewById(R.id.viewer_zoom_out);
        Button zoomIn = (Button) view.findViewById(R.id.viewer_zoom_in);
        Button rotate = (Button) view.findViewById(R.id.viewer_rotate);
        Button reset = (Button) view.findViewById(R.id.viewer_reset);
        Button bgToggle = (Button) view.findViewById(R.id.viewer_bg_toggle);
        Button close = (Button) view.findViewById(R.id.viewer_close);
        // 「源码」按钮：点开后弹一个小菜单，里面对公式位图才有「公式源代码」一项。
        // 不复用 viewer_preview：那是文件查看器专用的「预览 / 源码」切换位，改文案
        // 会串到另一条链路。
        configureWebView(imageWebView, bgColor);
        bindLoadingDismiss(imageWebView, imageLoading, new LoadClock() {
            public long at() { return imageLoadAt; }
        }, new Runnable() {
            // 第一张画出第一帧再恢复页面：用户从「缩略图转圈」直接进到全屏图，中间不闪
            public void run() { releasePageBusy(imagePage); }
        });
        final Button sourceBtn = (Button) view.findViewById(R.id.viewer_source);
        imageSourceBtn = sourceBtn;
        if (sourceBtn != null) {
            sourceBtn.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { openImageActions(sourceBtn); }
            });
        }

        imagePrev.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (imageIndex > 0) {
                    imageIndex--;
                    reloadImageWithHint();
                }
            }
        });
        imageNext.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (imageList != null && imageIndex < imageList.size() - 1) {
                    imageIndex++;
                    reloadImageWithHint();
                }
            }
        });
        zoomOut.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { evalJs(imageWebView, "viewerZoom(0.8)"); }
        });
        zoomIn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { evalJs(imageWebView, "viewerZoom(1.25)"); }
        });
        rotate.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                imageRotation = (imageRotation + 90) % 360;
                reloadImageWithHint();
            }
        });
        reset.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                imageRotation = 0;
                reloadImageWithHint();
            }
        });
        bgToggle.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { openBgPicker(); }
        });
        bindExport(view, imageWebView, "image", new ViewerExport.DirectSource() {
            public String get() { return currentBitmapSource(); }
        });
        close.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (imageDialog != null) imageDialog.dismiss();
            }
        });
        // 转圈兜底：图片没解码出来、页面也没能出画时，到点把转圈收掉（见 armLoadingWatchdog）
        armLoadingWatchdog(imageLoading, imageWatchdog);

        final AlertDialog dlg = AcDialog.builder(activity)
                .setView(view)
                .setCancelable(true)
                .create();
        // 捕获创建时的引用：dismiss() 的回调是 post 到主线程执行的，用户关掉预览
        // 后立刻点开另一张图时，这个回调会落在新实例创建之后。若按字段清理，
        // 被销毁的是新 WebView、被置空的是新 dialog —— 表现为白屏且关不掉。
        final WebView ownedWv = imageWebView;
        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            public void onDismiss(DialogInterface dialog) {
                if (ownedWv != null) {
                    try { ownedWv.destroy(); } catch (Exception ignored) {}
                }
                if (imageWebView == ownedWv) imageWebView = null;
                if (imageDialog == dlg) {
                    imageDialog = null;
                    imageList = null;
                    imageSourceBtn = null;
                    imageLoading = null;
                    // 查看器已经关掉：页面上的转圈再没有后续，直接恢复成原内容
                    releasePageBusy(imagePage);
                    imagePage = null;
                }
            }
        });
        imageDialog = dlg;
        imageDialog.getWindow().setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        imageDialog.getWindow().setBackgroundDrawable(new ColorDrawable(bgColor));
        // 照片翻页、旋转都要重新解码整页，先给提示：点下去那一刻就有转圈，
        // 翻到下一张也不会先闪一下空白。背景取自窗口底色，恰好盖住
        // 「按钮压下去了、页面还没画」的这段空档。
        imageLoading.setBackgroundDrawable(dimBackdrop());
        setLoadingText(imageLoading, R.string.viewercontroller_014);
        tintSpinner(imageLoading, 0xFFFFFFFF);
        // Activity 已结束还 show()：WindowManager$BadTokenException，主线程未捕获 = 闪退。
        // JS 桥回调是延迟派发的，点完「放大」立刻按返回就会走到这里（表格那条
        // 调用链在 MainActivity 侧还没有 try/catch 兜着）。
        if (activity.isFinishing() || activity.isDestroyed()) {
            releasePageBusy(page);
            return;
        }
        try {
            imageDialog.show();
        } catch (Throwable t) {
            LogUtil.w(TAG, "imageDialog.show failed: " + t.getMessage());
            releasePageBusy(page);
            return;
        }
        imageTapAt = tappedAt > 0 ? tappedAt : System.currentTimeMillis();
        // 点击那一下的反馈。页面若不接管，转场由这里给出；页面已接管时，整段等待
        // 早已有转圈，dialog 直接出第一张，不重复闪一下。
        if (pageBusy(imageTapAt, imageLoading)) deferredPageBusy(imageLoading);
        else pulseLoading(imageLoading);
        imagePage = page;
        loadAfterLayout(imageWebView, new Runnable() {
            public void run() { loadCurrentImage(); }
        });
    }

    /**
     * 图片查看器的默认底色。
     *
     * <p>公式位图是透明底、字色随主题（浅色主题接近黑，深色主题接近白），
     * 原先按位图统一给黑底，浅色主题下就是黑字落在黑底上——点开只看得到一整块黑，
     * 用户会以为图片没加载出来。这里给公式用正文底色，与聊天页里看到的一致。
     */
    private int defaultViewerBg(ImageInfo info) {
        if (info != null && info.math) {
            try {
                AppearanceManager am = AppearanceManager.getInstance();
                if (am != null) {
                    boolean dark = am.isDark();
                    // 强制不透明：导出 JPEG 要拿它铺底，半透明会出黑块
                    return am.getEffectiveColor(ThemeTokens.AC_SURFACE, dark) | 0xFF000000;
                }
            } catch (Throwable ignored) {
            }
            return 0xFFFFFFFF;
        }
        return info != null && "svg".equals(info.type) ? 0xFFFFFFFF : 0xFF000000;
    }

    private void loadCurrentImage() {
        if (imageList == null || imageCounter == null || imageWebView == null) return;

        ImageInfo info = imageList.get(imageIndex);
        LogUtil.d(TAG, "loadCurrentImage: idx=%d/%d type=%s remote=%s src=%s",
                imageIndex, imageList.size(), info.type, info.remote, LogUtil.preview(info.src, 120));
        // 未手动选过背景时逐张取默认色：从照片翻到公式（或反过来）不能沿用上一张的
        // 黑底/白底，否则公式在浅色主题下又变成黑字黑底。
        if (ViewerBg.get(activity) == ViewerBg.UNSET) {
            int want = defaultViewerBg(info);
            if (want != bgColor) {
                bgColor = want;
                if (imageDialog != null && imageDialog.getWindow() != null) {
                    imageDialog.getWindow().setBackgroundDrawable(new ColorDrawable(want));
                }
                if (imageWebView != null) imageWebView.setBackgroundColor(want);
            }
        }
        imageCounter.setText((imageIndex + 1) + "/" + imageList.size());
        imagePrev.setEnabled(imageIndex > 0);
        imageNext.setEnabled(imageIndex < imageList.size() - 1);
        // 只有公式位图才有源码可看：翻到普通图片时按钮自动收起，不和缩放、
        // 旋转挤在同一排。
        bindMathSource(info);
        if (info.failed) {
            showImageHtml(info);
            return;
        }
        if (info.remote) {
            loadRemoteImage(info);
            return;
        }
        showImageHtml(info);
    }

    /**
     * 图片搜索结果是远程地址：先把原图下载并转成 data URI，再按本地图渲染。
     *
     * <p>查看器页面用 {@code loadDataWithBaseURL(null,…)}（origin 为 null），
     * 直接把 http 地址塞给 {@code <img>} 会被当跨源资源拦掉；同时下载要放到
     * 后台线程，否则点开那一下主线程卡住。下载完成后写回同一份 ImageInfo，
     * 之后翻回来直接复用，不再重复下载。
     */
    private void loadRemoteImage(final ImageInfo info) {
        if (info.loading) {
            pulseLoading(imageLoading);
            return;
        }
        info.loading = true;
        imageLoadAt = markLoadBegin(imageLoading, imageWatchdog);
        pulseLoading(imageLoading);
        final String url = info.src;
        final List<ImageInfo> list = imageList;
        final int myIndex = imageIndex;
        new Thread(new Runnable() {
            public void run() {
                String got = null;
                String err = null;
                try {
                    got = AttachmentFiles.remoteToDataUri(url, 1600);
                } catch (Exception e) {
                    err = e.getMessage();
                } catch (OutOfMemoryError e) {
                    err = Strings.get(R.string.mainactivity_090);
                }
                final String data = got;
                final String error = err;
                loadingWatchdog.post(new Runnable() {
                    public void run() {
                        info.loading = false;
                        boolean current = imageDialog != null && imageList == list
                                && imageIndex == myIndex;
                        if (data != null) {
                            info.src = data;
                            info.remote = false;
                            info.failed = false;
                            if (current) loadCurrentImage();
                        } else {
                            info.failed = true;
                            info.errorMsg = error;
                            if (current) loadCurrentImage();
                            if (activity != null && !activity.isFinishing()
                                    && !activity.isDestroyed()) {
                                AcToast.showLong(activity, Strings.get(R.string.mainactivity_091,
                                        error == null ? Strings.get(R.string.viewercontroller_019) : error));
                            }
                        }
                    }
                });
            }
        }, "aichat-image-remote").start();
    }

    /** 把当前 ImageInfo 画进查看器 WebView（本地图、公式、SVG 或失败提示）。 */
    private void showImageHtml(ImageInfo info) {
        if (imageWebView == null) return;
        imageLoadAt = markLoadBegin(imageLoading, imageWatchdog);
        imageShownOnce = true;

        String bgColor = ViewerBg.hex(ViewerController.this.bgColor);
        String rotateCss = rotateTransform(imageRotation);

        String html;
        if (info.failed) {
            String msg = Strings.get(R.string.viewercontroller_019);
            String detail = info.errorMsg == null ? "" : info.errorMsg;
            html = "<!DOCTYPE html><html><head>" +
                    "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0,user-scalable=yes\">" +
                    "<style>" +
                    "*{margin:0;padding:0;}" +
                    "html,body{width:100%;height:100%;background:" + bgColor + ";overflow:auto;}" +
                    "body{display:table;}" +
                    ".fail-cell{display:table-cell;vertical-align:middle;text-align:center;padding:24px;" +
                    "color:#E6EDF3;font-size:14px;line-height:1.6;}" +
                    ".fail-sub{display:block;margin-top:6px;font-size:12px;opacity:.8;}" +
                    "</style></head><body>" +
                    "<div class=\"fail-cell\">" + Html.esc(msg) +
                    (detail.length() > 0 ? "<span class=\"fail-sub\">" + Html.esc(detail) + "</span>" : "") +
                    "</div></body></html>";
        } else if ("svg".equals(info.type) && info.svg != null && !info.svg.isEmpty()) {
            // 纯矢量 SVG：不做 flex 居中，自然流式并可滚动
            String svgHtml = info.svg;
            html = "<!DOCTYPE html><html><head>" +
                    "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0,user-scalable=yes\">" +
                    "<style>" +
                    "*{margin:0;padding:0;}" +
                    "html,body{width:100%;min-height:100%;background:" + bgColor + ";" +
                    "overflow:auto;-webkit-transform-origin:0 0;transform-origin:0 0;}" +
                    ".svg-wrap{width:100%;max-width:100%;" + rotateCss + "}" +
                    ".svg-wrap svg{width:100%;height:auto;max-width:100%;display:block;}" +
                    "</style>" +
                    "<script>var vZoom=1;function viewerZoom(f){vZoom=Math.min(5,Math.max(0.1,vZoom*f));" +
                    "var t='scale('+vZoom+')';" +
                    "document.body.style.webkitTransform=t;document.body.style.transform=t;}" +
                    ViewerBg.SET_BG_JS + "</script>" +
                    "</head><body>" +
                    "<div class=\"svg-wrap\">" + svgHtml + "</div>" +
                    "</body></html>";
        } else {
            // 位图。图片装在一个按旋转轴交换过尺寸的盒子里：90/270 时可用宽度
            // 是视口高度，否则宽公式（如 400x42）会被压到 226px 视口的 95%，
            // 再被 rotate 变换裁掉——即"旋转后被截断"。
            String src = MessageHtmlRenderer.escAttr(info.src);
            String alt = MessageHtmlRenderer.escAttr(info.alt);
            boolean swapped = (imageRotation == 90 || imageRotation == 270);
            int boxW = swapped ? imageWebView.getHeight() : imageWebView.getWidth();
            int boxH = swapped ? imageWebView.getWidth() : imageWebView.getHeight();
            if (boxW <= 0) boxW = 226;
            if (boxH <= 0) boxH = 871;
            float fill = swapped ? 0.62f : 0.95f;
            int maxW = Math.max(1, (int) (boxW * fill));
            int maxH = Math.max(1, (int) (boxH * fill));
            html = "<!DOCTYPE html><html><head>" +
                    "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0,user-scalable=yes\">" +
                    "<style>" +
                    "*{margin:0;padding:0;}" +
                    "html{width:100%;height:100%;}" +
                    "html,body{background:" + bgColor + ";overflow:auto;" +
                    "-webkit-transform-origin:0 0;transform-origin:0 0;}" +
                    "body{width:100%;height:100%;display:table;}" +
                    ".img-cell{display:table-cell;vertical-align:middle;text-align:center;width:100%;height:" + boxH + "px;}" +
                    "img,svg{display:inline-block;vertical-align:middle;max-width:" + maxW + "px;" +
                    "max-height:" + maxH + "px;" + rotateCss + "}" +
                    "</style>" +
                    "<script>var vZoom=1;function viewerZoom(f){vZoom=Math.min(5,Math.max(0.1,vZoom*f));" +
                    "var t='scale('+vZoom+')';" +
                    "document.body.style.webkitTransform=t;document.body.style.transform=t;}" +
                    ViewerBg.SET_BG_JS +
                    "</script>" +
                    "</head><body>" +
                    "<div class=\"img-cell\"><img src=\"" + src + "\" alt=\"" + alt + "\"></div>" +
                    "</body></html>";
        }
        imageWebView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
    }

    /**
     * 翻页 / 旋转后重新加载当前图片。
     *
     * <p>图片页在 API 19 上要重新解码整页再绘制，点下去到画出来之间会先闪一下空背景；
     * 这里先抬起提示、下一帧再加载，转圈能抢在空白之前出现。
     */
    private void reloadImageWithHint() {
        // 起点在真正发起加载时（loadCurrentImage）才记：这里提前记会让
        // 上一张图片迟到的完成回调被误认成「本轮已完成」，提示一闪就没。
        pulseLoading(imageLoading);
        PressFeedback.postNextFrame(new Runnable() {
            public void run() { loadCurrentImage(); }
        });
    }

    /**
     * 图片页的转场遮罩：顶部工具栏到圆角再往下到底部导航之间的整块区域压暗。
     *
     * <p>WebView 自身已经是窗口底色，遮罩只负责盖住「按钮已按下、画面还没画」的空档；
     * 上下两头略透、中间不透明，转圈落在不动的那一段上，不会跟着边缘一起发灰。
     * 盖住的是正在解码、还没画出来的那一帧，不存在半透明叠字的问题。
     */
    private android.graphics.drawable.Drawable dimBackdrop() {
        return new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] { 0xE6000000, 0xFF000000, 0xFF000000, 0xE6000000 });
    }

    /**
     * 图片查看页的「源码」入口：公式位图直接展源码，其它图片提示读不到源码。
     *
     * <p>按当前页判断，翻到普通图片后按钮本身已收起，这里再兜一次，防止
     * 用户正好点中翻页瞬间还没隐藏的按钮。
     */
    private void openImageActions(View anchor) {
        if (imageList == null || imageIndex < 0 || imageIndex >= imageList.size()) return;
        ImageInfo info = imageList.get(imageIndex);
        if (info != null && info.math && info.alt != null && info.alt.trim().length() > 0) {
            showMathSource(info.alt);
            return;
        }
        AcToast.show(activity, Strings.get(R.string.viewercontroller_011));
    }

    /**
     * 公式源代码：等宽字体、可选中、可复制。
     *
     * <p>位图在窄屏上放得再大，上下标、分数、嵌套括号也会糊；源码是核对和抄写
     * 公式的可靠办法。字色取主题正文色，深色页上不刺眼。
     */
    private void showMathSource(String latex) {
        if (latex == null || latex.length() == 0) return;
        if (activity.isFinishing()) return;

        LinearLayout panel = new LinearLayout(activity);
        panel.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (16 * activity.getResources().getDisplayMetrics().density + 0.5f);
        panel.setPadding(pad, pad, pad, pad);

        ScrollView sc = new ScrollView(activity);
        final TextView tv = new TextView(activity);
        tv.setText(latex);
        tv.setTextSize(15);
        tv.setTypeface(android.graphics.Typeface.MONOSPACE);
        tv.setTextIsSelectable(true);
        tv.setTextColor(ThemeTokens.get(activity, ThemeTokens.AC_TEXT));
        tv.setTag(R.id.ac_token_tag, ThemeTokens.AC_TEXT);
        sc.addView(tv);
        panel.addView(sc, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        AlertDialog dlg = AcDialog.builder(activity)
                .setTitle(Strings.get(R.string.viewercontroller_012))
                .setView(panel)
                .setPositiveButton(Strings.get(R.string.conversationmanageractivity_063), null)
                .setNegativeButton(Strings.get(R.string.conversationmanageractivity_064),
                        new DialogInterface.OnClickListener() {
                            public void onClick(DialogInterface d, int w) {
                                if (!ClipPermission.ensureOrGuide(activity)) return;
                                try {
                                    Object svc = activity.getSystemService(
                                            android.content.Context.CLIPBOARD_SERVICE);
                                    if (svc instanceof android.content.ClipboardManager) {
                                        ((android.content.ClipboardManager) svc).setPrimaryClip(
                                                android.content.ClipData.newPlainText(
                                                        "latex", tv.getText().toString()));
                                        AcToast.show(activity,
                                                Strings.get(R.string.conversationmanageractivity_065));
                                    }
                                } catch (Throwable t) {
                                    LogUtil.w(TAG, "copy math source failed: %s", t.getMessage());
                                }
                            }
                        })
                .create();
        dlg.show();
    }

    /** 公式图时才显示「源码」按钮；普通图片和翻页时同步收起。 */
    private void bindMathSource(ImageInfo info) {
        if (imageSourceBtn == null) return;
        boolean show = info != null && info.math
                && info.alt != null && info.alt.trim().length() > 0;
        imageSourceBtn.setVisibility(show ? View.VISIBLE : View.GONE);
    }

    // ==================== 表格 ====================

    void showTable(String tableHtml) {
        showTable(tableHtml, 0L);
    }

    /** @param tappedAt 页面上点下表格的时间，含义同 {@link #showImage(int, String, long)} */
    void showTable(String tableHtml, long tappedAt) {
        showTable(tableHtml, tappedAt, null);
    }

    /** @param page 同 {@link #showImage(int, String, long, WebView)} */
    void showTable(String tableHtml, long tappedAt, final WebView page) {
        LogUtil.i(TAG, "showTable: htmlLen=%d", tableHtml == null ? -1 : tableHtml.length());
        if (tableDialog != null && tableDialog.isShowing()) {
            tableDialog.dismiss();
        }
        if (tableHtml == null || tableHtml.isEmpty()) {
            AcToast.show(activity, Strings.get(R.string.viewercontroller_003));
            releasePageBusy(page);
            return;
        }

        tableRotation = 0;
        this.tableHtml = tableHtml;
        bgColor = ViewerBg.effective(activity, defaultDocBg());

        View view = activity.getLayoutInflater().inflate(R.layout.dialog_image_viewer, null);
        tableWebView = (WebView) view.findViewById(R.id.viewer_webview);
        tableLoading = view.findViewById(R.id.viewer_loading);
        tableShownOnce = false;

        // 隐藏图片专有控件
        view.findViewById(R.id.viewer_prev).setVisibility(View.GONE);
        view.findViewById(R.id.viewer_next).setVisibility(View.GONE);
        view.findViewById(R.id.viewer_counter).setVisibility(View.GONE);

        Button zoomOut = (Button) view.findViewById(R.id.viewer_zoom_out);
        Button zoomIn = (Button) view.findViewById(R.id.viewer_zoom_in);
        Button rotate = (Button) view.findViewById(R.id.viewer_rotate);
        Button reset = (Button) view.findViewById(R.id.viewer_reset);
        Button bgToggle = (Button) view.findViewById(R.id.viewer_bg_toggle);
        Button close = (Button) view.findViewById(R.id.viewer_close);

        configureWebView(tableWebView, bgColor);
        bindLoadingDismiss(tableWebView, tableLoading, new LoadClock() {
            public long at() { return tableLoadAt; }
        }, new Runnable() {
            public void run() { releasePageBusy(tablePage); }
        });

        zoomOut.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { evalJs(tableWebView, "viewerZoom(0.8)"); }
        });
        zoomIn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { evalJs(tableWebView, "viewerZoom(1.25)"); }
        });
        rotate.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                tableRotation = (tableRotation + 90) % 360;
                loadTableContent(tableHtml);
            }
        });
        reset.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                tableRotation = 0;
                loadTableContent(tableHtml);
            }
        });
        bgToggle.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { openBgPicker(); }
        });
        bindExport(view, tableWebView, "table", null);
        close.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (tableDialog != null) tableDialog.dismiss();
            }
        });

        final AlertDialog tDlg = AcDialog.builder(activity)
                .setView(view)
                .setCancelable(true)
                .create();
        // 同上：dismiss 回调可能迟到，只清理自己持有的那份资源
        final WebView ownedTableWv = tableWebView;
        tDlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            public void onDismiss(DialogInterface dialog) {
                if (ownedTableWv != null) {
                    try { ownedTableWv.destroy(); } catch (Exception ignored) {}
                }
                if (tableWebView == ownedTableWv) tableWebView = null;
                if (tableDialog == tDlg) {
                    tableDialog = null;
                    tableLoading = null;
                    releasePageBusy(tablePage);
                    tablePage = null;
                }
            }
        });
        tableDialog = tDlg;
        tableDialog.getWindow().setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        // Activity 已结束还 show()：WindowManager$BadTokenException，主线程未捕获 = 闪退。
        // JS 桥回调是延迟派发的，点完「放大」立刻按返回就会走到这里（表格那条
        // 调用链在 MainActivity 侧还没有 try/catch 兜着）。
        if (activity.isFinishing() || activity.isDestroyed()) {
            releasePageBusy(page);
            return;
        }
        tableTapAt = tappedAt > 0 ? tappedAt : System.currentTimeMillis();
        try {
            tableDialog.show();
        } catch (Throwable t) {
            LogUtil.w(TAG, "tableDialog.show failed: " + t.getMessage());
            releasePageBusy(page);
            return;
        }
        // 转圈兜底：页面迟迟不出画时到点收掉（见 armLoadingWatchdog）
        armLoadingWatchdog(tableLoading, tableWatchdog);
        tablePage = page;
        // 点击提交后、加载开始前：提示与遮罩先铺好，用户立刻看到「正在打开表格」
        // 表格与代码铺满整屏，遮罩用页面底色，只在中部浮出转圈与说明
        showOpening(tableLoading, R.string.viewercontroller_015,
                themeBackdrop(0xFF000000), spinnerColor(0xFFFFFFFF));
        // 页面上已经切到「打开中」的，转圈和遮罩都不必再闪一次
        if (pageBusy(tableTapAt, tableLoading)) deferredPageBusy(tableLoading);
        else endLoading(tableLoading);
        PressFeedback.postNextFrame(new Runnable() {
            public void run() {
                loadAfterLayout(tableWebView, new Runnable() {
                    public void run() { loadTableContent(tableHtml); }
                });
            }
        });
    }

    private void loadTableContent(String tableHtml) {
        if (tableWebView == null) return;

        LogUtil.d(TAG, "loadTableContent: len=%d rot=%d", tableHtml.length(), tableRotation);
        tableShownOnce = true;
        String rotateCss = "";
        String rotateJs = "";
        if (tableRotation != 0) {
            rotateCss = "-webkit-transform:rotate(" + tableRotation + "deg);"
                    + "transform:rotate(" + tableRotation + "deg);";
            // 让包裹层成为一个足够大的正方形，覆盖旋转后的可视区域
            // （API 18 对 CSS transform 不产生滚动溢出）。
            rotateJs = "<script>" +
                    "(function fix(a){" +
                    "var w=document.querySelector('.table-wrap');" +
                    "var t=w&&w.querySelector('table');" +
                    "if(!t)return;" +
                    "var ow=t.offsetWidth,oh=t.offsetHeight;" +
                    "if((!ow||!oh)&&a<20){setTimeout(function(){fix(a+1);},50);return;}" +
                    "var s=Math.max(ow,oh);" +
                    "w.style.width=s+'px';" +
                    "w.style.height=s+'px';" +
                    "var m=document.querySelector('meta[name=viewport]');" +
                    "if(m)m.setAttribute('content','width='+s+',user-scalable=yes');" +
                    "})(0);" +
                    "</script>";
        }

        String bgColor = ViewerBg.hex(ViewerController.this.bgColor);
        boolean dark = docDark(ViewerController.this.bgColor);
        String cellFg = dark ? "#E6EDF3" : "#24292e";
        String border = dark ? "#484F58" : "#ddd";
        String html = "<!DOCTYPE html><html><head>" +
                "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0,user-scalable=yes\">" +
                "<style>" +
                "*{margin:0;padding:0;}" +
                "html,body{background:" + bgColor + ";padding:8px;overflow:auto;" +
                "-webkit-transform-origin:0 0;transform-origin:0 0;}" +
                ".table-wrap{display:inline-block;" + rotateCss + "}" +
                "table{border-collapse:collapse;font-size:14px;}" +
                // 字体色浅色固定、深色用亮色；单元格背景透明跟随 body：切背景只变底色，
                // th 不再写死 #f0f0f0，否则深色背景下表头留一块浅灰。
                "th,td{border:1px solid " + border + ";padding:8px 12px;text-align:left;" +
                "color:" + cellFg + ";background:transparent;}" +
                "th{font-weight:bold;white-space:nowrap;}" +
                "td{white-space:nowrap;}" +
                "</style>" +
                "<script>var vZoom=1;function viewerZoom(f){vZoom=Math.min(5,Math.max(0.1,vZoom*f));" +
                "var t='scale('+vZoom+')';" +
                "document.body.style.webkitTransform=t;document.body.style.transform=t;}" +
                ViewerBg.SET_BG_JS + "</script>" +
                "</head><body>" +
                "<div class=\"table-wrap\">" + tableHtml + "</div>" +
                rotateJs +
                "</body></html>";

        tableLoadAt = markLoadBegin(tableLoading, tableWatchdog);
        tableWebView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
    }

    // ==================== HTML / SVG 代码预览 ====================

    void showCode(String lang, String code) {
        showCode(lang, code, 0L, null);
    }

    /**
     * @param tappedAt 页面上点下「预览」的时间；{@code page} 同上：
     *                 页面已经把被点代码块换成转圈时，出画后通知它恢复，
     *                 与图片 / 表格同一个收尾动作。
     */
    void showCode(String lang, String code, long tappedAt, final WebView page) {
        LogUtil.i(TAG, "showCode: lang=%s len=%d", lang, code == null ? -1 : code.length());
        if (codeDialog != null && codeDialog.isShowing()) {
            codeDialog.dismiss();
        }
        if (code == null || code.isEmpty()) {
            AcToast.show(activity, Strings.get(R.string.viewercontroller_004));
            releasePageBusy(page);
            return;
        }
        codePage = page;

        codeRotation = 0;
        bgColor = ViewerBg.effective(activity, defaultDocBg());
        codeLang = lang;
        codeText = code;

        View view = activity.getLayoutInflater().inflate(R.layout.dialog_image_viewer, null);
        codeWebView = (WebView) view.findViewById(R.id.viewer_webview);
        codeLoading = view.findViewById(R.id.viewer_loading);
        codeShownOnce = false;

        view.findViewById(R.id.viewer_prev).setVisibility(View.GONE);
        view.findViewById(R.id.viewer_next).setVisibility(View.GONE);
        view.findViewById(R.id.viewer_counter).setVisibility(View.GONE);

        Button zoomOut = (Button) view.findViewById(R.id.viewer_zoom_out);
        Button zoomIn = (Button) view.findViewById(R.id.viewer_zoom_in);
        Button rotate = (Button) view.findViewById(R.id.viewer_rotate);
        Button reset = (Button) view.findViewById(R.id.viewer_reset);
        Button bgToggle = (Button) view.findViewById(R.id.viewer_bg_toggle);
        Button close = (Button) view.findViewById(R.id.viewer_close);

        configureWebView(codeWebView, bgColor);
        bindLoadingDismiss(codeWebView, codeLoading, new LoadClock() {
            public long at() { return codeLoadAt; }
        }, new Runnable() {
            // 第一帧出画再恢复页面：被点的代码块从「预览」的转圈变回原样
            public void run() { releasePageBusy(codePage); }
        });

        zoomOut.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { evalJs(codeWebView, "viewerZoom(0.8)"); }
        });
        zoomIn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { evalJs(codeWebView, "viewerZoom(1.25)"); }
        });
        rotate.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                codeRotation = (codeRotation + 90) % 360;
                loadCodePreview();
            }
        });
        reset.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                codeRotation = 0;
                loadCodePreview();
            }
        });
        bgToggle.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { openBgPicker(); }
        });
        bindExport(view, codeWebView, "code", null);
        close.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (codeDialog != null) codeDialog.dismiss();
            }
        });

        final AlertDialog cDlg = AcDialog.builder(activity)
                .setView(view)
                .setCancelable(true)
                .create();
        final WebView ownedCodeWv = codeWebView;
        cDlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            public void onDismiss(DialogInterface dialog) {
                if (ownedCodeWv != null) {
                    try { ownedCodeWv.destroy(); } catch (Exception ignored) {}
                }
                if (codeWebView == ownedCodeWv) codeWebView = null;
                if (codeDialog == cDlg) {
                    codeDialog = null;
                    codeText = null;
                    codeLang = null;
                    codeLoading = null;
                    releasePageBusy(codePage);
                    codePage = null;
                }
            }
        });
        codeDialog = cDlg;
        codeDialog.getWindow().setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        // AlertDialog 的窗口默认带 FLAG_ALT_FOCUSABLE_IM。系统判断「需不需要输入法」
        // 时只看原生 EditText，看不到 WebView 里的 <input>，于是这个 flag 一直不被清掉，
        // 页面里的输入框点上去永远不弹键盘、也收不到字符。
        // 显式设置 softInputMode 会清掉该 flag，键盘才随焦点出现。
        codeDialog.getWindow().setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        // Activity 已结束还 show()：WindowManager$BadTokenException，主线程未捕获 = 闪退。
        // JS 桥回调是延迟派发的，点完「放大」立刻按返回就会走到这里（表格那条
        // 调用链在 MainActivity 侧还没有 try/catch 兜着）。
        if (activity.isFinishing() || activity.isDestroyed()) {
            releasePageBusy(page);
            return;
        }
        try {
            codeDialog.show();
        } catch (Throwable t) {
            LogUtil.w(TAG, "codeDialog.show failed: " + t.getMessage());
            releasePageBusy(page);
            return;
        }
        // 转圈兜底：页面迟迟不出画时到点收掉（见 armLoadingWatchdog）
        armLoadingWatchdog(codeLoading, codeWatchdog);
        codeTapAt = tappedAt > 0 ? tappedAt : System.currentTimeMillis();
        // 页面已经把代码块换成转圈时整段等待早有反馈，不重复闪转场；
        // 其它入口仍照旧给一个「正在打开」提示
        if (pageBusy(codeTapAt, codeLoading)) deferredPageBusy(codeLoading);
        else pulseLoading(codeLoading);
        PressFeedback.postNextFrame(new Runnable() {
            public void run() {
                loadAfterLayout(codeWebView, new Runnable() {
                    public void run() { loadCodePreview(); }
                });
            }
        });
    }

    private void loadCodePreview() {
        if (codeWebView == null || codeText == null) return;

        LogUtil.d(TAG, "loadCodePreview: lang=%s len=%d rot=%d",
                codeLang, codeText.length(), codeRotation);
        codeShownOnce = true;
        String bgColor = ViewerBg.hex(ViewerController.this.bgColor);

        // 包裹层的真实盒子尺寸：旋转 90/270 时需要按交换后的轴给显式宽高
        int boxW = codeWebView.getWidth();
        int boxH = codeWebView.getHeight();
        if (boxW <= 0) boxW = activity.getResources().getDisplayMetrics().widthPixels;
        if (boxH <= 0) boxH = activity.getResources().getDisplayMetrics().heightPixels;
        String rotateCss = rotateTransformWrap(codeRotation, boxW, boxH);
        // 侧转 90/270 时包裹层的内容盒变成竖版（宽 = boxH）。声明了
        // width="600" 的 SVG 会被自身 max-width:100% 按更窄的盒子压缩成一条，
        // 所以把旋转后内容盒的真实宽度告诉页面，让 SVG 能撑满。
        boolean sideways = (codeRotation == 90 || codeRotation == 270);

        String html;
        if ("svg".equals(codeLang)) {
            html = buildCodePreviewHtml(codeText, codeLang, bgColor, rotateCss, false,
                    sideways ? boxH : 0, false);
        } else {
            String trimmed = codeText.trim().toLowerCase();
            boolean isFullDoc = trimmed.startsWith("<!doctype") || trimmed.startsWith("<html");
            html = buildCodePreviewHtml(codeText, codeLang, bgColor, rotateCss, isFullDoc,
                    sideways ? boxH : 0, docDark(ViewerController.this.bgColor));
        }

        codeLoadAt = markLoadBegin(codeLoading, codeWatchdog);
        codeWebView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
    }

    private String buildCodePreviewHtml(String code, String lang, String bgColor,
            String rotateCss, boolean isFullHtmlDoc, int sideW) {
        return buildCodePreviewHtml(code, lang, bgColor, rotateCss, isFullHtmlDoc, sideW,
                docDark(bgColor == null ? 0xFFFFFFFF : parseHex(bgColor)));
    }

    /** 把 {@code #RRGGBB} 解析成不透明 ARGB；解析失败返回白色。 */
    private int parseHex(String hex) {
        Integer v = ViewerBg.parse(hex);
        return v == null ? 0xFFFFFFFF : v.intValue();
    }

    private String buildCodePreviewHtml(String code, String lang, String bgColor,
            String rotateCss, boolean isFullHtmlDoc, int sideW, boolean dark) {
        String zoomJs =
                "var vZoom=1;" +
                "function viewerZoom(f){vZoom=Math.min(5,Math.max(0.1,vZoom*f));" +
                "var t='scale('+vZoom+')';" +
                "document.body.style.webkitTransform=t;document.body.style.transform=t;}" +
                ViewerBg.SET_BG_JS;

        if ("svg".equals(lang)) {
            // 把 SVG 包进最小 HTML 页。
            // 工具栏是覆盖在 WebView 之上的，从 y=0 开始的内容会被挡住，
            // 所以整页下移工具栏高度。
            // 旋转施加在 SVG 自己的包裹层上：旋转内层而祖先仍按未旋转的盒子裁剪，
            // 会把溢出的部分裁掉（"旋转后空白/截断"），因此旋转后的盒子两轴都给显式尺寸。
            String wrapCss = rotateCss.isEmpty() ? "" : rotateCss + "!important;";
            String svgW = sideW > 0 ? "width:100%;max-width:none;" : "max-width:100%;";
            return "<!DOCTYPE html><html><head>" +
                    "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0,user-scalable=yes\">" +
                    "<style>" +
                    "*{margin:0;padding:0;}" +
                    "html{width:100%;height:100%;background:" + bgColor + ";" +
                    "overflow:hidden;-webkit-transform-origin:0 0;transform-origin:0 0;}" +
                    "body{width:100%;height:100%;background:" + bgColor + ";" +
                    "overflow:hidden;-webkit-transform-origin:0 0;transform-origin:0 0;" +
                    "padding:" + TOOLBAR_INSET_PX + "px 0 0 0;" +
                    "-webkit-box-sizing:border-box;box-sizing:border-box;}" +
                    ".preview-wrap{display:block;width:100%;overflow:visible;" + wrapCss + "}" +
                    ".preview-wrap svg{" + svgW + "height:auto;display:block;}" +
                    "</style>" +
                    "<script>" + zoomJs + "</script>" +
                    "</head><body>" +
                    "<div class=\"preview-wrap\">" + code + "</div>" +
                    "</body></html>";
        }

        if (isFullHtmlDoc) {
            // 完整 HTML 文档自带 body/html 规则，直接旋转 body 会和旋转补偿打架，
            // 整个页面滑出屏幕（"旋转后空白"）。改为把文档内容包进一个由我们
            // 完全控制几何的容器里。
            String wrapCss = ".viewer-rot{"
                    + (rotateCss.isEmpty() ? "" : rotateCss + "!important;")
                    + "-webkit-transform-origin:0 0 !important;transform-origin:0 0 !important;"
                    + "}" +
                    // 工具栏覆盖在 WebView 上，文档从 y=0 开始会藏到它后面。
                    // 文档自带 body 规则，所以用 !important 强制下移。
                    "body{padding-top:" + TOOLBAR_INSET_PX + "px !important;" +
                    "-webkit-box-sizing:border-box !important;box-sizing:border-box !important;}";
            String inject = "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0,user-scalable=yes\">"
                    + "<style>" + wrapCss + "</style>"
                    + "<script>" + zoomJs + "</script>";
            String doc;
            // 不再 code.toLowerCase()：那会给整篇文档生成一份小写副本（100KB 的模型输出
            // 就是 200KB 临时 char 数组，一次一份），而这里连着判两次。
            // 静态 Pattern 带 (?i) 一样是不区分大小写，且只扫到第一个命中为止。
            if (P_HEAD.matcher(code).find()) {
                doc = P_HEAD.matcher(code).replaceFirst(
                        "$0" + Matcher.quoteReplacement(inject));
            } else if (P_HTML.matcher(code).find()) {
                doc = P_HTML.matcher(code).replaceFirst(
                        "$0<head>" + Matcher.quoteReplacement(inject) + "</head>");
            } else {
                doc = "<!DOCTYPE html><html><head>" + inject
                        + "</head><body>" + code + "</body></html>";
            }
            if (rotateCss.isEmpty()) {
                return doc;
            }
            // 只包裹 body 内容，旋转施加在我们的容器上
            // 原来先用 doc.matches("(?is).*<body[^>]*>.*</body>.*") 判一次全文，
            // 再 replaceFirst 两次（每次各自就地编译 Pattern）。matches 那次是
            // 整篇回溯扫描，而 replaceFirst 找不到时本来就等于不替换——
            // 判据完全多余。这里改成两次 find()，省掉一整趟全文匹配。
            if (P_BODY_OPEN.matcher(doc).find() && P_BODY_CLOSE.matcher(doc).find()) {
                doc = P_BODY_OPEN.matcher(doc).replaceFirst("$1<div class=\"viewer-rot\">");
                doc = P_BODY_CLOSE.matcher(doc).replaceFirst("</div></body>");
            }
            return doc;
        }

        String fg = dark ? "#E6EDF3" : "#24292e";
        String kw = dark ? "#FF7B72" : "#d73a49";
        String str = dark ? "#A5D6FF" : "#032f62";
        String cmt = dark ? "#9BA3AE" : "#6a737d";
        String num = dark ? "#79C0FF" : "#005cc5";
        String type = dark ? "#D2A8FF" : "#6f42c1";

        // HTML 片段：包进最小页面
        return "<!DOCTYPE html><html><head>" +
                "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0,user-scalable=yes\">" +
                "<style>" +
                "*{margin:0;padding:0;}" +
                "html,body{width:100%;min-height:100%;background:" + bgColor + ";" +
                "overflow:auto;-webkit-transform-origin:0 0;transform-origin:0 0;}" +
                "body{padding:" + TOOLBAR_INSET_PX + "px 0 0 0;color:" + fg + ";" +
                "-webkit-box-sizing:border-box;box-sizing:border-box;}" +
                ".preview-wrap{" + rotateCss + "}" +
                // 高亮标记（若预览内容里带 .tk-* 类）在深色底上也要可读
                ".tk-kw,.tk-op{color:" + kw + ";}" +
                ".tk-str{color:" + str + ";}" +
                ".tk-cmt{color:" + cmt + ";}" +
                ".tk-num{color:" + num + ";}" +
                ".tk-type,.tk-fn{color:" + type + ";}" +
                "</style>" +
                "<script>" + zoomJs + "</script>" +
                "</head><body>" +
                "<div class=\"preview-wrap\">" + code + "</div>" +
                "</body></html>";
    }

    private static boolean isDarkByLuma(int argb) {
        int r = (argb >> 16) & 0xFF, g = (argb >> 8) & 0xFF, b = argb & 0xFF;
        return (r * 299 + g * 587 + b * 114) / 1000 < 128;
    }

    // 文档注入用的静态 Pattern：原来每一处 replaceFirst/matches 都会就地编译一次，
    // 且为了「不区分大小写」先对整篇文档做 toLowerCase 副本。静态预编译 + (?i) 既
    // 省掉整篇小写副本，也省掉每次进预览/旋转 90° 时的 4 次 Pattern.compile。
    private static final java.util.regex.Pattern P_HEAD =
            java.util.regex.Pattern.compile("(?i)<head[^>]*>");
    private static final java.util.regex.Pattern P_HTML =
            java.util.regex.Pattern.compile("(?i)<html[^>]*>");
    private static final java.util.regex.Pattern P_BODY_OPEN =
            java.util.regex.Pattern.compile("(?is)(<body[^>]*>)");
    private static final java.util.regex.Pattern P_BODY_CLOSE =
            java.util.regex.Pattern.compile("(?is)</body>");

    // ==================== 文件查看器（附件） ====================

    /**
     * 附件「查看文件」：默认显示带高亮的源码，HTML / SVG 右上角可切到渲染预览，
     * JS 右上角是「运行」。
     *
     * @param name 文件名（标题栏显示，也用来判断语言）
     * @param lang {@link FileKinds#languageOf} 的结果，空串表示当纯文本
     */
    void showDocument(String name, String lang, String code) {
        showDocument(name, lang, code, true, 0L, null);
    }

    /**
     * @param showHint 打开时是否给「正在准备内容」提示。反馈详情里的配色样例一页铺开
     *                 好几块，每块都转一次圈比内容本身还显眼，那边走这个版本关掉。
     */
    void showDocument(String name, String lang, String code, final boolean showHint) {
        showDocument(name, lang, code, showHint, 0L, null);
    }

    /**
     * @param tappedAt 页面上点下附件卡片的时间；{@code page} 同
     *                 {@link #showImage(int, String, long, WebView)}：页面在点击那一刻
     *                 已把卡片换成转圈，出画 / 关闭 / 失败后都要通知它恢复。
     */
    void showDocument(String name, String lang, String code, final boolean showHint,
                      long tappedAt, final WebView page) {
        LogUtil.i(TAG, "showDocument: name=%s lang=%s len=%d",
                name, lang, code == null ? -1 : code.length());
        if (docDialog != null && docDialog.isShowing()) {
            docDialog.dismiss();
        }
        if (code == null || code.length() == 0) {
            AcToast.show(activity, Strings.get(R.string.viewercontroller_005));
            releasePageBusy(page);
            return;
        }
        docPage = page;

        docName = name == null ? "" : name;
        docLang = lang == null ? "" : lang;
        docCode = code;
        docRotation = 0;
        bgColor = ViewerBg.effective(activity, defaultDocBg());
        // 默认看源码：用户点「查看文件」的意图多半是「这几行到底写了什么」，
        // 想看成品的再点一下右上角的预览。
        docSourceMode = true;

        View view = activity.getLayoutInflater().inflate(R.layout.dialog_image_viewer, null);
        docWebView = (WebView) view.findViewById(R.id.viewer_webview);
        docLoading = view.findViewById(R.id.viewer_loading);
        docShownOnce = false;
        docPreviewBtn = (Button) view.findViewById(R.id.viewer_preview);
        TextView title = (TextView) view.findViewById(R.id.viewer_title);

        // 这三个是图片/表格专用的：单文件没有上一张下一张
        view.findViewById(R.id.viewer_prev).setVisibility(View.GONE);
        view.findViewById(R.id.viewer_next).setVisibility(View.GONE);
        view.findViewById(R.id.viewer_counter).setVisibility(View.GONE);
        // 附件预览器同样支持背景色修改（用户明确要求「包括文件预览器」）。
        // 源码页/源码高亮的字色是固定的，深色背景下对比度会变差——这是用户要的
        // 「字体颜色不变」的取舍，不做自动反色。
        Button bgToggle = (Button) view.findViewById(R.id.viewer_bg_toggle);
        bgToggle.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { openBgPicker(); }
        });
        bindExport(view, docWebView, "doc", null);

        title.setText(TextKit.oneLine(docName));
        title.setVisibility(View.VISIBLE);
        // 标题右侧要让开「预览」按钮；没有预览按钮时只让开关闭按钮，
        // 否则长文件名的尾部会被压到 ✕ 底下（GONE 的锚点规则会被忽略）。
        RelativeLayout.LayoutParams titleLp =
                (RelativeLayout.LayoutParams) title.getLayoutParams();
        titleLp.addRule(RelativeLayout.LEFT_OF, R.id.viewer_close);

        Button zoomOut = (Button) view.findViewById(R.id.viewer_zoom_out);
        Button zoomIn = (Button) view.findViewById(R.id.viewer_zoom_in);
        Button rotate = (Button) view.findViewById(R.id.viewer_rotate);
        Button reset = (Button) view.findViewById(R.id.viewer_reset);
        Button close = (Button) view.findViewById(R.id.viewer_close);

        final boolean canPreview = FileKinds.isPreviewable(docName, docLang);
        // 后缀也是判据：.mjs / .jsx / .cjs 在高亮表里没有语言，只看 docLang 就没有运行入口
        final boolean canRun = FileKinds.isRunnable(docLang) || FileKinds.isScriptFile(docName);
        // 一个文件同时是「能预览」和「能运行」时不共用一颗按钮：JS 的预览是看渲染
        // 效果还是看源码没有意义（它只会运行），HTML 里若带脚本也只是当文档渲染。
        // 这里按能力给它该有的那颗：JS 用「运行」，HTML / SVG / MD 用「预览」。
        docOpenJsBtn = (Button) view.findViewById(R.id.viewer_open_js);
        if (docOpenJsBtn != null && canRun) {
            // 运行按钮：跳脚本运行器（带控制台与报错），与聊天页代码块的「运行」一致
            docOpenJsBtn.setText(Strings.get(R.string.viewercontroller_006));
            docOpenJsBtn.setVisibility(View.VISIBLE);
            titleLp.addRule(RelativeLayout.LEFT_OF, docOpenJsBtn.getId());
            docPreviewBtn.setVisibility(View.GONE);
            docOpenJsBtn.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    try {
                        activity.startActivity(MainActivity.newJsRunnerIntent(
                                activity, docCode, docLang));
                    } catch (Throwable t) {
                        LogUtil.w(TAG, "open js runner failed: %s", t.getMessage());
                    }
                }
            });
        } else if (canPreview) {
            docPreviewBtn.setText(Strings.get(R.string.viewercontroller_007));
            docPreviewBtn.setVisibility(View.VISIBLE);
            // 预览按钮占的位置要一起让出来，否则标题会压在按钮下面
            titleLp.addRule(RelativeLayout.LEFT_OF, R.id.viewer_preview);
            docPreviewBtn.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    docSourceMode = !docSourceMode;
                    docPreviewBtn.setText(docSourceMode ? Strings.get(R.string.viewercontroller_008) : Strings.get(R.string.viewercontroller_009));
                    loadDocument();
                }
            });
        }

        configureWebView(docWebView, bgColor);
        bindLoadingDismiss(docWebView, docLoading, new LoadClock() {
            public long at() { return docLoadAt; }
        }, new Runnable() {
            // 第一帧出画再恢复页面：附件卡片从转圈变回原样
            public void run() { releasePageBusy(docPage); }
        });

        zoomOut.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { evalJs(docWebView, "viewerZoom(0.8)"); }
        });
        zoomIn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { evalJs(docWebView, "viewerZoom(1.25)"); }
        });
        rotate.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                docRotation = (docRotation + 90) % 360;
                loadDocument();
            }
        });
        reset.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                docRotation = 0;
                // 重新加载本身就是一次复位：缩放变量 vZoom 也跟着回到 1
                loadDocument();
            }
        });
        close.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (docDialog != null) docDialog.dismiss();
            }
        });

        final AlertDialog dlg = AcDialog.builder(activity)
                .setView(view)
                .setCancelable(true)
                .create();
        final WebView ownedWv = docWebView;
        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            public void onDismiss(DialogInterface dialog) {
                if (ownedWv != null) {
                    try { ownedWv.destroy(); } catch (Exception ignored) {}
                }
                if (docWebView == ownedWv) docWebView = null;
                if (docDialog == dlg) {
                    docDialog = null;
                    docCode = null;
                    docName = null;
                    docLang = null;
                    docLoading = null;
                    docPreviewBtn = null;
                    docOpenJsBtn = null;
                    // 查看器已经关掉：页面上的转圈再没有后续，直接恢复成原内容
                    releasePageBusy(docPage);
                    docPage = null;
                }
            }
        });
        docDialog = dlg;
        docDialog.getWindow().setLayout(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT);
        // 同 showCode：不设 softInputMode，HTML 附件里的输入框收不到键盘
        docDialog.getWindow().setSoftInputMode(
                android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        // Activity 已结束还 show()：WindowManager$BadTokenException，主线程未捕获 = 闪退。
        // JS 桥回调是延迟派发的，点完「放大」立刻按返回就会走到这里（表格那条
        // 调用链在 MainActivity 侧还没有 try/catch 兜着）。
        if (activity.isFinishing() || activity.isDestroyed()) {
            releasePageBusy(page);
            return;
        }
        try {
            docDialog.show();
        } catch (Throwable t) {
            // 已结束时 show() 抛 BadTokenException，主线程未捕获 = 闪退
            LogUtil.w(TAG, "docDialog.show failed: " + t.getMessage());
            releasePageBusy(page);
            return;
        }
        // 转圈兜底：页面迟迟不出画时到点收掉（见 armLoadingWatchdog）
        armLoadingWatchdog(docLoading, docWatchdog);
        docTapAt = tappedAt > 0 ? tappedAt : System.currentTimeMillis();
        // 附件正文要先在后台跑高亮 / Markdown，构建期间整页是空的：
        // 提示必须在点击那一刻就出现，否则用户会以为「查看文件」没反应。
        // 页面已把卡片换成转圈时整段等待早有反馈，提示条不再淡入、直接显示。
        if (showHint) {
            showOpening(docLoading, R.string.viewercontroller_017,
                    themeBackdrop(0xE6000000), spinnerColor(0xFFFFFFFF));
            if (pageBusy(docTapAt, docLoading)) deferredPageBusy(docLoading);
        }
        loadAfterLayout(docWebView, new Runnable() {
            public void run() { loadDocument(); }
        });
    }

    private void loadDocument() {
        if (docWebView == null || docCode == null) return;

        // 构建整页 HTML 在后台线程，可能要几百毫秒到数秒；先给提示，页面出来再收起。
        docShownOnce = true;

        int boxW = docWebView.getWidth();
        int boxH = docWebView.getHeight();
        if (boxW <= 0) boxW = activity.getResources().getDisplayMetrics().widthPixels;
        if (boxH <= 0) boxH = activity.getResources().getDisplayMetrics().heightPixels;
        final String rotateCss = rotateTransformWrap(docRotation, boxW, boxH);
        final boolean sideways = (docRotation == 90 || docRotation == 270);
        // 构建 HTML 会跑 MarkdownPipeline 五六道正则、CodeHighlighter 逐字符匹配：
        // 40 万字符在 4.4 单核上要数百 ms 到 2s，主线程直接 ANR（每次旋转都会重跑）。
        // 输入全部快照后丢后台，构建完回主线程 load；用代际号丢弃过期结果。
        final String code = docCode;
        final String lang = docLang;
        final String name = docName;
        final boolean sourceMode = docSourceMode;
        final String bgHex = ViewerBg.hex(bgColor);
        final boolean dark = docDark(bgColor);
        final int seq = ++docLoadSeq;
        final int h = boxH;
        new Thread(new Runnable() {
            public void run() {
                String html;
                try {
                    if (sourceMode) {
                        html = SourcePage.build(lang, code, rotateCss, TOOLBAR_INSET_PX, bgHex,
                                dark);
                    } else if (FileKinds.isMarkdown(name)) {
                        html = buildMarkdownHtml(code, rotateCss, bgHex, dark);
                    } else {
                        String trimmed = code.trim().toLowerCase();
                        boolean isFullDoc = "html".equals(lang)
                                && (trimmed.startsWith("<!doctype") || trimmed.startsWith("<html"));
                        html = buildCodePreviewHtml(code, lang, bgHex, rotateCss,
                                isFullDoc, sideways ? h : 0, dark);
                    }
                } catch (Throwable t) {
                    LogUtil.w(TAG, "loadDocument build failed: %s", t.getMessage());
                    // 页面构建失败，这一版不会出画：被点卡片上的转圈不能一直留着
                    activity.runOnUiThread(new Runnable() {
                        public void run() { releasePageBusy(docPage); }
                    });
                    return;
                }
                final String out = html;
                activity.runOnUiThread(new Runnable() {
                    public void run() {
                        if (seq != docLoadSeq) return;
                        if (activity.isFinishing() || activity.isDestroyed()) {
                            releasePageBusy(docPage);
                            return;
                        }
                        if (docWebView == null) return;
                        docLoadAt = markLoadBegin(docLoading, docWatchdog);
                        docWebView.loadDataWithBaseURL(null, out, "text/html", "UTF-8", null);
                    }
                });
            }
        }, "aichat-doc-html").start();
    }

    /** 源码页由 {@link SourcePage} 生成（纯字符串逻辑，可单测）。 */
    private String buildSourceHtml(String lang, String code, String rotateCss) {
        String html = SourcePage.build(lang, code, rotateCss, TOOLBAR_INSET_PX,
                ViewerBg.hex(bgColor), docDark(bgColor));
        LogUtil.d(TAG, "buildSourceHtml: lang=%s chars=%d -> %d", lang, code.length(), html.length());
        return html;
    }

    /**
     * Markdown 预览：先截断再渲染。
     *
     * <p>顺序不能反。{@code MarkdownPipeline} 里有代码保护、公式、脚注、上下标
     * 五六道正则，十万字符跑下来在 API 18 上要好几秒，主线程直接 ANR。
     */
    private String buildMarkdownHtml(String md, String rotateCss, String bgHex) {
        return buildMarkdownHtml(md, rotateCss, bgHex, docDark(bgColor));
    }

    private String buildMarkdownHtml(String md, String rotateCss, String bgHex, boolean dark) {
        String shown = md.length() > MarkdownPage.MAX_CHARS
                ? md.substring(0, MarkdownPage.MAX_CHARS) : md;
        long t0 = System.currentTimeMillis();
        String body = MarkdownPipeline.render(shown, activity);
        String html = MarkdownPage.build(body, md.length(), rotateCss, TOOLBAR_INSET_PX, bgHex,
                dark);
        LogUtil.d(TAG, "buildMarkdownHtml: chars=%d -> %d in %dms",
                shown.length(), html.length(), System.currentTimeMillis() - t0);
        return html;
    }

    // ==================== 公共 ====================

    /**
     * 是否按深色预览配色（文件查看器 / 表格 / 代码预览）。取外观当前明暗；
     * 外观未初始化或读取失败时按浅色处理，不让页面生成因此中断。
     */
    private boolean isDarkMode() {
        try {
            AppearanceManager am = AppearanceManager.getInstance();
            return am != null && am.isDark();
        } catch (Throwable t) {
            LogUtil.w(TAG, "isDarkMode failed: %s", t.getMessage());
            return false;
        }
    }

    /**
     * 查看器（非图片）的默认底色：深色模式用主题代码底色，浅色沿用白底。
     * ViewerBg.UNSET 才走这里；用户手动选过背景色后一律以所选色为准。
     */
    private int defaultDocBg() {
        if (isDarkMode()) {
            try {
                return ThemeTokens.get(activity, ThemeTokens.AC_CODE_BG) | 0xFF000000;
            } catch (Throwable t) {
                LogUtil.w(TAG, "defaultDocBg failed: %s", t.getMessage());
            }
        }
        return 0xFFFFFFFF;
    }

    /**
     * 查看器页面的「实际深色」判断：用户没手动选过背景时按外观明暗；但表格预览
     * 历史上默认白底，主题不是显式深色时保持浅色文字不变。手动选过背景时按所选
     * 背景色的明暗，避免深色背景上仍是深色字。
     */
    private boolean docDark(int bg) {
        if (ViewerBg.get(activity) != ViewerBg.UNSET) return isDarkByLuma(bg);
        return isDarkMode();
    }

    /** 读取「这一次加载」的起点，供 WebView 完成回调判断是不是自己的那一轮。 */
    private interface LoadClock {
        long at();
    }

    /**
     * 首次加载的提示时机：表格与代码在点击的同一帧里灌页面，API 19 上最慢；
     * 这里的提示必须由调用方在点击那一刻就挂上（{@link #showOpening}），
     * 页面完成后再由 {@code onPageFinished} 收起。
     */
    private void showOpening(View loading, int textRes, android.graphics.drawable.Drawable backdrop,
                             int spinColor) {
        if (loading == null) return;
        setLoadingText(loading, textRes);
        if (backdrop != null) loading.setBackgroundDrawable(backdrop);
        tintSpinner(loading, spinColor);
        pulseLoading(loading);
    }

    /**
     * 整屏遮罩：上下两头略透、中间不透明。
     *
     * <p>用页面底色而不是纯黑：浅色主题下铺一块黑，转圈出现前后会闪一下明显的黑框；
     * 两头透出一点底色，转圈落在中间不动的那一段上，看起来像页面自己在「生成」。
     */
    private android.graphics.drawable.Drawable themeBackdrop(int solid) {
        // 上下两端留六成不透明、中间完全不透明；只用四个停止点，API 18 的
        // GradientDrawable 颜色表太长会静默截断，看起来像整屏一块死黑
        int edge = solid & 0x99000000;
        return new android.graphics.drawable.GradientDrawable(
                android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                new int[] { edge, solid, solid, edge });
    }

    /** 转圈颜色：明暗主题下都要在遮罩上看清，取不到主色时用调用方给的兜底色。 */
    private int spinnerColor(int fallback) {
        try {
            return ThemeTokens.get(activity, ThemeTokens.AC_PRIMARY);
        } catch (Throwable t) {
            // 外观未初始化（极早期初始化路径）：用调用方给的兜底色
            return fallback;
        }
    }

    /** 遮罩里的转圈与说明按主题主色 / 正文色着色；说明固定用底色与遮罩的对比色。 */
    private void tintSpinner(View loading, int color) {
        if (loading == null) return;
        android.widget.ProgressBar pb = (android.widget.ProgressBar)
                loading.findViewById(R.id.viewer_loading_spin);
        // setIndeterminateTintList 是 API 21+；API 19 上直接调会抛 NoSuchMethodError，
        // 版本判断必须跟着方法走而不是跟着「有没有这个控件」走。
        ThemeApplier.tintIndeterminate(pb, color);
    }

    /** 提示条里的说明：每种查看器说清「正在打开什么」，比统一一句更容易对上刚才点的按钮。 */
    private void setLoadingText(View loading, int textRes) {
        if (loading == null) return;
        TextView tv = (TextView) loading.findViewById(R.id.viewer_loading_text);
        if (tv != null) tv.setText(textRes);
    }

    /**
     * 淡入 + 轻微放大，把视线引到提示上。
     *
     * <p>静态黑底文字在 258dp 的小屏上很容易被当成页面没反应；先小一号半透明再放大
     * 回原尺寸，眼睛能立刻注意到「这里是点击之后新出现的东西」。提示条不拦触摸。
     *
     * <p>不复用 {@link AcToast}：Toast 由系统排队、最长 3.5 秒自行消失，而构建何时结束
     * 无法预知；API 19 上 Toast 还容易落到全屏 dialog 窗口后面。
     */
    private void pulseLoading(View tv) {
        if (tv == null) return;
        tv.animate().cancel();
        tv.setAlpha(0f);
        tv.setScaleX(0.9f);
        tv.setScaleY(0.9f);
        tv.setVisibility(View.VISIBLE);
        tv.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200).start();
    }

    /**
     * 页面渲染完成后收起提示条。API 18 没有 {@code onPageCommitVisible}，
     * 统一用每次加载都会回调的 {@code onPageFinished}。
     *
     * <p>只认晚于本次加载起点的回调：旋转 / 翻页时上一次加载的完成回调可能迟到，
     * 按它收起会把新一轮的转圈提前藏掉，用户又会看到「点了没反应」。
     */
    private void bindLoadingDismiss(WebView wv, final View tv, final LoadClock clock) {
        bindLoadingDismiss(wv, tv, clock, null);
    }

    /**
     * @param done 页面出画后要做的事（例如通知聊天页收起「打开中」转圈），可为 null
     */
    private void bindLoadingDismiss(final WebView wv, final View tv, final LoadClock clock,
                                    final Runnable done) {
        if (wv == null) return;
        // 不要用 wv.getWebViewClient() 取「原客户端」再代为回调：那是 API 26 才有的方法，
        // API 19 上调用会抛 NoSuchMethodError，点开任何带 loading 的预览都直接闪退。
        // 而且这里也不需要它——configureWebView 装的客户端只覆写了 shouldOverrideUrlLoading，
        // onPageFinished 是空实现，委托出去等于什么都不做。
        wv.setWebViewClient(new WebViewClient() {
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return true;
            }

            public void onPageFinished(WebView view, String url) {
                long startedAt = clock.at();
                hideLoading(tv, startedAt);
                // 上一次加载迟到的回调不算：那时这一轮还没发起，页面上的转圈要继续留着
                if (done != null && (startedAt <= 0 || System.currentTimeMillis() >= startedAt)) {
                    done.run();
                }
            }
        });
    }

    /**
     * 装载「出不来也要收」的兜底。
     *
     * <p>页面出画靠 {@code onPageFinished}。转圈一直不停，只有两种可能：页面根本没画出来，
     * 或者页面画出来了但 {@code onPageFinished} 没来。两种情况下用户看到的都是「点了
     * 一直在转」，所以这里不去分辨，到点先把转圈收掉，页面本身照常留在对话框里。
     *
     * <p>计时放在当前线程的 Looper 上：发起加载的要么是主线程，要么是 {@link #loadAfterLayout}
     * 的布局回调，两者都有 Looper。
     */
    private void armLoadingWatchdog(final View tv, final Runnable token) {
        // 每次 new Handler() 的 target 都不同，removeCallbacks 撤不掉上一轮的计时，
        // 多次加载会攒下一串到点同时触发的回调（把新一轮的转圈提前收掉）。
        loadingWatchdog.removeCallbacks(token);
        loadingWatchdog.postDelayed(token, LOADING_WATCHDOG_MS);
    }

    /** 这一轮开始构建页面：记下时刻，让完成回调只认晚于它的那一次，并重新计时兜底。 */
    private long markLoadBegin(View tv, Runnable token) {
        long now = System.currentTimeMillis();
        armLoadingWatchdog(tv, token);
        return now;
    }

    /** 收起某一处转圈（兜底或正常结束都走这里）。 */
    private void endLoading(View tv) {
        if (tv == null) return;
        if (tv.getVisibility() != View.VISIBLE) return;
        hideLoading(tv, 0L);
    }

    /**
     * 页面上是否已经接管了这次点击的等待反馈。
     *
     * <p>聊天页 / 只读页在点击图片、表格的那一刻就把被点元素换成转圈，并把这一页其余
     * 地方按下去，整段等待已经有明确反馈；此时查看器再放一次转圈只会「闪一下」。
     * 判据是点击到代码执行之间的间隔——页面是点击当下标记的，超过
     * {@link #PAGE_BUSY_WINDOW_MS} 还没执行说明页面没接管（旧页面脚本或其它入口）。
     */
    private boolean pageBusy(long tappedAt, View loading) {
        if (loading == null) return false;
        long gap = System.currentTimeMillis() - tappedAt;
        boolean busy = tappedAt > 0 && gap >= 0 && gap < PAGE_BUSY_WINDOW_MS;
        LogUtil.d(TAG, "pageBusy: gap=%dms busy=%s", gap, busy);
        return busy;
    }

    /**
     * 页面已经接管时，等待反馈留在页面上，但必须先给一句「正在打开」。
     *
     * <p>整段等待里查看器是空的：页面那边被点的图换成了转圈，对话框这边只有一张
     * 还没出画的 WebView。把整屏提示条立刻显示出来，出画后再收起——
     * 和直接 {@link #pulseLoading} 的区别只是它已经现在就可见，点击与出画之间
     * 不会再出现「什么都没有」的空白。
     */
    private void deferredPageBusy(View loading) {
        if (loading == null) return;
        loading.animate().cancel();
        loading.setAlpha(1f);
        loading.setScaleX(1f);
        loading.setScaleY(1f);
        loading.setVisibility(View.VISIBLE);
    }

    /**
     * 通知页面「查看器已经弹出（或已关闭），可以收起打开中状态」。
     *
     * <p>聊天页与只读页在点击那一刻把被点元素（图片缩略、表格、附件卡片）换成转圈，
     * 并记下原内容。恢复必须等查看器真弹出来之后，不能由页面自己定时：大图解码在
     * 低配机上一秒以上很常见，提前恢复会先闪回原图再弹出查看器。页面里同时暂停了
     * 正文重绘（{@code __holdRender}），由同一个恢复动作释放。
     */
    private static void releasePageBusy(WebView page) {
        if (page == null) return;
        evalJs(page, "window.__acOpenDone&&window.__acOpenDone()");
    }

    /** 取「页面上点下查看按钮」的时间；0 表示取不到，按刚点过处理。 */
    interface TapAt {
        void onAt(long at);
    }

    /**
     * 淡出后置 GONE；同一预览里再次旋转 / 切换时若又需要提示，{@link #pulseLoading} 会恢复。
     *
     * @param startedAt 发起这次加载的时间；完成回调早于它说明是上一轮的迟到回调，直接忽略
     */
    private void hideLoading(final View tv, long startedAt) {
        if (tv == null || tv.getVisibility() != View.VISIBLE) return;
        if (startedAt > 0 && System.currentTimeMillis() < startedAt) return;
        // 取消上一次未走完的淡出：否则先后两次加载的回调会把提示提前藏掉
        tv.animate().cancel();
        tv.animate().alpha(0f).setDuration(160).withEndAction(new Runnable() {
            public void run() {
                tv.setVisibility(View.GONE);
            }
        }).start();
    }

    /** 预览 WebView 的统一配置：可缩放、禁用外部跳转、指定底色。 */
    private void configureWebView(WebView wv, int background) {
        wv.getSettings().setJavaScriptEnabled(true);
        wv.getSettings().setBuiltInZoomControls(true);
        wv.getSettings().setDisplayZoomControls(false);
        wv.getSettings().setUseWideViewPort(true);
        wv.getSettings().setLoadWithOverviewMode(true);
        wv.getSettings().setSupportZoom(true);
        wv.setBackgroundColor(background);
        // 页面来自 loadDataWithBaseURL(null, …)，默认会被当成本地页面：
        // 附件里的 HTML 自己引的 https 样式和图片会被拦掉，预览只剩一块白。
        wv.getSettings().setAllowFileAccess(false);
        wv.getSettings().setAllowFileAccessFromFileURLs(false);
        wv.getSettings().setAllowUniversalAccessFromFileURLs(false);
        wv.setWebViewClient(new WebViewClient() {
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                // 页面里点链接不动这一页；表单提交同样拦掉（GET 表单会直接替换掉整个文档）
                return true;
            }

            public void onReceivedHttpAuthRequest(WebView view,
                    android.webkit.HttpAuthHandler handler, String host, String realm) {
                if (handler != null) handler.cancel();
            }
        });
    }

    /**
     * 等 dialog 里的 WebView 完成首次布局再加载。布局前加载会按 0×0 视口渲染，
     * 出现空白/错版（直到用户点重置 "#" 触发一次按正确尺寸重载）。
     */
    private void loadAfterLayout(final WebView wv, final Runnable load) {
        if (wv.getWidth() > 0 && wv.getHeight() > 0) {
            load.run();
            return;
        }
        wv.getViewTreeObserver().addOnGlobalLayoutListener(
                new ViewTreeObserver.OnGlobalLayoutListener() {
            public void onGlobalLayout() {
                wv.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                load.run();
            }
        });
    }

    /**
     * 打开背景色选择。选定后立即：① 更新统一字段并持久化；② 同步所有已打开
     * 预览 WebView 的控件底色与 DOM 背景。这样旋转按钮重新 load HTML、
     * 屏幕旋转、重开查看器、进程重建都从 {@link ViewerBg} 读到同一个色，
     * 不会再"改回默认"。
     */
    private void openBgPicker() {
        ViewerBg.showPicker(activity, bgColor, new ViewerBg.Callback() {
            public void onPicked(int argb) {
                boolean wasDark = docDark(bgColor);
                boolean nowDark = docDark(argb);
                bgColor = argb;
                ViewerBg.set(activity, argb);
                String hex = ViewerBg.hex(argb);
                applyBg(imageWebView, argb, hex);
                applyBg(tableWebView, argb, hex);
                applyBg(codeWebView, argb, hex);
                applyBg(docWebView, argb, hex);
                if (wasDark != nowDark) {
                    // 底色明暗变了，HTML 里的字色是构建时写死的：重建当前页，
                    // 否则深底上留深色字（或浅底留亮色字）看不清。
                    if (docDialog != null && docDialog.isShowing()) loadDocument();
                    if (tableDialog != null && tableDialog.isShowing()
                            && ViewerController.this.tableHtml != null) {
                        loadTableContent(ViewerController.this.tableHtml);
                    }
                    if (codeDialog != null && codeDialog.isShowing()) loadCodePreview();
                }
                LogUtil.i(TAG, "viewer bg picked: %s", hex);
            }
        });
    }

    /** 控件底色 + DOM 背景一起改；DOM 用统一脚本，保证表格单元格也跟随、字体色不动。 */
    private void applyBg(WebView wv, int argb, String hex) {
        if (wv == null) return;
        try { wv.setBackgroundColor(argb); } catch (Exception ignored) {}
        evalJs(wv, "if(typeof viewerSetBg==='function')viewerSetBg('" + hex + "')");
    }

    /**
     * 绑定「导出为 PNG/JPEG」按钮，四类查看器共用。
     *
     * @param direct 图片查看器传 {@link #currentBitmapSource}：当前页是本地可读源时
     *               直接落原图（零背景、保原分辨率）；其余查看器传 null，走截图 + 裁背景。
     */
    private void bindExport(View view, final WebView wv, final String tag,
                            final ViewerExport.DirectSource direct) {
        Button b = (Button) view.findViewById(R.id.viewer_export);
        if (b == null) return;
        b.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                ViewerExport.choose(activity, wv, bgColor, tag, direct);
            }
        });
    }

    /**
     * 当前页是否来自本地可读源（{@code data:} / {@code file:}）。
     *
     * <p>只在图片查看器、且当前页是位图时返回非 null：SVG 是标记片段没有可直出的
     * 位图字节，{@code http(s)} 不在导出时二次下载（防盗链/超时/流量不可控），
     * 两者都返回 null 走截图 + 裁背景。
     */
    private String currentBitmapSource() {
        if (imageList == null || imageIndex < 0 || imageIndex >= imageList.size()) return null;
        ImageInfo info = imageList.get(imageIndex);
        if (!"raster".equals(info.type)) return null;
        String s = info.src;
        if (s == null) return null;
        if (s.startsWith("data:image/") || s.startsWith("file://")) return s;
        return null;
    }

    /**
     * 让旋转后的内容保持在正坐标区间的 CSS。裸 rotate() 会绕元素中心转，
     * 把部分内容推到负 x/y 被裁掉且无法滚动到（"旋转后被截断"）。
     * translate 百分比相对元素自身盒子（W×H），所以 90/270 时包裹层必须按
     * 交换后的盒子（竖↔横）给尺寸，否则位移落在错误的轴上，内容整体移出屏幕。
     */
    private static String rotateTransform(int deg) {
        switch (deg) {
            case 90:
                return "-webkit-transform:rotate(90deg) translateY(-100%);" +
                        "transform:rotate(90deg) translateY(-100%);" +
                        "-webkit-transform-origin:0 0;transform-origin:0 0;";
            case 180:
                return "-webkit-transform:translate(100%,100%) rotate(180deg);" +
                        "transform:translate(100%,100%) rotate(180deg);" +
                        "-webkit-transform-origin:0 0;transform-origin:0 0;";
            case 270:
                return "-webkit-transform:translateY(100%) rotate(270deg);" +
                        "transform:translateY(100%) rotate(270deg);" +
                        "-webkit-transform-origin:0 0;transform-origin:0 0;";
            default:
                return "";
        }
    }

    /**
     * 代码/SVG/HTML 预览包裹层专用的旋转 CSS。
     *
     * <p>包裹层是整宽（W = 视口宽，H = 内容高），而 rotateTransform 里的百分比
     * 位移是相对这个盒子计算的。90/270 时可视内容要占交换后的盒子，裸
     * translateY(-100%) 会按包裹层的*高度*在旋转轴上位移，内容整体落到可视区
     * 之外（"旋转后空白"）。给交换后的轴补显式像素宽度，才能让旋转后的内容
     * 落在正坐标区间并可滚动到。
     */
    private static String rotateTransformWrap(int deg, int boxW, int boxH) {
        if (deg == 90) {
            return "width:" + boxH + "px;" +
                    "-webkit-transform:rotate(90deg) translate(0,-100%);" +
                    "transform:rotate(90deg) translate(0,-100%);" +
                    "-webkit-transform-origin:0 0;transform-origin:0 0;";
        }
        if (deg == 270) {
            return "width:" + boxH + "px;" +
                    "-webkit-transform:rotate(-90deg) translate(-100%,0);" +
                    "transform:rotate(-90deg) translate(-100%,0);" +
                    "-webkit-transform-origin:0 0;transform-origin:0 0;";
        }
        if (deg == 180) {
            return "-webkit-transform:translate(100%,100%) rotate(180deg);" +
                    "transform:translate(100%,100%) rotate(180deg);" +
                    "-webkit-transform-origin:0 0;transform-origin:0 0;";
        }
        return "";
    }

    /** API 19+ 用 evaluateJavascript，API 18 回退 loadUrl。 */
    private static void evalJs(WebView wv, String js) {
        if (wv == null) return;
        if (android.os.Build.VERSION.SDK_INT >= 19) {
            wv.evaluateJavascript(js, null);
        } else {
            LogUtil.v(TAG, "evalJs: API<19 fallback loadUrl: %s", LogUtil.preview(js, 120));
            // loadUrl 会按 URL 解析：'#' 之后整段丢失、'%' 触发解码，代码里这两者都常见
            wv.loadUrl("javascript:" + TextKit.forJsUrl(js));
        }
    }

    /** 屏幕旋转后 dialog 窗口尺寸需要重新铺满，否则会留下黑边。 */
    void onConfigurationChanged() {
        // 部分 ROM 在配置变更时会重建 WebView 渲染层，DOM 内联背景可能丢失。
        // 用持久化字段重新施加一次，保证「旋转后背景色不改回默认」。
        String hex = ViewerBg.hex(bgColor);
        applyBg(imageWebView, bgColor, hex);
        applyBg(tableWebView, bgColor, hex);
        applyBg(codeWebView, bgColor, hex);
        applyBg(docWebView, bgColor, hex);
        if (imageDialog != null && imageDialog.isShowing()) {
            imageDialog.getWindow().setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        if (tableDialog != null && tableDialog.isShowing()) {
            tableDialog.getWindow().setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        if (codeDialog != null && codeDialog.isShowing()) {
            codeDialog.getWindow().setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        if (docDialog != null && docDialog.isShowing()) {
            docDialog.getWindow().setLayout(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
    }

    /** 页面销毁时释放三个预览 WebView，避免持有已销毁的 Activity。 */
    void destroy() {
        // 任何一步抛异常都不能打断后续释放（否则泄漏 WebView，且 onDestroy 抛 = 闪退）
        try {
            // 顺序不能反：每个对话框的 onDismiss 里也会 destroy 自己的 WebView。
            // 先 destroy 再 dismiss，回调拿到的就是已经销毁的实例（第二次 destroy 直接崩）。
            if (imageDialog != null) {
                try { imageDialog.dismiss(); } catch (Throwable ignored) {}
                imageDialog = null;
            }
            if (tableDialog != null) {
                try { tableDialog.dismiss(); } catch (Throwable ignored) {}
                tableDialog = null;
            }
            if (codeDialog != null) {
                try { codeDialog.dismiss(); } catch (Throwable ignored) {}
                codeDialog = null;
            }
            if (docDialog != null) {
                try { docDialog.dismiss(); } catch (Throwable ignored) {}
                docDialog = null;
            }
            if (imageWebView != null) {
                try { imageWebView.destroy(); } catch (Throwable ignored) {}
                imageWebView = null;
            }
            if (tableWebView != null) {
                try { tableWebView.destroy(); } catch (Throwable ignored) {}
                tableWebView = null;
            }
            if (codeWebView != null) {
                try { codeWebView.destroy(); } catch (Throwable ignored) {}
                codeWebView = null;
            }
            if (docWebView != null) {
                try { docWebView.destroy(); } catch (Throwable ignored) {}
                docWebView = null;
            }
        } catch (Throwable t) {
            LogUtil.w(TAG, "destroy failed: %s", t.getMessage());
        }
    }
}
