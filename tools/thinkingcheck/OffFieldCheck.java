package xyz.zip8919.app.aichat;

import org.json.JSONObject;

/**
 * 「关闭思考」字段写法的离线验证（纯 JDK，不依赖网络与设备）。
 *
 * <p>断言的是 2026-11 在两个真实端点上实测出来的结论：
 * <ul>
 *   <li>两家都认 {@code thinking:{type:disabled}}；</li>
 *   <li>{@code enable_thinking} / {@code chat_template_kwargs} / {@code thinking_budget}
 *       被静默忽略，不该再发；</li>
 *   <li>只认 effort 的家族（o 系列 / GPT-5）只发 {@code reasoning_effort}，
 *       不能带 thinking 对象（OpenAI 官方会 400）；</li>
 *   <li>Anthropic 关闭要带 budget 0。</li>
 * </ul>
 *
 * <p>断言直接读取请求体 {@link JSONObject} 的字段与嵌套对象，不用整串 contains。
 */
public final class OffFieldCheck {

    private static int failed = 0;
    private static int passed = 0;

    public static void main(String[] args) {
        // 常见的 OpenAI 兼容端点（混元 / DeepSeek / Kimi / GLM / 商汤）
        ProviderInfo p = new ProviderInfo();
        p.thinkingParamName = "thinking";
        p.thinkingType = "object";

        JSONObject hy = body("hy4-flash", p);
        JSONObject hyThinking = hy.optJSONObject("thinking");
        check("混元只发 thinking.type=disabled：" + hy,
                hyThinking != null && "disabled".equals(hyThinking.opt("type")));
        check("不再发 enable_thinking（实测被忽略）", !hy.has("enable_thinking"));
        check("不再发 chat_template_kwargs（实测被忽略）", !hy.has("chat_template_kwargs"));
        check("不再发 thinking_budget（实测被忽略）", !hy.has("thinking_budget"));

        JSONObject sn = body("sensenova-6.8-flash", p);
        JSONObject snThinking = sn.optJSONObject("thinking");
        check("商汤同样只发 thinking 对象",
                !sn.has("enable_thinking") && snThinking != null
                        && "disabled".equals(snThinking.opt("type")));

        // OpenAI o 系列：只认 reasoning_effort，带 thinking 会 400
        ProviderInfo oa = new ProviderInfo();
        oa.thinkingParamName = "thinking";
        oa.thinkingType = "object";
        JSONObject o3 = body("o3-mini", oa);
        check("o 系列只发 reasoning_effort：" + o3,
                o3.has("reasoning_effort")
                        && o3.optString("reasoning_effort", "").length() > 0
                        && !o3.has("thinking"));
        JSONObject g5 = body("gpt-5.1", oa);
        check("gpt-5.1 发 effort=none（真正的关闭）：" + g5,
                g5.has("reasoning_effort")
                        && "none".equals(g5.optString("reasoning_effort", "")));

        // Anthropic：关闭必须 budget 0，且不能同时给对象与预算冲突的写法
        JSONObject claude = body("claude-sonnet-4", p);
        check("Claude 关闭带 thinking_budget=0：" + claude,
                claude.has("thinking_budget") && claude.optInt("thinking_budget", -1) == 0);

        // 提供商自填字段（用户为某个端点手填的键）要保留
        ProviderInfo custom = new ProviderInfo();
        custom.thinkingParamName = "enable_reasoning";
        custom.thinkingType = "boolean";
        JSONObject cu = body("my-gateway-model", custom);
        check("自填字段保留 enable_reasoning=false：" + cu,
                cu.has("enable_reasoning")
                        && Boolean.FALSE.equals(cu.opt("enable_reasoning")));

        if (failed > 0) {
            System.out.println("FAILED " + failed + " / " + (failed + passed));
            System.exit(1);
        }
        System.out.println("OK " + passed + " checks");
    }

    private static JSONObject body(String model, ProviderInfo p) {
        JSONObject b = new JSONObject();
        b.put("model", model);
        ThinkingOff.apply(b, p, model);
        // 模拟真实链路：请求体会序列化再在发送/诊断处解析回对象
        try {
            return new JSONObject(b.toString());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void check(String name, boolean ok) {
        if (ok) {
            passed++;
            System.out.println("  ok   " + name);
        } else {
            failed++;
            System.out.println("  FAIL " + name);
        }
    }
}
