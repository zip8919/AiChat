package xyz.zip8919.app.aichat;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * 反馈附件预览：取数据 → 交给已有的 {@link ViewerController}。
 *
 * <p>刻意不另做预览页。App 里的查看器（图片 / 表格 / 代码 / 文件）本来就带缩放、
 * 旋转、背景色、导出和上下条，再写一套只是多一份要维护、还缺这些功能的分支。
 * 这里只负责「把网络附件变成查看器认得的东西」：
 * <ul>
 *   <li>图片 → 下载 → 采样解码 → data URI → {@link ViewerController#showImage}；
 *       一次把所有图片都转好，查看器里的上一张/下一张直接用</li>
 *   <li>文本（日志、JSON、CSV、代码等）→ {@link ViewerController#showDocument}，
 *       该高亮的按后缀高亮，.md 还能切渲染预览</li>
 *   <li>PDF 与其它二进制 → 查看器打不开，交还调用方用系统应用打开</li>
 * </ul>
 */
final class AttachmentViewer {

    private static final String TAG = "AttachmentViewer";

    /** 单张图片的下载上限，超过就不整张读进内存。 */
    private static final int IMAGE_MAX_BYTES = 20 * 1024 * 1024;
    /** 查看器里的大图长边，与本地附件一致（再大 base64 也进不了 WebView）。 */
    private static final int VIEW_PX = 1600;
    /** 单张压缩后的字节上限，超了降一档质量重压。 */
    private static final int VIEW_URI_MAX_BYTES = 900 * 1024;

    private AttachmentViewer() {
    }

    /** 附件是什么，决定走哪个查看器。取值与后端 {@code kind}、网页端保持一致。 */
    static final class Kind {
        static final String IMAGE = "image";
        static final String TEXT = "text";
        static final String PDF = "pdf";
        static final String OTHER = "other";
        /** 主题包：本地按主题解析后给详情 + 主题预览，不按文本看。 */
        static final String THEME = "theme";
    }

    /** 能不能在应用内的查看器里看。 */
    static boolean canPreview(String kind) {
        return Kind.IMAGE.equals(kind) || Kind.TEXT.equals(kind) || Kind.THEME.equals(kind);
    }

    /**
     * 打开一条附件。
     *
     * @param items   同一条反馈下的全部附件，图片会一起交给查看器以支持上下条
     * @param start   从哪一条开始（按地址定位，列表顺序变了也不错位）
     * @param onFallback 应用内看不了的，回调交给调用方用系统打开
     */
    static void open(final Activity activity, final ViewerController viewer,
                     final List<Item> items, final Item start,
                     final Fallback onFallback) {
        open(activity, viewer, items, start, null, onFallback, null);
    }

    /**
     * @param inlineTheme 已经解析出来的主题（例如从反馈正文里抠出来的）。非空时
     *                    主题附件直接用它，不再去网络取——取回来也常常是空内容。
     */
    static void open(final Activity activity, final ViewerController viewer,
                     final List<Item> items, final Item start, final Theme inlineTheme,
                     final Fallback onFallback, final Handoff handoff) {
        if (activity == null || viewer == null || items == null || start == null) return;

        if (Kind.IMAGE.equals(start.kind)) {
            openImages(activity, viewer, items, start, onFallback, handoff);
            return;
        }
        if (start.isTheme()) {
            openTheme(activity, viewer, start, inlineTheme, onFallback, handoff);
            return;
        }
        if (Kind.TEXT.equals(start.kind)) {
            openText(activity, viewer, start, onFallback, handoff);
            return;
        }
        // PDF 需要系统阅读器渲染，其它二进制本来也没有可读内容，不需要等下载
        if (onFallback != null) onFallback.openWithSystem(start.url);
    }

    /**
     * 应用内打开这条附件之前，是否要先等网络。
     *
     * <p>图片、文字、主题包都是从服务端取回来的（主题包还要解析、落临时文件），
     * 这段时间宿主页面没有任何变化；其它二进制直接交系统应用处理，不需要等。
     */
    static boolean needsNetwork(Item it) {
        if (it == null) return false;
        if (Kind.TEXT.equals(it.kind) || Kind.IMAGE.equals(it.kind)) return true;
        return it.isTheme();
    }

    /** 应用内看不到时的出口，通常是 {@code Intent.ACTION_VIEW}。 */
    interface Fallback {
        void openWithSystem(String url);
    }

    /**
     * 内容已取到（或确认取不到）、马上要交给查看器。
     *
     * <p>给宿主收起「打开中」用。宿主点下去就先挂上转圈，而下载、解码都在后台，
     * 下载回来的那一帧不通知，宿主只能靠定时猜：猜短了会在下载途中把圈收掉，
     * 猜长了就变成「圈一直转，点别的按钮才消失」。
     */
    interface Handoff {
        void onDataReady();
    }

    /** 一条附件。kind 取自接口，老接口没带就按后缀猜。 */
    static final class Item {
        final String name;
        final String sizeText;
        final String url;
        String kind;

        Item(String name, String sizeText, String url, String kind) {
            this.name = name == null ? "" : name;
            this.sizeText = sizeText == null ? "" : sizeText;
            this.url = url == null ? "" : url;
            String k = kind == null ? "" : kind;
            this.kind = k.length() == 0 ? guessKind(this.name) : k;
        }

        /**
         * 按内容判定是主题包时打上标记。
         *
         * <p>服务端认不出 {@code .actheme}，会把 kind 写成 {@code other}；文件名又被
         * 改过（少后缀、被重命名）时连后缀都靠不住。调用方按内容认出主题后调这里，
         * 后续预览就统一走主题那条路。
         */
        void markTheme() {
            this.kind = Kind.THEME;
        }

        /**
         * 是不是主题文件。
         *
         * <p>两种来源都要认：老附件没有 {@code kind}，只能看后缀；
         * 新接口把 {@code .actheme} 归成 {@code other}（服务端不认这个类型），
         * 于是也要按后缀兜一次——不然主题永远落到「按纯文本打开」那条路上。
         */
        boolean isTheme() {
            return Kind.THEME.equals(kind) || name.toLowerCase().endsWith(THEME_SUFFIX);
        }
    }

    /** 主题包后缀，与 {@link ThemeRepository} 落盘用的一致。 */
    static final String THEME_SUFFIX = ".actheme";

    /** 接口里的附件数组 → 列表；没有地址的条目直接丢掉。 */
    static List<Item> parse(JSONArray arr) {
        List<Item> out = new ArrayList<Item>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Item it = new Item(o.optString("name"), o.optString("sizeText"),
                    o.optString("url"), o.optString("kind"));
            if (it.url.length() == 0) continue;
            out.add(it);
        }
        return out;
    }

    /** 老接口没带 kind 时按后缀判断，至少图片与文本能认出来。 */
    static String guessKind(String name) {
        String n = name == null ? "" : name.toLowerCase();
        if (n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg")
                || n.endsWith(".gif") || n.endsWith(".webp") || n.endsWith(".bmp")) {
            return Kind.IMAGE;
        }
        if (n.endsWith(".pdf")) return Kind.PDF;
        if (n.endsWith(".log") || n.endsWith(".txt") || n.endsWith(".json") || n.endsWith(".md")
                || n.endsWith(".csv") || n.endsWith(".xml") || n.endsWith(".yml")
                || n.endsWith(".yaml") || n.endsWith(".ini") || n.endsWith(".cfg")
                || n.endsWith(".conf") || n.endsWith(".java") || n.endsWith(".js")
                || n.endsWith(".html") || n.endsWith(".htm") || n.endsWith(".svg")) {
            return Kind.TEXT;
        }
        return Kind.OTHER;
    }

    // ---------------------------------------------------------------- 图片

    /**
     * 所有图片一起转成 data URI 再开查看器：查看器按数组翻页，
     * 只给一张就变成「点了下一张是空白」。
     */
    private static void openImages(final Activity activity, final ViewerController viewer,
                                   final List<Item> items, final Item start,
                                   final Fallback onFallback, final Handoff handoff) {
        final List<Item> images = new ArrayList<Item>();
        int startIndex = 0;
        for (int i = 0; i < items.size(); i++) {
            Item it = items.get(i);
            if (!Kind.IMAGE.equals(it.kind)) continue;
            if (it == start) startIndex = images.size();
            images.add(it);
        }
        if (images.isEmpty()) {
            if (onFallback != null) onFallback.openWithSystem(start.url);
            return;
        }
        final int index = startIndex;
        final Handler ui = new Handler(Looper.getMainLooper());

        new Thread(new Runnable() {
            public void run() {
                final JSONArray arr = new JSONArray();
                String failure = null;
                for (int i = 0; i < images.size(); i++) {
                    Item it = images.get(i);
                    String src = null;
                    try {
                        src = remoteDataUri(it.url);
                    } catch (Exception e) {
                        LogUtil.w(TAG, "image %s failed: %s", it.name, e.getMessage());
                    }
                    if (src == null) {
                        // 当前这张都拿不到就直接报错；其它图失败只是少一张，不打断
                        if (i == index) {
                            failure = it.name;
                            break;
                        }
                        continue;
                    }
                    try {
                        JSONObject o = new JSONObject();
                        o.put("src", src);
                        o.put("alt", it.name);
                        o.put("type", "raster");
                        arr.put(o);
                    } catch (Exception e) {
                        LogUtil.w(TAG, "image json failed: %s", e.getMessage());
                    }
                }

                final String bad = failure;
                final String json = arr.toString();
                ui.post(new Runnable() {
                    public void run() {
                        // 先把「内容已经到手」告诉宿主，再弹查看器：宿主据此撤掉打开中的转圈
                        if (handoff != null) handoff.onDataReady();
                        if (activity.isFinishing()) return;
                        if (bad != null || arr.length() == 0) {
                            AcToast.show(activity, Strings.get(R.string.feedbackdetailactivity_022));
                            return;
                        }
                        viewer.showImage(Math.min(index, arr.length() - 1), json);
                    }
                });
            }
        }, "aichat-attachment-image").start();
    }

    /**
     * 下载并按长边采样解码，压成 data URI。
     *
     * <p>不落盘：附件是「看一眼就走」的，落盘就得配一套回收逻辑，
     * 而会话删除时还得判断哪张图还有引用。
     */
    private static String remoteDataUri(String urlStr) throws Exception {
        byte[] data = download(urlStr, IMAGE_MAX_BYTES);
        Bitmap bmp = null;
        Bitmap scaled = null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, VIEW_PX);
            bmp = BitmapFactory.decodeByteArray(data, 0, data.length, o);
            if (bmp == null) return null;

            int w = bmp.getWidth();
            int h = bmp.getHeight();
            int max = Math.max(w, h);
            if (max > VIEW_PX) {
                float ratio = (float) VIEW_PX / max;
                scaled = Bitmap.createScaledBitmap(bmp,
                        Math.max(1, Math.round(w * ratio)),
                        Math.max(1, Math.round(h * ratio)), true);
            }
            Bitmap src = scaled != null ? scaled : bmp;
            boolean alpha = src.hasAlpha();
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            // 带透明的（截图、图标）用 PNG，JPEG 会把透明压成黑底
            if (alpha) {
                src.compress(Bitmap.CompressFormat.PNG, 100, bos);
            } else {
                src.compress(Bitmap.CompressFormat.JPEG, 85, bos);
            }
            String mime = alpha ? "png" : "jpeg";
            if (bos.size() > VIEW_URI_MAX_BYTES) {
                ByteArrayOutputStream jpg = new ByteArrayOutputStream();
                src.compress(Bitmap.CompressFormat.JPEG, 70, jpg);
                if (jpg.size() < bos.size()) {
                    bos = jpg;
                    mime = "jpeg";
                }
            }
            LogUtil.d(TAG, "image %dx%d -> %d bytes (%s)", w, h, bos.size(), mime);
            return "data:image/" + mime + ";base64,"
                    + android.util.Base64.encodeToString(bos.toByteArray(), android.util.Base64.NO_WRAP);
        } finally {
            if (scaled != null) scaled.recycle();
            if (bmp != null) bmp.recycle();
        }
    }

    private static int sampleSize(int w, int h, int target) {
        int max = Math.max(w, h);
        int sample = 1;
        while (max / (sample * 2) >= target) sample *= 2;
        return sample;
    }

    // ---------------------------------------------------------------- 文本

    /** 文本走文件查看器：按后缀高亮，.md 可切渲染预览。 */
    private static void openText(final Activity activity, final ViewerController viewer,
                                 final Item it, final Fallback onFallback, final Handoff handoff) {
        final Handler ui = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() {
            public void run() {
                String text = null;
                boolean truncated = false;
                try {
                    String api = previewApiOf(it.url);
                    if (api != null) {
                        byte[] raw = download(api, 8 * 1024 * 1024);
                        JSONObject o = new JSONObject(new String(raw, "UTF-8"));
                        if (!o.optBoolean("ok")) {
                            throw new Exception(o.optString("message", "preview failed"));
                        }
                        text = o.optString("text", "");
                        truncated = o.optBoolean("truncated", false);
                    } else {
                        // 没有签名链接格式时退回直接读，服务端会按类型给内容
                        text = new String(download(it.url, 1024 * 1024), "UTF-8");
                    }
                } catch (Exception e) {
                    LogUtil.w(TAG, "text %s failed: %s", it.name, e.getMessage());
                }

                final String body = text;
                final boolean cut = truncated;
                ui.post(new Runnable() {
                    public void run() {
                        if (handoff != null) handoff.onDataReady();
                        if (activity.isFinishing()) return;
                        if (body == null) {
                            AcToast.show(activity, Strings.get(R.string.feedbackdetailactivity_023));
                            return;
                        }
                        if (body.trim().length() == 0) {
                            AcToast.show(activity, Strings.get(R.string.feedbackdetailactivity_024));
                            return;
                        }
                        if (cut) {
                            AcToast.show(activity, Strings.get(R.string.feedbackdetailactivity_025));
                        }
                        String fileLang = FileKinds.languageOf(it.name);
                        if (isScript(it.name, fileLang)) {
                            // 脚本文件：直接进运行器，带控制台与报错，功能与聊天页代码块的「运行」一致
                            activity.startActivity(MainActivity.newJsRunnerIntent(
                                    activity, body, fileLang.length() > 0 ? fileLang : "js"));
                            return;
                        }
                        // HTML / SVG 带上可预览标记：查看器默认看源码，右上角切到渲染效果，
                        // 渲染时也支持 JS 与外部 https 资源（与聊天页预览同一条路径）
                        viewer.showDocument(it.name, fileLang, body);
                    }
                });
            }
        }, "aichat-attachment-text").start();
    }

    /**
     * 这段附件是不是脚本：能直接进运行器，而不是只看源码。
     *
     * <p>两条判据都要：{@link FileKinds#languageOf} 认出来的 {@code js}，以及按后缀
     * 认出来的脚本（{@code .mjs} / {@code .jsx} / {@code .cjs} 在高亮表里没有语言）。
     * 只看高亮语言时，这类脚本打开后只有源码，「运行」入口永远不会出现。
     */
    private static boolean isScript(String name, String lang) {
        return FileKinds.isRunnable(lang) || FileKinds.isScriptFile(name);
    }

    /**
     * 从一段文字里找出主题包 JSON 并解析。带了 markdown 围栏、前后有说明文字的都能认。
     *
     * <p>给两处用：反馈正文里粘的主题全文、以及服务端预览接口返回的 {@code text}。
     * 解析不出来返回 null——调用方据此判断「这里确实没有主题内容」。
     */
    static Theme themeFromText(String raw) {
        if (raw == null) return null;
        String text = raw.trim();
        if (text.length() == 0) return null;
        // 主题包里 CSS 常带 `{`：从头逐个 `{` 试配对等于对整份 CSS 反复扫描，几百 KB 时能卡住主线程。
        // 真的主题第一个 `{` 就是根对象，直接按它配对，失败再顺序找下一处，最多试几次。
        if (text.charAt(0) == '{') {
            int end = matchBrace(text, 0);
            if (end > 0) {
                Theme fast = ThemeRepository.getInstance()
                        .fromValidated(text.substring(0, end + 1));
                if (fast != null) return fast;
            }
        }
        int from = 0;
        while (true) {
            int start = text.indexOf('{', from);
            if (start < 0) return null;
            int end = matchBrace(text, start);
            if (end > start) {
                Theme t = ThemeRepository.getInstance()
                        .fromValidated(text.substring(start, end + 1));
                if (t != null) return t;
                from = start + 1;
            } else {
                return null;
            }
        }
    }

    /**
     * 反馈正文里没带完整主题时，退一步从文字里认名字、作者与说明。
     *
     * <p>用户反馈主题问题时往往只贴一段描述（「这套深色的名字叫夜航，作者是小林……」），
     * 附件只有文件名。这里按「名字叫 X」「作者 X」「说明 X」这类写法认一次；
     * 一条都认不出来就返回 null，界面上只显示文件名，不硬造内容。
     */
    static Theme themeMetaFromText(String raw) {
        if (raw == null) return null;
        String text = raw.trim();
        if (text.length() == 0 || text.length() > 4000) return null;
        String name = after(text, "名字叫|名称是|名为|主题叫|叫做|叫");
        String author = after(text, "作者是|作者|由|来自");
        String desc = after(text, "说明是|说明|简介是|简介|描述是|描述|用途是|用途");
        if (name.length() == 0 && author.length() == 0 && desc.length() == 0) return null;
        Theme t = new Theme();
        t.name = name;
        t.author = author;
        t.description = desc;
        return t;
    }

    /** 匹配 {@code 关键字 + 可选分隔符 + 到标点/换行为止} 的那一段。 */
    private static String after(String text, String keys) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "(?:" + keys + ")\\s*[:：]?\\s*[「『“\"]?([^\\s，。；、,;\\n「」『』“”\"]{1,32})")
                .matcher(text);
        if (!m.find()) return "";
        return m.group(1).trim();
    }

    /** 从 {@code start} 处的 '{' 找配对的 '}'；字符串里的花括号与转义不算。 */
    private static int matchBrace(String s, int start) {
        int depth = 0;
        boolean inStr = false;
        for (int i = start; i < s.length(); i++) {
            char c = s.charAt(i);
            if (inStr) {
                if (c == '\\') i++;
                else if (c == '"') inStr = false;
                continue;
            }
            if (c == '"') inStr = true;
            else if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }

    /** 签名下载链接换成预览接口，token 与查询串原样保留。 */
    private static String previewApiOf(String url) {
        if (url == null) return null;
        int i = url.indexOf("/api/attachment?");
        if (i < 0) return null;
        return url.substring(0, i) + "/api/preview?" + url.substring("/api/attachment?".length() + i);
    }

    // ---------------------------------------------------------------- 主题

    /**
     * 主题包（{@code .actheme}）。
     *
     * <p>不能按文本预览：签名直链给的是原始文件，对主题包来说是压缩过的二进制；
     * 就算走 {@code /api/preview}，服务端认不出 {@code .actheme}，返回的
     * {@code text} 是空的——这就是反馈详情里「点预览显示空文件」的来历。
     * 主题包本来就是给本应用读的，直接下载下来按主题规则解析，用主题预览页看效果。
     *
     * <p>解析成功时临时落一份到主题目录（预览页按 id 取主题），看完即删；
     * 解析不出来就交还调用方下载，让用户自己拿原文件。
     */
    private static void openTheme(final Activity activity, final ViewerController viewer,
                                  final Item it, final Theme inline, final Fallback onFallback,
                                  final Handoff handoff) {
        final Handler ui = new Handler(Looper.getMainLooper());
        if (inline != null) {
            // 已经解析好了：只差写一份给预览页，放后台做，别卡住点击那一下
            new Thread(new Runnable() {
                public void run() {
                    final File cached = stashTheme(activity, it.name, inline);
                    ui.post(new Runnable() {
                        public void run() {
                            if (handoff != null) handoff.onDataReady();
                            launchTheme(activity, it, inline, cached, onFallback);
                        }
                    });
                }
            }, "aichat-attachment-theme").start();
            return;
        }
        new Thread(new Runnable() {
            public void run() {
                File file = null;
                Theme theme = null;
                try {
                    byte[] raw = download(it.url, THEME_MAX_BYTES);
                    theme = themeFromText(new String(raw, "UTF-8"));
                } catch (Exception e) {
                    LogUtil.w(TAG, "theme %s direct failed: %s", it.name, e.getMessage());
                }
                if (theme == null) {
                    // 直链给的是原始文件，主题包常被压过：退回预览接口，服务端解出来的是文本
                    theme = themeFromText(fetchPreviewText(it.url));
                }
                if (theme != null) file = stashTheme(activity, it.name, theme);
                final Theme parsed = theme;
                final File kept = file;
                ui.post(new Runnable() {
                    public void run() {
                        if (handoff != null) handoff.onDataReady();
                        launchTheme(activity, it, parsed, kept, onFallback);
                    }
                });
            }
        }, "aichat-attachment-theme").start();
    }

    /** 打开主题预览；解析失败就退回下载，至少让用户拿到原文件。 */
    private static void launchTheme(Activity activity, Item it, Theme theme, File file,
                                    Fallback onFallback) {
        if (activity.isFinishing()) {
            discardTheme(file);
            return;
        }
        if (theme == null || file == null) {
            AcToast.show(activity, Strings.get(R.string.feedbackdetailactivity_027));
            if (onFallback != null) onFallback.openWithSystem(it.url);
            return;
        }
        Intent i = new Intent(activity, ThemePreviewActivity.class);
        i.putExtra("theme_id", theme.id);
        // 只读：这里的「应用」会把别人的主题装到本机，反馈页里不该给这个入口
        i.putExtra(ThemePreviewActivity.EXTRA_READ_ONLY, true);
        // 主题名与简介写进预览页：进来先看到「这是哪一套、干什么用的」，再看配色
        String name = theme.name == null ? "" : theme.name.trim();
        if (name.length() > 0) i.putExtra(ThemePreviewActivity.EXTRA_TITLE, name);
        StringBuilder intro = new StringBuilder();
        String desc = theme.description == null ? "" : theme.description.trim();
        if (desc.length() > 0) intro.append(desc);
        String author = theme.author == null ? "" : theme.author.trim();
        if (author.length() > 0) {
            if (intro.length() > 0) intro.append('\n');
            intro.append(Strings.get(R.string.feedbackdetailactivity_029, author));
        }
        if (intro.length() > 0) i.putExtra(ThemePreviewActivity.EXTRA_DESCRIPTION, intro.toString());
        activity.startActivity(i);
    }

    /** 走预览接口取文本；没有可用接口或调用失败都返回 null。 */
    private static String fetchPreviewText(String url) {
        String api = previewApiOf(url);
        if (api == null) return null;
        try {
            byte[] raw = download(api, 8 * 1024 * 1024);
            JSONObject o = new JSONObject(new String(raw, "UTF-8"));
            if (!o.optBoolean("ok")) return null;
            return o.optString("text", "");
        } catch (Exception e) {
            LogUtil.w(TAG, "theme preview api failed: %s", e.getMessage());
            return null;
        }
    }

    /** 主题包大小上限：正常的主题只有几 KB 到几十 KB。 */
    private static final int THEME_MAX_BYTES = 2 * 1024 * 1024;

    /**
     * 把附件里的主题临时放进主题目录，返回落盘后的文件。
     * id 取文件名（与 {@code ThemeRepository} 的规则一致），重名时换一个新 id，
     * 免得把用户自己装的主题覆盖掉。
     */
    private static File stashTheme(android.content.Context ctx, String attachName, Theme theme) {
        try {
            if (theme == null) return null;
            ThemeRepository repo = ThemeRepository.getInstance();
            File dir = new File(StorageManager.getInstance(ctx).getThemesDir());
            if (!dir.isDirectory() && !dir.mkdirs()) return null;
            String base = attachName == null ? "" : attachName.trim();
            if (base.toLowerCase().endsWith(THEME_SUFFIX)) {
                base = base.substring(0, base.length() - THEME_SUFFIX.length());
            }
            base = ThemeRepository.safeFileName(base);
            if (base.length() == 0) base = "feedback-theme";
            String id = base;
            for (int n = 1; n < 50 && repo.find(id) != null; n++) id = base + "-fb" + n;
            // 落盘用的 id 与内存里这份一致，预览页才能按它取到
            theme.id = id;
            File out = new File(dir, id + THEME_SUFFIX);
            java.io.OutputStream os = new java.io.FileOutputStream(out);
            try {
                os.write(theme.toJson().getBytes("UTF-8"));
            } finally {
                try {
                    os.close();
                } catch (Exception ignored) {
                    // 关闭失败不影响已写出的内容
                }
            }
            repo.invalidate();
            LogUtil.i(TAG, "stashTheme: %s -> %s (%d bytes)", attachName, out.getName(), out.length());
            return out;
        } catch (Exception e) {
            LogUtil.w(TAG, "stashTheme failed: %s", e.getMessage());
            return null;
        }
    }

    /**
     * 预览页退出后由宿主调用，删掉临时落盘的主题。
     * 失败也不报错：主题目录里的多余文件用户能在主题管理里看到并删掉。
     */
    static void discardTheme(File f) {
        if (f == null) return;
        try {
            if (f.delete()) {
                LogUtil.d(TAG, "discardTheme: %s", f.getName());
                ThemeRepository.getInstance().invalidate();
            }
        } catch (Exception e) {
            LogUtil.w(TAG, "discardTheme failed: %s", e.getMessage());
        }
    }

    // ---------------------------------------------------------------- 网络

    /** 读整段响应；超过上限直接中断，不把内存吃满。 */
    private static byte[] download(String urlStr, int max) throws Exception {
        URL url = new URL(urlStr == null ? "" : urlStr.trim());
        final DebugNet.Track cap = DebugNet.track("GET", urlStr);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        try {
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("User-Agent", "AiChat-Android");
            // 老系统默认套件太少，部分 CDN 直接握手失败，走应用统一的兼容层
            if (conn instanceof javax.net.ssl.HttpsURLConnection) {
                try {
                    TlsCompat.apply((javax.net.ssl.HttpsURLConnection) conn);
                } catch (Exception e) {
                    LogUtil.w(TAG, "tls apply failed: %s", e.getMessage());
                }
            }
            final String reqHdrs = DebugNet.snapshotHeaders(conn);
            final DebugNet.Recorder rec = DebugNet.startTrack(cap, reqHdrs);
            int code = conn.getResponseCode();
            if (rec != null) rec.status(code, DebugNet.readResponseHeaders(conn));
            if (code != 200) throw new Exception("HTTP " + code);
            InputStream in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int total = 0;
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > max) throw new Exception("body too large");
                    out.write(buf, 0, n);
                }
            } finally {
                try { in.close(); } catch (Exception ignored) { }
            }
            if (rec != null) {
                rec.progressBytes(total);
                rec.finish();
            }
            return out.toByteArray();
        } catch (Exception e) {
            DebugNet.endTrack(cap, e.getClass().getSimpleName() + ": " + e.getMessage());
            throw e;
        } finally {
            DebugNet.endTrack(cap, Strings.get(R.string.debugcapture_036));
            try { conn.disconnect(); } catch (Exception ignored) { }
        }
    }
}
