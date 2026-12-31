package xyz.zip8919.app.aichat;

import android.util.Base64;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.HttpsURLConnection;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 七牛云的余额、资源包与用量查询：AK/SK 签名（HmacSHA1 + URL 安全 Base64）的 GET 调用。
 *
 * <p>七牛云的推理网关（{@code api.qnaigc.com}）只按 API Key 提供推理，查不到余额；
 * 账户余额与资源包在财务对外 API（{@code api.qiniu.com/billing-api}）上，
 * 用量与消费在 AI 大模型的统计接口（{@code api.qnaigc.com/v4/stat}）上，
 * 这两组接口都只认 AccessKey / SecretKey 现场签名，密钥不能离开设备。
 *
 * <p>只调只读接口：
 * <ul>
 *   <li>{@code /billing-api/v1/account/balance-overview}：可用额度、现金、赠送金、信用额度、欠费与实时消费；</li>
 *   <li>{@code /billing-api/v1/respack/month-overview}：资源包当月概览（总量 / 已用 / 剩余）；</li>
 *   <li>{@code /v4/stat/usage}：近 7 天按模型统计的 Token 用量；</li>
 *   <li>{@code /v4/stat/usage/apikey/cost?type=month}：本月按 API Key 的预估消费；</li>
 *   <li>{@code /v3/tokens/aks}：账号下的 API Key 列表（看是否有订阅 Key）。</li>
 * </ul>
 * <b>Token Plan（企业订阅积分）没有公开的查询接口</b>：只能通过 Key 列表判断是否持有订阅 Key，
 * 具体积分余量只能在登录后的控制台「AI 大模型推理 → 我的订阅」看，这里在说明里写清。
 *
 * <p>为什么是「探测式」：和腾讯云那套一样，各接口返回结构可能随版本增删，
 * 某个接口不可用就记一条原因继续下一个，最后显示「有什么就显示什么」；
 * 诊断模式（长按「查询余额」）还会把每个接口的原始返回一并列出。
 *
 * <p>签名按官方 AK/SK 文档实现：待签串 = Method + 空格 + Path(含?query) + \nHost: host + \n\n，
 * 再用 SecretKey 做 HMAC-SHA1，结果做 URL 安全 Base64（保留 = 号），
 * Authorization 头为 {@code Qiniu <AccessKey>:<EncodedSign>}。
 */
final class QiniuCloudApi {

    private static final String TAG = "QiniuCloudApi";
    private static final String HOST_BILL = "api.qiniu.com";
    private static final String HOST_AI = "api.qnaigc.com";

    /** 查询结果：字段行 + 原始响应 + 错误说明，交给 {@link BalanceDialog} 展示。 */
    static final class Result {
        boolean ok;
        String error;
        String note;
        String body;
        int code;
        String url;
        JSONObject json;
        final List<String[]> fields = new ArrayList<String[]>();
        final List<String[]> probes = new ArrayList<String[]>();
        final List<String[]> raws = new ArrayList<String[]>();

        void add(String name, String value) {
            if (value == null) return;
            String v = value.trim();
            if (v.length() == 0) return;
            fields.add(new String[] { name, v });
        }

        void probe(String name, String path, String status, String detail) {
            probes.add(new String[] { name, path, status, detail });
        }

        void raw(String title, String body) {
            if (body != null && body.length() > 0) raws.add(new String[] { title, body });
        }
    }

    private QiniuCloudApi() {
    }

