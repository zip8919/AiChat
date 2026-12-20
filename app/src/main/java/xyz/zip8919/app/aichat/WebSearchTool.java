package xyz.zip8919.app.aichat;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.Locale;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * DeepSeek Search / Fetch tooling exposed to the chat model through the
 * standard OpenAI tool_calls interface.
 *
 * Search and Fetch are billed per successful request by DeepSeek, so the
 * caller controls the master switch in Settings.
 */
public class WebSearchTool {
    private static final String TAG = "WebSearchTool";

    public static final String TOOL_SEARCH = "web_search";
    public static final String TOOL_FETCH = "web_fetch";
    /** 图片搜索：只走 Tavily；返回图片直链，视觉模型可直接看到图像内容。 */
    public static final String TOOL_IMAGE = "image_search";
    /** 本地工具：读取设备当前日期时间，不走网络、不需要任何 Key。 */
    public static final String TOOL_TIME = "get_current_time";

    private static final String SEARCH_PATH = "/v1/tools/search";
    private static final String FETCH_PATH = "/v1/tools/fetch";
    private static final int DEFAULT_COUNT = 5;
    // 搜索条数与摘要长度上限已搬进设置（见 Limits.searchMaxCount /
    // searchSummaryChars / searchTotalSummaryChars），默认值仍是 10 / 1200 / 6000
    /**
     * 仅作为网络读取的 OOM / 内存保护上限（1MB），不是业务截断：
     * web_fetch 的正文仍完整传给模型、完整保存、完整展示。
     */
    private static final int MAX_RESPONSE_CHARS = 1024 * 1024;
    private static final int SEARCH_TIMEOUT_MS = 25000;
    private static final int FETCH_TIMEOUT_MS = 35000;

    /** Marker pair wrapping one tool call + result inside a message body. */
    public static final String TRACE_START = "[tool]";
    public static final String TRACE_END = "[/tool]";

    /** Lets the UI interrupt a search/fetch request through the same connection slot. */
    public interface RequestGuard {
        boolean shouldAbort();
        void onConnection(HttpURLConnection conn);
    }

    private static class PostResult {
        int code;
        String body;
        String error;
    }

