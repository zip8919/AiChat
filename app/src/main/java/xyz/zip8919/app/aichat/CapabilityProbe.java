package xyz.zip8919.app.aichat;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

import javax.net.ssl.HttpsURLConnection;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 模型连通性与能力测试：基础连通、工具调用、视觉能力、关闭思考四项。
 *
 * <p><b>为什么改成这四项</b>：开源客户端（Chatbox）的模型测试就是按能力逐项
 * 发请求并逐项给结果（基础对话 → 视觉 → 工具调用）；旧版本逐个探测思考档位
 * 既慢又测不出可信差异（同档三次 8 / 968 / 8 token），还让界面出现一堆
 * 「档位支持」的假结论。现在不再探测档位，只回答四个能落到配置上的问题：
 * 能不能正常回话、能不能调用工具、能不能看图、关闭思考后是否还在输出思考。
 *
 * <p><b>每项都带 AI 的回复结果</b>：每项测试的响应正文会随流式到达实时回调给
 * 调用方（{@link Listener#onItemReply}），结束后再落成最终结果
 * （{@link Listener#onItemDone}）。请求用 {@code stream:true} 发出；若端点忽略
 * {@code stream} 直接回 JSON，也按整段 JSON 解析。
 *
 * <p><b>为什么每项只判「实际返回」</b>：端点对不认识的字段几乎一律回 200，
 * 只看状态码分不出「支持」与「静默忽略」。工具调用必须真的出现
 * {@code tool_calls}；视觉必须换两张图都答对（单轮可猜中，判据在
 * {@link VisionJudge}）；关闭思考必须与开启思考的对照请求比较，确认关闭后
 * 不再有推理正文。
 *
 * <p>全部方法<b>阻塞</b>，调用方放工作线程；回调由调用方自行切回主线程。
 */
final class CapabilityProbe {

    private static final String TAG = "CapabilityProbe";

    /** 四项测试的下标，界面按这个顺序展示。 */
    static final int ITEM_BASIC = 0;
    static final int ITEM_TOOL = 1;
    static final int ITEM_VISION = 2;
    static final int ITEM_OFF = 3;
    static final int ITEM_COUNT = 4;

    private static final int CONNECT_TIMEOUT_MS = 20000;
    private static final int READ_TIMEOUT_MS = 90000;
    private static final int VISION_TIMEOUT_MS = 60000;
    private static final int BASIC_MAX_TOKENS = 128;
    /**
     * 基础连通性第一次只回「思考内容」、正文还没开始时，加大预算再问一次的上限。
     * 强制思考的模型（如 hy4-flash）常把 128 token 全花在思考上，正文被截断，
     * 一次就判未通过会把本来能正常用的模型误伤。
     */
    private static final int BASIC_RETRY_MAX_TOKENS = 1024;
    private static final int TOOL_MAX_TOKENS = 384;
    private static final int VISION_MAX_TOKENS = 48;
    private static final int OFF_MAX_TOKENS = 1024;
    private static final int MAX_REPLY_CHARS = 2000;

    /**
     * 429（限流）与 502/503/504（网关/上游临时不可用）都属于临时错误：
     * 自动退避重试两次（等 1s、2s）再判结果，免得一次抖动就把模型测成失败。
     */
    private static final int TRANSIENT_MAX_RETRIES = 2;
    private static final long TRANSIENT_RETRY_BASE_MS = 1000L;

    /**
     * 发给模型的测试话术。
     *
     * <p>这些是发给模型的请求文本，不属于界面文案，按 AGENTS.md 的例外留在代码里，
     * 不迁进资源文件（同旧版探测问题、工具描述的处理）。
     */
    private static final String BASIC_ASK = "你好，请用一句简短的话回复。";
    private static final String TOOL_ASK = "请调用工具查询北京现在的天气。";
    private static final String TOOL_NAME = "get_weather";
    private static final String VISION_ASK = "图中的数字是多少？只回答数字，不要解释。";
    private static final String OFF_ASK =
            "一件商品原价128元，先打八折，再在折后价基础上加收5%的手续费，最后又减了9元。"
            + "请一步一步算出最终价格，最后一行只写数字。";

    /** 探测图 A：128×128 白底黑字「93」；B 为「7」。两张图换图复测用。 */
    static final String IMAGE_A_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAIAAAACACAAAAADmVT4XAAAFQ0lEQVR42u2ab0yVZRTAH+QK"
            + "F8Eul5syjcmfwAzk4mgWWcMtB0atD0GuDG2tEU1Xa42iaY7WlOHaoA/JcrXabEojw3KZozZN"
            + "wRoDJBTRC947hbQL9wJ2hfsP7uXtQ7bdc+77vs95X9z80PN8Yec9zznvj+fPec5z3hsjsXvb"
            + "FjEBIAAEgAAQAAJAAAgAASAABIAAEAACQAAIgHvcDGrKge4+x6jbFzAmmjKz1xWv4Xqbsdvt"
            + "znGXyxMMBOcWxyWaU9LSH7LmG9VsJKXWuyMNdX3g3YuKvaVrbbufXiH/iviNDXZFOyWAnx+T"
            + "9VXWo9D/Kmdsio9rAhjdrOjpjdu6ABh7op8O8O19Ko7S+/UBsPiDVIC9MaqOkk7qA2BsLw2g"
            + "jucn7hedAOwwBeAzvp+kXp0AS2/yAbrjCI6yPPoAWBUXYDaP5KhSJ4BxkgfQhCzu/+Ccc9bV"
            + "W5+Bnp+RBzCVvNV8avDPv0PTzq6vticTVgECCKBg9uKtOwr/21CxLhwFYCj9uCcEvTUmc+cA"
            + "ARyC3csjXoMIjkFD++OfumQ22dCDCGADB6AU9DaPR6j82UD3pERql9BBlKEO4IGHYw1QHoCu"
            + "LtAIqtGawnqYD3SFgPgykF6CfVtp6/55KCaoJyTdsHMBEC05egDQ9rGoA9iBlBsL+1qB5HCQ"
            + "AEKqPBhgBEjLUF8knyUBjKBDWR3AAyM36osO6U4SwDEolqoD+LWkkxcpnQa/gYmRVUtWPI3k"
            + "21C0Eb74Ocrh/1THScsTgeRGfSeg6Bvlvd7buH4YPNixiZOWw2V2ORyrOuY30hVfHfDdcgyd"
            + "PoXGsOwTXlq+E+r6gHIS7UrWJhP4KlUGZGtAxgBOQT60gAuoNYwcjmm6AqW2tMRzLyZokFPc"
            + "kWframy6X8MIrDngJ90L0KxuiTiOa6KcfkQGyOuk3ozex9P2X/IXiH4/20UfAUPJ0XkSwAi+"
            + "rC7b89vY7MT5hkwZr7WaFmFuG+lm9JqGZfWhxl2wzcPdBYw1JNMBjBpLAYeLXPwCxfLP6Q4T"
            + "tBYjrjw1ya+QbHmP7G+55nLI4OuUAkU11d0Zxb0Vnh6z/dj0ginapoVyO64jAgzzEtK57wux"
            + "zep5Sn3gRKr8oqsHWeHiICEpbsQHSDupQjJVIxO2S4bmwMXVSkrLW5CXV4k1ovF9MPQnVF2Q"
            + "JBt4tJ12MXgFAuQgdYxyWmPr6BkenfLFWiwri4qLljDGjmyL1DfvJK2UvkegPJlCLNPJtApt"
            + "a/BOQ7t1UD0SqjV/O8jwc4hmq6A4pb9U+7U3UqrQWQ32Mr1T4IW1gwGqHSo5dOiegnpnpLR+"
            + "LdFswAlls94RaIXVw6NUuyo0IT5aHIhqJ+HhmwdC6ju7rivZ/YBjMTcQFTaNR7sJ7UbV0+Mo"
            + "DVn03AnZyPwFrvq9yQWIZYZnmmF53X8QZ8TlMnnQ0opDbvh4/teNUUviNDcSGsKMMZb9aP7a"
            + "LJPJ6JlydXeeRXuXmS+thMnWkX//xmQVWK1ppuRk5p25Zuv96a+o9z98mZsPxBJ2druGTBC2"
            + "7yTCFHDbfkkvQJl0NwBqJb0Aq9x3A6BW0guw4oq0cID4LyW9AHlXpYUD5HZLOgFiqr3SggES"
            + "981KOgGKu6hfzZQBzHsmFOItDyCx8nelUB0diEY7Os4Nh6O/tpRufVbxLubr7zv/x1BAXpm5"
            + "qbQsSXlmZHPCgG1w6KbTOekPBKSEJeaMrNwNBdzdId2wO6673K6JmWAwGDLEGVMsqRmZuYUW"
            + "9aUhfl0vAASAABAAAkAACAABIAAEgAAQAAJAAAiA/z3AP08tP8vf9hVuAAAAAElFTkSuQmCC";

    /** 第二张图：数字 7，换图复测用。 */
    static final String IMAGE_B_BASE64 =
            "iVBORw0KGgoAAAANSUhEUgAAAIAAAACACAAAAADmVT4XAAACm0lEQVR42u2Z3UtUQRiH5+yu"
            + "X+WimCkaC4mE1I1ikCAF3RQkFBLSRUQIUZjmt/4VVooSRQQihCAIkhQkKBFKRgWBJLaxtLSy"
            + "BKIsiyxb+bHe/87NmXeGdyHfufyxM+/DszNz5sxxMiq7zacEQAAEQAAEQAAEQAAEQAAEQAAE"
            + "QAC8tAcOoX2Xv0AABEAADjtA8ESWAe4FswuQ0+3xhxkr7VcAx73lsaclA8O7mAx47OlYuStO"
            + "hrYhuTzHugqeYX01qDgN7FTFIan7yroPTMapM8CSgdoVCEI/A5wG5rC+6g2wGrg0D0HRelAx"
            + "GljB+qrNe30bAEMY5HaxPg3jU5jcrGQFGNnBaTWg0914Em6HkpA0vWE9kDxPkndhKwZ2q2OQ"
            + "nP3CeiSbipkJMDZQj0+dkxE/p4EF11Ovz89q4MpbCEpiRzmP5auuc899zfqGAA/RX14n64vJ"
            + "70lMbpezAoz+wxnVrz2GySRMhRKQXHvF+m74ImG4CRka2DsVhaThI+vb8XTUggATA+c+Q1D9"
            + "w8dp4D3WV/0+VgNXX0NQGivgvCEJu849HZT6dADXLlzQoTgBNl5i0nqcFWDsDw7URxyJdiWT"
            + "OobjXCde7hANjG/RX8htLMP9mggk5xeJADQDMxFbAogGGpchqFlzOA18WHbtwtT6tFXQjIOU"
            + "pclXnBQDkVlMOvPJAigAj/YhONKuOAE2JzC5U8IK8CQNgb/X5GitPWvSZTjEDZN7dn0DExvW"
            + "NiHSRpQ5HYbk4jsTAG0Ds2GrAvQNXFiC4Mw3h9PApyWXAKP62qugBftX/DX72qRpIDqDSVeu"
            + "mQBNgMd7EBS2KU6AxDgmd4tZAZ6mIAj0GNa39NmOcyMSAAEQAAEQAAEQAAEQAAEQAAEQgP8O"
            + "4ADjmqorB+8WhgAAAABJRU5ErkJggg==";

    /** 单项结果：通过/未通过/未判定（null）以及 AI 的回复。 */
    static final class Item {
        final int index;
        Boolean pass;
        /** 失败或未判定原因；界面在状态下方显示。 */
        String note = "";
        /** AI 的回复正文（工具项为调用内容，视觉项为两轮回复，关闭思考项为关闭后的回复）。 */
        String reply = "";
        /** 思考过程正文（若端点返回了 reasoning_content）。 */
        String reasoning = "";
        long ms;
        boolean skipped;
        /** 本次项累计消耗：视觉两张图、关闭思考多次请求都会累加进来。 */
        int promptTokens;
        int completionTokens;
        int totalTokens;
        /** 本次项因 429/502 等临时错误自动重试的次数（多次请求会累加）。 */
        int retries;
        /** 正在自动重试等待中的提示文字（空表示不在等待）；界面在原因行显示，结束后清掉。 */
        String retryWait = "";
        /**
         * 历史字段：旧版只让「明确未通过」的项可重试。现在行尾按钮统一由
         * {@link #actionOf(Item)} 决定（未通过、未判定、已停止、被跳过都可重试/补测）。
         */
        boolean canRetry;
        /** 重试说明只追加一次，避免同一条结果被多次 done 重复拼接。 */
        boolean retryNoted;

        Item(int index) {
            this.index = index;
        }
    }

    static final class Report {
        final Item[] items = new Item[ITEM_COUNT];
        /** 前置校验失败原因（提供商、地址、Key、模型）；为空表示测试已经跑起来。 */
        String error = "";

        Report() {
            for (int i = 0; i < ITEM_COUNT; i++) items[i] = new Item(i);
        }

        boolean ok() {
            return error == null || error.length() == 0;
        }

        boolean anyConclusion() {
            for (int i = 0; i < ITEM_COUNT; i++) {
                if (items[i].pass != null) return true;
            }
            return false;
        }

        int promptTokens() {
            int n = 0;
            for (int i = 0; i < ITEM_COUNT; i++) n += items[i].promptTokens;
            return n;
        }

        int completionTokens() {
            int n = 0;
            for (int i = 0; i < ITEM_COUNT; i++) n += items[i].completionTokens;
            return n;
        }

        int totalTokens() {
            int n = 0;
            for (int i = 0; i < ITEM_COUNT; i++) n += items[i].totalTokens;
            return n;
        }

        /** 四项累计耗时（毫秒）：汇总表用量列里与 token 数一起展示。 */
        long totalMs() {
            long n = 0;
            for (int i = 0; i < ITEM_COUNT; i++) n += items[i].ms;
            return n;
        }
    }

    /** 测试过程回调：开始、实时回复、单项完成；全部在工作线程上调用。 */
    interface Listener {
        void onItemStart(int index);

        void onItemReply(int index, String reply);

        void onItemDone(int index, Item item);

        /**
         * 遇到 429/502/503/504 时回调：界面显示「遇到 HTTP xxx，N 秒后自动重试（第 i/2 次）」，
         * 让用户知道还在动，也能点停止打断等待。
         *
         * @param code   HTTP 状态码
         * @param retry  即将进行的第几次重试（从 1 开始）
         * @param max    最多重试次数
         * @param delayMs 距离重发的等待毫秒数
         */
        default void onItemRetryWait(int index, int code, int retry, int max, long delayMs) { }
    }

    /** 用户点停止时返回 true，测试在下一个请求前退出。 */
    interface Stop {
        boolean stopped();
    }

    private CapabilityProbe() {
    }

    /**
     * 依次测试四项能力：基础连通 → 工具调用 → 视觉能力 → 关闭思考。
     *
     * <p>基础连通没通过就不再发后面的请求（与 Chatbox 的 testModelCapabilities 一致），
     * 把后三项标成「已跳过」；既省额度，也避免把同一个认证/网络错误重复报四遍。
     *
     * @param stop 每发一次请求前检查；返回 true 则把剩余项标为已停止
     */
    static Report probe(ProviderInfo p, String modelName, Listener listener, Stop stop) {
        Report rep = new Report();
        if (p == null) {
            rep.error = Strings.get(R.string.capabilityprobe_002);
            return rep;
        }
        ProviderInfo snap = p.copy();
        if (!Endpoint.isHttpUrl(snap.apiUrl)) {
            rep.error = Strings.get(R.string.capabilityprobe_003);
            return rep;
        }
        if (snap.apiKey == null || snap.apiKey.trim().length() == 0) {
            rep.error = Strings.get(R.string.capabilityprobe_004);
            return rep;
        }
        String model = modelName == null ? "" : modelName.trim();
        if (model.length() == 0) {
            rep.error = Strings.get(R.string.capabilityprobe_005);
            return rep;
        }
        // 每次测试从干净状态开始：上一次真实聊天记下的「关不掉」不能顺着本次判定继续生效。
        ThinkingOff.forget(model);
        String url = Endpoint.chatUrl(snap);

        runBasic(rep.items[ITEM_BASIC], url, snap, model, listener, stop);
        if (!Boolean.TRUE.equals(rep.items[ITEM_BASIC].pass)) {
            skip(rep, ITEM_TOOL, stopped(stop)
                    ? Strings.get(R.string.capabilityprobe_047)
                    : Strings.get(R.string.capabilityprobe_046), listener);
            return rep;
        }
        if (stopped(stop)) {
            skip(rep, ITEM_TOOL, Strings.get(R.string.capabilityprobe_047), listener);
            return rep;
        }

        runTool(rep.items[ITEM_TOOL], url, snap, model, listener, stop);
        if (stopped(stop)) {
            skip(rep, ITEM_VISION, Strings.get(R.string.capabilityprobe_047), listener);
            return rep;
        }

        runVision(rep.items[ITEM_VISION], url, snap, model, listener, stop);
        if (stopped(stop)) {
            skip(rep, ITEM_OFF, Strings.get(R.string.capabilityprobe_047), listener);
            return rep;
        }

        runOff(rep.items[ITEM_OFF], url, snap, model, listener, stop);
        return rep;
    }

    /**
     * 只重测某一项（测试结果行上的「重试」）：不跑其它项，也不在基础失败后连带跳过。
     * 前置校验失败时把原因放进 {@code note}，由界面像普通项一样展示。
     */
    static Item probeItem(ProviderInfo p, String modelName, int index, Listener listener, Stop stop) {
        Item item = new Item(index);
        if (index < 0 || index >= ITEM_COUNT) return item;
        if (stopped(stop)) {
            item.skipped = true;
            item.note = Strings.get(R.string.capabilityprobe_047);
            if (listener != null) listener.onItemStart(index);
            done(listener, item);
            return item;
        }
        if (p == null) {
            item.note = Strings.get(R.string.capabilityprobe_002);
        } else if (!Endpoint.isHttpUrl(p.apiUrl)) {
            item.note = Strings.get(R.string.capabilityprobe_003);
        } else if (p.apiKey == null || p.apiKey.trim().length() == 0) {
            item.note = Strings.get(R.string.capabilityprobe_004);
        } else if (modelName == null || modelName.trim().length() == 0) {
            item.note = Strings.get(R.string.capabilityprobe_005);
        }
        if (item.note.length() > 0) {
            if (listener != null) listener.onItemStart(index);
            done(listener, item);
            return item;
        }
        ProviderInfo snap = p.copy();
        String model = modelName.trim();
        ThinkingOff.forget(model);
        String url = Endpoint.chatUrl(snap);
        try {
            if (index == ITEM_BASIC) {
                runBasic(item, url, snap, model, listener, stop);
            } else if (index == ITEM_TOOL) {
                runTool(item, url, snap, model, listener, stop);
            } else if (index == ITEM_VISION) {
                runVision(item, url, snap, model, listener, stop);
            } else {
                runOff(item, url, snap, model, listener, stop);
            }
        } catch (Throwable t) {
            item.pass = null;
            item.note = t.getClass().getSimpleName() + ": " + t.getMessage();
            LogUtil.w(TAG, "probeItem %d failed: %s", index, item.note);
            done(listener, item);
        }
        return item;
    }

    /**
     * 单项重测；若重测的是基础连通且这次通过，再依次补测 follow[j]=true 的后续项
     * （界面传入仍处于「已跳过/未测」的工具、视觉、关闭思考）。
     *
     * <p>为什么在底层做：三个界面都要「基础重试成功后自动补跑被跳过的后续项」，
     * 各自循环容易漏写停止判断或重复代码；这里统一按 listener 回调每一项的开始/完成。
     *
     * @param follow 长度为 {@link #ITEM_COUNT}；null 表示后续三项全部补测
     * @return 按执行顺序返回的每项结果（第一项是本次重测的项，后面是自动补测的项）
     */
    static List<Item> probeItemAndFollow(ProviderInfo p, String modelName, int index,
            boolean[] follow, Listener listener, Stop stop) {
        List<Item> out = new ArrayList<Item>();
        Item first = probeItem(p, modelName, index, listener, stop);
        out.add(first);
        if (index != ITEM_BASIC || !Boolean.TRUE.equals(first.pass)) return out;
        for (int j = ITEM_BASIC + 1; j < ITEM_COUNT; j++) {
            if (follow != null && !follow[j]) continue;
            out.add(probeItem(p, modelName, j, listener, stop));
        }
        return out;
    }

    /**
     * 测试是否算「失败」：只有前置校验没过、或四项都没得出明确结论时才算。
     * 基础连通未通过、视觉不支持、关闭思考关不掉都是明确结论，不算失败。
     */
    static boolean failed(Report rep) {
        return rep == null || !rep.ok() || !rep.anyConclusion();
    }

    /** 单项结论可重试：未通过、未判定都行；被跳过的项可单项补测（见 {@link #actionOf(Item)}）。 */
    static boolean retryable(Item item) {
        if (item == null || item.skipped) return false;
        return !Boolean.TRUE.equals(item.pass);
    }

    /** 行尾动作按钮：无 / 测试（跳过项）/ 重试（未通过、未判定、已停止或未配置 Key）/ 停止（正在测试或自动重试等待）。 */
    static final int ACTION_NONE = 0;
    static final int ACTION_TEST = 1;
    static final int ACTION_RETRY = 2;
    static final int ACTION_STOP = 3;

    /**
     * 某项结束后行尾该显示什么动作：
     * 被跳过的（基础未通过）显示「测试」可单独测；已停止的显示「重试」；
     * 未通过、未判定（端点超时、空响应等）也显示「重试」；未配置 Key 的前置校验失败也显示
 * 「重试」（补好 Key 后可直接重测）；通过不显示。
     * （正在测试/自动重试等待的「停止」没有结论对象，由界面在开始/等待时直接设置。）
     */
    static int actionOf(Item item) {
        if (item == null) return ACTION_NONE;
        if (item.skipped) {
            return Strings.get(R.string.capabilityprobe_047).equals(item.note)
                    ? ACTION_RETRY : ACTION_TEST;
        }
        if (!Boolean.TRUE.equals(item.pass)) return ACTION_RETRY;
        return ACTION_NONE;
    }

    /** 结果三态色：通过绿、未通过红；未判定 / 跳过 / 无数据用传入的次级文字色。 */
    static int passColor(Item item) {
        if (item == null || item.skipped || item.pass == null) return 0;
        return item.pass.booleanValue() ? 0xFF2E7D32 : 0xFFC62828;
    }

    /** 动作按钮文案；ACTION_NONE 返回空串。 */
    static String actionText(int action) {
        if (action == ACTION_TEST) return Strings.get(R.string.capabilityprobe_077);
        if (action == ACTION_RETRY) return Strings.get(R.string.capabilityprobe_050);
        if (action == ACTION_STOP) return Strings.get(R.string.capabilityprobe_078);
        return "";
    }

    private static boolean stopped(Stop stop) {
        return stop != null && stop.stopped();
    }

    /** 提供商是否还没填 API Key（这类模型直接标「未配置 Key」，不发请求不占额度）。 */
    static boolean missingKey(ProviderInfo p) {
        return p == null || p.apiKey == null || p.apiKey.trim().length() == 0;
    }

    /** 没连上或读失败（且不是用户点的停止）：多半是端点抖动，判未判定让人重试。 */
    private static boolean isEmptyResponse(Reply r) {
        if (r == null || r.error == null) return false;
        if (r.httpCode > 0) return false;
        String msg = r.error;
        return !(msg.contains("停止") || msg.contains("Stopped") || msg.contains("stopped"));
    }

    private static void skip(Report rep, int from, String note, Listener listener) {
        for (int i = from; i < ITEM_COUNT; i++) {
            Item it = rep.items[i];
            it.skipped = true;
            it.pass = null;
            it.note = note;
            if (listener != null) listener.onItemDone(i, it);
        }
    }

    // ---- 1. 基础连通性 ----

    private static void runBasic(final Item item, String url, ProviderInfo snap, String model,
            final Listener listener, Stop stop) {
        long t0 = System.currentTimeMillis();
        if (listener != null) listener.onItemStart(item.index);
        if (stopped(stop)) {
            item.skipped = true;
            item.note = Strings.get(R.string.capabilityprobe_047);
            done(listener, item);
            return;
        }
        final PartialListener partial = new PartialListener() {
            public void onPartial(Reply reply, boolean done) {
                if (listener != null) listener.onItemReply(item.index, display(reply));
            }
            public void onItemRetryWait(int idx, int code, int retry, int max, long delayMs) {
                if (listener != null) listener.onItemRetryWait(idx, code, retry, max, delayMs);
            }
        };
        Reply r = streamPost(url, snap.apiKey, basicBody(model, BASIC_MAX_TOKENS), READ_TIMEOUT_MS,
                partial, stop, item.index);
        addUsage(item, r);
        // 强制思考的模型首答可能把 128 token 全用在思考过程，正文还没开始就被截断；
        // 也可能是端点偶发失败、回了 200 但流里只有 [DONE]（空响应）。两种情况都
        // 加大预算再问一次，拿到正文（或至少拿到思考内容）就按第二次的结果算。
        String firstContent = r.content.toString().trim();
        String firstReasoning = r.reasoning.toString().trim();
        boolean empty = r.error == null && ok2xx(r) && firstContent.length() == 0;
        if (empty && !stopped(stop)) {
            Reply again = streamPost(url, snap.apiKey, basicBody(model, BASIC_RETRY_MAX_TOKENS),
                    READ_TIMEOUT_MS, partial, stop, item.index);
            addUsage(item, again);
            boolean gotSomething = again.error == null && ok2xx(again)
                    && (again.content.toString().trim().length() > 0
                        || again.reasoning.toString().trim().length() > 0);
            if (gotSomething) r = again;
            LogUtil.w(TAG, "basic empty reply (%s), retried with %d max_tokens -> %s",
                    firstReasoning.length() > 0 ? "reasoning only" : "no content",
                    BASIC_RETRY_MAX_TOKENS, r.httpCode);
        }
        item.ms = System.currentTimeMillis() - t0;
        if (r.error != null) {
            if (isEmptyResponse(r)) {
                // 200 后连接在首字节前被断开：多半是端点抖动 / 流不支持，先给未判定让用户重试一次，
                // 不把正常模型误判成未通过（同「发送了但没收到回复」）
                item.pass = null;
                item.note = Strings.get(R.string.capabilityprobe_080);
            } else {
                item.pass = Boolean.FALSE;
                item.note = ProviderTester.explainNetwork(snap, r.error);
            }
            LogUtil.w(TAG, "basic probe network error: %s", r.error);
        } else if (!ok2xx(r)) {
            item.pass = Boolean.FALSE;
            item.note = ProviderTester.describeFailure(snap, r.httpCode, r.raw, model);
            LogUtil.w(TAG, "basic probe HTTP %d", r.httpCode);
        } else {
            String content = TextKit.cut(r.content.toString().trim(), MAX_REPLY_CHARS);
            String reasoning = TextKit.cut(r.reasoning.toString().trim(), MAX_REPLY_CHARS);
            item.reply = content.length() > 0 ? content : reasoning;
            item.reasoning = reasoning;
            if (content.length() > 0) {
                item.pass = Boolean.TRUE;
            } else if (reasoning.length() > 0) {
                item.pass = Boolean.FALSE;
                item.note = Strings.get(R.string.capabilityprobe_041);
            } else {
                // 两次都没拿到正文：模型已回 200 但没有内容（可能是空响应偶发），按未判定可重试
                item.pass = null;
                item.note = Strings.get(R.string.capabilityprobe_040);
            }
        }
        if (listener != null) listener.onItemReply(item.index, display(item));
        done(listener, item);
    }

    private static JSONObject basicBody(String model, int maxTokens) {
        try {
            JSONObject body = baseBody(model, maxTokens);
            body.put("messages", messages(BASIC_ASK, null));
            return body;
        } catch (Exception e) {
            LogUtil.w(TAG, "build basic body failed: %s", e.getMessage());
            return null;
        }
    }

    // ---- 2. 工具调用连通性 ----

    private static void runTool(final Item item, String url, ProviderInfo snap, String model,
            final Listener listener, Stop stop) {
        long t0 = System.currentTimeMillis();
        if (listener != null) listener.onItemStart(item.index);
        if (stopped(stop)) {
            item.skipped = true;
            item.note = Strings.get(R.string.capabilityprobe_047);
            done(listener, item);
            return;
        }
        Reply r = streamPost(url, snap.apiKey, toolBody(model), READ_TIMEOUT_MS,
                new PartialListener() {
                    public void onPartial(Reply reply, boolean done) {
                        if (listener != null) listener.onItemReply(item.index, display(reply));
                    }
                    public void onItemRetryWait(int idx, int code, int retry, int max, long delayMs) {
                        if (listener != null) listener.onItemRetryWait(idx, code, retry, max, delayMs);
                    }
                }, stop, item.index);
        item.ms = System.currentTimeMillis() - t0;
        addUsage(item, r);
        if (r.error != null) {
            if (isEmptyResponse(r)) {
                item.pass = null;
                item.note = Strings.get(R.string.capabilityprobe_080);
            } else {
                item.pass = Boolean.FALSE;
                item.note = ProviderTester.explainNetwork(snap, r.error);
            }
            LogUtil.w(TAG, "tool probe network error: %s", r.error);
        } else if (!ok2xx(r)) {
            item.pass = Boolean.FALSE;
            item.note = ProviderTester.describeFailure(snap, r.httpCode, r.raw, model);
            LogUtil.w(TAG, "tool probe HTTP %d", r.httpCode);
        } else {
            String tool = r.toolName.toString().trim();
            String args = r.toolArgs.toString().trim();
            String content = r.content.toString().trim();
            String reasoning = r.reasoning.toString().trim();
            if (tool.length() > 0) {
                item.reply = TextKit.cut(tool + "(" + args + ")", MAX_REPLY_CHARS);
                item.pass = Boolean.TRUE;
            } else if (content.length() > 0) {
                item.reply = TextKit.cut(content, MAX_REPLY_CHARS);
                item.pass = Boolean.FALSE;
                item.note = Strings.get(R.string.capabilityprobe_042);
            } else if (reasoning.length() > 0) {
                item.reply = TextKit.cut(reasoning, MAX_REPLY_CHARS);
                item.reasoning = TextKit.cut(reasoning, MAX_REPLY_CHARS);
                item.pass = Boolean.FALSE;
                item.note = Strings.get(R.string.capabilityprobe_040);
            } else {
                item.pass = null;
                item.note = Strings.get(R.string.capabilityprobe_040);
            }
        }
        if (listener != null) listener.onItemReply(item.index, display(item));
        done(listener, item);
    }

    private static JSONObject toolBody(String model) {
        try {
            JSONObject body = baseBody(model, TOOL_MAX_TOKENS);
            JSONArray tools = new JSONArray();
            JSONObject fn = new JSONObject();
            fn.put("name", TOOL_NAME);
            fn.put("description", "Get the current weather for a city");
            JSONObject params = new JSONObject();
            params.put("type", "object");
            JSONObject props = new JSONObject();
            JSONObject city = new JSONObject();
            city.put("type", "string");
            city.put("description", "City name");
            props.put("city", city);
            params.put("properties", props);
            JSONArray req = new JSONArray();
            req.put("city");
            params.put("required", req);
            fn.put("parameters", params);
            JSONObject def = new JSONObject();
            def.put("type", "function");
            def.put("function", fn);
            tools.put(def);
            body.put("tools", tools);
            body.put("tool_choice", "auto");
            body.put("messages", messages(TOOL_ASK, null));
            return body;
        } catch (Exception e) {
            LogUtil.w(TAG, "build tool body failed: %s", e.getMessage());
            return null;
        }
    }

    // ---- 3. 视觉能力 ----

    private static void runVision(final Item item, String url, ProviderInfo snap, String model,
            final Listener listener, Stop stop) {
        long t0 = System.currentTimeMillis();
        if (listener != null) listener.onItemStart(item.index);
        final String[] replyA = new String[]{""};
        VisionJudge.Round a = askVision(url, snap, model, IMAGE_A_BASE64,
                VisionJudge.ANSWER_A, VisionJudge.ANSWER_A_CN, item.index, listener, replyA, item, stop);
        if (Boolean.FALSE.equals(a.correct)) {
            item.pass = Boolean.FALSE;
            item.reply = TextKit.cut(replyA[0], MAX_REPLY_CHARS);
            item.note = roundReason(a);
            item.ms = System.currentTimeMillis() - t0;
            if (listener != null) listener.onItemReply(item.index, item.reply);
            done(listener, item);
            return;
        }
        if (a.correct == null) {
            if (stopped(stop)) {
                item.skipped = true;
                item.note = Strings.get(R.string.capabilityprobe_047);
                done(listener, item);
                return;
            }
            // 第一张没读出结论：再发一次同一张图，多给一次机会（思考型模型首次容易空正文）
            VisionJudge.Round again = askVision(url, snap, model, IMAGE_A_BASE64,
                    VisionJudge.ANSWER_A, VisionJudge.ANSWER_A_CN, item.index, listener, replyA, item, stop);
            if (again.correct == null) {
                item.pass = null;
                item.reply = TextKit.cut(replyA[0], MAX_REPLY_CHARS);
                item.note = Strings.get(R.string.capabilityprobe_010, roundReason(again));
                item.ms = System.currentTimeMillis() - t0;
                if (listener != null) listener.onItemReply(item.index, item.reply);
                done(listener, item);
                return;
            }
            a = again;
            if (Boolean.FALSE.equals(a.correct)) {
                item.pass = Boolean.FALSE;
                item.reply = TextKit.cut(replyA[0], MAX_REPLY_CHARS);
                item.note = roundReason(a);
                item.ms = System.currentTimeMillis() - t0;
                if (listener != null) listener.onItemReply(item.index, item.reply);
                done(listener, item);
                return;
            }
        }
        if (stopped(stop)) {
            item.skipped = true;
            item.reply = TextKit.cut(replyA[0], MAX_REPLY_CHARS);
            item.note = Strings.get(R.string.capabilityprobe_047);
            done(listener, item);
            return;
        }
        final String[] replyB = new String[]{""};
        VisionJudge.Round b = askVision(url, snap, model, IMAGE_B_BASE64,
                VisionJudge.ANSWER_B, VisionJudge.ANSWER_B_CN, item.index, listener, replyB, item, stop);
        VisionJudge.Result j = VisionJudge.combine(a, b);
        item.pass = j.supported;
        StringBuilder sb = new StringBuilder();
        sb.append(Strings.get(R.string.capabilityprobe_038, TextKit.cut(replyA[0], 400)));
        if (replyB[0].length() > 0) {
            sb.append("\n").append(Strings.get(R.string.capabilityprobe_039,
                    TextKit.cut(replyB[0], 400)));
        }
        item.reply = sb.toString();
        if (!Boolean.TRUE.equals(j.supported)) item.note = resultReason(j);
        item.ms = System.currentTimeMillis() - t0;
        if (listener != null) listener.onItemReply(item.index, item.reply);
        done(listener, item);
    }

    private static VisionJudge.Round askVision(String url, ProviderInfo snap, String model,
            String imageBase64, String answer, String answerCn, final int index,
            final Listener listener, final String[] replyOut, final Item tokenSink, Stop stop) {
        VisionJudge.Round out = new VisionJudge.Round();
        final String[] live = new String[]{""};
        Reply v = streamPost(url, snap.apiKey, visionBody(snap, model, imageBase64),
                VISION_TIMEOUT_MS, new PartialListener() {
                    public void onPartial(Reply reply, boolean done) {
                        String d = display(reply);
                        if (d.length() > 0) {
                            live[0] = d;
                            if (listener != null) listener.onItemReply(index, d);
                        }
                    }
                    public void onItemRetryWait(int idx, int code, int retry, int max, long delayMs) {
                        if (listener != null) listener.onItemRetryWait(idx, code, retry, max, delayMs);
                    }
                }, stop, index);
        addUsage(tokenSink, v);
        if (v.error != null) {
            out.note = ProviderTester.explainNetwork(snap, v.error);
            replyOut[0] = live[0];
            return out;
        }
        if (ok2xx(v)) {
            String content = v.content.toString().trim();
            replyOut[0] = content.length() > 0 ? content : v.reasoning.toString().trim();
            out = VisionJudge.judgeText(v.content.toString(), answer, answerCn);
            return out;
        }
        if (visionRejection(v.httpCode)) {
            out.correct = Boolean.FALSE;
            out.note = Strings.get(R.string.capabilityprobe_013,
                    ProviderTester.shortError(v.raw));
            replyOut[0] = live[0];
            return out;
        }
        out.note = ProviderTester.describeFailure(snap, v.httpCode, v.raw, model);
        replyOut[0] = live[0];
        return out;
    }

    // ---- 4. 关闭思考 ----

    private static void runOff(final Item item, String url, ProviderInfo snap, String model,
            final Listener listener, Stop stop) {
        long t0 = System.currentTimeMillis();
        if (listener != null) listener.onItemStart(item.index);
        if (stopped(stop)) {
            item.skipped = true;
            item.note = Strings.get(R.string.capabilityprobe_047);
            done(listener, item);
            return;
        }
        Reply base = streamPost(url, snap.apiKey, thinkingOnBody(snap, model), READ_TIMEOUT_MS,
                new PartialListener() {
                    public void onPartial(Reply reply, boolean done) {
                        // 对照请求只用于判断有没有思考，不覆盖「关闭后的回复」
                    }
                    public void onItemRetryWait(int idx, int code, int retry, int max, long delayMs) {
                        if (listener != null) listener.onItemRetryWait(idx, code, retry, max, delayMs);
                    }
                }, stop, item.index);
        addUsage(item, base);
        if (base.error != null || !ok2xx(base)) {
            String why = base.error != null
                    ? ProviderTester.explainNetwork(snap, base.error)
                    : ProviderTester.describeFailure(snap, base.httpCode, base.raw, model);
            item.pass = null;
            item.note = Strings.get(R.string.capabilityprobe_048, why);
            item.ms = System.currentTimeMillis() - t0;
            done(listener, item);
            return;
        }
        boolean baseThinking = base.reasoning.toString().trim().length() > 0;
        if (stopped(stop)) {
            item.skipped = true;
            item.note = Strings.get(R.string.capabilityprobe_047);
            done(listener, item);
            return;
        }
        Reply off = sendOff(url, snap, model, item.index, listener, stop);
        addUsage(item, off);
        if (off.error != null) {
            item.pass = null;
            item.note = ProviderTester.explainNetwork(snap, off.error);
            item.ms = System.currentTimeMillis() - t0;
            done(listener, item);
            return;
        }
        if (!ok2xx(off)) {
            if (off.httpCode == 400 || off.httpCode == 422) {
                // 无思考能力的模型常会直接拒绝 thinking / reasoning 字段（400/422）：
                // 既然它本来就不输出思考内容，关闭思考自然也是「关得掉」，不能算未通过。
                if (!baseThinking) {
                    item.pass = Boolean.TRUE;
                    item.note = Strings.get(R.string.capabilityprobe_083);
                } else {
                    item.pass = Boolean.FALSE;
                    item.note = Strings.get(R.string.capabilityprobe_045,
                            ProviderTester.shortError(off.raw));
                }
            } else {
                item.pass = null;
                item.note = ProviderTester.describeFailure(snap, off.httpCode, off.raw, model);
            }
            item.ms = System.currentTimeMillis() - t0;
            done(listener, item);
            return;
        }
        String content = TextKit.cut(off.content.toString().trim(), MAX_REPLY_CHARS);
        String reasoning = TextKit.cut(off.reasoning.toString().trim(), MAX_REPLY_CHARS);
        item.reply = content.length() > 0 ? content : reasoning;
        item.reasoning = reasoning;
        if (!baseThinking) {
            // 开启思考时也没有推理正文：模型本身没有思考能力（或无思考过程）。
            // 它从不输出思考内容，关闭思考对它天然生效——判通过而不是未判定，
            // 否则每个无思考模型都显示「未判定」还会被算进失败。
            item.pass = Boolean.TRUE;
            item.note = Strings.get(R.string.capabilityprobe_082);
            item.ms = System.currentTimeMillis() - t0;
            if (listener != null) listener.onItemReply(item.index, display(item));
            done(listener, item);
            return;
        }
        boolean offThinking = off.reasoning.toString().trim().length() > 0;
        if (!offThinking) {
            item.pass = Boolean.TRUE;
            item.note = Strings.get(R.string.capabilityprobe_049);
            item.ms = System.currentTimeMillis() - t0;
            if (listener != null) listener.onItemReply(item.index, display(item));
            done(listener, item);
            return;
        }
        // 关闭后仍有推理正文：再发一次确认，避免端点抖动一次就把模型判成关不掉
        if (!stopped(stop)) {
            Reply again = sendOff(url, snap, model, item.index, listener, stop);
            addUsage(item, again);
            if (again.error == null && ok2xx(again)) {
                String c2 = TextKit.cut(again.content.toString().trim(), MAX_REPLY_CHARS);
                String r2 = TextKit.cut(again.reasoning.toString().trim(), MAX_REPLY_CHARS);
                item.reply = c2.length() > 0 ? c2 : r2;
                item.reasoning = r2;
                offThinking = again.reasoning.toString().trim().length() > 0;
            }
        }
        if (offThinking) {
            item.pass = Boolean.FALSE;
            item.note = Strings.get(R.string.capabilityprobe_043);
        } else {
            item.pass = Boolean.TRUE;
            item.note = Strings.get(R.string.capabilityprobe_049);
        }
        item.ms = System.currentTimeMillis() - t0;
        if (listener != null) listener.onItemReply(item.index, display(item));
        done(listener, item);
    }

    private static Reply sendOff(String url, ProviderInfo snap, String model, final int index,
            final Listener listener, Stop stop) {
        return streamPost(url, snap.apiKey, offBody(snap, model), READ_TIMEOUT_MS,
                new PartialListener() {
                    public void onPartial(Reply reply, boolean done) {
                        if (listener != null) listener.onItemReply(index, display(reply));
                    }
                    public void onItemRetryWait(int idx, int code, int retry, int max, long delayMs) {
                        if (listener != null) listener.onItemRetryWait(idx, code, retry, max, delayMs);
                    }
                }, stop, index);
    }

    private static JSONObject thinkingOnBody(ProviderInfo p, String model) {
        try {
            JSONObject body = baseBody(model, OFF_MAX_TOKENS);
            String pName = p.thinkingParamName;
            if (pName == null || pName.trim().length() == 0) pName = "thinking";
            if ("boolean".equals(p.thinkingType)) {
                body.put(pName, true);
                body.put("thinking_budget", OFF_MAX_TOKENS);
            } else {
                JSONObject t = new JSONObject();
                t.put("type", "enabled");
                body.put(pName, t);
                if (ReasoningProfiles.needsBudget(model)) {
                    body.put("thinking_budget", OFF_MAX_TOKENS);
                }
            }
            body.put("messages", messages(OFF_ASK, null));
            return body;
        } catch (Exception e) {
            LogUtil.w(TAG, "build thinking-on body failed: %s", e.getMessage());
            return null;
        }
    }

    private static JSONObject offBody(ProviderInfo p, String model) {
        try {
            JSONObject body = baseBody(model, OFF_MAX_TOKENS);
            ThinkingOff.apply(body, p, model);
            body.put("messages", messages(OFF_ASK, null));
            return body;
        } catch (Exception e) {
            LogUtil.w(TAG, "build off body failed: %s", e.getMessage());
            return null;
        }
    }

    // ---- 请求体 ----

    private static JSONArray messages(String content, String imageBase64) throws Exception {
        JSONArray msgs = new JSONArray();
        JSONObject m = new JSONObject();
        m.put("role", "user");
        if (imageBase64 == null) {
            m.put("content", content);
        } else {
            JSONArray parts = new JSONArray();
            JSONObject text = new JSONObject();
            text.put("type", "text");
            text.put("text", content);
            parts.put(text);
            JSONObject img = new JSONObject();
            img.put("type", "image_url");
            JSONObject u = new JSONObject();
            u.put("url", "data:image/png;base64," + imageBase64);
            img.put("image_url", u);
            parts.put(img);
            m.put("content", parts);
        }
        msgs.put(m);
        return msgs;
    }

    private static JSONObject baseBody(String model, int maxTokens) throws Exception {
        JSONObject body = new JSONObject();
        body.put("model", model);
        body.put("max_tokens", maxTokens);
        body.put("stream", true);
        // 让 OpenAI 兼容端点在流式最后一片带上 usage，测试界面要显示每项 Token 消耗；
        // 不认这个字段的端点会在 streamPost 里自动去掉再重试一次。
        JSONObject opts = new JSONObject();
        opts.put("include_usage", true);
        body.put("stream_options", opts);
        return body;
    }

    private static JSONObject visionBody(ProviderInfo p, String model, String imageBase64) {
        try {
            JSONObject body = baseBody(model, VISION_MAX_TOKENS);
            ThinkingOff.apply(body, p, model);
            body.put("messages", messages(VISION_ASK, imageBase64));
            return body;
        } catch (Exception e) {
            LogUtil.w(TAG, "build vision body failed: %s", e.getMessage());
            return null;
        }
    }

    // ---- 流式 HTTP ----

    private static final class Reply {
        int httpCode;
        String error;
        String raw = "";
        final StringBuilder content = new StringBuilder();
        final StringBuilder reasoning = new StringBuilder();
        final StringBuilder toolName = new StringBuilder();
        final StringBuilder toolArgs = new StringBuilder();
        /** 响应 usage：流式取最后一片的累计值，非流式取整段 JSON 的 usage。 */
        int promptTokens;
        int completionTokens;
        int totalTokens;
        /** 本次请求因 429/502/503/504 自动重试的次数。 */
        int retries;

        boolean hasAny() {
            return content.length() > 0 || reasoning.length() > 0 || toolName.length() > 0;
        }
    }

    private interface PartialListener {
        void onPartial(Reply reply, boolean done);

        /** 自动重试等待通知透传给界面；不需要的监听实现可忽略。 */
        void onItemRetryWait(int index, int code, int retry, int max, long delayMs);
    }

    private static boolean ok2xx(Reply r) {
        return r.httpCode >= 200 && r.httpCode < 300;
    }

    private static boolean visionRejection(int code) {
        return code == 400 || code == 413 || code == 415 || code == 422;
    }

    /**
     * 自动重试等待中的提示：「遇到 HTTP 429，1 秒后自动重试（第 1/2 次）…」
     * 让用户知道没卡住；等待期间界面仍可点停止。
     */
    static String retryWaitText(int code, int retry, int max, long delayMs) {
        long sec = (delayMs + 999L) / 1000L;
        if (sec < 1) sec = 1;
        return Strings.get(R.string.capabilityprobe_056, code, sec, retry, max);
    }

    /** 当前能显示的 AI 回复：工具调用优先，其次正文，再其次思考内容。 */
    private static String display(Reply r) {
        String tn = r.toolName.toString().trim();
        if (tn.length() > 0) {
            return TextKit.cut(tn + "(" + r.toolArgs.toString().trim() + ")", MAX_REPLY_CHARS);
        }
        String c = r.content.toString().trim();
        if (c.length() > 0) return TextKit.cut(c, MAX_REPLY_CHARS);
        String re = r.reasoning.toString().trim();
        return TextKit.cut(re, MAX_REPLY_CHARS);
    }

    private static String display(Item item) {
        return item.reply == null || item.reply.length() == 0 ? "" : item.reply;
    }

    private static void done(Listener listener, Item item) {
        if (item != null) {
            if (item.retries > 0 && !item.retryNoted) {
                item.retryNoted = true;
                String s = Strings.get(R.string.capabilityprobe_055, item.retries);
                item.note = (item.note == null || item.note.length() == 0) ? s : item.note + " · " + s;
            }
            item.canRetry = retryable(item);
        }
        if (listener != null) listener.onItemDone(item.index, item);
    }

    /**
     * 发一次流式请求，边读边回调；兼容端点忽略 {@code stream} 直接回整段 JSON。
     *
     * <p>读超时不能设 0（见 AGENTS.md §12）：思考型模型可能几十秒才出首包，
     * 但卡死的连接必须有上限，否则界面会永远停在「测试中」。
     */
    private static Reply streamPost(String url, String apiKey, JSONObject body, int timeoutMs,
            final PartialListener listener, Stop stop) {
        return streamPost(url, apiKey, body, timeoutMs, listener, stop, -1);
    }

    private static Reply streamPost(String url, String apiKey, JSONObject body, int timeoutMs,
            final PartialListener listener, Stop stop, int index) {
        Reply out = postWithTransientRetry(url, apiKey, body, timeoutMs, listener, stop, index);
        // 个别兼容端点不认 stream_options 会直接回 400/422：去掉该字段再发一次，
        // 否则本来能用的模型会被测成失败（只是拿不到 Token 消耗）。
        if ((out.httpCode == 400 || out.httpCode == 422) && out.raw != null
                && out.raw.contains("stream_options")
                && body != null && body.has("stream_options")) {
            LogUtil.w(TAG, "retry without stream_options after HTTP %d", out.httpCode);
            body.remove("stream_options");
            Reply retry = postWithTransientRetry(url, apiKey, body, timeoutMs, listener, stop, index);
            if (retry.error == null) {
                retry.retries += out.retries;
                return retry;
            }
        }
        return out;
    }

    /**
     * 429 限流与 502/503/504 网关抖动属于临时错误：隔 1s、2s 再各发一次，
     * 仍失败才把最后一次的响应交给结果判定。
     *
     * <p>等待期间尊重停止信号，最多多等 3 秒；只有 HTTP 状态码会触发，
     * 读流中途断线不重试（避免已显示的回复片段被重复追加）。
     */
    private static Reply postWithTransientRetry(String url, String apiKey, JSONObject body,
            int timeoutMs, final PartialListener listener, Stop stop, final int index) {
        Reply out = postOnce(url, apiKey, body, timeoutMs, listener);
        int retried = 0;
        while (transientHttp(out.httpCode) && retried < TRANSIENT_MAX_RETRIES && !stopped(stop)) {
            retried++;
            long delay = TRANSIENT_RETRY_BASE_MS * retried;
            LogUtil.w(TAG, "HTTP %d transient, retry %d/%d after %d ms",
                    out.httpCode, retried, TRANSIENT_MAX_RETRIES, delay);
            if (!sleepQuietly(delay, stop, listener, index, out.httpCode, retried,
                    TRANSIENT_MAX_RETRIES, delay)) break;
            if (stopped(stop)) break;
            out = postOnce(url, apiKey, body, timeoutMs, listener);
            out.retries = retried;
        }
        return out;
    }

    /** 会被自动重试的临时 HTTP 状态码。 */
    private static boolean transientHttp(int code) {
        return code == 429 || code == 502 || code == 503 || code == 504;
    }

    /**
     * 等待重试：分段睡，每 100ms 检查一次停止信号，用户点停止能立刻退出等待；
     * 开始时回调界面显示「自动重试中」，不让界面看起来像卡住。
     * 返回 false 表示等待被停止或线程被中断。
     */
    private static boolean sleepQuietly(long ms, Stop stop, PartialListener listener,
            int index, int code, int retry, int max, long delayMs) {
        if (listener != null) listener.onItemRetryWait(index, code, retry, max, delayMs);
        long end = System.currentTimeMillis() + ms;
        try {
            while (true) {
                if (stopped(stop)) return false;
                long left = end - System.currentTimeMillis();
                if (left <= 0) return true;
                Thread.sleep(Math.min(100L, left));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** 真正发一次 POST 并读响应；streamPost 负责 stream_options 的降级重试。 */
    private static Reply postOnce(String url, String apiKey, JSONObject body, int timeoutMs,
            final PartialListener listener) {
        Reply out = new Reply();
        if (body == null) {
            out.error = Strings.get(R.string.capabilityprobe_018);
            return out;
        }
        String payload = body.toString();
        HttpURLConnection conn = null;
        final DebugNet.Track cap = DebugNet.track("POST", url);
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            if (conn instanceof HttpsURLConnection) {
                TlsCompat.apply((HttpsURLConnection) conn);
            }
            conn.setRequestMethod("POST");
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("Accept", "text/event-stream, application/json");
            conn.setRequestProperty("Accept-Encoding", "identity");
            if (apiKey != null && apiKey.trim().length() > 0) {
                conn.setRequestProperty("Authorization", "Bearer " + apiKey.trim());
            }
            conn.setDoOutput(true);
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            byte[] bytes = payload.getBytes("UTF-8");
            conn.setFixedLengthStreamingMode(bytes.length);
            final String reqHdrs = DebugNet.snapshotHeaders(conn);
            final DebugNet.Recorder rec = DebugNet.startTrack(cap, reqHdrs);
            if (rec != null) rec.request(null, payload);
            OutputStream os = conn.getOutputStream();
            os.write(bytes);
            os.flush();
            os.close();
            out.httpCode = conn.getResponseCode();
            if (rec != null) rec.status(out.httpCode, DebugNet.readResponseHeaders(conn));
            if (out.httpCode < 200 || out.httpCode >= 300) {
                out.raw = readLimited(conn.getErrorStream(), 8192);
                if (rec != null) {
                    rec.response(out.raw);
                    rec.finish();
                }
                return out;
            }
            readStream(conn.getInputStream(), out, rec, listener);
            if (rec != null) {
                rec.response(out.raw);
                rec.finish();
            }
            LogUtil.d(TAG, "probe stream POST -> %d (content=%d reasoning=%d tool=%s)",
                    out.httpCode, out.content.length(), out.reasoning.length(),
                    out.toolName.toString());
        } catch (Exception e) {
            out.error = e.getClass().getSimpleName() + ": " + e.getMessage();
            LogUtil.w(TAG, "probe POST failed: %s", out.error);
            DebugNet.endTrack(cap, out.error);
        } finally {
            DebugNet.endTrack(cap, Strings.get(R.string.debugcapture_036));
            if (conn != null) conn.disconnect();
        }
        return out;
    }

    /**
     * 读响应：SSE 逐行解析；整段 JSON 在结束时解析。
     *
     * <p>4.4 上只能用 {@code BufferedReader.readLine()} 读 SSE——每次 {@code data:}
     * 事件是一行 JSON，按行读比自己拼字节缓冲可靠，也不会把中文多字节拆坏。
     */
    private static void readStream(InputStream in, Reply out, DebugNet.Recorder rec,
            final PartialListener listener) throws Exception {
        BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
        StringBuilder raw = new StringBuilder();
        boolean sawData = false;
        long lastNotify = 0L;
        try {
            String line;
            while ((line = r.readLine()) != null) {
                if (raw.length() < 65536) raw.append(line).append('\n');
                String t = line.trim();
                if (t.length() == 0) continue;
                if (t.startsWith("data:")) {
                    sawData = true;
                    String data = t.substring(5).trim();
                    if (data.length() == 0) continue;
                    if ("[DONE]".equals(data)) break;
                    boolean changed = false;
                    try {
                        JSONObject chunk = new JSONObject(data);
                        changed = parseChunk(chunk, out);
                    } catch (Exception pe) {
                        // 非 JSON 的 data 行（个别中转会发心跳）跳过，不影响主流程
                    }
                    if (changed) {
                        long now = System.currentTimeMillis();
                        if (now - lastNotify >= 80L) {
                            lastNotify = now;
                            maybePartial(out, rec, listener);
                        }
                    }
                } else if (t.startsWith(":") || t.startsWith("event:")
                        || t.startsWith("id:") || t.startsWith("retry:")) {
                    // SSE 注释、事件名与重试字段：不参与正文解析
                }
                // 其余行（整段 JSON 或 HTML 错误页）先落 raw，最后统一处理
            }
            out.raw = raw.toString();
            if (!sawData) parseWhole(out);
            else maybePartial(out, rec, listener);
            if (listener != null) listener.onPartial(out, true);
        } finally {
            try {
                r.close();
            } catch (Exception ignored) {
                // 关闭失败不影响已经读到的结果
            }
        }
    }

    private static void maybePartial(Reply out, DebugNet.Recorder rec,
            PartialListener listener) {
        String d = display(out);
        if (d.length() > 0 && rec != null) rec.partial(d);
        if (listener != null && out.hasAny()) listener.onPartial(out, false);
    }

    /** 解析一条流式 JSON 分片。 */
    private static boolean parseChunk(JSONObject chunk, Reply out) {
        if (chunk == null) return false;
        JSONObject err = chunk.optJSONObject("error");
        if (err != null) {
            String msg = text(err, "message");
            if (msg.length() == 0) msg = err.toString();
            out.error = msg;
            return false;
        }
        JSONObject usage = chunk.optJSONObject("usage");
        if (usage != null) applyUsage(usage, out);
        JSONArray choices = chunk.optJSONArray("choices");
        if (choices == null || choices.length() == 0) return false;
        JSONObject c0 = choices.optJSONObject(0);
        if (c0 == null) return false;
        JSONObject d = c0.optJSONObject("delta");
        if (d == null) d = c0.optJSONObject("message");
        if (d == null) return false;
        boolean changed = false;
        changed |= appendField(out.content, d, "content");
        changed |= appendField(out.reasoning, d, "reasoning_content");
        if (!changed) changed |= appendField(out.reasoning, d, "reasoning");
        JSONArray tc = d.optJSONArray("tool_calls");
        if (tc != null) changed |= parseToolCalls(tc, out);
        JSONObject fc = d.optJSONObject("function_call");
        if (fc != null) {
            appendField(out.toolName, fc, "name");
            appendField(out.toolArgs, fc, "arguments");
            changed = true;
        }
        return changed;
    }

    /** 整段 JSON（非流式响应或错误体）解析成与流式同样的字段。 */
    private static void parseWhole(Reply out) {
        String raw = out.raw == null ? "" : out.raw.trim();
        if (raw.length() == 0) return;
        try {
            JSONObject o = new JSONObject(raw);
            JSONObject usage = o.optJSONObject("usage");
            if (usage != null) applyUsage(usage, out);
            JSONObject err = o.optJSONObject("error");
            if (err != null) {
                String msg = text(err, "message");
                out.error = msg.length() > 0 ? msg : err.toString();
                return;
            }
            JSONArray choices = o.optJSONArray("choices");
            if (choices == null || choices.length() == 0) return;
            JSONObject c0 = choices.optJSONObject(0);
            if (c0 == null) return;
            JSONObject msg = c0.optJSONObject("message");
            if (msg == null) msg = c0.optJSONObject("delta");
            if (msg == null) {
                String legacy = text(c0, "text");
                if (legacy.length() > 0) out.content.append(legacy);
                return;
            }
            appendField(out.content, msg, "content");
            if (out.reasoning.length() == 0) appendField(out.reasoning, msg, "reasoning_content");
            if (out.reasoning.length() == 0) appendField(out.reasoning, msg, "reasoning");
            JSONArray tc = msg.optJSONArray("tool_calls");
            if (tc != null) parseToolCalls(tc, out);
            JSONObject fc = msg.optJSONObject("function_call");
            if (fc != null) {
                appendField(out.toolName, fc, "name");
                appendField(out.toolArgs, fc, "arguments");
            }
        } catch (Exception e) {
            // 非 JSON 响应（HTML 网关错误页等）没有可提取的正文，保留 raw 供错误展示
        }
    }

    /**
     * 记录响应里的 usage。
     *
     * <p>流式时有的端点只在最后一个 chunk 带 usage，也有的每片都带累计值：
     * 这里用最新一次的非零值覆盖（而不是相加），两种端点都得到正确总数。
     */
    private static void applyUsage(JSONObject u, Reply out) {
        if (u == null || out == null) return;
        int p = intField(u, "prompt_tokens", "input_tokens");
        int c = intField(u, "completion_tokens", "output_tokens");
        int t = intField(u, "total_tokens", null);
        if (t <= 0) t = p + c;
        if (p <= 0 && c <= 0 && t <= 0) return;
        out.promptTokens = p;
        out.completionTokens = c;
        out.totalTokens = t;
    }

    private static int intField(JSONObject o, String key, String alt) {
        if (o == null) return 0;
        if (o.has(key) && !o.isNull(key)) {
            int v = o.optInt(key, 0);
            if (v > 0) return v;
        }
        if (alt != null && o.has(alt) && !o.isNull(alt)) {
            return o.optInt(alt, 0);
        }
        return 0;
    }

    /** 把一次响应的 usage 累加到测试项（视觉、关闭思考可能发多次请求，都要算）。 */
    private static void addUsage(Item item, Reply r) {
        if (item == null || r == null) return;
        item.promptTokens += r.promptTokens;
        item.completionTokens += r.completionTokens;
        item.totalTokens += r.totalTokens;
        item.retries += r.retries;
    }

    private static boolean parseToolCalls(JSONArray tc, Reply out) {
        boolean changed = false;
        for (int i = 0; i < tc.length(); i++) {
            JSONObject call = tc.optJSONObject(i);
            if (call == null) continue;
            int idx = call.optInt("index", 0);
            if (idx != 0) continue;
            JSONObject fn = call.optJSONObject("function");
            if (fn == null) continue;
            changed |= appendField(out.toolName, fn, "name");
            changed |= appendField(out.toolArgs, fn, "arguments");
        }
        return changed;
    }

    /** 把字符串字段（或 Anthropic 的分块数组）追加到缓冲；返回是否有新增内容。 */
    private static boolean appendField(StringBuilder sb, JSONObject o, String key) {
        Object v = o.opt(key);
        if (v == null || v == JSONObject.NULL) return false;
        int before = sb.length();
        if (v instanceof String) {
            sb.append((String) v);
        } else if (v instanceof JSONArray) {
            JSONArray parts = (JSONArray) v;
            for (int i = 0; i < parts.length(); i++) {
                JSONObject part = parts.optJSONObject(i);
                if (part == null) continue;
                String ty = text(part, "type");
                if (ty.length() > 0 && !"text".equals(ty)) continue;
                sb.append(text(part, "text"));
            }
        }
        return sb.length() > before;
    }

    /** 取字符串字段，显式 null 返回空串（4.4 的 optString 对 null 会返回 "null"）。 */
    private static String text(JSONObject o, String key) {
        if (o == null) return "";
        if (o.isNull(key)) return "";
        String s = o.optString(key, "");
        return s == null || "null".equals(s) ? "" : s;
    }

    private static String readLimited(InputStream in, int max) {
        if (in == null) return "";
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            char[] buf = new char[1024];
            int n;
            while ((n = r.read(buf)) > 0) {
                sb.append(buf, 0, n);
                if (sb.length() >= max) break;
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        } finally {
            if (r != null) {
                try {
                    r.close();
                } catch (Exception ignored) {
                    // 读错误体失败不影响主流程
                }
            }
        }
    }

    // ---- 文案转换 ----

    private static String roundReason(VisionJudge.Round r) {
        if (r.note != null && r.note.length() > 0) return r.note;
        return reasonText(r.reason, r.arg);
    }

    private static String resultReason(VisionJudge.Result r) {
        if (r.note != null && r.note.length() > 0) return r.note;
        return reasonText(r.reason, r.arg);
    }

    private static String reasonText(int reason, String arg) {
        switch (reason) {
            case VisionJudge.REASON_NO_BODY:
                return Strings.get(R.string.capabilityprobe_019);
            case VisionJudge.REASON_EMPTY:
                return Strings.get(R.string.capabilityprobe_020);
            case VisionJudge.REASON_NO_IMAGE:
                return Strings.get(R.string.capabilityprobe_021);
            case VisionJudge.REASON_NO_DIGIT:
                return Strings.get(R.string.capabilityprobe_022, arg);
            default:
                return "";
        }
    }

    // ---- 结果落库与徽标（多处共用，避免各页面各写一份判定） ----

    /**
     * 把报告里已得出的结论写回模型配置；未判定的项保持原值。
     *
     * <p>只有真的写入了结论才更新 {@code probedAt}——只测出「基础连通」不算
     * 能力结论，列表上仍应显示未测试。
     */
    static void applyTo(ModelInfo target, Report rep) {
        if (target == null || rep == null || !rep.ok()) return;
        Item basic = rep.items[ITEM_BASIC];
        if (basic.pass != null) target.basicOk = basic.pass.booleanValue();
        applyItem(target, rep.items[ITEM_TOOL]);
        applyItem(target, rep.items[ITEM_VISION]);
        applyItem(target, rep.items[ITEM_OFF]);
    }

    /** 单项重试后写回配置：只改这一项对应的能力字段；未通过也是结论。 */
    static void applyItem(ModelInfo target, Item item) {
        if (target == null || item == null || item.skipped || item.pass == null) return;
        if (item.index == ITEM_BASIC) {
            // 基础连通未通过也是结论，但不更新 probedAt（能力尚未得出结论）
            target.basicOk = item.pass.booleanValue();
            return;
        }
        boolean changed = false;
        if (item.index == ITEM_TOOL) {
            target.supportsTools = item.pass.booleanValue();
            changed = true;
        } else if (item.index == ITEM_VISION) {
            target.supportsVision = item.pass.booleanValue();
            changed = true;
        } else if (item.index == ITEM_OFF) {
            // 无思考模型（开启思考时也没有推理正文）：判通过只说明「它本来就不输出思考」，
            // 不能据此把「支持思考」打开，thinkingOffBlocked 也保留原值。
            if (!item.skipped && noThinkingNote(item.note)) {
                changed = false;
            } else {
                target.supportsThinking = true;
                target.thinkingOffBlocked = !item.pass.booleanValue();
                changed = true;
            }
        }
        if (changed) target.probedAt = System.currentTimeMillis();
    }

    /** 「关闭思考」项的说明是「模型没有思考内容」——无思考能力的模型，不改支持思考开关。 */
    static boolean noThinkingNote(String note) {
        if (note == null || note.length() == 0) return false;
        return note.equals(Strings.get(R.string.capabilityprobe_082))
                || note.equals(Strings.get(R.string.capabilityprobe_083));
    }

    /** 单项的 Token 消耗文案；端点没返回 usage 时为空串（界面就不显示这段）。 */
    static String tokenText(Item item) {
        if (item == null || item.totalTokens <= 0) return "";
        return Strings.get(R.string.capabilityprobe_051,
                item.promptTokens, item.completionTokens, item.totalTokens);
    }

    /**
     * 表格「用量」列：本次合计 token 数 + 该项测试耗时（如「128 tokens · 1.2 s」）。
     * 两者一起看才知道「快不快、贵不贵」；没拿到用量时给横线占位，保持列对齐。
     * 耗时同样取不到（0）就只显示 token，不拖一个空尾巴。
     */
    static String usageText(Item item) {
        if (item == null || item.totalTokens <= 0) return "—";
        if (item.ms <= 0) return String.valueOf(item.totalTokens);
        return Strings.get(R.string.capabilityprobe_085, item.totalTokens, durationText(item.ms));
    }

    /**
     * 汇总表「用量」列：整份报告（四个模型项相加）的 token 数 + 总耗时。
     * 与单项 {@link #usageText(Item)} 同一格式，列宽也对齐。
     */
    static String usageText(Report rep) {
        if (rep == null || rep.totalTokens() <= 0) return "—";
        long ms = rep.totalMs();
        if (ms <= 0) return String.valueOf(rep.totalTokens());
        return Strings.get(R.string.capabilityprobe_085, rep.totalTokens(), durationText(ms));
    }

    /** 测试耗时的短文案：不足 1 秒给毫秒，1 秒及以上给一位小数的秒。 */
    static String durationText(long ms) {
        if (ms < 1000) return ms + " ms";
        long tenths = (ms + 50) / 100;
        return (tenths / 10) + "." + (tenths % 10) + " s";
    }

    /** 合计消耗文案；没有用量时为空串。 */
    static String totalTokenText(int total, int prompt, int completion) {
        if (total <= 0) return "";
        return Strings.get(R.string.capabilityprobe_052, total, prompt, completion);
    }

    /** 单项结论短文：通过 / 未通过 / 未判定 / 已跳过。 */
    static String stateText(Item item) {
        if (item == null) return Strings.get(R.string.capabilityprobe_035);
        if (item.skipped) return Strings.get(R.string.capabilityprobe_036);
        if (item.pass == null) return Strings.get(R.string.capabilityprobe_035);
        return Strings.get(item.pass.booleanValue()
                ? R.string.capabilityprobe_033 : R.string.capabilityprobe_034);
    }

    /**
     * 四项都列出来的详细一行，如「基础连通 通过 · 工具调用 未通过 · 视觉能力 已跳过 · 关闭思考 未判定」。
     * 列表徽标只列通过的项（{@link #badgeText}）；结果弹窗要看得到每一项的结论，用这个。
     */
    static String detailText(Report rep) {
        if (rep == null) return "";
        if (!rep.ok()) return rep.error == null ? "" : rep.error;
        StringBuilder sb = new StringBuilder();
        sb.append(Strings.get(R.string.modelconfigactivity_181)).append(" ")
                .append(stateIcon(rep.items[ITEM_BASIC]));
        sb.append("  ").append(Strings.get(R.string.capabilityprobe_028)).append(" ")
                .append(stateIcon(rep.items[ITEM_TOOL]));
        sb.append("  ").append(Strings.get(R.string.capabilityprobe_029)).append(" ")
                .append(stateIcon(rep.items[ITEM_VISION]));
        sb.append("  ").append(Strings.get(R.string.capabilityprobe_030)).append(" ")
                .append(stateIcon(rep.items[ITEM_OFF]));
        return sb.toString();
    }

    /**
     * 结果图标：✓ 通过的项、✗ 未通过/未判定/跳过。
     * 汇总明细里用图标替代「通过/未通过」三四字，一行能放得下四个结论。
     * 说明：这里只是排版的符号，放在代码里属于协议/符号字面量例外，或者用字符串资源？
     * 按回归检查规则，非中文字面量允许（✓✗ 不是中文），所以可直接用。
     */
    static String stateIcon(Item item) {
        if (item == null) return "✗";
        if (item.skipped) return "—";
        if (item.pass == null) return "?";
        return item.pass.booleanValue() ? "✓" : "✗";
    }

    /** 一行结果文案：基础连通 通过/未通过 + 通过的工具调用、视觉、关闭思考。 */
    static String badgeText(Report rep) {
        if (rep == null || !rep.ok()) return Strings.get(R.string.modelconfigactivity_118);
        Item basic = rep.items[ITEM_BASIC];
        if (basic.pass == null) return Strings.get(R.string.modelconfigactivity_184);
        StringBuilder sb = new StringBuilder();
        sb.append(Strings.get(R.string.modelconfigactivity_181))
                .append(Strings.get(basic.pass.booleanValue()
                        ? R.string.modelconfigactivity_182 : R.string.modelconfigactivity_183));
        if (Boolean.TRUE.equals(rep.items[ITEM_TOOL].pass)) {
            sb.append(" · ").append(Strings.get(R.string.capabilityprobe_028));
        }
        if (Boolean.TRUE.equals(rep.items[ITEM_VISION].pass)) {
            sb.append(" · ").append(Strings.get(R.string.capabilityprobe_029));
        }
        if (Boolean.TRUE.equals(rep.items[ITEM_OFF].pass)) {
            sb.append(" · ").append(Strings.get(R.string.capabilityprobe_030));
        }
        return sb.toString();
    }
}