    /**
     * 一次查全：余额、资源包、用量、本月消费与订阅 Key。
     *
     * <p>展示顺序固定为：可用额度 → 本月消费 → 资源包 → 近 7 天用量 → Token Plan 说明，
     * 余额数字单独看没有意义，本月已花了多少、还剩多少资源包一起看才知道够不够用。
     */
    static Result collect(String accessKey, String secretKey, boolean diagnostic) {
        Result all = new Result();
        String ak = accessKey == null ? "" : accessKey.trim();
        String sk = secretKey == null ? "" : secretKey.trim();

        Result bal = balance(ak, sk);
        Result cost = monthCost(ak, sk);
        Result pack = respackOverview(ak, sk);
        Result usage = weekUsage(ak, sk);
        Result keys = keyList(ak, sk);

        all.fields.addAll(bal.fields);
        all.fields.addAll(cost.fields);
        all.fields.addAll(pack.fields);
        all.fields.addAll(usage.fields);
        all.fields.addAll(keys.fields);

        all.probes.addAll(bal.probes);
        all.probes.addAll(cost.probes);
        all.probes.addAll(pack.probes);
        all.probes.addAll(usage.probes);
        all.probes.addAll(keys.probes);

        all.raws.addAll(bal.raws);
        all.raws.addAll(cost.raws);
        all.raws.addAll(pack.raws);
        all.raws.addAll(usage.raws);
        all.raws.addAll(keys.raws);

        all.code = bal.code > 0 ? bal.code : (cost.code > 0 ? cost.code : pack.code);
        all.url = bal.url;
        all.body = bal.body != null ? bal.body : cost.body;
        all.ok = !all.fields.isEmpty();

        StringBuilder note = new StringBuilder();
        if (!all.ok) {
            all.error = bal.error != null ? bal.error
                    : (cost.error != null ? cost.error : pack.error);
        }
        if (bal.error != null && bal.fields.isEmpty()) append(note, "账户余额：" + bal.error);
        if (cost.error != null) append(note, "本月消费：" + cost.error);
        if (pack.error != null && pack.fields.isEmpty()) append(note, "资源包：" + pack.error);
        if (usage.error != null && usage.fields.isEmpty()) append(note, "近期用量：" + usage.error);
        if (usage.note != null) append(note, usage.note);
        if (keys.note != null) append(note, keys.note);
        if (pack.note != null) append(note, pack.note);
        if (diagnostic) {
            append(note, "诊断模式：逐个接口的调用结果与原始返回见下方，可复制反馈。");
        } else {
            append(note, "长按「查询余额」可查看各接口的诊断信息。");
        }
        all.note = note.toString();
        return all;
    }

    /** 诊断视图：逐接口的调用结果 + 每个接口的原始返回。 */
    static String diagnosticText(Result r) {
        if (r == null) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("接口调用结果\n");
        for (int i = 0; i < r.probes.size(); i++) {
            String[] p = r.probes.get(i);
            sb.append(p[0]).append("（").append(p[1]).append("）：").append(p[2]);
            if (p[3] != null && p[3].length() > 0) sb.append(" —— ").append(p[3]);
            sb.append('\n');
        }
        for (int i = 0; i < r.raws.size(); i++) {
            String[] x = r.raws.get(i);
            sb.append('\n').append("== ").append(x[0]).append(" ==\n").append(x[1]).append('\n');
        }
        return sb.toString();
    }

    private static void append(StringBuilder sb, String line) {
        if (line == null || line.length() == 0) return;
        if (sb.length() > 0) sb.append('\n');
        sb.append(line);
    }

    // ---- 各个查询 ----

    /** 账户余额：{@code {code, data:{available_balance, cash_balance, ...}, message}}，金额是 1e8 整数。 */
    private static Result balance(String ak, String sk) {
        Result r = get(HOST_BILL, "/billing-api/v1/account/balance-overview", "", ak, sk);
        record(r, "账户余额", "/billing-api/v1/account/balance-overview");
        if (!r.ok) return r;
        JSONObject data = r.json == null ? null : r.json.optJSONObject("data");
        if (data == null) {
            r.ok = false;
            r.error = "余额接口返回里没有 data";
            return r;
        }
        String cur = data.optString("currency", "CNY");
        boolean usd = "USD".equalsIgnoreCase(cur);
        String unit = usd ? "美元" : "元";
        long avail = data.has("available_balance")
                ? objLong(data, "available_balance") : objLong(data, "balance");
        r.add("可用额度", money(avail) + " " + unit);
        if (data.has("cash_balance")) {
            r.add("现金余额", money(objLong(data, "cash_balance")) + " " + unit);
        }
        if (data.has("present_balance")) {
            r.add("赠送金余额", money(objLong(data, "present_balance")) + " " + unit);
        }
        long credit = objLong(data, "credit_line");
        if (credit > 0) r.add("信用额度", money(credit) + " " + unit);
        long unpaid = objLong(data, "unpaid_money");
        if (unpaid > 0) r.add("欠费金额", money(unpaid) + " " + unit);
        if (data.has("estimated_bills_money")) {
            r.add("本月实时消费", money(objLong(data, "estimated_bills_money")) + " " + unit);
        }
        if (r.fields.isEmpty()) {
            r.ok = false;
            r.error = "余额接口返回里没有可展示的字段";
        }
        return r;
    }

