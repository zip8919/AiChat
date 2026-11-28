package xyz.zip8919.app.aichat;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 「档位一律原样下发」与「旧探测结论作废」的离线验证（纯 JDK）。
 *
 * <p>前提：档位强度实测分不出档间差异（同题同档三次 8 / 968 / 8 token），
 * 能力探测只回答「能不能关」。因此：
 * <ul>
 *   <li>用户选的六档必须<b>原样</b>进请求，不能被家族表或旧档位集合替换——
 *       替换会让界面显示的档位与实际发出去的对不上，正是这次要修的问题；</li>
 *   <li>唯一的例外是「关不掉却选了关闭」：落到最低档，避免请求还在试图关闭；</li>
 *   <li>下拉永远是六档全集（能关时再加「关闭」），不再按旧结论裁剪。</li>
 * </ul>
 */
public final class LevelPassThroughCheck {

    private static int failed = 0;
    private static int passed = 0;

    public static void main(String[] args) {
        // ---- 1. 六档原样下发，任何家族都不改写 ----
        String[] models = {"hy4-flash", "sensenova-6.8-flash", "o3-mini", "gpt-5.2",
                "deepseek-v4-flash", "gemini-3-pro", "grok-4", "完全没见过的模型"};
        for (String model : models) {
            for (String level : ThinkingLevels.ORDER) {
                // 旧结论：不论是「只认 high」还是「六档全支持」，都不该影响下发
                for (List<String> legacy : legacySets()) {
                    String actual = ThinkingLevels.resolve(level, legacy);
                    check(model + " 选 " + level + "（旧集合 " + legacy + "）原样下发，实际 " + actual,
                            level.equals(actual));
                }
            }
        }

        // ---- 2. off 原样下发；只有明确关不掉时才落到最低档 ----
        check("off 能关时原样下发", "off".equals(ThinkingLevels.resolve("off", null)));
        check("off 能关时原样下发（有旧集合）",
                "off".equals(ThinkingLevels.resolve("off", Arrays.asList("low", "high"))));
        check("关不掉 + off → 最低档",
                "low".equals(ThinkingLevels.resolve("off",
                        Arrays.asList("low", "medium"), false)));

        // ---- 3. 下拉：六档全集，能关时带「关闭」 ----
        List<String> canOff = ThinkingLevels.choices(true);
        List<String> cannotOff = ThinkingLevels.choices(false);
        List<String> expectCan = new ArrayList<String>(ThinkingLevels.ORDER);
        expectCan.add(0, ThinkingLevels.OFF);
        check("能关：关 + 六档 = " + canOff, canOff.equals(expectCan));
        check("关不掉：只有六档 = " + cannotOff, cannotOff.equals(ThinkingLevels.ORDER));

        // ---- 4. 旧结论被清空后，界面停在用户选的那一档 ----
        int pos = ThinkingLevels.indexIn(canOff, "xhigh");
        check("选 xhigh 时下拉停在 #" + pos, pos == canOff.indexOf("xhigh"));
        check("当前档位总能被选中，不会被落档挪走",
                ThinkingLevels.indexIn(canOff, "minimal") == canOff.indexOf("minimal"));

        // ---- 5. ModelInfo.clearLevels 真的清干净 ----
        ModelInfo m = new ModelInfo();
        m.setLevelList(Arrays.asList("high", "xhigh"));
        m.levelsUnverifiable = true;
        check("写入旧档位后 levelsProbed 为真", m.levelsProbed());
        m.clearLevels();
        check("clearLevels 后没有残留档位", !m.levelsProbed() && m.levelList().isEmpty());
        check("clearLevels 后 unverifiable 归零", !m.levelsUnverifiable);

        System.out.println();
        System.out.println("通过 " + passed + " 项，失败 " + failed + " 项");
        if (failed > 0) System.exit(1);
    }

    /** 旧版可能留下的几种档位集合：只认高档、全部支持、含自定义词。 */
    private static List<List<String>> legacySets() {
        List<List<String>> out = new ArrayList<List<String>>();
        out.add(new ArrayList<String>());
        out.add(new ArrayList<String>(ThinkingLevels.ORDER));
        out.add(new ArrayList<String>(Arrays.asList("high", "xhigh")));
        out.add(new ArrayList<String>(Arrays.asList("max")));
        return out;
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
