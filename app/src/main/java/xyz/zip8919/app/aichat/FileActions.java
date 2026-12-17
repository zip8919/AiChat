package xyz.zip8919.app.aichat;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.util.Base64;
import android.view.ViewGroup;
import android.webkit.WebView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.Locale;

/**
 * 文件类操作的统一入口：判断类型、用第三方应用打开、分享、预览图片。
 *
 * <p>原先这套逻辑散在小工具页里，存储管理的两个列表各自抄了一份（而且抄漏了
 * 一半类型），结果是同一个文件在不同页面能用不同应用打开。收在一处之后，
 * 「打开方式不对」只需要改这张表。
 *
 * <p>所有方法都必须在主线程调用（会直接弹 UI）。
 */
final class FileActions {

    private static final String TAG = "FileActions";

    /** 单张图片做 base64 预览的上限，超出退回「用第三方应用打开」。 */
    private static final long PREVIEW_MAX_BYTES = 8L * 1024 * 1024;
    /** 预览对话框能安全承载的 data URI 上限（字符数，约 3MB 原始字节）。 */
    private static final int PREVIEW_URI_MAX_CHARS = 4 * 1024 * 1024;

    private FileActions() {
    }

    /**
     * 扩展名 → MIME。
     *
     * <p>不写成一张大表也不用系统 {@code MimeTypeMap}：API 18 的映射表缺很多类型
     * （svg / js / webp 常缺），缺了就会退成 {@code *}{@code /*}，系统把文件列表
     * 里所有应用都列出来——用户看到的「默认应用错误」多半是这一步造成的。
     * 这里先查自己的表，查不到再问系统，最后才退到 {@code application/octet-stream}。
     */
    static String mimeOf(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.US);
        int dot = n.lastIndexOf('.');
        String ext = dot >= 0 && dot < n.length() - 1 ? n.substring(dot + 1) : "";

        if (ext.equals("png")) return "image/png";
        if (ext.equals("jpg") || ext.equals("jpeg")) return "image/jpeg";
        if (ext.equals("gif")) return "image/gif";
        if (ext.equals("webp")) return "image/webp";
        if (ext.equals("bmp")) return "image/bmp";
        if (ext.equals("svg")) return "image/svg+xml";
        if (ext.equals("pdf")) return "application/pdf";
        if (ext.equals("html") || ext.equals("htm")) return "text/html";
        if (ext.equals("css")) return "text/css";
        if (ext.equals("js")) return "application/javascript";
        if (ext.equals("json")) return "application/json";
        if (ext.equals("xml")) return "text/xml";
        if (ext.equals("txt") || ext.equals("log") || ext.equals("ini")
                || ext.equals("cfg") || ext.equals("conf")) return "text/plain";
        if (ext.equals("md") || ext.equals("markdown")) return "text/markdown";
        if (ext.equals("csv")) return "text/csv";
        if (ext.equals("zip")) return "application/zip";
        if (ext.equals("apk")) return "application/vnd.android.package-archive";
        if (ext.equals("mp4")) return "video/mp4";
        if (ext.equals("mp3")) return "audio/mpeg";

        String sys = android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(ext);
        if (sys != null && sys.length() > 0) return sys;

