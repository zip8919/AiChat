package xyz.zip8919.app.aichat;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * OpenAI 风格 tool_calls 的解析与序列化。
 *
 * <p>流式响应里的 tool_calls 是按 index 增量下发的：第一个分片带 id 与 name，
 * 后续分片只带 arguments 的片段。这里统一成「按 index 累积成一个对象」的模型，
 * 调用方拿到的都是完整结构。
 *
 * <p>协议上有一条硬要求：assistant(tool_calls) 里的每一个 id 都必须有对应的
 * tool 消息，否则多数端点直接返回 400。{@link #appendResult} 与
 * {@link #limitNotice} 就是为这条规则服务的。
 */
final class ToolCalls {

    private ToolCalls() {
    }

    /** 非流式响应里的 tool_calls 是完整的，转成内部结构（name/arguments 扁平化）。 */
    static void normalize(JSONArray raw, JSONArray out) throws Exception {
        if (raw == null) return;
        for (int i = 0; i < raw.length(); i++) {
            JSONObject item = raw.optJSONObject(i);
            if (item == null) continue;
            JSONObject tc = new JSONObject();
            tc.put("id", item.optString("id", ""));
            JSONObject fn = item.optJSONObject("function");
            tc.put("name", fn == null ? "" : fn.optString("name", ""));
            tc.put("arguments", fn == null ? "{}" : fn.optString("arguments", "{}"));
            out.put(tc);
        }
    }

    /** 把流式分片里的 tool_calls 增量合并到 acc（按 index 对齐，arguments 直接拼接）。 */
    static void accumulate(JSONArray acc, JSONArray deltas) throws Exception {
        if (deltas == null) return;
        for (int i = 0; i < deltas.length(); i++) {
            JSONObject d = deltas.optJSONObject(i);
            if (d == null) continue;
            int index = d.optInt("index", i);
            while (acc.length() <= index) {
                JSONObject empty = new JSONObject();
                empty.put("id", "");
                empty.put("name", "");
                empty.put("arguments", "");
                acc.put(empty);
            }
            JSONObject tc = acc.getJSONObject(index);
            if (d.has("id") && !d.isNull("id")) {
                String id = d.optString("id", "");
                if (id.length() > 0) tc.put("id", id);
            }
            JSONObject fn = d.optJSONObject("function");
            if (fn == null) continue;
            if (fn.has("name") && !fn.isNull("name")) {
                String name = fn.optString("name", "");
                if (name.length() > 0) {
                    String old = tc.optString("name", "");
                    // name 在协议里是完整下发的（只有 arguments 分片）。少数兼容端点
                    // 每片都重复同一个 name，旧实现无条件 old + name 会拼成
                    // "web_searchweb_search"，工具直接找不到、整轮白跑。
                    if (old.length() == 0 || name.startsWith(old)) {
                        tc.put("name", name);
                    }
                }
            }
            if (fn.has("arguments") && !fn.isNull("arguments")) {
                tc.put("arguments", tc.optString("arguments", "") + fn.optString("arguments", ""));
            }
        }
    }

    /** 至少有一个带 name 的调用才值得执行；只有空壳的分片应当忽略。 */
    static boolean hasUsable(JSONArray calls) {
        if (calls == null) return false;
        for (int i = 0; i < calls.length(); i++) {
            JSONObject tc = calls.optJSONObject(i);
            if (tc != null && tc.optString("name", "").length() > 0) return true;
        }
        return false;
    }

    /**
     * 追加一轮 assistant(tool_calls)。{@code mirror} 非空时同时写一份到工具历史，
     * 供后续轮次回放以及「从出错处重试」使用。
     */
    static void appendAssistant(JSONArray conversation, JSONArray mirror, String content,
            JSONArray calls, String reasoning) throws Exception {
        JSONArray payload = new JSONArray();
        for (int i = 0; i < calls.length(); i++) {
            JSONObject tc = calls.getJSONObject(i);
            String name = tc.optString("name", "");
            if (name.length() == 0) continue;
            String id = tc.optString("id", "");
            if (id.length() == 0) {
                id = "call_" + i + "_" + System.currentTimeMillis();
                tc.put("id", id);
            }
            String argText = tc.optString("arguments", "");
            if (argText.trim().length() == 0) argText = "{}";

            JSONObject out = new JSONObject();
            out.put("id", id);
            out.put("type", "function");
            JSONObject fn = new JSONObject();
            fn.put("name", name);
            fn.put("arguments", argText);
            out.put("function", fn);
            payload.put(out);
        }
        if (payload.length() == 0) return;

        JSONObject assistant = new JSONObject();
        assistant.put("role", "assistant");
        assistant.put("content", content == null || content.length() == 0 ? JSONObject.NULL : content);
        // DeepSeek thinking 模式的硬要求：带 tool_calls 的 assistant 消息必须把
        // 该轮的 reasoning_content 原样传回，否则下一轮直接 400
        // （The `reasoning_content` in the thinking mode must be passed back to the API）。
        // 只在非空时写：普通模型不接受这个字段，传空串也会被某些端点判为非法。
        if (reasoning != null && reasoning.length() > 0) {
            assistant.put("reasoning_content", reasoning);
        }
        assistant.put("tool_calls", payload);
        conversation.put(assistant);
        if (mirror != null) mirror.put(assistant);
    }

    /** 追加一条 tool 结果。id 为空也要写，保证 assistant/tool 数量对齐。 */
    static void appendResult(JSONArray conversation, JSONArray mirror, String id, String content)
            throws Exception {
        JSONObject tm = new JSONObject();
        tm.put("role", "tool");
        tm.put("tool_call_id", id == null ? "" : id);
        tm.put("content", content == null ? "" : content);
        conversation.put(tm);
        if (mirror != null) mirror.put(tm);
    }

    /** 单轮调用超限时，给未执行的调用补的 tool 结果。 */
    static String limitNotice(int maxPerRound) {
        try {
            JSONObject json = new JSONObject();
            json.put("error", Strings.get(R.string.toolcalls_001) + maxPerRound + Strings.get(R.string.toolcalls_002));
            json.put("limit_notice", Strings.get(R.string.toolcalls_003));
            return json.toString();
        } catch (Exception e) {
            return Strings.get(R.string.toolcalls_004);
        }
    }

    /**
     * 用户中止本轮时，给未执行的调用补的 tool 结果。
     *
     * <p>必须有：assistant 消息里的 tool_calls 已经发出去了，少一条 tool 回复，
     * 下一次请求就是 400（insufficient tool messages following tool_calls message）。
     */
    static String abortNotice() {
        try {
            JSONObject json = new JSONObject();
            json.put("error", Strings.get(R.string.toolcalls_005));
            return json.toString();
        } catch (Exception e) {
            return Strings.get(R.string.toolcalls_006);
        }
    }

    /**
     * 超限未执行时追加到 trace 的卡片。只写 conversation 不写 trace 的话，
     * 界面上完全看不出「还有个调用没跑」，用户会以为模型自己漏了一步。
     */
    static String limitTraceBlock(int maxPerRound) {
        try {
            JSONObject display = new JSONObject();
            display.put("tool", "limit");
            display.put("error", Strings.get(R.string.toolcalls_007) + maxPerRound + Strings.get(R.string.toolcalls_008));
            return WebSearchTool.TRACE_START + display.toString() + WebSearchTool.TRACE_END;
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * 工具执行期间的「正在调用」占位卡片：与结果卡片同款外观，先挂进气泡，
     * 执行完由 trace 里的结果卡片接替。
     *
     * <p>以前这一段时间只有一行纯文本状态，结果卡片要等执行完才出现，
     * 用户看到的调用过程是一片空白。
     */
    static String liveCard(String name, JSONObject args) {
        try {
            return "<div class=\"tool-card tool-live-card\"><div class=\"tool-card-head\">"
                    + Html.esc(statusText(name, args))
                    + "</div></div>";
        } catch (Exception e) {
            return "";
        }
    }

    /** 工具执行期间显示在气泡里的状态文案。 */
    static String statusText(String name, JSONObject args) {
        if (WebSearchTool.TOOL_TIME.equals(name)) {
            return Strings.get(R.string.toolcalls_009);
        }
        if (WebSearchTool.TOOL_SEARCH.equals(name)) {
            String query = args == null ? "" : args.optString("query", "");
            return query.length() > 0 ? Strings.get(R.string.toolcalls_010) + TextKit.shorten(query, 60) : Strings.get(R.string.toolcalls_011);
        }
        if (WebSearchTool.TOOL_FETCH.equals(name)) {
            String url = args == null ? "" : args.optString("url", "");
            return url.length() > 0 ? Strings.get(R.string.toolcalls_012) + TextKit.shorten(url, 60) : Strings.get(R.string.toolcalls_013);
        }
        if (HttpRequestTool.TOOL_HTTP.equals(name)) {
            String url = args == null ? "" : args.optString("url", "");
            String method = args == null ? "GET" : args.optString("method", "GET");
            return url.length() > 0
                    ? Strings.get(R.string.toolcalls_014) + method.toUpperCase(java.util.Locale.US) + " " + TextKit.shorten(url, 60)
                    : Strings.get(R.string.toolcalls_015);
        }
        return Strings.get(R.string.toolcalls_016) + TextKit.shorten(name, 40);
    }
}
