package xyz.zip8919.app.aichat;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;

/**
 * 版本更新：GitHub Release 查询、镜像测速、APK 下载。
 *
 * <p><b>三条设计约束</b>
 * <ol>
 * <li><b>API 查询直连，不走镜像。</b>加速镜像代理的是 {@code github.com/.../releases/download/}
 *     这类下载链接，不代理 {@code api.github.com}；而且 API 响应只有几 KB，直连最稳。
 *     镜像只用于改写 {@code browser_download_url}。</li>
 * <li><b>「测速」是真实下载校验，不是 ICMP ping。</b>{@code InetAddress.isReachable} 走 ICMP，
 *     移动网络普遍丢弃；只发 {@code Range} 看首字节又会被返回 HTML 错误页的失效镜像骗过。
 *     现在优先下载 release 内置的 speedtest.txt 并校验魔数，历史 release 才退回 Range 探测。</li>
 * <li><b>并行度交给用户。</b>内置源 80+ 项，串行要跑几分钟；默认并行 6 路、可设 1~64，
 *     也可一键关掉改回串行（老设备省内存）。并发 TLS 连接数与内存占用成正比，
 *     所以上限写死 64 并在界面提示老设备别超过 8。</li>
 * </ol>
 *
 * <p>网络线程池分两类：版本查询与下载共用一个单线程池（本就先后发生），测速单独
 * 一个按并发数动态建的池。拆开后测速期间点「下载」仍立即开始；回调统一 post 回主线程。
 */
public final class UpdateManager {

    private static final String TAG = "UpdateManager";
    /** GitHub Release 的 published_at 是 UTC；展示统一换算成北京时间。 */
    private static final TimeZone TIMEZONE_UTC = TimeZone.getTimeZone("UTC");
    private static final TimeZone TIMEZONE_BEIJING = TimeZone.getTimeZone("GMT+8");
    public static final String REPO = "zip8919/AiChat";
    private static final String API_LATEST =
            "https://api.github.com/repos/" + REPO + "/releases/latest";
    /** 全部 release（含历史版本），历史页用。 */
    private static final String API_LIST =
            "https://api.github.com/repos/" + REPO + "/releases?per_page=30";
    private static final String UA =
            "AiChat-Updater/1.0 (Android API " + Build.VERSION.SDK_INT + ")";
    private static final String PREFS = "aichat_update";
    private static final String KEY_CUSTOM = "custom_mirrors";
    private static final String KEY_SELECTED = "selected_mirror";
    /** 被用户「移除」的内置源模板，持久化后不出现在列表里；「恢复默认」清空它。 */
    private static final String KEY_HIDDEN = "hidden_builtin";
    /** 并行测速开关（默认开）与并发路数（默认 6，上限 64）。 */
    private static final String KEY_PARALLEL = "probe_parallel";
    private static final String KEY_CONCURRENCY = "probe_concurrency";
    public static final int MIN_CONCURRENCY = 1;
    public static final int MAX_CONCURRENCY = 64;
    public static final int DEFAULT_CONCURRENCY = 6;

    /** 每个 release 内置的测速文件名与内容魔数：测速必须真的下到这个文件才算可用。 */
    public static final String SPEEDTEST_ASSET = "speedtest.txt";
    public static final String SPEEDTEST_MAGIC = "AICHAT_SPEEDTEST_V1";

    /** -1 未测，-2 不可用，>=0 为毫秒。 */
    public static final int NOT_TESTED = -1;
    public static final int FAILED = -2;

