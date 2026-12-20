package xyz.zip8919.app.aichat;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.cert.X509Certificate;
import java.util.List;
import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import org.json.JSONArray;
import org.json.JSONObject;

public class ApiClient {

    private static final String TAG = "ApiClient";

    // 非流式响应体上限（字符），防止超大响应在 API19 上 OOM
    private static final int MAX_RESPONSE_CHARS = 4 * 1024 * 1024;

    public static class CallResult {
        public String response;  // non-null on success
        public String error;     // non-null on failure (includes HTTP code + body)
    }

    /**
     * Non-streaming chat completion with detailed error info.
     */
    public static CallResult callWithError(ProviderInfo provider, String model,
            List<Message> messages, String systemPrompt, String thinkingLevel) {

        CallResult result = new CallResult();
        LogUtil.i(TAG, "callWithError -> model=%s provider=%s stream=false", model, provider.name);
        try {
            // 与主流程同一口径落档：模型探测过档位、且不含全局档时换成最近可用档，
            // 否则标题生成会在只认 max 的模型上被 400，标题静默失败。
            String level = ChatTransport.resolveThinkingLevel(model, provider, thinkingLevel);
            JSONObject body = buildRequestBody(model, provider, messages, systemPrompt, level, false);
            // 512: models that ignore all thinking-off switches burn tokens on
            // reasoning first; 50 left no room for the actual title (empty content)
            body.put("max_tokens", 512);
            // 参数先求值：不加守卫的话，关掉日志也要把请求体序列化两遍（含 preview 的截取）
            if (LogUtil.ENABLED) {
                String payload = body.toString();
                LogUtil.v(TAG, "callWithError body(%d): %s", payload.length(),
                        LogUtil.preview(payload, 1200));
            }
            result = doRequestWithError(Endpoint.chatUrl(provider), provider.apiKey, body, 20000);
        } catch (Exception e) {
            LogUtil.e(TAG, "callWithError build/request exception: " + e.getMessage(), e);
            result.error = e.getMessage();
        }
        LogUtil.i(TAG, "callWithError <- ok=%s response=%s error=%s",
                (result != null && result.response != null),
                (result != null && result.response != null) ? LogUtil.preview(result.response, 500) : "null",
                (result != null && result.error != null) ? LogUtil.preview(result.error, 500) : "null");
        return result;
    }

    /**
     * Query DeepSeek balance.
     * @return JSON string with balance info, or null on error
     */
    public static String queryBalance(ProviderInfo provider) {
        return queryBalance(provider, "/user/balance");
    }

    /**
     * 余额查询的完整结果：非 200 也把响应体和状态码带回来。
     *
     * <p>只返回 String 的老接口在非 200 时直接给 null，界面只能报「查询失败」，
     * 而余额查不到的真实原因十有八九就在错误响应体里（余额接口路径不对 → 404 网关页、
     * key 没有该接口权限 → 403 JSON 错误、平台根本不提供余额接口）。
     * 用户要求「遇错可查看错误详情」，所以状态码与响应体都必须带出来。
     */
    static final class BalanceResponse {
        int code;
        /** 原始响应体（已清洗不可见字符）；网络层失败时为 null。 */
        String body;
        /** 网络层异常的说明；HTTP 层失败时为 null。 */
        String error;
        String url;
        /** 诊断信息（逐接口调用结果 + 原始返回）；非诊断模式下为 null。 */
        String diagnostic;

        boolean ok() {
            return code == 200 && body != null;
        }
    }

    /**
     * 按指定路径查询余额。
     *
     * @param path 相对 Base URL 的余额接口路径，由 {@link ProviderInfo#effectiveBalancePath()}
     *             给出（用户填的优先，其次平台预设自带）。为空时退回 DeepSeek 的老路径。
     * @return 原始响应体（已做不可见字符清洗），失败返回 null
     */
    public static String queryBalance(ProviderInfo provider, String path) {
        BalanceResponse r = queryBalanceFull(provider, path);
        return r.ok() ? r.body : null;
    }