        // 不认识就按二进制流给：宁可让用户从「能处理二进制」的应用里挑，
        // 也不要给 */* 把文本编辑器、浏览器全列进来
        return "application/octet-stream";
    }

    /**
     * 位图才算「图片」。
     *
     * <p>{@code .svg} 故意排除在外：它是文本（能编辑、能高亮），而且
     * {@code BitmapFactory} 不认它。以前按 MIME 的 {@code image/} 前缀一刀切，
     * 结果 SVG 被当成图片送去预览，WebView 的 {@code <img src="data:image/svg+xml">}
     * 在部分内核算不出尺寸，直接显示「图片已损坏」的占位图，编辑入口也被一起挡掉。
     */
    static boolean isImage(String name) {
        String ext = extOf(name);
        return ext.equals("png") || ext.equals("jpg") || ext.equals("jpeg")
                || ext.equals("gif") || ext.equals("webp") || ext.equals("bmp");
    }

    static boolean isSvg(String name) {
        return "svg".equals(extOf(name));
    }

    private static String extOf(String name) {
        String n = name == null ? "" : name.toLowerCase(Locale.US);
        int dot = n.lastIndexOf('.');
        return dot >= 0 && dot < n.length() - 1 ? n.substring(dot + 1) : "";
    }

    /**
     * 用第三方应用打开。
     *
     * <p>走 chooser 而不是裸 {@code ACTION_VIEW}：系统里一旦有应用把该 MIME 注册成
     * 默认，用户就再也选不到别的——「默认应用错误」正是这么来的。每次给一次选择，
     * 代价是一次点击，收益是用户永远能自己纠正。
     */
    static void open(Activity a, File f) {
        if (a == null || f == null || !f.isFile()) {
            AcToast.show(a, Strings.get(R.string.fileactions_001));
            return;
        }
        String mime = mimeOf(f.getName());
        try {
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(FileActions.uriOf(f), mime);
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            a.startActivity(Intent.createChooser(view, Strings.get(R.string.fileactions_002, f.getName())));
            LogUtil.i(TAG, "open: %s mime=%s", f.getName(), mime);
        } catch (ActivityNotFoundException e) {
            AcToast.showLong(a, Strings.get(R.string.fileactions_003, f.getName()));
        } catch (Throwable t) {
            LogUtil.w(TAG, "open failed: %s : %s", f.getName(), t.getMessage());
            AcToast.show(a, Strings.get(R.string.fileactions_005));
        }
    }

    /** 分享给其它应用（微信 / 邮件 / 网盘…）。 */
    static void share(Activity a, File f) {
        if (a == null || f == null || !f.isFile()) {
            AcToast.show(a, Strings.get(R.string.fileactions_006));
            return;
        }
        String mime = mimeOf(f.getName());
        try {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType(mime);
            send.putExtra(Intent.EXTRA_STREAM, FileActions.uriOf(f));
            send.putExtra(Intent.EXTRA_SUBJECT, f.getName());
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            a.startActivity(Intent.createChooser(send, Strings.get(R.string.fileactions_007, f.getName())));
            LogUtil.i(TAG, "share: %s mime=%s", f.getName(), mime);
        } catch (Throwable t) {
            LogUtil.w(TAG, "share failed: %s : %s", f.getName(), t.getMessage());
            AcToast.show(a, Strings.get(R.string.fileactions_008));
        }
    }

    static Uri uriOf(File f) {
        return FilePathProvider.uriFor(f);
    }

    // ==================== 文本类：查看 / 编辑 / 预览运行 ====================

    /** 只读查看文本内容，带语法高亮，可一键复制全文。 */
    static void viewText(final Activity a, final File f) {
        if (a == null || f == null || !f.isFile()) return;
        if (isImage(f.getName())) {
            previewImage(a, f);
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                try {
                    final String content = StorageManager.getInstance(a.getApplicationContext())
                            .readFile(f.getAbsolutePath());
                    if (content == null) {
                        a.runOnUiThread(new Runnable() {
                            public void run() {
                                if (a.isFinishing() || a.isDestroyed()) return;
                                AcToast.show(a, Strings.get(R.string.fileactions_009));
                            }
                        });
                        return;
                    }
                    final String lang = sniffLang(f.getName(), content);
                    final String html = buildHighlightHtml(content, lang);
                    a.runOnUiThread(new Runnable() {
                        public void run() {
                            if (a.isFinishing() || a.isDestroyed()) return;
                            try {
                                showTextDialog(a, f, content, lang, html);
                            } catch (Throwable t) {
                                // 4.4 上 Activity 已结束时 show() 抛 BadTokenException，
                                // 未捕获就是整页闪退；提示一次即可，不能让主线程挂掉
                                LogUtil.w(TAG, "showTextDialog failed: %s", t.getMessage());
                                AcToast.show(a, Strings.get(R.string.fileactions_005));
                            }
                        }
                    });
                } catch (Throwable t) {
                    LogUtil.w(TAG, "viewText failed: %s : %s", f.getName(), t.getMessage());
                }
            }
        }, "aichat-view-text").start();
    }

    /**
     * 语言判定：**先看扩展名，再看内容**。
     *
     * <p>只看内容会栽在带 XML 声明的 SVG 上：{@code <?xml version="1.0"?>} 开头，
     * 内容嗅探命中 {@code startsWith("<")} 就判成 html，于是矢量图被当成网页渲染，
     * 用户看到一片空白。
     */
    static String sniffLang(String name, String content) {
        String byExt = FileKinds.languageOf(name);
        if (byExt.length() > 0) return byExt;
        return MainActivity.detectLang(content);
    }

    /** 按扩展名判断是不是二进制。二进制文件绝不能当文本读写：按 UTF-8 解再存回去，等于把文件写坏。 */
    static boolean isBinaryName(String name) {
        // svg 的 MIME 也是 image/*，但它是纯文本，必须放过
        if (isSvg(name)) return false;
        String m = mimeOf(name);
        return m.startsWith("image/") || m.equals("application/zip")
                || m.equals("application/pdf") || m.startsWith("audio/")
                || m.startsWith("video/")
                || m.equals("application/vnd.android.package-archive");
    }

    /**
     * 文件头兜底判定：扩展名可能被改名改掉（例如把 {@code x.png} 改成「截图 v2.0」），
     * 只靠名字判二进制就会漏，随后按 UTF-8 读出乱码再写回，等于把原图永久写坏。
     *
     * <p>只看前 512 字节：出现 NUL 直接判二进制；C0 控制字符（\t \n \r 之外）占比超过
     * 10% 也判二进制。多字节 UTF-8（中文）高位字节不受影响。
     */
    private static boolean looksBinary(File f) {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            byte[] buf = new byte[512];
            int n = in.read(buf);
            if (n <= 0) return false;   // 空文件按文本处理
            int bad = 0;
            for (int i = 0; i < n; i++) {
                int b = buf[i] & 0xFF;
                if (b == 0) return true;
                if (b < 0x09 || (b > 0x0D && b < 0x20)) bad++;
            }
            return bad * 100 / n > 10;
        } catch (Throwable t) {
            // 读不出来就别让用户编辑：写坏的比例远高于「确实是文本但读不了」
            return true;
        } finally {
            if (in != null) {
                try { in.close(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * 非 UTF-8 文本兜底：{@code readFile} 按 UTF-8 解码，非法字节会被替换成 U+FFFD，
     * 保存时再原路写回，整篇中文就永久变成「�」。Windows 记事本产出的 GBK 文本很常见，
     * 只读前 8KB 做一次严格解码即可判定（endOfInput=false，允许末尾多字节被截断）。
     */
    private static boolean looksNonUtf8(File f) {
        java.io.FileInputStream in = null;
        try {
            in = new java.io.FileInputStream(f);
            byte[] buf = new byte[8192];
            int n = in.read(buf);
            if (n <= 0) return false;
            java.nio.charset.CharsetDecoder dec = java.nio.charset.Charset.forName("UTF-8")
                    .newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT);
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf, 0, n);
            java.nio.charset.CoderResult r =
                    dec.decode(bb, java.nio.CharBuffer.allocate(n + 8), false);
            return r.isError();
        } catch (Throwable t) {
            return false;   // 读失败交给后面的 readFile 报「读取失败」，这里不拦
        } finally {
            if (in != null) {
                try { in.close(); } catch (Throwable ignored) {}
            }
        }
    }

    /** 编辑文本并覆盖保存。{@code onSaved} 用于让调用页刷新列表，可为 null。 */
    static void editText(final Activity a, final File f, final Runnable onSaved) {
        if (a == null || f == null || !f.isFile()) return;
        if (isImage(f.getName())) {
            AcToast.show(a, Strings.get(R.string.fileactions_010));
            return;
        }
        if (isBinaryName(f.getName())) {
            AcToast.show(a, Strings.get(R.string.fileactions_011));
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                if (looksBinary(f)) {
                    a.runOnUiThread(new Runnable() {
                        public void run() {
                            if (a.isFinishing() || a.isDestroyed()) return;
                            AcToast.show(a, Strings.get(R.string.fileactions_012));
                        }
                    });
                    return;
                }
                if (looksNonUtf8(f)) {
                    // 按 UTF-8 读出来就已经是 U+FFFD 了，保存回去必然把原文写坏
                    a.runOnUiThread(new Runnable() {
                        public void run() {
                            if (a.isFinishing() || a.isDestroyed()) return;
                            AcToast.show(a, Strings.get(R.string.fileactions_013));
                        }
                    });
                    return;
                }
                final String content = StorageManager.getInstance(a.getApplicationContext())
                        .readFile(f.getAbsolutePath());
                a.runOnUiThread(new Runnable() {
                    public void run() {
                        if (a.isFinishing() || a.isDestroyed()) return;
                        if (content == null) {
                            AcToast.show(a, Strings.get(R.string.fileactions_014));
                            return;
                        }
                        final android.widget.EditText input = new android.widget.EditText(a);
                        input.setInputType(android.text.InputType.TYPE_CLASS_TEXT
                                | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
                                | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
                        input.setText(content);
                        input.setTextSize(12);
                        AcDialog.builder(a)
                                .setTitle(Strings.get(R.string.fileactions_015, f.getName()))
                                .setView(input)
                                .setPositiveButton(Strings.get(R.string.fileactions_016), new DialogInterface.OnClickListener() {
                                    public void onClick(DialogInterface d, int w) {
                                        String ok = StorageManager.getInstance(a.getApplicationContext())
                                                .saveExport(f.getName(), input.getText().toString());
                                        LogUtil.i(TAG, "editText: save %s ok=%s",
                                                f.getName(), (ok != null));
                                        if (ok == null) {
                                            AcToast.show(a, Strings.get(R.string.fileactions_017));
                                            return;
                                        }
                                        StorageActivity.invalidateCache();
                                        if (onSaved != null) onSaved.run();
                                    }
                                })
                                .setNegativeButton(Strings.get(R.string.fileactions_018), null)
                                .show();
                    }
                });
            }
        }, "aichat-edit-text").start();
    }

    /**
     * 预览 / 运行：html、svg 交给查看器（源码与渲染效果可切换）；
     * 脚本交给 {@link JsRunnerActivity} 直接执行；
     * 其余文本进查看器的源码页（带高亮，可复制、可另存），不再塞进 JS 运行器——
     * 那段文本本来就不是脚本，进运行器只会得到一个「脚本出错」的控制台。
     */
    static void previewCode(final Activity a, final ViewerController viewer, final File f) {
        if (a == null || f == null || !f.isFile()) return;
        final String name = f.getName();
        if (isImage(name)) {
            previewImage(a, f);
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                try {
                    final String content = StorageManager.getInstance(a.getApplicationContext())
                            .readFile(f.getAbsolutePath());
                    a.runOnUiThread(new Runnable() {
                        public void run() {
                            if (a.isFinishing() || a.isDestroyed()) return;
                            if (content == null) {
                                AcToast.show(a, Strings.get(R.string.fileactions_019));
                                return;
                            }
                            String lang = sniffLang(name, content);
                            LogUtil.i(TAG, "previewCode: %s lang=%s", name, lang);
                            try {
                                // 判据看后缀：.mjs / .jsx / .cjs 在高亮表里没有对应语言（lang 为空），
                                // 但它们是脚本，运行器才是该去的地方
                                if (FileKinds.isRunnable(lang) || FileKinds.isScriptFile(name)) {
                                    a.startActivity(MainActivity.newJsRunnerIntent(a, content,
                                            lang.length() > 0 ? lang : "js"));
                                } else {
                                    // 查看器默认源码视图；html / svg / md 右上角还能切到渲染效果
                                    viewer.showDocument(name, lang, content);
                                }
                            } catch (Throwable t) {
                                LogUtil.w(TAG, "previewCode failed: %s : %s", name, t.getMessage());
                                AcToast.show(a, Strings.get(R.string.fileactions_005));
                            }
                        }
                    });
                } catch (Throwable t) {
                    LogUtil.w(TAG, "previewCode read failed: %s : %s", name, t.getMessage());
                }
            }
        }, "aichat-preview-code").start();
    }

    private static void showTextDialog(Activity a, File f, final String content,
                                       String lang, String html) {
        final WebView wv = new WebView(a);
        wv.getSettings().setJavaScriptEnabled(false);
        wv.setBackgroundColor(0xFFFFFFFF);
        int viewH = (int) (a.getResources().getDisplayMetrics().density * 380);
        wv.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, viewH));
        wv.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);
        AlertDialog dialog = AcDialog.builder(a)
                .setTitle(f.getName() + "  [" + lang + "]")
                .setView(wv)
                .setPositiveButton(Strings.get(R.string.fileactions_020), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        if (!ClipPermission.ensureOrGuide(a)) return;
                        android.content.ClipboardManager cm =
                                (android.content.ClipboardManager) a.getSystemService(
                                        android.content.Context.CLIPBOARD_SERVICE);
                        if (cm != null) {
                            cm.setPrimaryClip(android.content.ClipData.newPlainText("aichat", content));
                            AcToast.show(a, Strings.get(R.string.fileactions_021));
                        }
                    }
                })
                .setNegativeButton(Strings.get(R.string.fileactions_022), null)
                .create();
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            public void onDismiss(DialogInterface d) {
                try { wv.destroy(); } catch (Throwable ignored) { }
            }
        });
        dialog.show();
    }

    private static String buildHighlightHtml(String content, String lang) {
        return "<!DOCTYPE html><html><head><meta charset=\"UTF-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<style>"
                + "html,body{margin:0;padding:0;background:#fff;}"
                + "pre{margin:8px;padding:8px;background:#F5F5F5;font-family:monospace;font-size:12px;"
                + "white-space:pre-wrap;word-wrap:break-word;}"
                + ".tk-kw{color:#d73a49;font-weight:bold;}"
                + ".tk-str{color:#032f62;}"
                + ".tk-cmt{color:#6a737d;font-style:italic;}"
                + ".tk-num{color:#005cc5;}"
                + ".tk-type{color:#6f42c1;}"
                + ".tk-fn{color:#6f42c1;}"
                + ".tk-op{color:#d73a49;}"
                + "</style></head><body><pre>"
                + CodeHighlighter.highlight(content, lang)
                + "</pre></body></html>";
    }

    /**
     * 应用内预览图片：读成 base64 data URI 塞进 WebView。不用 {@code file://}，
     * 避免 WebView 的文件访问限制；读盘与编码都在后台线程。
     */
    static void previewImage(final Activity a, final File f) {
        // 参数必须 final：匿名内部类要捕获它们（项目按 Java 7 语法编译）
        if (a == null || f == null || !f.isFile()) {
            AcToast.show(a, Strings.get(R.string.fileactions_023));
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                try {
                    final String uri = readImageDataUri(f);
                    a.runOnUiThread(new Runnable() {
                        public void run() {
                            if (a.isFinishing() || a.isDestroyed()) return;
                            if (uri == null) {
                                AcToast.showLong(a, Strings.get(R.string.fileactions_024));
                                return;
                            }
                            try {
                                showImageDialog(a, f, uri);
                            } catch (Throwable t) {
                                LogUtil.w(TAG, "showImageDialog failed: %s : %s",
                                        f.getName(), t.getMessage());
                                AcToast.show(a, Strings.get(R.string.fileactions_005));
                            }
                        }
                    });
                } catch (Throwable t) {
                    LogUtil.w(TAG, "previewImage failed: %s : %s", f.getName(), t.getMessage());
                }
            }
        }, "aichat-preview-image").start();
    }

    private static String readImageDataUri(File f) {
        long len = f.length();
        if (len > PREVIEW_MAX_BYTES || len == 0) return null;
        String lower = f.getName().toLowerCase(Locale.US);
        if (lower.endsWith(".gif") || lower.endsWith(".webp")) {
            // 动图必须保留原始字节：BitmapFactory 只会取首帧，走采样会把动画弄没。
            FileInputStream in = null;
            try {
                in = new FileInputStream(f);
                ByteArrayOutputStream bos = new ByteArrayOutputStream((int) len);
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
                String uri = "data:" + mimeOf(f.getName()) + ";base64,"
                        + Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP);
                return uri.length() <= PREVIEW_URI_MAX_CHARS ? uri : null;
            } catch (IOException e) {
                LogUtil.w(TAG, "readImageDataUri failed: %s", e.getMessage());
                return null;
            } finally {
                if (in != null) {
                    try { in.close(); } catch (IOException ignored) { }
                }
            }
        }
        // 静态图走采样：4000x3000 直接 base64 会让 WebView 解码出 48MB 位图。
        // viewDataUri 按 alpha 重编码，输出可能反而大于输入，这里再卡一道上限。
        String uri = AttachmentFiles.viewDataUri(f.getAbsolutePath());
        return uri != null && uri.length() <= PREVIEW_URI_MAX_CHARS ? uri : null;
    }

    private static void showImageDialog(final Activity a, final File f, String dataUri) {
        final WebView wv = new WebView(a);
        wv.getSettings().setJavaScriptEnabled(false);
        wv.getSettings().setBuiltInZoomControls(true);
        wv.getSettings().setDisplayZoomControls(false);
        wv.getSettings().setUseWideViewPort(true);
        wv.getSettings().setLoadWithOverviewMode(true);
        wv.setBackgroundColor(0xFF202020);
        int viewH = (int) (a.getResources().getDisplayMetrics().density * 420);
        wv.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, viewH));
        String html = "<!DOCTYPE html><html><head>"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1.0,user-scalable=yes\">"
                + "<style>*{margin:0;padding:0;}"
                + "html,body{width:100%;height:100%;background:#202020;display:table;}"
                + ".cell{display:table-cell;vertical-align:middle;text-align:center;}"
                + "img{max-width:100%;max-height:100%;}</style></head><body>"
                + "<div class=\"cell\"><img src=\"" + dataUri + "\"></div>"
                + "</body></html>";
        wv.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null);

        AlertDialog dialog = AcDialog.builder(a)
                .setTitle(f.getName())
                .setView(wv)
                .setPositiveButton(Strings.get(R.string.fileactions_025), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        open(a, f);
                    }
                })
                .setNeutralButton(Strings.get(R.string.fileactions_026), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        share(a, f);
                    }
                })
                .setNegativeButton(Strings.get(R.string.fileactions_027), null)
                .create();
        dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            public void onDismiss(DialogInterface d) {
                // 不销毁会每次预览泄漏一个 WebView 及其渲染资源
                try { wv.destroy(); } catch (Throwable ignored) { }
            }
        });
        dialog.show();
    }
}
