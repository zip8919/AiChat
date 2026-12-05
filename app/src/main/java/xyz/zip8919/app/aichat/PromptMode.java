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
 * <p>这与主题生成模板的「留空即恢复内置默认」是同一套约定，区别在于系统提示词
 * 需要一个可切换的显式状态——否则用户把自定义内容清空后，界面无法表达
 * 「现在又是内置默认了」。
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
     */
    static void migrateIfNeeded(Context ctx) {
        SharedPreferences p = prefs(ctx);
        if (p.getBoolean(KEY_MIGRATED, false)) return;

        String saved = p.getString(KEY_SYSTEM_PROMPT, "");
        boolean custom = false;
        if (saved != null && saved.trim().length() > 0) {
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
        if (!custom) e.putString(KEY_SYSTEM_PROMPT, "");
        e.apply();
        LogUtil.i("PromptMode", "migrate: saved=%d chars, custom=%s", saved == null ? 0 : saved.length(), custom);
    }
}