    /** 余额查询完整版：带 HTTP 状态码与错误详情，供余额页展示原始 JSON 与失败原因。 */
    static BalanceResponse queryBalanceFull(ProviderInfo provider, String path) {
        BalanceResponse out = new BalanceResponse();
        HttpURLConnection conn = null;
        long startTs = System.currentTimeMillis();
        String p = (path == null || path.trim().length() == 0) ? "/user/balance" : path.trim();
        String balanceUrl = Endpoint.joinApi(provider.apiUrl, p);
        out.url = balanceUrl;
        final DebugNet.Track cap = DebugNet.track("GET", balanceUrl);
        LogUtil.i(TAG, "queryBalance -> %s (%s)", balanceUrl, LogUtil.thread());
        try {
            URL url = new URL(balanceUrl);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Accept", "application/json");
            // 显式拒接压缩：Android 4.4 的 HttpURLConnection 在部分 ROM 上不会
            // 对「服务端主动 gzip」做透明解压，拿到的是 gzip 二进制，交给
            // JSONObject 必然抛异常 —— 表现就是「余额解析错误」。声明 identity
            // 后服务端返回明文 JSON，同时下面仍按 Content-Encoding 兜一层。
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setRequestProperty("Authorization", "Bearer " + provider.apiKey);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);

            if (conn instanceof HttpsURLConnection) {
                setupTLS((HttpsURLConnection) conn);
            }

            final String reqHdrs = DebugNet.snapshotHeaders(conn);
            final DebugNet.Recorder rec = DebugNet.startTrack(cap, reqHdrs);
            int code = conn.getResponseCode();
            if (rec != null) rec.status(code, DebugNet.readResponseHeaders(conn));
            out.code = code;
            LogUtil.d(TAG, "queryBalance HTTP code=%d in %d ms", code, System.currentTimeMillis() - startTs);

            java.io.InputStream in;
            if (code >= 200 && code < 300) {
                in = conn.getInputStream();
            } else {
                // 非 200 时错误体在 ErrorStream 里，getInputStream 会直接抛异常，
                // 错误原因就丢了
                LogUtil.w(TAG, "queryBalance non-200: HTTP %d", code);
                in = conn.getErrorStream();
            }
            if (in == null) {
                if (rec != null) rec.finish();
                return out;
            }

            String enc = conn.getContentEncoding();
            if (enc != null && enc.toLowerCase().contains("gzip")) {
                LogUtil.w(TAG, "queryBalance body gzip-encoded, decoding manually");
                in = new java.util.zip.GZIPInputStream(in);
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            try {
                String line;
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                }
            } finally {
                reader.close();
            }
            String body = sb.toString().trim();
            // 错误响应不一定是 JSON（网关会回 HTML），只做不可见字符清洗，
            // 不强求截到花括号，否则用户看到的是空串
            body = (code >= 200 && code < 300) ? sanitizeJson(body) : body.trim();
            out.body = body;
            LogUtil.i(TAG, "queryBalance <- len=%d body=%s", body.length(),
                    LogUtil.preview(body, 500));
            if (rec != null) {
                rec.response(body);
                rec.finish();
            }
            return out;
        } catch (Exception e) {
            LogUtil.e(TAG, "queryBalance EXCEPTION: " + e.getMessage(), e);
            out.error = e.getClass().getSimpleName() + ": " + e.getMessage();
            DebugNet.endTrack(cap, out.error);
            return out;
        } finally {
            DebugNet.endTrack(cap, Strings.get(R.string.debugcapture_036));
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * 清洗余额响应体，只保留最外层的 JSON 对象。
     *
     * <p>实机上出现过「body 看着是正常 JSON，{@code new JSONObject} 却抛异常」：
     * 首部混进了 UTF-8 BOM 或零宽字符，肉眼完全看不出来；部分网关还会在 JSON
     * 前后附加一小段不可见字节。这里统一剔掉不可见字符，并截取第一个 '{' 到
     * 最后一个 '}'，比直接把原始流交给 JSONObject 稳。
     */
    static String sanitizeJson(String raw) {
        if (raw == null) return null;
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\uFEFF' || c == '\u0000' || c == '\u200B'
                    || c == '\u200C' || c == '\u200D') {
                continue;
            }
            sb.append(c);
        }
        String s = sb.toString().trim();
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start >= 0 && end > start) return s.substring(start, end + 1);
        return s;
    }

    // ---- private helpers ----

    private static String doRequest(String urlStr, String apiKey,
            JSONObject body, int readTimeout) throws Exception {
        HttpURLConnection conn = null;
        long startTs = System.currentTimeMillis();
        final DebugNet.Track cap = DebugNet.track("POST", urlStr);
        LogUtil.d(TAG, "doRequest -> %s (readTimeout=%d)", urlStr, readTimeout);
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            conn.setDoOutput(true);
            conn.setConnectTimeout(30000);
            conn.setReadTimeout(readTimeout);

            if (conn instanceof HttpsURLConnection) {
                setupTLS((HttpsURLConnection) conn);
            }

            String payload = body.toString();
            LogUtil.v(TAG, "doRequest body (%d chars): %s", payload.length(), LogUtil.preview(payload, 1500));
            final String reqHdrs = DebugNet.snapshotHeaders(conn);
            final DebugNet.Recorder rec = DebugNet.startTrack(cap, reqHdrs);
            if (rec != null) rec.request(null, payload);
            OutputStream os = conn.getOutputStream();
            os.write(payload.getBytes("UTF-8"));
            os.close();

            int code = conn.getResponseCode();
            if (rec != null) rec.status(code, DebugNet.readResponseHeaders(conn));
            LogUtil.d(TAG, "doRequest HTTP code=%d in %d ms", code, System.currentTimeMillis() - startTs);
            if (code != 200) {
                LogUtil.e(TAG, "doRequest FAILED: HTTP %d", code);
                if (rec != null) {
                    rec.fail("HTTP " + code);
                    rec.finish();
                }
                throw new Exception("HTTP " + code);
            }

            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), "UTF-8"));
            StringBuilder sb = new StringBuilder();
            String line;
            // 响应体设上限，避免超大/异常响应在 API19 设备上把整个 body 读进内存导致 OOM
            while ((line = reader.readLine()) != null) {
                sb.append(line);
                if (sb.length() > MAX_RESPONSE_CHARS) {
                    LogUtil.w(TAG, "doRequest response exceeds %d chars, truncated", MAX_RESPONSE_CHARS);
                    break;
                }
            }
            reader.close();
            String raw = sb.toString();
            if (LogUtil.ENABLED) {
                LogUtil.d(TAG, "doRequest <- %d chars in %d ms: %s", raw.length(),
                        System.currentTimeMillis() - startTs, LogUtil.preview(raw, 500));
            }
            if (rec != null) {
                rec.response(raw);
                rec.finish();
            }
            return raw;
        } catch (Exception e) {
            LogUtil.e(TAG, "doRequest EXCEPTION: " + e.getMessage(), e);
            DebugNet.endTrack(cap, e.getClass().getSimpleName() + ": " + e.getMessage());
            throw e;
        } finally {
            DebugNet.endTrack(cap, Strings.get(R.string.debugcapture_036));
            if (conn != null) conn.disconnect();
        }
    }

    private static CallResult doRequestWithError(String urlStr, String apiKey,
            JSONObject body, int readTimeout) {
        CallResult result = new CallResult();
        HttpURLConnection conn = null;
        long startTs = System.currentTimeMillis();
        final DebugNet.Track cap = DebugNet.track("POST", urlStr);
        LogUtil.d(TAG, "doRequestWithError -> %s (readTimeout=%d)", urlStr, readTimeout);
        try {
            URL url = new URL(urlStr);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setRequestProperty("Authorization", "Bearer " + apiKey);
            // 与 queryBalance 一致：显式拒接压缩，避免 Android 4.4 部分 ROM 上
            // 对「服务端主动 gzip」不做透明解压，拿到 gzip 二进制后解析失败
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setDoOutput(true);
            conn.setConnectTimeout(30000);
            conn.setReadTimeout(readTimeout);

            if (conn instanceof HttpsURLConnection) {
                setupTLS((HttpsURLConnection) conn);
            }

            String payload = body.toString();
            LogUtil.v(TAG, "doRequestWithError body (%d chars): %s", payload.length(), LogUtil.preview(payload, 1500));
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
            LogUtil.d(TAG, "doRequestWithError HTTP code=%d in %d ms", code, System.currentTimeMillis() - startTs);
            if (code != 200) {
                String errText = result.error;
                // Read error body
                try {
                    // 无错误体时 getErrorStream() 返回 null，需判空避免 NPE 被吞
                    java.io.InputStream errStream = conn.getErrorStream();
                    if (errStream == null) {
                        result.error = "HTTP " + code;
                        LogUtil.e(TAG, "doRequestWithError FAILED: HTTP %d (no error body)", code);
                    } else {
                        BufferedReader errReader = new BufferedReader(
                                new InputStreamReader(errStream, "UTF-8"));
                        StringBuilder errBody = new StringBuilder();
                        String line;
                        // 错误体设上限，避免超大错误响应导致 OOM
                        while ((line = errReader.readLine()) != null) {
                            errBody.append(line);
                            if (errBody.length() > MAX_RESPONSE_CHARS) {
                                LogUtil.w(TAG, "doRequestWithError error body exceeds %d chars, truncated", MAX_RESPONSE_CHARS);
                                break;
                            }
                        }
                        errReader.close();
                        result.error = "HTTP " + code + ": " + errBody.toString();
                        LogUtil.e(TAG, "doRequestWithError FAILED: HTTP %d body=%s", code, LogUtil.preview(errBody.toString(), 800));
                    }
                } catch (Exception e) {
                    result.error = "HTTP " + code;
                    LogUtil.e(TAG, "doRequestWithError FAILED: HTTP %d (error body unreadable: %s)", code, e.getMessage());
                }
                if (rec != null) {
                    rec.response(result.error);
                    rec.fail(errText == null ? "HTTP " + code : errText);
                    rec.finish();
                }
                return result;
            }

            java.io.InputStream in = conn.getInputStream();
            String enc = conn.getContentEncoding();
            if (enc != null && enc.toLowerCase().contains("gzip")) {
                LogUtil.w(TAG, "doRequestWithError body gzip-encoded, decoding manually");
                in = new java.util.zip.GZIPInputStream(in);
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            StringBuilder sb = new StringBuilder();
            try {
                String line;
                // 响应体设上限，避免超大/异常响应在 API19 设备上把整个 body 读进内存导致 OOM
                while ((line = reader.readLine()) != null) {
                    sb.append(line);
                    if (sb.length() > MAX_RESPONSE_CHARS) {
                        LogUtil.w(TAG, "doRequestWithError response exceeds %d chars, truncated", MAX_RESPONSE_CHARS);
                        break;
                    }
                }
            } finally {
                reader.close();
            }
            // 复用 queryBalance 的清洗：BOM/NUL/零宽字符、截取首 { 到末 }
            String raw = sb.toString();
            result.response = sanitizeJson(raw);
            // 响应体上限 4MB，这里原先会为一行日志再复制两份整串
            if (LogUtil.ENABLED) {
                LogUtil.d(TAG, "doRequestWithError <- %d chars in %d ms: %s", raw.length(),
                        System.currentTimeMillis() - startTs, LogUtil.preview(raw, 500));
            }
            if (rec != null) {
                rec.response(raw);
                rec.finish();
            }
        } catch (Exception e) {
            LogUtil.e(TAG, "doRequestWithError EXCEPTION: " + e.getMessage(), e);
            result.error = e.getMessage();
            DebugNet.endTrack(cap, e.getMessage());
        } finally {
            DebugNet.endTrack(cap, Strings.get(R.string.debugcapture_036));
            if (conn != null) conn.disconnect();
        }
        return result;
    }

    private static JSONObject buildRequestBody(String model, ProviderInfo provider,
            List<Message> messages, String systemPrompt,
            String thinkingLevel, boolean stream) throws Exception {

        JSONObject json = new JSONObject();
        json.put("model", model);
        json.put("stream", stream);

        JSONArray msgs = new JSONArray();

        // System prompt
        if (systemPrompt != null && !systemPrompt.isEmpty()) {
            JSONObject sm = new JSONObject();
            sm.put("role", "system");
            sm.put("content", systemPrompt);
            msgs.put(sm);
        }

        // Messages (strip thinking content from assistant messages)
        for (Message m : messages) {
            JSONObject mm = new JSONObject();
            mm.put("role", m.role);
            String content = m.content;
            if (Message.ROLE_ASSISTANT.equals(m.role)) {
                content = removeThinkingContent(content);
            }
            mm.put("content", content);
            msgs.put(mm);
        }

        json.put("messages", msgs);
        LogUtil.d(TAG, "buildRequestBody: model=%s stream=%s msgs=%d(+system=%s) thinking=%s type=%s param=%s",
                model, stream, messages == null ? 0 : messages.size(),
                (systemPrompt != null && !systemPrompt.isEmpty()), thinkingLevel,
                provider.thinkingType, provider.thinkingParamName);

        // Thinking parameters (null = skip entirely, for title gen etc.)
        String pName = provider.thinkingParamName;
        if (pName == null || pName.trim().length() == 0) pName = "thinking";
        if (thinkingLevel != null && !"off".equals(thinkingLevel)) {
            if ("boolean".equals(provider.thinkingType)) {
                // SiliconFlow style
                json.put(pName, true);
                json.put("thinking_budget", ThinkingLevels.budget(thinkingLevel));
            } else {
                // DeepSeek style (object type)
                JSONObject thinkingObj = new JSONObject();
                thinkingObj.put("type", "enabled");
                json.put(pName, thinkingObj);
                String effort = ThinkingLevels.reasoningEffort(thinkingLevel);
                if (effort != null) json.put("reasoning_effort", effort);
            }
        } else if (thinkingLevel != null && "off".equals(thinkingLevel)) {
            // 与流式聊天共用同一套关闭方案：按家族/提供商挑唯一一个字段，
            // 不再四类字段一起发（严格端点会因此 400）。
            ThinkingOff.apply(json, provider, model);
        }
        // thinkingLevel == null: skip all thinking params

        return json;
    }

    /**
     * Pull choices[0].message.content out of a non-streaming completion body.
     * Returns null when the shape is not recognised, so callers can report a
     * parse failure instead of rendering an empty reply.
     */
    static String extractMessageContent(String responseBody) {
        if (responseBody == null) return null;
        try {
            JSONObject json = new JSONObject(responseBody);
            JSONArray choices = json.optJSONArray("choices");
            if (choices == null || choices.length() == 0) return null;
            JSONObject msg = choices.getJSONObject(0).optJSONObject("message");
            if (msg == null) return null;
            // content 缺失或为 null 时返回 null，让调用方走「响应解析失败」而非渲染空气泡
            if (!msg.has("content") || msg.isNull("content")) return null;
            String content = msg.optString("content", null);
            if (content == null) return null;
            return removeThinkingContent(content);
        } catch (Exception e) {
            LogUtil.e(TAG, "extractMessageContent failed: " + e.getMessage());
            return null;
        }
    }

    static String removeThinkingContent(String content) {
        if (content == null) return "";
        String withoutThinking = stripBlock(content, "[thinking]", "[/thinking]", 11);
        return stripBlock(withoutThinking, WebSearchTool.TRACE_START, WebSearchTool.TRACE_END,
                WebSearchTool.TRACE_END.length()).trim();
    }

    /**
     * Remove {@code [start]...[/end]} blocks (inclusive).
     *
     * <p>未闭合时只丢掉开标签、保留后面的内容。旧实现对未闭合块直接 break，
     * 把整段后半部分一起丢掉——打断、断流、模型漏写结束标记都会命中，
     * 表现就是「回答莫名其妙少了一半」。
     */
    private static String stripBlock(String content, String startTag, String endTag, int endLen) {
        StringBuilder result = new StringBuilder();
        int start = 0;
        while (start < content.length()) {
            int tagStart = content.indexOf(startTag, start);
            if (tagStart == -1) {
                result.append(content.substring(start));
                break;
            }
            if (tagStart > start) {
                result.append(content.substring(start, tagStart));
            }
            int tagEnd = content.indexOf(endTag, tagStart);
            if (tagEnd == -1) {
                result.append(content.substring(tagStart + startTag.length()));
                break;
            }
            start = tagEnd + endLen;
        }
        return result.toString();
    }

    private static void setupTLS(HttpsURLConnection conn) {
        TlsCompat.apply(conn);
    }
}
