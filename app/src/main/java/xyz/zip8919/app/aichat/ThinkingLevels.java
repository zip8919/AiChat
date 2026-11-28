package xyz.zip8919.app.aichat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * 思考档位的定义、排序与「落档」（把全局档位换成模型真正接受的档位）。
 *
 * <p><b>为什么不止三档</b>：各家对推理强度的取值并不统一。OpenAI 有
 * {@code minimal} 与 {@code xhigh}，DeepSeek 与 Anthropic 走 {@code max}，
 * 界面上原来只有「低 / 中 / 高」三档，探测也只探三档的话，只认 {@code max}
 * 的模型会被判成「不支持思考」，实际能用却用不上。
 *
 * <p><b>档位顺序</b>：{@link #ORDER} 从省到费：minimal &lt; low &lt; medium &lt; high
 * &lt; xhigh &lt; max。所有比较都基于这个下标，不依赖字符串。
 *
 * <p>本类全是纯函数，不碰配置、不碰网络，便于单独验证。
 */
final class ThinkingLevels {

    static final String OFF = "off";

    /** 六档，按推理强度从低到高。下标即优先级，比较一律用它。 */
    static final List<String> ORDER = Arrays.asList(
            "minimal", "low", "medium", "high", "xhigh", "max");

    /**
     * 六档的界面文案资源，键与 {@link #ORDER} 一致。
     *
     * <p>存资源 id 而不是取好的字符串：静态字段的取值发生在类初始化时，早于
     * {@code AcApp.onCreate} 里的 {@code Strings.init}，直接取会拿到空指针。
     */
    private static final int[] LABEL_IDS = {
            R.string.thinkinglevels_001, R.string.thinkinglevels_002, R.string.thinkinglevels_003,
            R.string.thinkinglevels_004, R.string.thinkinglevels_005, R.string.thinkinglevels_006};

    private ThinkingLevels() {
    }

    /** 是否为内置六档之一（不含 off）。 */
    static boolean isBuiltin(String level) {
        return ORDER.contains(level);
    }

    /** 档位下标；非内置档位返回 -1。 */
    static int indexOf(String level) {
        return level == null ? -1 : ORDER.indexOf(level.trim().toLowerCase(Locale.US));
    }

    /** 中文档位名，用于列表与结果提示。未知值原样返回。 */
    static String label(String level) {
        int i = indexOf(level);
        if (i >= 0) return Strings.get(LABEL_IDS[i]);
        return level == null ? "" : level;
    }

    /** 关闭。与六档合用一套文案，选择列表与结果提示口径一致。 */
    static String offLabel() {
        return Strings.get(R.string.thinkinglevels_007);
    }

    /** 档位的界面文案（含 off）；未知值原样返回。 */
    static String pickLabel(String level) {
        return OFF.equalsIgnoreCase(level == null ? "" : level.trim())
                ? offLabel() : label(level);
    }

    /**
     * 可选档位：以「关闭」（能关时）开头，后面接<b>全部六档</b>。
     *
     * <p><b>为什么不再按探测结论裁剪</b>：档位强度是否生效在实测里根本分不出来
     * （同题同档三次，推理 token 8 / 968 / 8；档内波动比档间差异还大），
     * 所以能力探测只回答「能不能关」这一件事，档位不再有实测结论。既然没有可信
     * 结论，就列全集：选哪档由用户决定，不再由一次不可信的测量决定。
     *
     * <p>旧版按旧探测结论裁剪过列表（例如只列出「高」），那些裁剪依据已经被判定
     * 为不可信，把用户挡在六档之外没有道理。
     *
     * @param offSupported 模型是否真的能关掉思考。真实聊天里端点明确拒收关闭写法时
     *                     传 false，列表里就不出现「关闭」——留着它只会让用户选到
     *                     一个「看起来关了、实际还在想」的选项。
     */
    static List<String> choices(boolean offSupported) {
        List<String> out = new ArrayList<String>();
        if (offSupported) out.add(OFF);
        out.addAll(ORDER);
        return out;
    }

    /**
     * 当前位置：全局档位不在可选列表里时，指向最近可落的那一档。
     *
     * <p>不返回 -1：返回 -1 会让 Spinner 显示空白，看起来像「档位没设置」。
     */
    static int indexIn(List<String> choices, String global) {
        if (choices == null || choices.isEmpty()) return 0;
        int i = choices.indexOf(global);
        if (i >= 0) return i;
        String actual = resolve(global, withoutOff(choices));
        int j = choices.indexOf(actual);
        return j >= 0 ? j : 0;
    }

    /** 去掉「关闭」后的档位集合，供 {@link #resolve} 使用。 */
    private static List<String> withoutOff(List<String> choices) {
        List<String> out = new ArrayList<String>();
        for (String c : choices) {
            if (!OFF.equalsIgnoreCase(c)) out.add(c);
        }
        return out;
    }

    /** 把 {@code low,high} 这种存储格式拆成列表（去空、去重、按档位顺序排列）。 */
    static List<String> parse(String csv) {
        List<String> out = new ArrayList<String>();
        if (csv == null || csv.trim().length() == 0) return out;
        String[] parts = csv.split(",");
        for (String p : parts) {
            String v = p == null ? "" : p.trim().toLowerCase(Locale.US);
            if (v.length() > 0 && !out.contains(v)) out.add(v);
        }
        sort(out);
        return out;
    }

    /** 序列化为 {@code low,high}；空集合返回空串。 */
    static String join(List<String> levels) {
        if (levels == null || levels.isEmpty()) return "";
        List<String> copy = new ArrayList<String>(levels);
        sort(copy);
        StringBuilder sb = new StringBuilder();
        for (String l : copy) {
            if (l == null || l.length() == 0) continue;
            if (sb.length() > 0) sb.append(',');
            sb.append(l);
        }
        return sb.toString();
    }

    /** 升序排（省 → 费）；未知档位排在最后，保持相对顺序。 */
    static void sort(List<String> list) {
        java.util.Collections.sort(list, new java.util.Comparator<String>() {
            public int compare(String a, String b) {
                int ia = indexOf(a);
                int ib = indexOf(b);
                if (ia < 0) ia = Integer.MAX_VALUE;
                if (ib < 0) ib = Integer.MAX_VALUE;
                return ia - ib;
            }
        });
    }

    /** 中文串，如「低、高、最高」。 */
    static String describe(List<String> levels) {
        if (levels == null || levels.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (String l : levels) {
            if (sb.length() > 0) sb.append('、');
            sb.append(label(l));
        }
        return sb.toString();
    }

    /**
     * 落档：只把「选不了的那一项」改掉，其余原样下发。
     *
     * <p>唯一的例外是 {@code off}：模型确实关不掉时（端点明确拒收关闭写法）落到
     * 最低档，避免「界面已经没有关闭项、请求却还在试图关闭」。
     *
     * <p>六档一律原样下发，不再按探测集合或家族先验替换。理由有两条：
     * <ul>
     *   <li>档位强度的探测结论不可信（实测档内波动大于档间差异），按它替换等于
     *       拿一个测不准的结果去改写用户明确的选择；</li>
     *   <li>端点对不认识的档位几乎一律回 200 并静默忽略，替换并不会更「安全」，
     *       只会让界面显示的和实际发出去的对不上。</li>
     * </ul>
     *
     * @param global 全局档位，可能为 null / "off"
     * @param available 模型的可用档位集合，可为空；只剩「off 能不能关」这一层含义
     * @return 实际要下发的档位
     */
    static String resolve(String global, List<String> available) {
        return resolve(global, available, true);
    }

    /**
     * @param offSupported 模型能否真正关掉思考。false 且全局是 off 时落到最低档。
     */
    static String resolve(String global, List<String> available, boolean offSupported) {
        if (global == null || global.length() == 0) return global;
        if (OFF.equalsIgnoreCase(global)) {
            if (offSupported || available == null || available.isEmpty()) return global;
            return lowest(available);
        }
        return global;
    }

    /** 集合里强度最低的档位；没有可识别档位时返回集合第一项。 */
    static String lowest(List<String> available) {
        if (available == null || available.isEmpty()) return "";
        String best = null;
        for (String l : available) {
            int li = indexOf(l);
            if (li < 0) continue;
            if (best == null || li < indexOf(best)) best = l;
        }
        return best == null ? available.get(0) : best;
    }

    /** 集合里强度最高的档位；没有可识别档位时返回集合第一项。 */
    static String highest(List<String> available) {
        if (available == null || available.isEmpty()) return "";
        String best = null;
        for (String l : available) {
            int li = indexOf(l);
            if (li < 0) continue;
            if (best == null || li > indexOf(best)) best = l;
        }
        return best == null ? available.get(0) : best;
    }

    /**
     * 档位 → {@code reasoning_effort} 取值。
     *
     * <p>六档直接同名字段下发：OpenAI 认 minimal/low/medium/high，DeepSeek 与
     * Anthropic 认 max，{@code xhigh} 在部分端点上是别名。下发原值而不是压成
     * high/max，探测才能逐档验证「这个词这个端点收不收」。
     */
    static String reasoningEffort(String level) {
        String v = level == null ? "" : level.trim().toLowerCase(Locale.US);
        if (v.length() == 0 || OFF.equals(v)) return null;
        return v;
    }

    /**
     * 档位 → {@code thinking_budget} 数值（boolean 型端点的预算写法）。
     *
     * <p>这套端点的档位本就只是「预算大小」，探测时若逐档发同一个数值，
     * 六档结果必然一致，等于没探。所以每档给一个可区分的预算，
     * 让端点自己的下限校验（如 Anthropic 要求 ≥1024）能真正体现出来。
     */
    static int budget(String level) {
        int i = indexOf(level);
        switch (i) {
            case 0: return 1024;   // minimal
            case 1: return 2048;   // low
            case 2: return 4096;   // medium（与旧版一致）
            case 3: return 8192;
            case 4: return 16384;
            case 5: return 32768;  // max（旧版 high 的预算）
            default: return 4096;
        }
    }
}