    /** 资源包当月概览：按计费项汇总的当月总量 / 已用 / 剩余。 */
    private static Result respackOverview(String ak, String sk) {
        String query = "page=1&page_size=100";
        Result r = get(HOST_BILL, "/billing-api/v1/respack/month-overview", query, ak, sk);
        record(r, "资源包", "/billing-api/v1/respack/month-overview?" + query);
        if (!r.ok) return r;
        JSONArray arr = dataArray(r.json);
        if (arr == null) {
            r.ok = false;
            r.error = "资源包接口返回里没有列表";
            return r;
        }
        // AI 相关（大模型 / Token）的资源包排前面，其余按返回顺序
        List<JSONObject> ai = new ArrayList<JSONObject>();
        List<JSONObject> other = new ArrayList<JSONObject>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String name = o.optString("item_name", "");
            if (name.indexOf("AI") >= 0 || name.indexOf("大模型") >= 0
                    || name.toLowerCase(Locale.US).indexOf("token") >= 0) {
                ai.add(o);
            } else {
                other.add(o);
            }
        }
        List<JSONObject> merged = new ArrayList<JSONObject>(ai);
        merged.addAll(other);
        int shown = 0;
        int limit = 8;
        for (int i = 0; i < merged.size(); i++) {
            JSONObject o = merged.get(i);
            String name = o.optString("item_name", "").trim();
            if (name.length() == 0) name = "资源包";
            String zone = o.optString("zone_name", "").trim();
            String time = o.optString("available_time", "").trim();
            String suffix = "";
            if (zone.length() > 0) suffix += "（" + zone + "）";
            if (time.length() > 0) suffix += "「" + time + "」";
            String unit = o.optString("respack_unit", "").trim();
            String value = "剩余 " + numStr(o, "month_remain") + unit
                    + " · 本月已用 " + numStr(o, "month_used") + unit
                    + " · 总量 " + numStr(o, "total_surplus") + unit;
            if (shown < limit) {
                r.add("资源包 · " + name + suffix, value);
                shown++;
            }
        }
        if (merged.isEmpty()) {
            r.ok = true;
            r.note = "当前没有生效中的资源包，按量计费直接从账户余额扣费。";
            return r;
        }
        if (merged.size() > limit) {
            r.note = "另有 " + (merged.size() - limit) + " 个资源包未列出，可在控制台「资源包管理」查看。";
        }
        return r;
    }

    /** 近 7 天的 Token 用量（AK/SK 鉴权，按 API Key 分组、按模型统计）。 */
    private static Result weekUsage(String ak, String sk) {
        SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        f.setTimeZone(TimeZone.getTimeZone("GMT+8"));
        long now = System.currentTimeMillis();
        String start = f.format(new Date(now - 6L * 86400000L)) + "T00:00:00+08:00";
        SimpleDateFormat tf = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US);
        tf.setTimeZone(TimeZone.getTimeZone("GMT+8"));
        String end = tf.format(new Date(now)) + "+08:00";
        String query = "granularity=day&start=" + start.replace("+", "%2B")
                + "&end=" + end.replace("+", "%2B") + "&timezone=Asia/Shanghai";
        Result r = get(HOST_AI, "/v4/stat/usage", query, ak, sk);
        record(r, "近 7 天用量", "/v4/stat/usage");
        if (!r.ok) return r;
        JSONArray arr = r.json == null ? null : r.json.optJSONArray("data");
        if (arr == null) {
            r.ok = false;
            r.error = "用量接口返回里没有 data 数组";
            return r;
        }
        Map<String, Double> totals = new LinkedHashMap<String, Double>();
        int models = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject keyGroup = arr.optJSONObject(i);
            if (keyGroup == null) continue;
            JSONArray ms = keyGroup.optJSONArray("models");
            if (ms == null) continue;
            for (int j = 0; j < ms.length(); j++) {
                JSONObject m = ms.optJSONObject(j);
                if (m == null) continue;
                models++;
                JSONArray items = m.optJSONArray("items");
                if (items == null) continue;
                for (int k = 0; k < items.length(); k++) {
                    JSONObject it = items.optJSONObject(k);
                    if (it == null) continue;
                    String unit = it.optString("unit", "");
                    double total = optDouble(it, "total");
                    Double prev = totals.get(unit);
                    totals.put(unit, (prev == null ? 0d : prev.doubleValue()) + total);
                }
            }
        }
        if (totals.isEmpty()) {
            r.ok = false;
            r.error = "近 7 天没有用量记录";
            return r;
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, Double> e : totals.entrySet()) {
            if (sb.length() > 0) sb.append("；");
            sb.append(decimal(e.getValue())).append(e.getKey());
        }
        r.add("近 7 天用量", sb.toString());
        r.note = "近 7 天用量按 " + models + " 条模型记录汇总，数据有延迟，仅供参考。";
        return r;
    }

    /** 本月预估消费（按 API Key 汇总，标准价、未扣资源包）。 */
    private static Result monthCost(String ak, String sk) {
        Result r = get(HOST_AI, "/v4/stat/usage/apikey/cost", "type=month&timezone=Asia/Shanghai", ak, sk);
        record(r, "本月消费", "/v4/stat/usage/apikey/cost?type=month");
        if (!r.ok) return r;
        JSONObject data = r.json == null ? null : r.json.optJSONObject("data");
        JSONArray keys = data == null ? null : data.optJSONArray("api_keys");
        if (keys == null) {
            r.ok = false;
            r.error = "消费接口返回里没有 api_keys";
            return r;
        }
        double total = 0;
        int n = 0;
        for (int i = 0; i < keys.length(); i++) {
            JSONObject k = keys.optJSONObject(i);
            if (k == null) continue;
            total += optDouble(k, "total_fee");
            n++;
        }
        r.add("本月消费", "¥" + decimal(total) + "（" + n + " 个 Key，标准价，未扣资源包）");
        return r;
    }

    /**
     * API Key 列表：看看账号下有没有订阅 Key（keyType=subscription）。
     *
     * <p>Token Plan 的积分余量没有公开接口，这里只能告诉用户「有没有订阅」，
     * 具体余量在说明里指向控制台。
     */
    private static Result keyList(String ak, String sk) {
        Result r = get(HOST_AI, "/v3/tokens/aks", "", ak, sk);
        record(r, "API Key 列表", "/v3/tokens/aks");
        if (!r.ok) return r;
        JSONArray arr = r.json == null ? null : r.json.optJSONArray("data");
        if (arr == null) {
            r.ok = false;
            r.error = "Key 列表接口返回里没有 data 数组";
            return r;
        }
        int subs = 0;
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o != null && "subscription".equals(o.optString("keyType", ""))) subs++;
        }
        if (subs > 0) {
            r.add("Token Plan 订阅 Key", subs + " 个");
        }
        r.note = subs > 0
                ? "Token Plan 订阅积分余量暂无公开查询接口，请在七牛云控制台「AI 大模型推理 → 我的订阅」查看。"
                : "未发现 Token Plan 订阅 Key；订阅积分余量请在七牛云控制台「AI 大模型推理 → 我的订阅」查看。";
        return r;
    }

    private static void record(Result r, String name, String path) {
        String detail = r.error != null ? r.error
                : (r.fields.isEmpty() ? "无字段" : "成功 " + r.fields.size() + " 项");
        r.probe(name, path, r.ok ? "OK" : ("失败 HTTP " + r.code), detail);
        r.raw(name, r.body);
    }

    // ---- HTTP 与签名 ----

    /**
     * 发一次 AK/SK 签名的 GET 请求。
     *
     * <p>两种响应外壳都要认：{@code api.qiniu.com} 是 {@code {code,message,data}}，
     * {@code api.qnaigc.com} 是 {@code {status,data|error}}。
     */
    private static Result get(String host, String path, String query, String ak, String sk) {
        Result out = new Result();
        if (ak.length() == 0 || sk.length() == 0) {
            out.error = "请先填写七牛云 AccessKey 与 SecretKey";
            return out;
        }
        final String q = query == null ? "" : query;
        out.url = "https://" + host + path + (q.length() > 0 ? "?" + q : "");
        final DebugNet.Track cap = DebugNet.track("GET", out.url);
        HttpURLConnection conn = null;
        try {
            String token = ak + ":" + sign(sk, host, path, q);
            URL url = new URL(out.url);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Authorization", "Qiniu " + token);
            // 老机型不让系统做代理压缩，拿到的必须是明文 JSON
            conn.setRequestProperty("Accept-Encoding", "identity");
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(15000);
            if (conn instanceof HttpsURLConnection) {
                TlsCompat.apply((HttpsURLConnection) conn);
            }
            final String hdrs = DebugNet.snapshotHeaders(conn);
            final DebugNet.Recorder rec = DebugNet.startTrack(cap, hdrs);
            int code = conn.getResponseCode();
            if (rec != null) rec.status(code, DebugNet.readResponseHeaders(conn));
            out.code = code;
            InputStream in = code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream();
            String body = readAll(in);
            if (rec != null) {
                rec.response(body);
                rec.finish();
            }
            out.body = body;
            LogUtil.i(TAG, "GET %s%s HTTP %d body=%s", path, q.length() > 0 ? "?" + q : "",
                    code, LogUtil.preview(body, 300));
            if (code == 401 || code == 403) {
                out.error = "鉴权失败（HTTP " + code + "），请检查 AccessKey 与 SecretKey";
                return out;
            }
            if (body == null || body.length() == 0) {
                out.error = "接口没有返回内容（HTTP " + code + "）";
                return out;
            }
            JSONObject json = new JSONObject(ApiClient.sanitizeJson(body));
            out.json = json;
            if (json.has("status")) {
                if (!json.optBoolean("status", false)) {
                    // qnaigc 的 error 可能是字符串，也可能是 {message,type} 对象
                    Object err = json.opt("error");
                    String msg = null;
                    if (err instanceof JSONObject) {
                        msg = ((JSONObject) err).optString("message", null);
                    } else if (err != null && !JSONObject.NULL.equals(err)) {
                        msg = String.valueOf(err);
                    }
                    out.error = msg != null && msg.length() > 0 ? msg
                            : "接口返回失败（HTTP " + code + "）";
                    return out;
                }
                if (code >= 400) {
                    out.error = "接口返回 HTTP " + code;
                    return out;
                }
                out.ok = true;
                return out;
            }
            int biz = json.optInt("code", 0);
            if (biz != 0) {
                out.error = describeBiz(biz, json.optString("message", ""));
                return out;
            }
            out.ok = code >= 200 && code < 300;
            if (!out.ok) out.error = "接口返回 HTTP " + code;
            return out;
        } catch (java.net.SocketTimeoutException e) {
            LogUtil.w(TAG, "GET %s timeout: %s", path, e);
            out.error = "连接七牛云超时，请检查网络后重试";
            DebugNet.endTrack(cap, e.getClass().getSimpleName() + ": " + e.getMessage());
            return out;
        } catch (Exception e) {
            LogUtil.e(TAG, "GET %s exception: %s", path, e.getMessage(), e);
            out.error = e.getClass().getSimpleName() + ": " + e.getMessage();
            DebugNet.endTrack(cap, out.error);
            return out;
        } finally {
            DebugNet.endTrack(cap, Strings.get(R.string.debugcapture_036));
            if (conn != null) conn.disconnect();
        }
    }

    /** 待签串 = "GET path?query\nHost: host\n\n"，HmacSHA1 后 URL 安全 Base64。 */
    private static String sign(String secretKey, String host, String path, String query) throws Exception {
        StringBuilder sb = new StringBuilder();
        sb.append("GET ").append(path);
        if (query.length() > 0) sb.append('?').append(query);
        sb.append("\nHost: ").append(host).append("\n\n");
        Mac mac = Mac.getInstance("HmacSHA1");
        mac.init(new SecretKeySpec(secretKey.getBytes("UTF-8"), "HmacSHA1"));
        byte[] raw = mac.doFinal(sb.toString().getBytes("UTF-8"));
        return Base64.encodeToString(raw, Base64.URL_SAFE | Base64.NO_WRAP);
    }

    /** 财务接口的业务错误码：常见是鉴权失败与参数错误，能翻译就翻译。 */
    private static String describeBiz(int code, String message) {
        String msg = message == null ? "" : message.trim();
        if (code == 1000) return "请求参数不正确" + (msg.length() > 0 ? "：" + msg : "");
        if (code == 1013) return "账户余额获取失败" + (msg.length() > 0 ? "：" + msg : "");
        if (code == 1009) return "资源包概览获取失败" + (msg.length() > 0 ? "：" + msg : "");
        if (code == 401 || msg.toLowerCase(Locale.US).indexOf("unauthorized") >= 0) {
            return "鉴权失败，请检查 AccessKey 与 SecretKey" + (msg.length() > 0 ? "：" + msg : "");
        }
        return "接口返回错误 " + code + (msg.length() > 0 ? "：" + msg : "");
    }

    // ---- 数据读取 ----

    /** 兼容 data 直接是数组，或包在 {@code list} / {@code items} 里的情况。 */
    private static JSONArray dataArray(JSONObject json) {
        if (json == null) return null;
        JSONArray arr = json.optJSONArray("data");
        if (arr != null) return arr;
        JSONObject data = json.optJSONObject("data");
        if (data == null) return null;
        arr = data.optJSONArray("list");
        if (arr == null) arr = data.optJSONArray("items");
        return arr;
    }

    private static long objLong(JSONObject o, String key) {
        Object v = o.opt(key);
        if (v == null || JSONObject.NULL.equals(v)) return 0L;
        if (v instanceof Number) return ((Number) v).longValue();
        try {
            return new BigDecimal(String.valueOf(v).trim()).longValue();
        } catch (Throwable t) {
            return 0L;
        }
    }

    private static double optDouble(JSONObject o, String key) {
        Object v = o.opt(key);
        if (v == null || JSONObject.NULL.equals(v)) return 0d;
        if (v instanceof Number) return ((Number) v).doubleValue();
        try {
            return Double.parseDouble(String.valueOf(v).trim());
        } catch (Throwable t) {
            return 0d;
        }
    }

    private static String numStr(JSONObject o, String key) {
        Object v = o.opt(key);
        if (v == null || JSONObject.NULL.equals(v)) return "0";
        if (v instanceof Number) {
            return decimal(((Number) v).doubleValue());
        }
        return String.valueOf(v).trim();
    }

    /** 1e8 定点整数转成「元」，保留两位小数。 */
    private static String money(long raw) {
        return BigDecimal.valueOf(raw).movePointLeft(8)
                .setScale(2, RoundingMode.HALF_UP).toPlainString();
    }

    /** 去掉多余的 0：整数原样，小数最多两位。 */
    private static String decimal(double d) {
        try {
            BigDecimal b = BigDecimal.valueOf(d).setScale(2, RoundingMode.HALF_UP).stripTrailingZeros();
            return b.toPlainString();
        } catch (Throwable t) {
            return String.valueOf(d);
        }
    }

    private static String readAll(InputStream in) {
        if (in == null) return null;
        StringBuilder sb = new StringBuilder();
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
            r.close();
        } catch (Exception e) {
            LogUtil.w(TAG, "read body failed: %s", e.getMessage());
        }
        return sb.toString();
    }
}
