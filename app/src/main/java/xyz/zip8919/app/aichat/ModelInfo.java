package xyz.zip8919.app.aichat;

public class ModelInfo {
    /** 请求里真正发给 API 的模型 ID，同时是全局唯一键。 */
    public String name;
    /**
     * 界面显示名称（可空）。
     *
     * <p>模型 ID 常常又长又难认（{@code deepseek-v4-flash-0731}），用户想显示成「快速版」
     * 时填这里。请求体仍然发 {@link #name}，两者互不影响。空值回退到 {@code name}。
     */
    public String displayName;
    /** 提供商唯一标识（{@link ProviderInfo#name}）。 */
    public String provider;
    public boolean supportsThinking;
    /**
     * 是否支持多模态输入（{@code content} 里放 {@code image_url} 块）。
     *
     * <p>默认关闭：把图片塞进请求体是「端点不认就整条 400」的操作，不能靠猜。
     * 用户在模型配置里显式勾上才发图；没勾时图片附件只写一行说明，
     * 不会让模型对着「看不见的图」瞎编。
     */
    public boolean supportsVision;

    /**
     * 是否支持工具调用（OpenAI function calling）。
     *
     * <p>默认开启：升级前所有模型都会收到 {@code tools} 数组，不能因为新增字段
     * 就让老配置悄悄失去工具能力。连通性测试测出「模型没有调用工具」时才关掉，
     * 请求侧据此不再下发 {@code tools}。
     */
    public boolean supportsTools = true;

    /**
     * 最近一次能力测试里基础连通性是否通过。
     *
     * <p>默认 true（没测过不标成不可用）。基础连通未通过是「模型/Key 不可用」的
     * 明确结论，列表上给「不可用」徽标；它不算测试失败，仍按「未得出结论」之外的
     * 正常结论展示。老配置没有这个字段，读取时按 true 处理。
     */
    public boolean basicOk = true;

    /**
     * 旧版探测留下的档位集合，逗号分隔（如 {@code low,high,max}）。
     *
     * <p><b>已停用</b>：档位强度实测分不出档间差异（同题同档三次 8 / 968 / 8 token），
     * 能力探测只回答「能不能关」。这个字段不再写入，配置加载时由一次性迁移清空，
     * 请求侧也不再按它落档（见 {@link ThinkingLevels#resolve}）。
     * 保留字段只为读得懂旧配置，不要在新代码里用它做判断。
     */
    @Deprecated
    public String thinkingLevels;

    /** 能力探测时间（毫秒）。0 表示从未探测，界面显示「未探测」。 */
    public long probedAt;

    /** 旧版「档位结论不可区分」标记。已停用，读取时一律清零。 */
    @Deprecated
    public boolean levelsUnverifiable;

    /**
     * 该模型无法关闭思考：探测或实际请求里确认「关」之后仍有推理痕迹。
     *
     * <p>为真时界面不再把「关闭」当成有效选项，避免用户以为开关失灵。
     * o 系列、Gemini Pro、部分推理专用模型属于这一类。
     */
    public boolean thinkingOffBlocked;

    /** 界面上一律用它，读不到显示名就回退模型 ID。 */
    public String label() {
        if (displayName != null && displayName.trim().length() > 0) return displayName.trim();
        return name == null ? "" : name;
    }

    /**
     * 唯一键：「提供商 + 模型 ID」。
     *
     * <p><b>为什么不能只用 name</b>：同一个模型 ID 在不同提供商各挂一份是常态
     * （{@code deepseek-v4-flash} 在 DeepSeek 官方与中转站都有），而
     * {@code deepseek-v4-flash} 这个名字本身并不唯一。早先用 name 当默认模型的
     * 标识，两条同名记录会<b>同时</b>在列表里显示「默认」，切换也分不清是哪一条。
     *
     * <p>分隔符用 U+001F（单元分隔符）：模型 ID 与提供商名都是可见字符，
     * 不可能出现控制字符，因此不会与真实名字产生歧义。存储层直接当普通字符串处理。
     */
    public String key() {
        return (provider == null ? "" : provider) + '\u001f' + (name == null ? "" : name);
    }

    /** 模型 ID 与提供商都相同，才算同一条配置。 */
    public boolean sameAs(ModelInfo other) {
        if (other == null) return false;
        return key().equals(other.key());
    }

    /** 旧逻辑遗留：解析 {@link #thinkingLevels}。字段本身已停用，新代码不要再调。 */
    @Deprecated
    public java.util.List<String> levelList() {
        return ThinkingLevels.parse(thinkingLevels);
    }

    /** 旧逻辑遗留：是否有旧版档位结论。新代码请用 {@code probedAt > 0} 判断「探过」。 */
    @Deprecated
    public boolean levelsProbed() {
        return thinkingLevels != null && thinkingLevels.trim().length() > 0;
    }

    /**
     * 清掉旧版留下的档位记录。
     *
     * <p>不再写新值进去：档位强度没有实测结论，配置里就不该留「支持哪几档」这种
     * 看起来像结论的东西。写空串而不是 null，序列化与读取两端都简单。
     */
    public void clearLevels() {
        thinkingLevels = "";
        levelsUnverifiable = false;
    }

    /** 写入档位集合（旧逻辑遗留；档位已不再探测，新代码用 {@link #clearLevels}）。 */
    @Deprecated
    public void setLevelList(java.util.List<String> levels) {
        thinkingLevels = ThinkingLevels.join(levels);
        if (thinkingLevels.length() > 0) supportsThinking = true;
    }

    public ModelInfo copy() {
        ModelInfo m = new ModelInfo();
        m.name = name;
        m.displayName = displayName;
        m.provider = provider;
        m.supportsThinking = supportsThinking;
        m.supportsVision = supportsVision;
        m.supportsTools = supportsTools;
        m.basicOk = basicOk;
        m.thinkingLevels = thinkingLevels;
        m.probedAt = probedAt;
        m.levelsUnverifiable = levelsUnverifiable;
        m.thinkingOffBlocked = thinkingOffBlocked;
        return m;
    }
}