    public static JSONArray buildToolDefinitions(boolean includeWebTools, boolean includeHttpTool)
            throws Exception {
        JSONArray tools = new JSONArray();

        if (includeWebTools) {
            JSONObject search = new JSONObject();
            search.put("type", "function");
            JSONObject searchFn = new JSONObject();
            searchFn.put("name", TOOL_SEARCH);
            searchFn.put("description",
                    "联网搜索互联网。用于查询实时信息、新闻、价格、天气、版本、人物事件等你无法确定或可能过时的内容。"
                            + "遇到这类问题时先调用本工具检索，再基于结果回答，并在回答中引用来源链接。"
                            + "不要编造工具结果；搜索失败时如实说明。简单常识或纯推理问题可以直接回答。");
            JSONObject searchParams = new JSONObject();
            searchParams.put("type", "object");
            JSONObject searchProps = new JSONObject();
            JSONObject query = new JSONObject();
            query.put("type", "string");
            query.put("description", "搜索关键词，1-128 个字符");
            searchProps.put("query", query);
            JSONObject count = new JSONObject();
            count.put("type", "integer");
            count.put("description", "返回结果条数，1-" + Limits.searchMaxCount + "，默认 5");
            count.put("minimum", 1);
            count.put("maximum", Limits.searchMaxCount);
            searchProps.put("count", count);
            searchParams.put("properties", searchProps);
            searchParams.put("required", new JSONArray().put("query"));
            searchFn.put("parameters", searchParams);
            search.put("function", searchFn);
            tools.put(search);

            JSONObject fetch = new JSONObject();
            fetch.put("type", "function");
            JSONObject fetchFn = new JSONObject();
            fetchFn.put("name", TOOL_FETCH);
            fetchFn.put("description",
                    "抓取指定网页的正文并以 Markdown 返回。适合在搜索结果中继续阅读某篇网页的详细内容。");
            JSONObject fetchParams = new JSONObject();
            fetchParams.put("type", "object");
            JSONObject fetchProps = new JSONObject();
            JSONObject url = new JSONObject();
            url.put("type", "string");
            url.put("description", "要抓取的 http/https 网页地址");
            fetchProps.put("url", url);
            fetchParams.put("properties", fetchProps);
            fetchParams.put("required", new JSONArray().put("url"));
            fetchFn.put("parameters", fetchParams);
            fetch.put("function", fetchFn);
            tools.put(fetch);

            JSONObject image = new JSONObject();
            image.put("type", "function");
            JSONObject imageFn = new JSONObject();
            imageFn.put("name", TOOL_IMAGE);
            imageFn.put("description",
                    "联网搜索图片，返回图片直链与描述。适合需要展示人物、地点、物体、产品外观、"
                            + "图表、海报等视觉内容的场景。当前模型若支持图片输入，图片会直接随结果提供，"
                            + "你可以看到图像内容并据此回答；不支持时只能拿到链接与描述，"
                            + "请在回答里说明无法直接查看图片，不要臆测画面细节。"
                            // 编号要写进工具定义：模型回答里点名「第几张」时得有个唯一的号可用
                            + "每张图带 ref 编号（P1、P2…），引用图片时写编号。");
            JSONObject imageParams = new JSONObject();
            imageParams.put("type", "object");
            JSONObject imageProps = new JSONObject();
            JSONObject imageQuery = new JSONObject();
            imageQuery.put("type", "string");
            imageQuery.put("description", "图片搜索关键词，1-128 个字符");
            imageProps.put("query", imageQuery);
            JSONObject imageCount = new JSONObject();
            imageCount.put("type", "integer");
            imageCount.put("description", "返回图片数量，1-8，默认 6");
            imageCount.put("minimum", 1);
            imageCount.put("maximum", 8);
            imageProps.put("count", imageCount);
            imageParams.put("properties", imageProps);
            imageParams.put("required", new JSONArray().put("query"));
            imageFn.put("parameters", imageParams);
            image.put("function", imageFn);
            tools.put(image);
        }

        // 时间工具不依赖网络、不依赖任何 Key，因此无论联网开关是否开启都提供
        JSONObject time = new JSONObject();
        time.put("type", "function");
        JSONObject timeFn = new JSONObject();
        timeFn.put("name", TOOL_TIME);
        timeFn.put("description",
                "获取设备当前的日期、时间、星期与时区。涉及今天、现在、此刻、几号、星期几、今年等时间敏感问题时"
                        + "必须先调用，不要凭训练数据猜测当前日期。");
        JSONObject timeParams = new JSONObject();
        timeParams.put("type", "object");
        timeParams.put("properties", new JSONObject());
        timeFn.put("parameters", timeParams);
        time.put("function", timeFn);
        tools.put(time);

        // 通用 HTTP 工具：默认关闭，只有用户在设置里显式打开才出现在 tools 数组里。
        // 没打开时模型根本看不到它，也就不可能调用。
        if (includeHttpTool) {
            tools.put(HttpRequestTool.definition());
        }

        return tools;
    }

    /**
     * 工具能力描述已经全部写进 {@code tools[].function.description}——那是协议自带字段，
     * 每轮本来就要发。以前这里再拼一段中文把同样的信息说一遍，等于每轮白烧约 200 token。
     *
     * <p>保留方法签名，是为了让 {@code MainActivity} 与「端点不支持 tools 时回退」的
     * 路径不用改：回退时这两个函数本来就该返回空。
     */
    public static String buildSystemPrompt(boolean includeWebTools) {
        return "";
    }

    public static String appendToSystemPrompt(String base, boolean includeWebTools) {
        return base == null ? "" : base;
    }

