package xyz.zip8919.app.aichat;

import android.webkit.WebView;

/**
 * 老设备兼容封装。
 *
 * <p>目标运行时是 API 19（Android 4.4.2），minSdk 18；{@code WebView.evaluateJavascript}
 * 及其回调从 API 19 才有，API 18 只能走 {@code loadUrl("javascript:...")}。这里把版本
 * 判断集中到一处，业务代码只调用封装方法，避免 SDK_INT 分支继续散落在 MainActivity。
 */
final class CompatKit {

    private CompatKit() {
    }

    /**
     * 当前系统是否支持带回调的 {@code evaluateJavascript}（API 19+）。
     *
     * <p>需要读取 JS 返回值的调用方在 API 18 上必须走各自的降级分支，
     * 因为 {@code loadUrl("javascript:...")} 没有可靠的回传通道。
     */
    static boolean supportsEvaluateJavascript() {
        return android.os.Build.VERSION.SDK_INT >= 19;
    }

    /**
     * 向 WebView 下发一段脚本：API 19+ 用 {@code evaluateJavascript}，
     * API 18 回退到 {@code javascript:} URL。调用方负责线程与异常处理。
     */
    static void evalJs(WebView wv, String js) {
        if (supportsEvaluateJavascript()) {
            wv.evaluateJavascript(js, null);
        } else {
            wv.loadUrl("javascript:" + TextKit.forJsUrl(js));
        }
    }
}
