package xyz.zip8919.app.aichat;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 系统提示词的来源状态：内置默认，或用户自定义。
 *
 * <p>内置默认的正文在 {@code strings_ui.xml} 里随安装包一起更新。选内置默认时
 * <b>不落盘任何提示词内容</b>，每次请求现取，所以版本一升级就是最新的那一份；
 * 用户点「改用自定义」后才把正文写进 {@code system_prompt}，此后不再跟随版本，
 * 直到点「恢复默认」。
 *
 * <p>自定义内容为空时保存的就是空提示词：不回退内置默认。要回到默认请点
 * 「恢复默认」按钮，切换按钮与提示词内容互不干扰。
 */
final class PromptMode {

    /** 与 {@link SettingsActivity#PREFS_NAME} 同一个存储文件。 */
    static final String PREFS_NAME = "aichat_settings";
    /** 自定义提示词正文。只在 {@code custom} 为 true 时有意义。 */
    static final String KEY_SYSTEM_PROMPT = "system_prompt";
    /** 是否使用自定义提示词。缺省 false，即内置默认。 */
    static final String KEY_CUSTOM = "system_prompt_custom";

    /**
     * 一次性迁移标记。老版本把默认提示词全文填进输入框，用户点一次「保存」就
     * 把当时的文案固化成了自定义内容，此后升级再也拿不到新版默认。
     */
    private static final String KEY_MIGRATED = "system_prompt_migrated_v1_26_5";

    private PromptMode() {
    }

    static boolean isCustom(Context ctx) {
        return prefs(ctx).getBoolean(KEY_CUSTOM, false);
    }

    static void setCustom(Context ctx, boolean custom) {
        prefs(ctx).edit().putBoolean(KEY_CUSTOM, custom).apply();
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS_NAME, 0);
    }

    /**
     * 升级时把用户保存过的旧提示词收进预设，然后切回内置默认。
     *
     * <p>与当前默认文案相同的（用户只是点过保存，没改过内容）直接清空，不占预设位；
     * 确实改过的备份成「升级前的提示词」，预设已满 20 个时保持自定义不动，
     * 宁可这次不跟随版本，也不丢用户写过的内容。
     *
     * <p>空内容的判定与 1.29.9「空白保存就是空提示词」对齐：
     * <ul>
     *   <li>{@code saved} 为 null 或长度为 0：视为从未设置，保持内置默认并清空键；</li>
     *   <li>{@code saved} 非空但全是空白：视为用户保存过的空提示词，保持自定义、
     *       把 {@code KEY_SYSTEM_PROMPT} 落成空串，<b>不</b>调用
     *       {@link PresetStore#backupOnce} 去备份空内容；</li>
     *   <li>其它非空内容：按原逻辑与默认模板比较，不同则尝试备份，备份失败
     *       （预设已满）才保持自定义且不清空原文。</li>
     * </ul>
     */
    static void migrateIfNeeded(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (p.getBoolean(KEY_MIGRATED, false)) return;

        String saved = p.getString(KEY_SYSTEM_PROMPT, "");
        boolean custom = false;
        boolean blankCustom = false;
        if (saved == null || saved.length() == 0) {
            // 从未设置：按内置默认处理，下面会清空键
        } else if (saved.trim().length() == 0) {
            // 非空但全空白：用户保存过空提示词，保持自定义且不备份空内容
            custom = true;
            blankCustom = true;
        } else {
            String body = saved.trim();
            boolean sameAsDefault = body.equals(
                    SettingsActivity.defaultSystemPromptTemplate().trim());
            // 与默认一致 = 用户没改过；备份失败（预设已满）= 只能留着自定义
            if (!sameAsDefault && !PresetStore.backupOnce(ctx, body,
                    Strings.get(R.string.promptmode_001))) {
                custom = true;
            }
        }

        SharedPreferences.Editor e = p.edit()
                .putBoolean(KEY_CUSTOM, custom)
                .putBoolean(KEY_MIGRATED, true);
        // 未自定义时清空旧内容；空白自定义也要把原文落成空串而非保留空白
        if (!custom || blankCustom) e.putString(KEY_SYSTEM_PROMPT, "");
        e.apply();
        LogUtil.i("PromptMode", "migrate: saved=%d chars, custom=%s", saved == null ? 0 : saved.length(), custom);
    }
}