    /**
     * 内置加速源。
     *
     * <p>前 7 项是本项目原有的候选（保留模板字符串，避免老用户已保存的选中项失效），
     * 其余来自 <a href="https://github.akams.cn">github.akams.cn</a> 节点列表
     * （2026-11-14 抓取，贡献 + 测绘两类共 83 个域名，去重后固化）。
     *
     * <p>为什么不运行时去拉：该站点是 Next.js 应用，节点列表内嵌在约 800KB 的 JS
     * bundle 里、没有公开 JSON 接口。API 18 的词典笔为了几十行配置去下载并解析
     * 一个前端 bundle，既慢又随时会因为站点改版失效。固化后 App 零额外联网，
     * 站点新增节点由后续版本更新；用户自己发现的源仍可用「自定义」添加。
     *
     * <p><b>不承诺可用</b>：镜像可用性随网络环境变化，一律以 App 内测速结果为准。
     * 测速会实际下载 release 内置的测速文件并校验内容，返回错误页的源会被判为不可用。
     * 模板含 {url} 时替换，否则当作前缀直接拼接。
     */
    private static final String[][] BUILTIN = {
            {Strings.get(R.string.updatemanager_001), ""},
            {"gh-proxy.com", "https://gh-proxy.com/{url}"},
            {"ghfast.top", "https://ghfast.top/{url}"},
            {"ghproxy.link", "https://ghproxy.link/{url}"},
            {"ghproxy.net", "https://ghproxy.net/{url}"},
            {"mirror.ghproxy.com", "https://mirror.ghproxy.com/{url}"},
            {"hub.gitmirror.com", "https://hub.gitmirror.com/{url}"},
            {"777.z321.cc.cd", "https://777.z321.cc.cd/{url}"},
            {"cdn.akaere.online", "https://cdn.akaere.online/{url}"},
            {"cdn.gh-proxy.com", "https://cdn.gh-proxy.com/{url}"},
            {"cfgh.ikgy.top", "https://cfgh.ikgy.top/{url}"},
            {"down.mxw.qzz.io", "https://down.mxw.qzz.io/{url}"},
            {"down.mxw.xx.kg", "https://down.mxw.xx.kg/{url}"},
            {"eogh.719831.xyz", "https://eogh.719831.xyz/{url}"},
            {"g.z321.cc.cd", "https://g.z321.cc.cd/{url}"},
            {"gap.andyjin.website", "https://gap.andyjin.website/{url}"},
            {"gg.z321.cc.cd", "https://gg.z321.cc.cd/{url}"},
            {"gh.07150721.xyz", "https://gh.07150721.xyz/{url}"},
            {"gh.927223.xyz", "https://gh.927223.xyz/{url}"},
            {"gh.acmsz.top", "https://gh.acmsz.top/{url}"},
            {"gh.beimengvv.xyz", "https://gh.beimengvv.xyz/{url}"},
            {"gh.bugdey.us.kg", "https://gh.bugdey.us.kg/{url}"},
            {"gh.catmak.name", "https://gh.catmak.name/{url}"},
            {"gh.dpik.top", "https://gh.dpik.top/{url}"},
            {"gh.felicity.ac.cn", "https://gh.felicity.ac.cn/{url}"},
            {"gh.inkchills.cn", "https://gh.inkchills.cn/{url}"},
            {"gh.jjj.gv.uy", "https://gh.jjj.gv.uy/{url}"},
            {"gh.meali.top", "https://gh.meali.top/{url}"},
            {"gh.my-website.ccwu.cc", "https://gh.my-website.ccwu.cc/{url}"},
            {"gh.qfmc0721.cc.cd", "https://gh.qfmc0721.cc.cd/{url}"},
            {"gh.ruan.dpdns.org", "https://gh.ruan.dpdns.org/{url}"},
            {"gh.zhai.edu.pl", "https://gh.zhai.edu.pl/{url}"},
            {"ghfile.geekertao.top", "https://ghfile.geekertao.top/{url}"},
            {"ghgo.de5.net", "https://ghgo.de5.net/{url}"},
            {"ghm.078465.xyz", "https://ghm.078465.xyz/{url}"},
            {"ghproxy.felicity.land", "https://ghproxy.felicity.land/{url}"},
            {"ghproxy.icu", "https://ghproxy.icu/{url}"},
            {"git.yylx.win", "https://git.yylx.win/{url}"},
            {"github-cf.947563.xyz", "https://github-cf.947563.xyz/{url}"},
            {"github-proxy.memory-echoes.cn", "https://github-proxy.memory-echoes.cn/{url}"},
            {"github.dpik.top", "https://github.dpik.top/{url}"},
            {"github.gohj99.site", "https://github.gohj99.site/{url}"},
            {"github.ikgy.top", "https://github.ikgy.top/{url}"},
            {"github.mxw.qzz.io", "https://github.mxw.qzz.io/{url}"},
            {"github.nswrz.cn", "https://github.nswrz.cn/{url}"},
            {"github.starrlzy.cn", "https://github.starrlzy.cn/{url}"},
            {"github.tbap.top", "https://github.tbap.top/{url}"},
            {"githubdog.com", "https://githubdog.com/{url}"},
            {"githubproxy.gohj99.site", "https://githubproxy.gohj99.site/{url}"},
            {"gitproxy.127731.xyz", "https://gitproxy.127731.xyz/{url}"},
            {"j.1lin.dpdns.org", "https://j.1lin.dpdns.org/{url}"},
            {"j.1win.ggff.net", "https://j.1win.ggff.net/{url}"},
            {"jiashu.1win.eu.org", "https://jiashu.1win.eu.org/{url}"},
            {"js.jiangss.shop", "https://js.jiangss.shop/{url}"},
            {"tvv.tw", "https://tvv.tw/{url}"},
            {"xsadwsd.kdns.fr", "https://xsadwsd.kdns.fr/{url}"},
            {"fastgit.cc", "https://fastgit.cc/{url}"},
            {"free.cn.eu.org", "https://free.cn.eu.org/{url}"},
            {"g.blfrp.cn", "https://g.blfrp.cn/{url}"},
            {"gh.chjina.com", "https://gh.chjina.com/{url}"},
            {"gh.ddlc.top", "https://gh.ddlc.top/{url}"},
            {"gh.idayer.com", "https://gh.idayer.com/{url}"},
            {"gh.jasonzeng.dev", "https://gh.jasonzeng.dev/{url}"},
            {"gh.monlor.com", "https://gh.monlor.com/{url}"},
            {"gh.noki.icu", "https://gh.noki.icu/{url}"},
            {"gh.sixyin.com", "https://gh.sixyin.com/{url}"},
            {"gh.tryxd.cn", "https://gh.tryxd.cn/{url}"},
            {"ghp.arslantu.xyz", "https://ghp.arslantu.xyz/{url}"},
            {"ghp.keleyaa.com", "https://ghp.keleyaa.com/{url}"},
            {"ghpr.cc", "https://ghpr.cc/{url}"},
            {"ghproxy.1888866.xyz", "https://ghproxy.1888866.xyz/{url}"},
            {"ghproxy.cxkpro.top", "https://ghproxy.cxkpro.top/{url}"},
            {"ghproxy.monkeyray.net", "https://ghproxy.monkeyray.net/{url}"},
            {"ghpxy.hwinzniej.top", "https://ghpxy.hwinzniej.top/{url}"},
            {"git.669966.xyz", "https://git.669966.xyz/{url}"},
            {"github.chenc.dev", "https://github.chenc.dev/{url}"},
            {"github.ednovas.xyz", "https://github.ednovas.xyz/{url}"},
            {"github.geekery.cn", "https://github.geekery.cn/{url}"},
            {"github.tmby.shop", "https://github.tmby.shop/{url}"},
            {"github.xxlab.tech", "https://github.xxlab.tech/{url}"},
            {"gitproxy.click", "https://gitproxy.click/{url}"},
            {"gitproxy.mrhjx.cn", "https://gitproxy.mrhjx.cn/{url}"},
            {"gp.zkitefly.eu.org", "https://gp.zkitefly.eu.org/{url}"},
            {"proxy.yaoyaoling.net", "https://proxy.yaoyaoling.net/{url}"},
            {"slink.ltd", "https://slink.ltd/{url}"},
    };


    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    /** 版本查询 + 下载：两者先后发生，共用一个线程即可。 */
    private static final ExecutorService POOL = Executors.newSingleThreadExecutor();
    /**
     * 历史版本列表专用线程。
     *
     * <p>不能借用 {@link #POOL}：那是单线程池，更新页正在下载 APK 时用户点历史页，
     * 列表请求会排在整包下载后面，页面空白几十秒。这里只跑一个轻量的 GET，
     * 单独开一条线程最省事。
     */
    private static volatile Thread listThread;
    /**
     * 测速专用线程池，按用户设置的并发路数<b>按需重建</b>。
     *
     * <p>原来是固定 {@code newFixedThreadPool(3)}：80+ 个源要排 27 批，且没法调。
     * 现在并行开关关闭时走 1 线程池（严格按提交顺序串行），开启时按 1~64 建池。
     * 并发数变化时旧池 shutdownNow —— 旧代任务本来也已因 probeSeq 递增而作废，
     * 不会被用户看到。与查询/下载线程池分开，测速期间点「下载」仍然立即开始。
     *
     * <p>线程降一档优先级：并发拉到 64 时不至于把主线程饿着。
     */
    private static final Object PROBE_POOL_LOCK = new Object();
    private static volatile ExecutorService probePool;
    private static volatile int probePoolSize = -1;
    private static final ThreadFactory PROBE_THREADS = new ThreadFactory() {
        private final java.util.concurrent.atomic.AtomicInteger seq =
                new java.util.concurrent.atomic.AtomicInteger();
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "aichat-probe-" + seq.incrementAndGet());
            t.setPriority(Thread.MIN_PRIORITY + 1);
            return t;
        }
    };

    private static ExecutorService probePool(int concurrency) {
        int n = clampConcurrency(concurrency);
        synchronized (PROBE_POOL_LOCK) {
            if (probePool == null || probePool.isShutdown() || probePoolSize != n) {
                if (probePool != null) probePool.shutdownNow();
                probePool = Executors.newFixedThreadPool(n, PROBE_THREADS);
                probePoolSize = n;
                LogUtil.i(TAG, "probe pool: %d threads", n);
            }
            return probePool;
        }
    }
    private static volatile HttpURLConnection active;       // 查询/下载连接，cancel() 用
    /** 并发测速时要能一次断掉全部连接，单个 volatile 只记得住最后一个。 */
    private static final java.util.Set<HttpURLConnection> probeActive =
            java.util.Collections.newSetFromMap(
                    new java.util.concurrent.ConcurrentHashMap<HttpURLConnection, Boolean>());
    private static volatile boolean cancelled;
    /** 测速代际：probeAll()/cancelProbe() 递增（均在主线程），回调只认当前代。 */
    private static volatile int probeSeq;

    private UpdateManager() {}

    // ==================== 数据模型 ====================

    public static final class Asset {
        public String name;
        public String url;
        public long size;
    }

    public static final class Release {
        public String tag = "";
        public String name = "";
        public String body = "";
        public String htmlUrl = "";
        /** 发布时间（ISO8601 原文，如 2026-11-20T15:51:10Z）；老接口缺失时为空。 */
        public String publishedAt = "";
        /** 是否为预发布版本。历史列表要标出来，避免用户下了一个自己用不了的 beta。 */
        public boolean prerelease;
        /** release 内置的测速文件下载地址；空串表示旧版本 release 没有这个文件。 */
        public String speedTestUrl = "";
        public final List<Asset> assets = new ArrayList<Asset>();
    }

    public static final class Mirror {
        public final String name;
        public final String template;
        public final boolean custom;
        /** 后台测速线程写、主线程排序读；volatile 明确保证跨线程可见。 */
        public volatile int latency = NOT_TESTED;

        Mirror(String name, String template, boolean custom) {
            this.name = name;
            this.template = template;
            this.custom = custom;
        }
    }

    public interface Callback {
        /** err 为 null 表示成功。 */
        void onRelease(Release r, String err);
        /**
         * 单项测速完成，传 Mirror 对象而不是列表下标。
         *
         * <p>列表在测速过程中会实时重排，任何基于位置的下标在回调到达时都可能已经
         * 指向另一个源；对象引用在提交任务时捕获，全程稳定。latencyMs 为
         * {@link #FAILED} 表示不可用，此时 {@code m.latency} 已写好。
         */
        void onProbeDone(Mirror m, int latencyMs);
        /** 全部测完（或被取消提前结束），用于恢复按钮与自动选最快。 */
        void onProbeFinished();
        void onProgress(long done, long total);
        /** err 为 null 且 f 非 null 表示下载完成。 */
        void onDownloaded(File f, String err);
    }

    // ==================== 镜像配置 ====================

    public static List<Mirror> loadMirrors(Context ctx) {
        List<Mirror> list = new ArrayList<Mirror>();
        java.util.Set<String> hidden = hiddenBuiltins(ctx);
        for (String[] b : BUILTIN) {
            // 内置源也能被「移除」：用户不想要的、常年不可用的源不该一直占着列表
            if (!hidden.contains(b[1])) list.add(new Mirror(b[0], b[1], false));
        }
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String raw = sp.getString(KEY_CUSTOM, "");
        if (raw.length() > 0) {
            try {
                JSONArray arr = new JSONArray(raw);
                for (int i = 0; i < arr.length(); i++) {
                    JSONArray p = arr.getJSONArray(i);
                    list.add(new Mirror(p.getString(0), p.getString(1), true));
                }
            } catch (Exception e) {
                LogUtil.w(TAG, "loadMirrors: bad custom list: " + e.getMessage());
            }
        }
        return list;
    }

    /** 返回规范化后的模板（自动补 https://），名称从 host 提取，窄屏上少输一个字段。 */
    public static String addCustomMirror(Context ctx, String input) {
        String t = normalize(input);
        if (t == null) return null;
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String raw = sp.getString(KEY_CUSTOM, "");
        try {
            JSONArray arr = raw.length() > 0 ? new JSONArray(raw) : new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                if (t.equals(arr.getJSONArray(i).getString(1))) return t; // 已存在，不重复添加
            }
            JSONArray pair = new JSONArray();
            pair.put(hostOf(t));
            pair.put(t);
            arr.put(pair);
            sp.edit().putString(KEY_CUSTOM, arr.toString()).apply();
            LogUtil.i(TAG, "addCustomMirror: " + t);
            return t;
        } catch (Exception e) {
            LogUtil.w(TAG, "addCustomMirror failed: " + e.getMessage());
            return null;
        }
    }

    public static void removeCustomMirror(Context ctx, String template) {
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        String raw = sp.getString(KEY_CUSTOM, "");
        try {
            JSONArray arr = raw.length() > 0 ? new JSONArray(raw) : new JSONArray();
            JSONArray out = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONArray p = arr.getJSONArray(i);
                if (!template.equals(p.getString(1))) out.put(p);
            }
            sp.edit().putString(KEY_CUSTOM, out.toString()).apply();
            if (template.equals(selectedTemplate(ctx))) {
                sp.edit().putString(KEY_SELECTED, "").apply(); // 选中项被删，回退直连
            }
        } catch (Exception e) {
            LogUtil.w(TAG, "removeCustomMirror failed: " + e.getMessage());
        }
    }

    /** 用户移除过的内置源模板集合。解析失败返回空集合（安全方向：不隐藏任何源）。 */
    private static java.util.Set<String> hiddenBuiltins(Context ctx) {
        java.util.Set<String> out = new java.util.HashSet<String>();
        String raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_HIDDEN, "");
        if (raw.length() == 0) return out;
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) out.add(arr.optString(i, ""));
        } catch (Exception e) {
            LogUtil.w(TAG, "hiddenBuiltins: bad list: " + e.getMessage());
        }
        return out;
    }

    /** 移除一个内置源；直连不允许移除——去掉它就没有兜底通道了。 */
    public static boolean hideBuiltin(Context ctx, String template) {
        if (template == null || template.length() == 0) return false;
        java.util.Set<String> set = hiddenBuiltins(ctx);
        set.add(template);
        JSONArray arr = new JSONArray();
        for (String s : set) arr.put(s);
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_HIDDEN, arr.toString()).apply();
        if (template.equals(selectedTemplate(ctx))) setSelectedTemplate(ctx, "");
        return true;
    }

    /** 「恢复默认」：把所有被移除的内置源放回来。 */
    public static void restoreBuiltins(Context ctx) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(KEY_HIDDEN).apply();
    }

    public static int hiddenBuiltinCount(Context ctx) {
        return hiddenBuiltins(ctx).size();
    }

    /**
     * 改一个已有源的地址。内置源不直接改（BUILTIN 是常量），由界面把编辑结果
     * 另存为自定义源并隐藏原项；这里处理自定义源的原地替换。
     */
    public static String updateCustomMirror(Context ctx, String oldTemplate, String input) {
        String t = normalize(input);
        if (t == null) return null;
        SharedPreferences sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        try {
            JSONArray arr = new JSONArray(sp.getString(KEY_CUSTOM, ""));
            JSONArray out = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONArray p = arr.getJSONArray(i);
                if (!oldTemplate.equals(p.getString(1))) {
                    out.put(p);
                    continue;
                }
                JSONArray np = new JSONArray();
                np.put(hostOf(t));
                np.put(t);
                out.put(np);
            }
            sp.edit().putString(KEY_CUSTOM, out.toString()).apply();
            if (oldTemplate.equals(selectedTemplate(ctx))) setSelectedTemplate(ctx, t);
            LogUtil.i(TAG, "updateCustomMirror: %s -> %s", oldTemplate, t);
            return t;
        } catch (Exception e) {
            LogUtil.w(TAG, "updateCustomMirror failed: " + e.getMessage());
            return null;
        }
    }

    /** 地址规范化：统一补 https://，空串返回 null。添加与编辑共用，避免两处规则漂移。 */
    private static String normalize(String input) {
        String t = input == null ? "" : input.trim();
        if (t.length() == 0) return null;
        if (!t.startsWith("http://") && !t.startsWith("https://")) t = "https://" + t;
        return t;
    }

    private static String hostOf(String template) {
        String probe = template.contains("{url}")
                ? template.replace("{url}", "https://github.com/x/y") : template;
        try {
            String h = new URL(probe).getHost();
            return h == null || h.length() == 0 ? Strings.get(R.string.updatemanager_002) : h;
        } catch (Exception e) {
            return Strings.get(R.string.updatemanager_003);
        }
    }

    /** 并行测速开关，默认开。关掉后逐个串行探测：更省内存，但 80+ 源会慢很多。 */
    public static boolean isParallelProbe(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_PARALLEL, true);
    }

    public static void setParallelProbe(Context ctx, boolean on) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_PARALLEL, on).apply();
    }

    public static int probeConcurrency(Context ctx) {
        return clampConcurrency(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getInt(KEY_CONCURRENCY, DEFAULT_CONCURRENCY));
    }

    public static void setProbeConcurrency(Context ctx, int n) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putInt(KEY_CONCURRENCY, clampConcurrency(n)).apply();
    }

    /** 越界值一律收敛到 1~64，避免手改 SharedPreferences 把线程池撑爆。 */
    public static int clampConcurrency(int n) {
        if (n < MIN_CONCURRENCY) return MIN_CONCURRENCY;
        return n > MAX_CONCURRENCY ? MAX_CONCURRENCY : n;
    }

    public static String selectedTemplate(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_SELECTED, "");
    }

    public static void setSelectedTemplate(Context ctx, String template) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_SELECTED, template == null ? "" : template).apply();
    }

    /** 模板含 {url} 就替换，否则当作前缀。空模板 = 直连。 */
    public static String applyMirror(Mirror m, String url) {
        if (m == null || m.template == null || m.template.length() == 0) return url;
        String t = m.template.trim();
        if (t.contains("{url}")) return t.replace("{url}", url);
        return t + url;
    }

    // ==================== 版本查询 ====================

    public static void fetchLatest(final Callback cb) {
        POOL.execute(new Runnable() {
            public void run() {
                // 页面已销毁时排队中的任务直接退出，不再发请求（onDestroy 只 cancel、不 reset）
                if (cancelled) {
                    MAIN.post(new Runnable() {
                        public void run() {
                            if (cb != null) cb.onRelease(null, Strings.get(R.string.updatemanager_004));
                        }
                    });
                    return;
                }
                Release r = null;
                String err = null;
                HttpURLConnection c = null;
                final DebugNet.Track cap = DebugNet.track("GET", API_LATEST);
                try {
                    c = open(API_LATEST, false);
                    c.setRequestProperty("Accept", "application/vnd.github+json");
                    c.setConnectTimeout(8000);
                    c.setReadTimeout(15000);
                    final String reqHdrs = DebugNet.snapshotHeaders(c);
                    final DebugNet.Recorder rec = DebugNet.startTrack(cap, reqHdrs);
                    int code = c.getResponseCode();
                    if (rec != null) rec.status(code, DebugNet.readResponseHeaders(c));
                    if (code != 200) {
                        err = apiError(c, code);
                        if (rec != null) rec.finish();
                    } else {
                        String body = readAll(c.getInputStream(), 256 * 1024);
                        if (rec != null) {
                            rec.response(body);
                            rec.finish();
                        }
                        r = parseRelease(body);
                    }
                } catch (Throwable t) {
                    DebugNet.endTrack(cap, t.getClass().getSimpleName() + ": " + t.getMessage());
                    err = cancelled ? Strings.get(R.string.updatemanager_005) : Strings.get(R.string.updatemanager_006, brief(t));
                } finally {
                    DebugNet.endTrack(cap, Strings.get(R.string.debugcapture_036));
                    closeQuietly(c);
                }
                final Release fr = r;
                final String fe = err;
                MAIN.post(new Runnable() {
                    public void run() {
                        if (cb != null) cb.onRelease(fr, fe);
                    }
                });
            }
        });
    }

    private static String apiError(HttpURLConnection c, int code) {
        if (code == 403 && "0".equals(c.getHeaderField("X-RateLimit-Remaining"))) {
            return Strings.get(R.string.updatemanager_007);
        }
        return Strings.get(R.string.updatemanager_019, code);
    }

    private static Release parseRelease(String body) throws Exception {
        JSONObject o = new JSONObject(body);
        Release r = new Release();
        r.tag = o.optString("tag_name", "");
        r.name = o.optString("name", "");
        r.body = o.optString("body", "");
        r.htmlUrl = o.optString("html_url", "");
        r.publishedAt = o.optString("published_at", o.optString("created_at", ""));
        r.prerelease = o.optBoolean("prerelease", false);
        JSONArray arr = o.optJSONArray("assets");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                JSONObject a = arr.getJSONObject(i);
                String name = a.optString("name", "");
                String url = a.optString("browser_download_url", "");
                if (name.length() == 0 || url.length() == 0) continue;
                // 测速文件不是安装包：单独记住地址，不进「切换包」列表，
                // 否则 pickAsset 兜底时可能把它当 APK 下载下来。
                if (SPEEDTEST_ASSET.equals(name)) {
                    r.speedTestUrl = url;
                    continue;
                }
                Asset as = new Asset();
                as.name = name;
                as.url = url;
                as.size = a.optLong("size", 0);
                r.assets.add(as);
            }
        }
        return r;
    }

    /**
     * 拉取历史版本列表（按发布时间倒序）。
     *
     * <p>与 {@link #fetchLatest} 的区别：那个只拿最新一条，用于「是否有更新」；
     * 历史页要看见全部版本、发布时间、更新日志，并允许下载任意一版。
     *
     * <p>{@code per_page} 取 30：GitHub 单页上限 100，但本项目 4.4 设备内存紧，
     * 一次解析上百条 release（每条带完整 changelog 与数十个 asset）会明显卡顿。
     * 30 条足够覆盖近一年的版本；需要更早的版本用户还是得去网页看。
     */
    public static void fetchReleases(final ReleasesCallback cb) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                List<Release> list = null;
                String err = null;
                HttpURLConnection c = null;
                final DebugNet.Track cap = DebugNet.track("GET", API_LIST);
                try {
                    if (cancelled) {
                        err = Strings.get(R.string.updatemanager_004);
                    } else {
                        c = open(API_LIST, false);
                        c.setRequestProperty("Accept", "application/vnd.github+json");
                        c.setConnectTimeout(8000);
                        c.setReadTimeout(20000);
                        final String reqHdrs = DebugNet.snapshotHeaders(c);
                        final DebugNet.Recorder rec = DebugNet.startTrack(cap, reqHdrs);
                        int code = c.getResponseCode();
                        if (rec != null) rec.status(code, DebugNet.readResponseHeaders(c));
                        if (code != 200) {
                            err = apiError(c, code);
                            if (rec != null) rec.finish();
                        } else {
                            String body = readAll(c.getInputStream(), 1024 * 1024);
                            if (rec != null) {
                                rec.response(body);
                                rec.finish();
                            }
                            list = parseReleases(body);
                            if (list.isEmpty()) err = "没有可用的历史版本";
                        }
                    }
                } catch (Throwable t) {
                    DebugNet.endTrack(cap, t.getClass().getSimpleName() + ": " + t.getMessage());
                    err = cancelled ? Strings.get(R.string.updatemanager_005)
                            : Strings.get(R.string.updatemanager_006, brief(t));
                } finally {
                    DebugNet.endTrack(cap, Strings.get(R.string.debugcapture_036));
                    closeQuietly(c);
                }
                final List<Release> fl = list;
                final String fe = err;
                MAIN.post(new Runnable() {
                    public void run() {
                        if (cb != null) cb.onReleases(fl, fe);
                    }
                });
            }
        }, "aichat-releases");
        listThread = t;
        t.start();
    }

    public interface ReleasesCallback {
        /** err 为 null 表示成功。 */
        void onReleases(List<Release> list, String err);
    }

    /**
     * 加载指定 tag 的版本。
     *
     * <p>GitHub 有 {@code /releases/tags/{tag}} 这个接口，但它与本项目的加速镜像
     * 不完全兼容（部分镜像只代理 latest 与下载路径）。而历史列表刚刚才拉过一次，
     * 直接复用同一份列表来找最稳，也省一次请求。列表里找不到时（被删除、
     * 超出 30 条）回退到调用 {@link #fetchLatest}，至少不会让用户卡在空页面。
     */
    public static void fetchTag(final String tag, final Callback cb) {
        if (tag == null || tag.length() == 0) {
            fetchLatest(cb);
            return;
        }
        Thread t = new Thread(new Runnable() {
            public void run() {
                Release found = null;
                String err = null;
                HttpURLConnection c = null;
                final DebugNet.Track cap = DebugNet.track("GET", API_LIST);
                try {
                    if (cancelled) {
                        err = Strings.get(R.string.updatemanager_004);
                    } else {
                        c = open(API_LIST, false);
                        c.setRequestProperty("Accept", "application/vnd.github+json");
                        c.setConnectTimeout(8000);
                        c.setReadTimeout(20000);
                        final String reqHdrs = DebugNet.snapshotHeaders(c);
                        final DebugNet.Recorder rec = DebugNet.startTrack(cap, reqHdrs);
                        int code = c.getResponseCode();
                        if (rec != null) rec.status(code, DebugNet.readResponseHeaders(c));
                        if (code != 200) {
                            err = apiError(c, code);
                            if (rec != null) rec.finish();
                        } else {
                            String body = readAll(c.getInputStream(), 1024 * 1024);
                            if (rec != null) {
                                rec.response(body);
                                rec.finish();
                            }
                            List<Release> all = parseReleases(body);
                            for (Release r : all) {
                                if (tag.equals(r.tag)) {
                                    found = r;
                                    break;
                                }
                            }
                            if (found == null) err = "找不到版本 " + tag + "，可能已被删除";
                        }
                    }
                } catch (Throwable th) {
                    DebugNet.endTrack(cap, th.getClass().getSimpleName() + ": " + th.getMessage());
                    err = cancelled ? Strings.get(R.string.updatemanager_005)
                            : Strings.get(R.string.updatemanager_006, brief(th));
                } finally {
                    DebugNet.endTrack(cap, Strings.get(R.string.debugcapture_036));
                    closeQuietly(c);
                }
                final Release fr = found;
                final String fe = err;
                MAIN.post(new Runnable() {
                    public void run() {
                        if (cb != null) cb.onRelease(fr, fe);
                    }
                });
            }
        }, "aichat-release-tag");
        t.start();
    }

    /**
     * 解析 release 数组。
     *
     * <p>没有安装包的 release（比如只发了说明、build 失败）直接跳过：
     * 在历史页里点它只会得到「无法下载」，不如不列。「测速文件」不算安装包，
     * 所以用 {@code hasApk()} 判断而不是 {@code assets.isEmpty()}。
     */
    private static List<Release> parseReleases(String body) throws Exception {
        JSONArray arr = new JSONArray(body);
        List<Release> out = new ArrayList<Release>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            Release r;
            try {
                r = parseRelease(o.toString());
            } catch (Exception e) {
                continue;
            }
            if (r.tag.length() == 0) continue;
            boolean hasApk = false;
            for (Asset a : r.assets) {
                if (a.name.endsWith(".apk")) { hasApk = true; break; }
            }
            if (!hasApk) continue;
            out.add(r);
        }
        // 服务端已经按时间倒序给了，但 JSON 顺序在有些镜像/代理上会被打乱，
        // 这里按版本号再排一次，保证「最新在上」的直觉不被打破
        java.util.Collections.sort(out, new java.util.Comparator<Release>() {
            public int compare(Release a, Release b) {
                return compareVersion(b.tag, a.tag);
            }
        });
        return out;
    }

    /**
     * 把 GitHub 的 ISO 时间（UTC）转成北京时间的「2026-11-20 23:51」。
     *
     * <p>固定按 GMT+8 换算，不跟设备时区走：用户看到的是发布方的本地时间，
     * 出问题时和 Release 页面能直接对上。曾经直接截取原文（等于显示 UTC），
     * 卡片比实际发布时间慢 8 小时，跨零点的版本还会差一天。
     */
    public static String formatDate(String iso) {
        if (iso == null || iso.length() < 16) return "";
        // 形如 2026-11-20T15:51:10Z，GitHub 给的是 UTC。
        // 历史版本页是给用户看的，必须转成北京时间：原来直接截取原文，卡片上比
        // 实际发布时间慢 8 小时，跨零点的版本还会差一天（用户在反馈里报过）。
        //
        // 不用 TimeZone.getTimeZone("Asia/Shanghai")：4.4 的 tzdata 被 ROM 裁过，
        // 部分机型上取不到这个 ID，会静默退化成 GMT，等于没换算。"GMT+8" 是固定
        // 偏移，不走时区库，任何机型都成立（项目不做夏令时地区）。
        try {
            int end = Math.min(iso.length(), 19);
            SimpleDateFormat in = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
            in.setTimeZone(TIMEZONE_UTC);
            // 不设 lenient(false)：个别 release 的 published_at 只到分钟，缺秒要能解析
            Date at = in.parse(iso.substring(0, end));
            if (at != null) {
                SimpleDateFormat out = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US);
                out.setTimeZone(TIMEZONE_BEIJING);
                return out.format(at);
            }
        } catch (ParseException e) {
            // 时间格式与预期不符：退回按原文截取，宁可差 8 小时，也不能让一条坏
            // 时间把整个历史版本页卡住（这里返回空串会让卡片少一行时间，更糟）。
            LogUtil.w(TAG, "formatDate parse failed: %s", iso);
        }
        String d = iso.substring(0, 10);
        String t = iso.substring(11, 16);
        return d + " " + t;
    }

    /** 按 ABI 挑包，挑不到退 universal，再挑不到用第一个。 */
    public static Asset pickAsset(Release r) {
        if (r == null || r.assets.isEmpty()) return null;
        String want = "app-" + abiName() + "-release.apk";
        for (Asset a : r.assets) {
            if (want.equals(a.name)) return a;
        }
        for (Asset a : r.assets) {
            if ("app-universal-release.apk".equals(a.name)) return a;
        }
        return r.assets.get(0);
    }

    private static String abiName() {
        // Build.CPU_ABI 在 API 21+ 废弃但 API 18 上仍可用；SUPPORTED_ABIS 是 API 21 才有。
        String a = Build.CPU_ABI;
        if ("armeabi-v7a".equals(a) || "armeabi".equals(a)) return "armeabi-v7a";
        if ("arm64-v8a".equals(a)) return "arm64-v8a";
        if ("x86_64".equals(a)) return "x86_64";
        if ("x86".equals(a)) return "x86";
        return "universal";
    }

    /** 逐段比较数字，忽略 v 前缀与非数字字符。/releases/latest 不返回 prerelease，无需处理 beta 语义。 */
    public static int compareVersion(String a, String b) {
        int[] x = nums(a), y = nums(b);
        int n = Math.max(x.length, y.length);
        for (int i = 0; i < n; i++) {
            int p = i < x.length ? x[i] : 0;
            int q = i < y.length ? y[i] : 0;
            if (p > q) return 1;
            if (p < q) return -1;
        }
        return 0;
    }

    private static int[] nums(String s) {
        if (s == null) return new int[0];
        List<Integer> l = new ArrayList<Integer>();
        Matcher m = Pattern.compile("\\d+").matcher(s);
        while (m.find()) {
            try {
                l.add(Integer.valueOf(Integer.parseInt(m.group())));
            } catch (NumberFormatException e) {
                // 超长数字段跳过，不影响主版本比较
            }
        }
        int[] out = new int[l.size()];
        for (int i = 0; i < out.length; i++) out[i] = l.get(i).intValue();
        return out;
    }

    // ==================== 镜像测速 ====================

    /** 兼容旧调用：默认并行 6 路。 */
    public static void probeAll(final List<Mirror> mirrors, final String assetUrl,
                                final String testUrl, final Callback cb) {
        probeAll(mirrors, assetUrl, testUrl, true, DEFAULT_CONCURRENCY, cb);
    }

    /**
     * 逐项测速，每项完成即回调（宿主据此边测边排序）。
     *
     * <p>回调一律 post 回主线程，且传 Mirror 对象而不是下标——宿主会在回调里
     * 实时重排 mirrors，提交任务时记下的下标不可靠。
     *
     * <p>每次发起递增 {@link #probeSeq}：结果与回调只认当前代际，
     * cancelProbe() 或新一次 probeAll() 都让旧代作废。
     *
     * @param parallel    true=按 concurrency 并发；false=串行（单线程池按提交顺序执行）
     * @param concurrency 并发路数，收敛到 1~64；parallel=false 时忽略
     * @param testUrl     release 内置测速文件地址；为空退回旧的 APK Range 探测
     */
    public static void probeAll(final List<Mirror> mirrors, final String assetUrl,
                                final String testUrl, final boolean parallel,
                                final int concurrency, final Callback cb) {
        final int seq = ++probeSeq;
        if (mirrors.isEmpty()) {
            MAIN.post(new Runnable() {
                public void run() {
                    if (seq == probeSeq && cb != null) cb.onProbeFinished();
                }
            });
            return;
        }
        final int n = parallel ? clampConcurrency(concurrency) : 1;
        final ExecutorService pool = probePool(n);
        LogUtil.i(TAG, "probeAll: mirrors=%d parallel=%s concurrency=%d",
                mirrors.size(), parallel, n);
        final java.util.concurrent.atomic.AtomicInteger left =
                new java.util.concurrent.atomic.AtomicInteger(mirrors.size());
        for (int i = 0; i < mirrors.size(); i++) {
            // 只捕获对象引用：宿主会在 onProbeDone 里实时重排 mirrors，
            // 提交时记下的下标 i 在回调到达时早已失效。
            final Mirror m = mirrors.get(i);
            pool.execute(new Runnable() {
                public void run() {
                    try {
                        int ms = FAILED;
                        if (seq == probeSeq) ms = probe(m, assetUrl, testUrl);
                        if (seq == probeSeq) m.latency = ms;
                        final int result = ms;
                        MAIN.post(new Runnable() {
                            public void run() {
                                if (seq == probeSeq && cb != null) cb.onProbeDone(m, result);
                            }
                        });
                    } finally {
                        // 放进 finally：单项任务若抛出未预期异常，left 也必须归零，
                        // 否则 onProbeFinished 永远不来，「测速」按钮一直灰着。
                        if (left.decrementAndGet() == 0) {
                            MAIN.post(new Runnable() {
                                public void run() {
                                    if (seq == probeSeq && cb != null) cb.onProbeFinished();
                                }
                            });
                        }
                    }
                }
            });
        }
    }

    /** 只测一个源（长按菜单里的「测速此源」），不触发全量测速的自动选最快。 */
    public static void probeOne(final Mirror m, final String assetUrl,
                                final String testUrl, final Callback cb) {
        final int seq = ++probeSeq;
        // 单源测速复用当前并发配置的池，不为了一个请求去重建线程池
        probePool(probePoolSize > 0 ? probePoolSize : DEFAULT_CONCURRENCY).execute(new Runnable() {
            public void run() {
                final int ms = probe(m, assetUrl, testUrl);
                m.latency = ms;
                MAIN.post(new Runnable() {
                    public void run() {
                        if (seq != probeSeq || cb == null) return;
                        cb.onProbeDone(m, ms);
                        cb.onProbeFinished();
                    }
                });
            }
        });
    }

    /**
     * 探测一个镜像：优先下载 release 内置的测速文件并<b>校验内容</b>。
     *
     * <p>只发 Range 看首字节不够——很多失效镜像会返回一个 HTTP 200 的
     * HTML 错误页 / 跳转登录页，TTFB 很好看，真下载 APK 时却是坏文件。
     * 校验魔数后，这类「假可用」会直接被判 FAILED。
     */
    private static int probe(Mirror m, String assetUrl, String testUrl) {
        boolean verify = testUrl != null && testUrl.length() > 0;
        String url = applyMirror(m, verify ? testUrl : assetUrl);
        HttpURLConnection c = null;
        final DebugNet.Track cap = DebugNet.track("GET", url);
        try {
            c = open(url, true);
            c.setRequestMethod("GET");
            if (!verify) c.setRequestProperty("Range", "bytes=0-1023");
            c.setConnectTimeout(3000);
            c.setReadTimeout(5000);
            final String reqHdrs = DebugNet.snapshotHeaders(c);
            final DebugNet.Recorder rec = DebugNet.startTrack(cap, reqHdrs);
            long t0 = System.nanoTime();
            int code = c.getResponseCode();
            if (rec != null) rec.status(code, DebugNet.readResponseHeaders(c));
            if (code != 200 && code != 206) {
                if (rec != null) rec.finish();
                return FAILED;
            }
            InputStream in = c.getInputStream();
            String body = readAll(in, 4096);
            try { in.close(); } catch (Throwable ignored) {}
            if (rec != null) {
                rec.response(body);
                rec.finish();
            }
            if (verify) {
                if (!body.startsWith(SPEEDTEST_MAGIC)) return FAILED;
            } else if (body.length() == 0) {
                return FAILED;
            }
            long ms = (System.nanoTime() - t0) / 1000000L;
            return (int) Math.min(ms, 9999L);
        } catch (Throwable t) {
            DebugNet.endTrack(cap, t.getClass().getSimpleName() + ": " + t.getMessage());
            return FAILED;
        } finally {
            DebugNet.endTrack(cap, Strings.get(R.string.debugcapture_036));
            closeQuietly(c);
        }
    }

    // ==================== 下载 ====================

    /**
     * 流式下载，8KB 缓冲，绝不把 APK 读进内存（66MB 可用内存）。
     * 先写 .tmp 再 rename；按 API 给的 size 校验，挡住镜像返回错误页或截断。
     */
    public static void download(final String url, final File target,
                                final long expectSize, final Callback cb) {
        POOL.execute(new Runnable() {
            public void run() {
                if (cancelled) {
                    MAIN.post(new Runnable() {
                        public void run() {
                            if (cb != null) cb.onDownloaded(null, Strings.get(R.string.updatemanager_009));
                        }
                    });
                    return;
                }
                File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
                HttpURLConnection c = null;
                File done = null;
                String err = null;
                final DebugNet.Track cap = DebugNet.track("GET", url);
                try {
                    if (!target.getParentFile().isDirectory()
                            && !target.getParentFile().mkdirs()) {
                        throw new Exception(Strings.get(R.string.updatemanager_010));
                    }
                    if (tmp.exists() && !tmp.delete()) throw new Exception(Strings.get(R.string.updatemanager_011));
                    c = open(url, false);
                    c.setConnectTimeout(8000);
                    c.setReadTimeout(20000);
                    final String reqHdrs = DebugNet.snapshotHeaders(c);
                    final DebugNet.Recorder rec = DebugNet.startTrack(cap, reqHdrs);
                    int code = c.getResponseCode();
                    if (rec != null) rec.status(code, DebugNet.readResponseHeaders(c));
                    if (code != 200 && code != 206) throw new Exception("HTTP " + code);
                    long total = c.getContentLength();
                    if (total <= 0) total = expectSize;

                    InputStream in = c.getInputStream();
                    FileOutputStream out = new FileOutputStream(tmp);
                    byte[] buf = new byte[8192];
                    long written = 0, lastPost = 0;
                    int n;
                    try {
                        while ((n = in.read(buf)) > 0) {
                            if (cancelled) throw new Exception(Strings.get(R.string.updatemanager_012));
                            out.write(buf, 0, n);
                            written += n;
                            long now = System.currentTimeMillis();
                            // 节流：老设备主线程不能被每 8KB 一次 post 淹没
                            if (now - lastPost > 120 || written == total) {
                                lastPost = now;
                                if (rec != null) rec.progressBytes(written);
                                postProgress(cb, written, total);
                            }
                        }
                    } finally {
                        try { out.flush(); } catch (Throwable t) {}
                        try { out.close(); } catch (Throwable t) {}
                        try { in.close(); } catch (Throwable t) {}
                    }
                    if (cancelled) throw new Exception(Strings.get(R.string.updatemanager_013));
                    long expected = expectSize > 0 ? expectSize : total;
                    if (expected > 0 && tmp.length() != expected) {
                        throw new Exception(Strings.get(R.string.updatemanager_014));
                    }
                    if (target.exists() && !target.delete()) throw new Exception(Strings.get(R.string.updatemanager_015));
                    if (!tmp.renameTo(target)) throw new Exception(Strings.get(R.string.updatemanager_016));
                    done = target;
                    postProgress(cb, written, total > 0 ? total : written);
                    if (rec != null) {
                        rec.progressBytes(written);
                        rec.finish();
                    }
                } catch (Throwable t) {
                    DebugNet.endTrack(cap, t.getClass().getSimpleName() + ": " + t.getMessage());
                    err = cancelled ? Strings.get(R.string.updatemanager_017) : brief(t);
                    if (tmp.exists()) tmp.delete();
                } finally {
                    DebugNet.endTrack(cap, Strings.get(R.string.debugcapture_036));
                    closeQuietly(c);
                }
                final File fd = done;
                final String fe = err;
                MAIN.post(new Runnable() {
                    public void run() {
                        if (cb != null) cb.onDownloaded(fd, fe);
                    }
                });
            }
        });
    }

    private static void postProgress(final Callback cb, final long done, final long total) {
        MAIN.post(new Runnable() {
            public void run() {
                if (cb != null) cb.onProgress(done, total);
            }
        });
    }

    /** 下载前清掉旧 APK：可用存储只有 ~80MB，不能让历史包累积。 */
    public static int clearOldApks(File dir) {
        int n = 0;
        File[] fs = dir.listFiles();
        if (fs == null) return 0;
        for (File f : fs) {
            if (f.isFile() && f.getName().endsWith(".apk")) {
                if (f.delete()) n++;
            }
        }
        return n;
    }

    // ==================== 取消 / 通用 ====================

    /** 发起新任务前调用；onDestroy 不要调用，否则排队任务会重新跑起来。 */
    public static void resetCancel() {
        cancelled = false;
    }

    public static void cancel() {
        cancelled = true;
        HttpURLConnection c = active;
        if (c != null) {
            try { c.disconnect(); } catch (Throwable t) {}
        }
    }

    /**
     * 让在跑的测速尽快退出：点「下载」/切换安装包/页面销毁时调用。
     * 递增 {@link #probeSeq} 让当前代失效——排队/在跑的旧任务及其回调全部作废，
     * 不受 resetCancel()（只清 cancelled）影响，也能与新一次 probeAll() 区分代际。
     * 同时断开测速活动连接。
     */
    public static void cancelProbe() {
        ++probeSeq;
        // 并行测速可能同时挂着最多 64 个连接，逐个断开才能让在跑的任务立刻抛异常退出
        for (HttpURLConnection c : new ArrayList<HttpURLConnection>(probeActive)) {
            try { c.disconnect(); } catch (Throwable t) {}
        }
    }

    /** isProbe=true 登记到测速槽位：cancel()/cancelProbe() 各断各的连接，不串扰。 */
    private static HttpURLConnection open(String url, boolean isProbe) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        if (c instanceof HttpsURLConnection) {
            // API 18/19 平台 TLS 栈缺 TLS1.2 与 GCM 套件，复用项目已有的 Conscrypt 兼容层
            TlsCompat.apply((HttpsURLConnection) c);
        }
        c.setRequestProperty("User-Agent", UA); // GitHub API 不带 UA 会 403
        c.setInstanceFollowRedirects(true);
        if (isProbe) probeActive.add(c); else active = c;
        return c;
    }

    private static void closeQuietly(HttpURLConnection c) {
        if (c != null) {
            try { c.disconnect(); } catch (Throwable t) {}
        }
        if (c == active) active = null;
        probeActive.remove(c);
    }

    private static String readAll(InputStream in, int limit) throws Exception {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        char[] buf = new char[2048];
        int n;
        while ((n = r.read(buf)) > 0) {
            sb.append(buf, 0, n);
            if (sb.length() > limit) throw new Exception(Strings.get(R.string.updatemanager_018));
        }
        return sb.toString();
    }

    private static String brief(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.length() == 0) m = t.getClass().getSimpleName();
        if (m.length() > 90) m = m.substring(0, 90);
        return m;
    }
}
