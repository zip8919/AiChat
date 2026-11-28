package xyz.zip8919.app.aichat;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 旧配置迁移的离线验证：把一段「旧版存下来的配置」喂给 {@code ConfigManager.parse}，
 * 看旧探测结论是否被清干净，且用户的其他设置一个都没动。
 *
 * <p>这次改动的风险不在新逻辑，而在迁移：清多了会把用户手填的能力标记抹掉，
 * 清少了旧结论继续影响界面。所以逐项断言。
 */
public final class ConfigMigrateCheck {

    private static int failed = 0;
    private static int passed = 0;

    public static void main(String[] args) throws Exception {
        // 旧版 v1.24.1 存下来的配置：探测过档位、标记了 unverifiable、确认过关不掉
        JSONObject old = legacyConfig(true);
        ConfigManager cfg = ConfigManager.createForTest(old);

        ModelInfo hy = cfg.findModel("tencentmaas", "hy4-flash");
        check("旧档位被清空", hy != null && !hy.levelsProbed());
        check("旧档位确实为空串", hy != null && "".equals(hy.thinkingLevels));
        check("unverifiable 归零", hy != null && !hy.levelsUnverifiable);
        check("支持思考没被改掉", hy != null && hy.supportsThinking);
        check("支持看图没被改掉", hy != null && hy.supportsVision);
        check("探测时间保留", hy != null && hy.probedAt > 0);
        check("关不掉的结论保留", hy != null && hy.thinkingOffBlocked);

        ModelInfo sn = cfg.findModel("sensenova", "sensenova-6.8-flash");
        check("没有旧档位的模型照样正常", sn != null && !sn.levelsProbed() && sn.supportsThinking);
        check("没探测过的模型探测时间仍为 0", sn != null && sn.probedAt == 0);

        check("全局档位不变", "high".equals(cfg.getThinkingLevel()));
        check("思考总开关不变", cfg.isThinkingEnabled());
        check("提供商思考写法不变",
                "object".equals(cfg.getProvider("tencentmaas").thinkingType));

        // 再存一次：标记写进去，档位字段恒为空
        JSONObject saved = cfg.toJsonForTest();
        check("保存后写上迁移标记", saved.optBoolean("levels_cleared_v2", false));
        JSONObject savedModel = saved.getJSONArray("models").getJSONObject(0);
        check("保存后档位恒为空", "".equals(savedModel.optString("thinking_levels", "x")));

        // 二次启动：即便有人手工把档位塞回配置，带着标记就不会再「被清」——
        // 说明清理只发生一次，不会在新版本自己写的数据上来回改
        JSONObject tampered = legacyConfig(true);
        tampered.put("levels_cleared_v2", true);
        ConfigManager cfg2 = ConfigManager.createForTest(tampered);
        ModelInfo again = cfg2.findModel("tencentmaas", "hy4-flash");
        check("带标记的配置不再清档位（迁移只跑一次）", again != null && again.levelsProbed());

        // 全新安装（没有 models 数组的极老配置）不崩
        JSONObject minimal = new JSONObject();
        minimal.put("providers", new JSONArray());
        minimal.put("models", new JSONArray());
        ConfigManager cfg3 = ConfigManager.createForTest(minimal);
        check("空配置不崩", cfg3.getModels().isEmpty());

        System.out.println();
        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
        if (failed > 0) System.exit(1);
    }

    private static JSONObject legacyConfig(boolean withLevels) throws Exception {
        JSONObject json = new JSONObject();
        JSONArray provs = new JSONArray();
        provs.put(provider("tencentmaas"));
        provs.put(provider("sensenova"));
        json.put("providers", provs);

        JSONArray models = new JSONArray();
        JSONObject hy = new JSONObject();
        hy.put("name", "hy4-flash");
        hy.put("provider", "tencentmaas");
        hy.put("supports_thinking", true);
        hy.put("supports_vision", true);
        hy.put("thinking_levels", withLevels ? "low,medium,high" : "");
        hy.put("probed_at", 1764345000000L);
        hy.put("levels_unverifiable", true);
        hy.put("thinking_off_blocked", true);
        models.put(hy);

        JSONObject sn = new JSONObject();
        sn.put("name", "sensenova-6.8-flash");
        sn.put("provider", "sensenova");
        sn.put("supports_thinking", true);
        sn.put("supports_vision", false);
        sn.put("thinking_levels", "");
        sn.put("probed_at", 0L);
        models.put(sn);
        json.put("models", models);

        json.put("default_model", "tencentmaas\u001fhy4-flash");
        json.put("thinking_level", "high");
        json.put("enable_thinking", true);
        // 旧版存下来的配置：没有 levels_cleared_v2 这个键
        return json;
    }

    private static JSONObject provider(String name) throws Exception {
        JSONObject p = new JSONObject();
        p.put("name", name);
        p.put("api_key", "sk-test");
        p.put("api_url", "https://example.com/v1");
        p.put("thinking_type", "object");
        p.put("thinking_param_name", "thinking");
        return p;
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