    /**
     * 本地时间工具：返回设备当前日期时间（含星期、时区、ISO 8601 与时间戳）。
     * 不访问网络，因此与联网开关、API Key 都无关。
     */
    public static String currentTimeResult() {
        try {
            java.util.Calendar cal = java.util.Calendar.getInstance();
            java.util.TimeZone tz = cal.getTimeZone();
            int rawOffset = tz.getOffset(cal.getTimeInMillis());
            String sign = rawOffset >= 0 ? "+" : "-";
            int absMin = Math.abs(rawOffset) / 60000;
            String offset = String.format(java.util.Locale.US, "%s%02d:%02d",
                    sign, absMin / 60, absMin % 60);

            java.text.SimpleDateFormat dateFmt =
                    new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US);
            java.text.SimpleDateFormat timeFmt =
                    new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US);
            java.text.SimpleDateFormat isoFmt =
                    new java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US);
            dateFmt.setTimeZone(tz);
            timeFmt.setTimeZone(tz);
            isoFmt.setTimeZone(tz);

            String[] weekdays = {"星期日", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六"};
            String weekday = weekdays[cal.get(java.util.Calendar.DAY_OF_WEEK) - 1];

            String date = dateFmt.format(cal.getTime());
            String time = timeFmt.format(cal.getTime());
            String iso = isoFmt.format(cal.getTime()) + offset;

            JSONObject result = new JSONObject();
            result.put("date", date);
            result.put("time", time);
            result.put("datetime", date + " " + time);
            result.put("weekday", weekday);
            result.put("iso8601", iso);
            result.put("timezone", tz.getID());
            result.put("utc_offset", offset);
            result.put("timestamp", cal.getTimeInMillis() / 1000);

            LogUtil.i(TAG, "currentTime <- %s %s (%s)", date + " " + time, weekday, tz.getID());
            return result.toString();
        } catch (Exception e) {
            LogUtil.e(TAG, "currentTime failed: " + e.getMessage(), e);
            return error("获取当前时间失败: " + messageOf(e));
        }
    }

    /**
     * Search always goes through DeepSeek's Search API. Prefer the current
     * provider when it is DeepSeek with a key, otherwise use the built-in
     * DeepSeek provider.
     */
    public static ProviderInfo resolveProvider(ConfigManager configManager, ProviderInfo current) {
        if (isDeepSeek(current) && hasApiKey(current)) return current;
        if (configManager != null) {
            List<ProviderInfo> providers = configManager.getProviders();
            for (int i = 0; i < providers.size(); i++) {
                ProviderInfo p = providers.get(i);
                if (isDeepSeek(p) && hasApiKey(p)) return p;
            }
        }
        return null;
    }

    public static boolean hasApiKey(ProviderInfo provider) {
        return provider != null && provider.apiKey != null && provider.apiKey.trim().length() > 0;
    }

    private static boolean isDeepSeek(ProviderInfo provider) {
        if (provider == null || provider.apiUrl == null) return false;
        return provider.apiUrl.toLowerCase(Locale.US).contains("deepseek.com");
    }

    /**
     * 统一的工具执行入口。{@code useTavily} 为 true 时走 Tavily 网关，
     * 否则走原来的 DeepSeek Search / Fetch。两条路都输出相同结构，上层无感知。
     * {@code tavilyKey} 由调用方从设置中读取并传入——密钥不写入源码，也不打进安装包。
     */
    public static String executeTool(ProviderInfo provider, String toolName, JSONObject args,
            String originalQuestion, RequestGuard guard, boolean useTavily, String tavilyKey) {
        return executeTool(provider, toolName, args, originalQuestion, guard, useTavily,
                tavilyKey, true);
    }

    /**
     * 带「联网开关」的执行入口。
     *
     * <p>{@code webEnabled=false} 时搜索类工具一律回「联网搜索已关闭」，且<b>在检查
     * 密钥之前</b>判断：以前关掉联网后模型若仍发起搜索（历史里带过工具调用、
     * 或端点在无工具时自己拼了一个），会走到密钥检查，报出「未配置 Key」——
     * 用户明明是按需关掉了搜索，却被告知要去填密钥，指向完全错误。
     */
    public static String executeTool(ProviderInfo provider, String toolName, JSONObject args,
            String originalQuestion, RequestGuard guard, boolean useTavily, String tavilyKey,
            boolean webEnabled) {
        try {
            // 本地工具优先处理：不需要 provider / Key，也不受搜索开关影响
            if (TOOL_TIME.equals(toolName)) {
                return currentTimeResult();
            }
            if (TOOL_SEARCH.equals(toolName)) {
                if (!webEnabled) return error(webOffResult());
                String query = args == null ? "" : args.optString("query", "").trim();
                if (query.length() == 0) return error("搜索词不能为空");
                if (query.length() > 128) query = query.substring(0, 128);
                int count = args == null ? DEFAULT_COUNT : args.optInt("count", DEFAULT_COUNT);
                if (count < 1) count = 1;
                if (count > Limits.searchMaxCount) count = Limits.searchMaxCount;
                if (useTavily) {
                    if (!TavilyTool.hasApiKey(tavilyKey)) {
                        return error("未配置 Tavily API Key，请到设置页填写后重试。");
                    }
                    return TavilyTool.search(query, count, tavilyKey, guard);
                }
                if (!hasApiKey(provider)) {
                    return error("未配置 DeepSeek API Key，无法使用联网搜索。");
                }
                String ori = originalQuestion == null ? "" : originalQuestion.trim();
                if (ori.length() > 128) ori = ori.substring(0, 128);
                return search(provider, query, count, ori, guard);
            }
            if (TOOL_IMAGE.equals(toolName)) {
                if (!webEnabled) return error(webOffResult());
                String query = args == null ? "" : args.optString("query", "").trim();
                if (query.length() == 0) return error("图片搜索词不能为空");
                if (query.length() > 128) query = query.substring(0, 128);
                int count = args == null ? 6 : args.optInt("count", 6);
                if (count < 1) count = 1;
                if (count > 8) count = 8;
                // DeepSeek 的 /v1/tools/search 没有图片能力，不要给模型一个
                // 「永远失败的搜索」，直接在结果里说清该去哪开
                if (!useTavily) {
                    return error("图片搜索需要 Tavily 后端，请到设置页把搜索后端切到 Tavily。");
                }
                if (!TavilyTool.hasApiKey(tavilyKey)) {
                    return error("未配置 Tavily API Key，无法搜索图片。");
                }
                return TavilyTool.imageSearch(query, count, tavilyKey, guard);
            }
            if (TOOL_FETCH.equals(toolName)) {
                if (!webEnabled) return error(webOffResult());
                String url = args == null ? "" : args.optString("url", "").trim();
                if (!isValidHttpUrl(url)) return error("抓取地址必须是合法的 http/https URL");
                if (useTavily) {
                    if (!TavilyTool.hasApiKey(tavilyKey)) {
                        return error("未配置 Tavily API Key，请到设置页填写后重试。");
                    }
                    return TavilyTool.extract(url, tavilyKey, guard);
                }
                if (!hasApiKey(provider)) {
                    return error("未配置 DeepSeek API Key，无法使用联网搜索。");
                }
                return fetch(provider, url, guard);
            }
            return error("未知工具: " + toolName);
        } catch (Exception e) {
            LogUtil.e(TAG, "executeTool failed: " + e.getMessage(), e);
            return error("联网工具执行失败: " + messageOf(e));
        }
    }

    /**
     * 联网关闭时的工具结果：告诉模型「不是坏了，是用户关掉了」，并给出下一步。
     *
     * <p>这是发给模型看的文本，属于工具返回内容的既有例外（不进资源文件的只有
     * 结果本身；用户可见的那一句在 {@code chatstreamrunner_018} 里）。
     */
    static String webOffResult() {
        return Strings.get(R.string.chatstreamrunner_017);
    }

    private static String search(ProviderInfo provider, String query, int count,
            String originalQuestion, RequestGuard guard) throws Exception {
        JSONObject body = new JSONObject();
        body.put("query", query);
        body.put("count", count);
        body.put("need_content", false);
        if (originalQuestion.length() > 0) body.put("ori_question", originalQuestion);

        LogUtil.i(TAG, "search -> query=%s count=%d", LogUtil.preview(query, 120), count);
        PostResult post = postJson(provider, SEARCH_PATH, body, SEARCH_TIMEOUT_MS, guard);
        if (post.code != 200) {
            LogUtil.w(TAG, "search failed: code=%d error=%s", post.code, post.error);
            return error("联网搜索失败: " + post.error);
        }

        JSONObject json = new JSONObject(post.body);
        JSONArray results = json.optJSONArray("results");
        JSONArray out = new JSONArray();
        int rawTotal = 0;
        int keptTotal = 0;
        // 单次搜索的摘要总预算：几条结果叠加后仍可能撑爆上下文，
        // 所以在「单条上限」之外再加一层总量控制，超出的条目只保留标题与链接。
        int budget = Limits.searchTotalSummaryChars;
        if (results != null) {
            for (int i = 0; i < results.length(); i++) {
                JSONObject item = results.optJSONObject(i);
                if (item == null) continue;
                JSONObject row = new JSONObject();
                row.put("title", item.optString("title", ""));
                row.put("url", item.optString("url", ""));
                String summary = item.optString("summary", "");
                if (summary.length() == 0) summary = item.optString("snippet", "");
                rawTotal += summary.length();
                int allow = Math.min(Limits.searchSummaryChars, budget);
                if (allow <= 0) {
                    summary = "";
                } else if (summary.length() > allow) {
                    summary = summary.substring(0, allow) + "…";
                }
                budget -= summary.length();
                keptTotal += summary.length();
                row.put("summary", summary);
                if (item.has("date") && !item.isNull("date")) {
                    row.put("date", item.optString("date", ""));
                }
                if (item.has("site_name") && !item.isNull("site_name")) {
                    row.put("site", item.optString("site_name", ""));
                }
                out.put(row);
            }
        }

        JSONObject result = new JSONObject();
        result.put("query", query);
        result.put("results", out);
        LogUtil.i(TAG, "search <- %d results, summary %d -> %d chars (per=%d, total=%d)",
                out.length(), rawTotal, keptTotal, Limits.searchSummaryChars, Limits.searchTotalSummaryChars);
        return result.toString();
    }

    private static String fetch(ProviderInfo provider, String url, RequestGuard guard) throws Exception {
        JSONObject body = new JSONObject();
        body.put("url", url);

        LogUtil.i(TAG, "fetch -> url=%s", LogUtil.preview(url, 200));
        PostResult post = postJson(provider, FETCH_PATH, body, FETCH_TIMEOUT_MS, guard);
        if (post.code != 200) {
            LogUtil.w(TAG, "fetch failed: code=%d error=%s", post.code, post.error);
            return error("网页抓取失败: " + post.error);
        }

        JSONObject json = new JSONObject(post.body);
        String content = json.optString("content", "");

        JSONObject result = new JSONObject();
        result.put("url", url);
        result.put("title", json.optString("title", ""));
        result.put("content", content);
        LogUtil.i(TAG, "fetch <- contentLen=%d", content.length());
        return result.toString();
    }

    public static void extractSources(String toolResult, List<String[]> out) {
        if (toolResult == null || out == null) return;
        try {
            JSONObject json = new JSONObject(toolResult);
            JSONArray results = json.optJSONArray("results");
            if (results != null) {
                for (int i = 0; i < results.length(); i++) {
                    JSONObject item = results.optJSONObject(i);
                    if (item == null) continue;
                    String url = item.optString("url", "");
                    if (url.length() == 0) continue;
                    out.add(new String[]{item.optString("title", ""), url});
                }
                return;
            }
            String url = json.optString("url", "");
            if (url.length() > 0) {
                out.add(new String[]{json.optString("title", ""), url});
            }
        } catch (Exception e) {
            LogUtil.w(TAG, "extractSources failed: " + e.getMessage());
        }
    }

    /**
     * Build a display block persisted with the assistant message so the user can
     * review what the model searched/fetched. Format: {@code [tool]{json}[/tool]}.
     * The JSON is parsed by MessageHtmlRenderer and rendered as a card; the whole
     * block is stripped from outbound history in ApiClient.removeThinkingContent.
     */
    public static String buildTraceBlock(String toolName, JSONObject args, String toolResult) {
        try {
            // 时间工具没有检索结果，单独走一条展示分支，否则会渲染成「搜索（0 条）」
            if (TOOL_TIME.equals(toolName)) {
                JSONObject display = new JSONObject();
                display.put("tool", TOOL_TIME);
                JSONObject t = toolResult == null || toolResult.trim().length() == 0
                        ? null : new JSONObject(toolResult);
                if (t != null && t.has("error") && !t.isNull("error")) {
                    display.put("error", sanitizeMarker(t.optString("error", ""), 400));
                } else if (t != null) {
                    display.put("datetime", sanitizeMarker(t.optString("datetime", ""), 60));
                    display.put("weekday", sanitizeMarker(t.optString("weekday", ""), 20));
                    display.put("timezone", sanitizeMarker(t.optString("timezone", ""), 60));
                }
                return TRACE_START + display.toString() + TRACE_END;
            }
            JSONObject display = new JSONObject();
            display.put("tool", toolName == null ? "" : toolName);
            if (args != null) {
                String q = args.optString("query", "");
                String u = args.optString("url", "");
                if (q.length() > 0) display.put("query", sanitizeMarker(q, 200));
                if (u.length() > 0) display.put("url", sanitizeMarker(u, 500));
                if (args.has("count")) display.put("count", args.optInt("count", 0));
            }

            JSONObject result = null;
            String rawResult = "";
            if (toolResult != null && toolResult.trim().length() > 0) {
                try {
                    result = new JSONObject(toolResult.trim());
                } catch (Exception ignored) {
                    // HTML / 纯文本输出不是 JSON：整段当结果正文展示，别让卡片直接消失
                    rawResult = toolResult.trim();
                }
            }
            if (result != null && result.has("error") && !result.isNull("error")) {
                display.put("error", sanitizeMarker(result.optString("error", ""), 400));
            } else if (TOOL_FETCH.equals(toolName)) {
                if (result != null) {
                    display.put("url", sanitizeMarker(result.optString("url", ""), 500));
                    display.put("title", sanitizeMarker(result.optString("title", ""), 200));
                    // 正文完整进卡片：不再截断、不再标记 truncated
                    display.put("content", sanitizeMarker(result.optString("content", "")));
                }
            } else if (TOOL_IMAGE.equals(toolName)) {
                if (result != null) {
                    if (result.has("query")) {
                        display.put("query", sanitizeMarker(result.optString("query", ""), 200));
                    }
                    JSONArray imgs = result.optJSONArray("images");
                    JSONArray rows = new JSONArray();
                    if (imgs != null) {
                        for (int i = 0; i < imgs.length(); i++) {
                            JSONObject item = imgs.optJSONObject(i);
                            if (item == null) continue;
                            JSONObject row = new JSONObject();
                            // 图片地址必须原样保留，任何加工都会让卡片加载不到图
                            row.put("image_url", item.optString("image_url", ""));
                            // 序号进卡片：模型说的 P2 与用户看到的第 2 张是同一张
                            row.put("ref", ImageNumerals.ref(i + 1));
                            String t = item.optString("title", "");
                            if (t.length() > 0) row.put("title", sanitizeMarker(t, 120));
                            rows.put(row);
                        }
                    }
                    display.put("images", rows);
                    display.put("count", rows.length());
                    String note = result.optString("note", "");
                    if (note.length() > 0) display.put("note", sanitizeMarker(note, 200));
                }
            } else {
                if (result != null) {
                    if (result.has("query")) {
                        display.put("query", sanitizeMarker(result.optString("query", ""), 200));
                    }
                    JSONArray results = result.optJSONArray("results");
                    JSONArray rows = new JSONArray();
                    if (results != null) {
                        for (int i = 0; i < results.length(); i++) {
                            JSONObject item = results.optJSONObject(i);
                            if (item == null) continue;
                            JSONObject row = new JSONObject();
                            row.put("title", sanitizeMarker(item.optString("title", ""), 200));
                            row.put("url", item.optString("url", ""));
                            String site = item.optString("site", "");
                            String date = item.optString("date", "");
                            if (site.length() > 0) row.put("site", sanitizeMarker(site, 80));
                            if (date.length() > 0) row.put("date", sanitizeMarker(date, 40));
                            // 摘要完整进卡片：不再做 400 字展示截断
                            row.put("summary", sanitizeMarker(item.optString("summary", "")));
                            rows.put(row);
                        }
                    }
                    display.put("results", rows);
                    if (rows.length() == 0) {
                        // HTML 执行 / HTTP 请求这类工具没有检索结果，把原始输出带进卡片，
                        // 否则渲染层会退化成「搜索（0 条）」。
                        String fallback = result.optString("content", "");
                        if (fallback.length() == 0) fallback = result.optString("text", "");
                        if (fallback.length() == 0) fallback = result.optString("output", "");
                        if (fallback.length() == 0) fallback = result.optString("html", "");
                        if (fallback.length() == 0) fallback = result.toString();
                        // 调用结果是 JSON 时缩进美化（.tool-fetch-content 是 pre-wrap，
                        // 换行能保留）。被截断的响应体或超长展示截断都会让 JSON 不完整：
                        // prettyJson 返回 null 就退回原文并标注「可能不完整」，既不
                        // 假装是完整结果，也不因解析失败让整张卡片消失。
                        String pretty = HttpRequestTool.prettyJson(fallback);
                        if (pretty != null) fallback = pretty;
                        // 只有 http 工具同步放宽展示上限，其他工具维持原来的 4000，
                        // 避免这次改动扩散到无关工具的结果展示。
                        int max = HttpRequestTool.TOOL_HTTP.equals(toolName) ? 32000 : 4000;
                        boolean cut = fallback.length() > max;
                        if (cut) fallback = fallback.substring(0, max);
                        StringBuilder note = new StringBuilder();
                        if (result.optBoolean("truncated", false)) {
                            note.append("\n（HTTP 响应已按 32 KB 截断，body 可能不是完整 JSON）");
                        }
                        if (cut) {
                            note.append("\n（结果过长，展示已截断，JSON 可能不完整）");
                        }
                        display.put("content", sanitizeMarker(fallback + note.toString()));
                    }
                }
            }
            if (result == null && rawResult.length() > 0) {
                display.put("content", sanitizeMarker(rawResult, 4000));
            }

            return TRACE_START + display.toString() + TRACE_END;
        } catch (Exception e) {
            LogUtil.w(TAG, "buildTraceBlock failed: " + e.getMessage());
            return "";
        }
    }

    /** Drop the trace markers from free text so a payload can never close its own block. */
    private static String sanitizeMarker(String text, int max) {
        if (text == null) return "";
        String cleaned = text.replace(TRACE_START, " ").replace(TRACE_END, " ");
        return truncate(cleaned, max);
    }

    /** 同上，但不做长度裁剪（摘要/正文按原样保留）。 */
    private static String sanitizeMarker(String text) {
        if (text == null) return "";
        return text.replace(TRACE_START, " ").replace(TRACE_END, " ");
    }

    private static PostResult postJson(ProviderInfo provider, String path, JSONObject body,
            int readTimeout, RequestGuard guard) {
        PostResult result = new PostResult();
        String urlStr = buildUrl(provider.apiUrl, path);

        for (int attempt = 0; attempt < 2; attempt++) {
            if (guard != null && guard.shouldAbort()) {
                result.code = -1;
                result.error = "已打断";
                return result;
            }

            HttpURLConnection conn = null;
            final DebugNet.Track cap = DebugNet.track("POST", urlStr);
            try {
                URL url = new URL(urlStr);
                conn = (HttpURLConnection) url.openConnection();
                conn.setRequestMethod("POST");
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Authorization", "Bearer " + provider.apiKey);
                conn.setDoOutput(true);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(readTimeout);
                if (conn instanceof HttpsURLConnection) {
                    TlsCompat.apply((HttpsURLConnection) conn);
                }
                if (guard != null) guard.onConnection(conn);
                if (guard != null && guard.shouldAbort()) {
                    result.code = -1;
                    result.error = "已打断";
                    return result;
                }

                String payload = body.toString();
                LogUtil.v(TAG, "postJson %s body: %s", path, LogUtil.preview(payload, 600));
                final String reqHdrs = DebugNet.snapshotHeaders(conn);
                final DebugNet.Recorder rec = DebugNet.startTrack(cap, reqHdrs);
                if (rec != null) rec.request(null, payload);
                OutputStream os = conn.getOutputStream();
                try {
                    os.write(payload.getBytes("UTF-8"));
                } finally {
                    os.close();
                }

                int code = conn.getResponseCode();
                if (rec != null) rec.status(code, DebugNet.readResponseHeaders(conn));
                InputStream stream = code == 200 ? conn.getInputStream() : conn.getErrorStream();
                String response = readStream(stream, MAX_RESPONSE_CHARS);
                result.code = code;
                result.body = response;
                if (rec != null) {
                    rec.response(response);
                    rec.finish();
                }
                if (code == 200) {
                    LogUtil.d(TAG, "postJson %s <- HTTP 200, %d chars", path, response.length());
                    return result;
                }

                result.error = "HTTP " + code + (response.length() > 0
                        ? ": " + truncate(response, 500) : "");
                LogUtil.w(TAG, "postJson %s <- HTTP %d", path, code);
                // 只对限流（429）与服务端错误（5xx）重试：这两类是明确的「未处理成功」。
                // 408 / 读写超时不重试——请求可能已被服务端处理并计费，重试会重复扣费。
                if (attempt == 0 && (code == 429 || code >= 500)) {
                    sleep(700);
                    continue;
                }
                return result;
            } catch (Exception e) {
                result.code = -1;
                result.error = messageOf(e);
                LogUtil.e(TAG, "postJson " + path + " failed: " + e.getMessage(), e);
                // 网络异常（超时、连接重置）直接返回，不重试：见上，避免重复计费
                DebugNet.endTrack(cap, messageOf(e));
                return result;
            } finally {
                DebugNet.endTrack(cap, Strings.get(R.string.debugcapture_036));
                if (conn != null) conn.disconnect();
                if (guard != null) guard.onConnection(null);
            }
        }
        return result;
    }

    private static String buildUrl(String apiUrl, String path) {
        String base = apiUrl == null ? "" : apiUrl.trim();
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        if (base.endsWith("/v1")) {
            base = base.substring(0, base.length() - 3);
        }
        return base + path;
    }

    private static String readStream(InputStream stream, int maxChars) throws Exception {
        if (stream == null) return "";
        BufferedReader reader = new BufferedReader(new InputStreamReader(stream, "UTF-8"));
        StringBuilder sb = new StringBuilder();
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                sb.append(line);
                if (sb.length() > maxChars) {
                    LogUtil.w(TAG, "response exceeds %d chars, truncated", maxChars);
                    break;
                }
            }
        } finally {
            reader.close();
        }
        return sb.toString();
    }

    private static boolean isValidHttpUrl(String url) {
        if (url == null || url.length() == 0 || url.length() > 8192) return false;
        String lower = url.toLowerCase(Locale.US);
        return lower.startsWith("http://") || lower.startsWith("https://");
    }

    private static String truncate(String text, int max) {
        if (text == null) return "";
        if (text.length() <= max) return text;
        return text.substring(0, max) + "...";
    }

    private static String messageOf(Exception e) {
        if (e == null) return "未知错误";
        String msg = e.getMessage();
        return msg == null || msg.length() == 0 ? e.getClass().getSimpleName() : msg;
    }

    private static String error(String message) {
        try {
            JSONObject json = new JSONObject();
            json.put("error", message);
            return json.toString();
        } catch (Exception e) {
            return "{\"error\":\"联网工具执行失败\"}";
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
